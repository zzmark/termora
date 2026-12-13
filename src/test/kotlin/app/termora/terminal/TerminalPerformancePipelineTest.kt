package app.termora.terminal

import app.termora.CancellableHandle
import app.termora.DisplayFrameIntervalTracker
import app.termora.FixedFrameIntervalProvider
import app.termora.PtyFrameIntervalProvider
import app.termora.PtyOutputDispatcher
import app.termora.PtyOutputScheduler
import app.termora.addons.zmodem.ZModemPtyConnectorAdaptor
import app.termora.frameIntervalNanosForRefreshRate
import app.termora.terminal.panel.TerminalBlink
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.awt.DisplayMode
import java.lang.management.ManagementFactory
import javax.swing.JPanel
import kotlin.system.measureTimeMillis
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import app.termora.terminal.document.DocumentImpl
import app.termora.terminal.document.TerminalLine
import app.termora.terminal.document.CharBuffer
import app.termora.terminal.document.TextStyle
import app.termora.terminal.model.DataListener
import app.termora.terminal.model.TerminalModel
import app.termora.terminal.model.TerminalModelImpl
import app.termora.terminal.model.ScrollingModel
import app.termora.terminal.parser.TerminalReader
import app.termora.terminal.document.Null

class TerminalPerformancePipelineTest {

    @Test
    fun `terminal line tracks version, ascii fast path, blink flag, and grapheme cache`() {
        val line = TerminalLine.createBlank(10, TextStyle.Default)
        val v0 = line.version
        assertTrue(line.isAsciiOnly())
        assertFalse(line.hasBlink())
        assertEquals(0, line.effectiveLength())

        line.write(0, CharBuffer("hello", TextStyle.Default))
        assertTrue(line.version > v0)
        assertTrue(line.isAsciiOnly())
        assertEquals(5, line.effectiveLength())

        val v1 = line.version
        line.wrapped = false
        assertEquals(v1, line.version)
        line.wrapped = true
        assertTrue(line.version > v1)

        line.write(5, CharBuffer("!", TextStyle.Default.blink(true)))
        assertTrue(line.hasBlink())
        assertTrue(line.isAsciiOnly())

        line.eraseChars(5, 1, TextStyle.Default)
        assertFalse(line.hasBlink())

        // 非 ASCII 与样式化空尾格应与 characters() 保持一致
        line.write(0, CharBuffer("你好😂e\u0301", TextStyle.Default.foreground(3)))
        line.eraseChars(7, 3, Char.Null, TextStyle.Default.background(2))
        val cells = line.renderedCells()
        val chars = line.characters()
        assertEquals(cells.size, chars.size)
        for (i in cells.indices) {
            assertEquals(cells[i].text, chars[i].first)
            assertEquals(cells[i].style, chars[i].second)
            assertEquals(cells[i].width, chars[i].third)
        }
    }

    @Test
    fun `terminal reader circular buffer handles wraparound, growth, addFirst, and clear`() {
        val reader = TerminalReader()
        assertTrue(reader.isEmpty())
        assertNull(reader.peek())
        assertFailsWith<NoSuchElementException> { reader.read() }

        // 先写再读制造 head/tail 回绕
        reader.addLast("0".repeat(900))
        repeat(800) { reader.read() }
        // 现在跨越初始 1024 容量边界并触发多次扩容
        val payload = "ABC-".repeat(1200)
        reader.addLast(payload)
        reader.addFirst('>')
        reader.addFirst(listOf('<', '!'))
        reader.addLast(listOf('@', '#'))

        assertEquals('<', reader.peek())
        assertEquals('<', reader.read())
        assertEquals('!', reader.read())
        assertEquals('>', reader.read())

        val out = StringBuilder()
        while (reader.isNotEmpty()) {
            out.append(reader.read())
        }
        assertEquals("0".repeat(100) + payload + "@#", out.toString())

        reader.addLast("\t\u001b\u0007\rZ")
        assertEquals("TABESCBELCRZ", reader.toString())
        reader.clear()
        assertTrue(reader.isEmpty())
    }

    @Test
    fun `terminal line buffer overflow, deleteLines, insertLines, and resize preserve semantics`() {
        val terminal = object : VisualTerminal() {
            private val self = this
            private val model = object : TerminalModelImpl(self) {
                override fun getMaxRows(): Int = 5
            }

            override fun getTerminalModel(): TerminalModel = model
        }
        terminal.getTerminalModel().resize(5, 20)

        var overflowCalls = 0
        var totalOverflow = 0
        terminal.getTerminalModel().addDataListener(object : DataListener {
            override fun onChanged(key: DataKey<*>, data: Any) {
                if (key == DocumentImpl.OverflowLines) {
                    overflowCalls++
                    totalOverflow += data as Int
                }
            }
        })

        // 写入 15 行（screen 5 行 + history 上限 5 行 => 应淘汰 5 行）
        val input = (1..15).joinToString("\r\n") { "line-$it" }
        terminal.write(input)

        val buf = terminal.getDocument().getCurrentTerminalLineBuffer()
        assertEquals(5, buf.getBufferCount())
        assertEquals(10, buf.getLineCount())
        assertEquals(5, totalOverflow)
        assertTrue(overflowCalls <= 5)

        // 局部滚动区 insertLines / deleteLines
        buf.deleteLines(2, 4, 1)
        buf.insertLines(2, 4, 1)
        assertEquals(10, buf.getLineCount())

        // resize 重排并保持选区可映射
        terminal.getSelectionModel().setSelection(Position(2, 1), Position(3, 5))
        terminal.getTerminalModel().resize(6, 10)
        assertTrue(terminal.getSelectionModel().hasSelection())
    }

    @Test
    fun `visual terminal write batches scroll events to at most one per write`() {
        val terminal = VisualTerminal()
        terminal.getTerminalModel().resize(5, 20)
        var scrollEvents = 0
        var writtenEvents = 0
        terminal.getTerminalModel().addDataListener(object : DataListener {
            override fun onChanged(key: DataKey<*>, data: Any) {
                if (key == ScrollingModel.Scroll) scrollEvents++
                if (key == VisualTerminal.Written) writtenEvents++
            }
        })

        val text = (1..100).joinToString("") { "\u001b[32mline-$it\u001b[0m\r\n" }
        terminal.write(text)

        assertEquals(1, writtenEvents)
        assertEquals(1, scrollEvents)
        assertEquals(
            terminal.getScrollingModel().getMaxVerticalScrollOffset(),
            terminal.getScrollingModel().getVerticalScrollOffset()
        )
    }

    private class FakeScheduler(var nowNanos: Long = 100_000_000L) : PtyOutputScheduler {
        val immediateQueue = ArrayDeque<() -> Unit>()
        val delayedQueue = mutableListOf<Pair<Int, () -> Unit>>()

        override fun nanoTime(): Long = nowNanos

        override fun invokeLater(task: () -> Unit) {
            immediateQueue.addLast(task)
        }

        override fun scheduleDelayed(delayMs: Int, task: () -> Unit): CancellableHandle {
            val entry = delayMs to task
            delayedQueue.add(entry)
            return object : CancellableHandle {
                override fun cancel() {
                    delayedQueue.remove(entry)
                }
            }
        }

        fun runImmediateAll() {
            while (immediateQueue.isNotEmpty()) {
                immediateQueue.removeFirst().invoke()
            }
        }
    }

    @Test
    fun `pty output dispatcher delivers idle first chunk immediately, coalesces burst, applies backpressure, and flushes on eof`() =
        runBlocking {
            val scheduler = FakeScheduler()
            val delivered = mutableListOf<String>()
            val dispatcher = PtyOutputDispatcher(
                scheduler = scheduler,
                frameIntervalProvider = FixedFrameIntervalProvider(16_000_000L),
                maxPendingChars = 20,
                maxDrainCharsPerFrame = 15,
                onBatch = { delivered.add(it) }
            )

            // 1. 空闲首包立即 invokeLater
            dispatcher.enqueue("A")
            assertEquals(1, scheduler.immediateQueue.size)
            assertTrue(scheduler.delayedQueue.isEmpty())
            scheduler.runImmediateAll()
            assertEquals(listOf("A"), delivered)

            // 2. 帧内连续包应合批并仅排一个 delayed timer
            scheduler.nowNanos += 2_000_000L
            dispatcher.enqueue("BB")
            dispatcher.enqueue("CC")
            dispatcher.enqueue("DD")
            assertEquals(0, scheduler.immediateQueue.size)
            assertEquals(1, scheduler.delayedQueue.size)

            // 触发 delayed timer
            scheduler.nowNanos += 16_000_000L
            val delayed = scheduler.delayedQueue.toList()
            scheduler.delayedQueue.clear()
            delayed.forEach { it.second.invoke() }
            assertEquals(listOf("A", "BBCCDD"), delivered)

            // 3. 背压：超过 maxPendingChars(20) 后挂起，直到 drain 释放
            scheduler.nowNanos += 20_000_000L
            dispatcher.enqueue("012345678901234567890") // 21 chars >= 20
            val resumed = CompletableDeferred<Unit>()
            val blockedProducer = launch {
                dispatcher.enqueue("TAIL")
                resumed.complete(Unit)
            }
            // 让协程跑到 await
            kotlinx.coroutines.yield()
            assertFalse(resumed.isCompleted)

            // drain 释放空间
            scheduler.runImmediateAll()
            scheduler.delayedQueue.toList().also { scheduler.delayedQueue.clear() }.forEach { it.second.invoke() }
            resumed.await()
            blockedProducer.join()

            // 4. EOF 时即使超过 maxDrainCharsPerFrame 也必须取消延迟 timer 并一次写完剩余数据
            scheduler.nowNanos += 2_000_000L
            dispatcher.enqueue("1234567890")
            dispatcher.enqueue("abcdefghij")
            dispatcher.flushOnEof()
            assertTrue(scheduler.delayedQueue.isEmpty())
            scheduler.runImmediateAll()
            assertEquals("A" + "BBCCDD" + "012345678901234567890" + "TAIL" + "1234567890abcdefghij", delivered.joinToString(""))
        }

    @Test
    fun `pty output dispatcher cancel drops pending data and wakes producer`() = runBlocking {
        val scheduler = FakeScheduler()
        val delivered = mutableListOf<String>()
        val dispatcher = PtyOutputDispatcher(
            scheduler = scheduler,
            maxPendingChars = 5,
            onBatch = { delivered.add(it) }
        )

        dispatcher.enqueue("123456")
        val woken = CompletableDeferred<Boolean>()
        val job = launch {
            try {
                dispatcher.enqueue("more")
                woken.complete(true)
            } catch (_: kotlinx.coroutines.CancellationException) {
                woken.complete(false)
            }
        }
        kotlinx.coroutines.yield()
        dispatcher.cancel()
        assertFalse(woken.await())
        job.join()
        assertTrue(scheduler.delayedQueue.isEmpty())
        scheduler.runImmediateAll()
        assertTrue(delivered.isEmpty())
    }

    @Test
    fun `frameIntervalNanosForRefreshRate clamps to 30Hz-144Hz and falls back to 60Hz`() {
        assertEquals(1_000_000_000L / 60, frameIntervalNanosForRefreshRate(-1))
        assertEquals(1_000_000_000L / 60, frameIntervalNanosForRefreshRate(DisplayMode.REFRESH_RATE_UNKNOWN))
        assertEquals(1_000_000_000L / 30, frameIntervalNanosForRefreshRate(15))
        assertEquals(1_000_000_000L / 30, frameIntervalNanosForRefreshRate(29))
        assertEquals(1_000_000_000L / 30, frameIntervalNanosForRefreshRate(30))
        assertEquals(1_000_000_000L / 60, frameIntervalNanosForRefreshRate(60))
        assertEquals(1_000_000_000L / 120, frameIntervalNanosForRefreshRate(120))
        assertEquals(1_000_000_000L / 144, frameIntervalNanosForRefreshRate(144))
        assertEquals(1_000_000_000L / 144, frameIntervalNanosForRefreshRate(240))
        assertEquals(1_000_000_000L / 144, frameIntervalNanosForRefreshRate(360))
    }

    @Test
    fun `display frame interval tracker caches clamped rate, reacts to graphicsConfiguration and stale recheck, and stops on dispose`() {
        class TestPanel : JPanel() {
            fun fireGraphicsConfigChange() {
                firePropertyChange("graphicsConfiguration", Any(), Any())
            }
        }

        val panel = TestPanel()
        var nowNanos = 10_000_000_000L
        var currentHz = 240
        var readCount = 0
        val tracker = DisplayFrameIntervalTracker(
            component = panel,
            refreshRateReader = {
                readCount++
                currentHz
            },
            nanoTimeProvider = { nowNanos },
            recheckIntervalNanos = 2_000_000_000L,
        )

        assertEquals(1, readCount)
        assertEquals(1_000_000_000L / 144, tracker.currentFrameIntervalNanos())

        // 未到复检周期不重读
        currentHz = 60
        nowNanos += 1_000_000_000L
        tracker.refreshOnEdtIfStale(nowNanos)
        assertEquals(1, readCount)
        assertEquals(1_000_000_000L / 144, tracker.currentFrameIntervalNanos())

        // 到 2s 复检周期后更新
        nowNanos += 1_000_000_000L
        tracker.refreshOnEdtIfStale(nowNanos)
        assertEquals(2, readCount)
        assertEquals(1_000_000_000L / 60, tracker.currentFrameIntervalNanos())

        // graphicsConfiguration 变化时即使仍在 2s 窗口内也立即更新
        currentHz = 120
        nowNanos += 100_000_000L
        panel.fireGraphicsConfigChange()
        assertEquals(3, readCount)
        assertEquals(1_000_000_000L / 120, tracker.currentFrameIntervalNanos())

        // dispose 后不再响应任何刷新或监听器
        tracker.dispose()
        assertEquals(0, panel.getPropertyChangeListeners("graphicsConfiguration").size)
        currentHz = 30
        nowNanos += 5_000_000_000L
        tracker.refreshOnEdtIfStale(nowNanos)
        panel.fireGraphicsConfigChange()
        assertEquals(3, readCount)
        assertEquals(1_000_000_000L / 120, tracker.currentFrameIntervalNanos())
    }

    @Test
    fun `pty output dispatcher dynamically adapts delay when frame interval changes`() = runBlocking {
        val scheduler = FakeScheduler()
        var currentInterval = frameIntervalNanosForRefreshRate(60)
        var refreshCalls = 0
        val provider = object : PtyFrameIntervalProvider {
            override fun currentFrameIntervalNanos(): Long = currentInterval
            override fun refreshOnEdtIfStale(nowNanos: Long) {
                refreshCalls++
            }
        }
        val delivered = mutableListOf<String>()
        val dispatcher = PtyOutputDispatcher(
            scheduler = scheduler,
            frameIntervalProvider = provider,
            onBatch = { delivered.add(it) }
        )

        // 1. 60Hz (16_666_666ns) 下首包立即交付，2ms 后进包应排 15ms timer
        dispatcher.enqueue("1")
        scheduler.runImmediateAll()
        assertEquals(1, refreshCalls)

        scheduler.nowNanos += 2_000_000L
        dispatcher.enqueue("2")
        assertEquals(1, scheduler.delayedQueue.size)
        assertEquals(15, scheduler.delayedQueue[0].first)

        // 2. 切换为 144Hz (6_944_444ns)，drain 后 2ms 进包应排 5ms timer
        currentInterval = frameIntervalNanosForRefreshRate(144)
        scheduler.nowNanos += 15_000_000L
        val delayed1 = scheduler.delayedQueue.toList()
        scheduler.delayedQueue.clear()
        delayed1.forEach { it.second.invoke() }
        assertEquals(2, refreshCalls)

        scheduler.nowNanos += 2_000_000L
        dispatcher.enqueue("3")
        assertEquals(1, scheduler.delayedQueue.size)
        assertEquals(5, scheduler.delayedQueue[0].first)

        // 3. 切换为 30Hz (33_333_333ns)，drain 后 2ms 进包应排 32ms timer
        currentInterval = frameIntervalNanosForRefreshRate(30)
        scheduler.nowNanos += 5_000_000L
        val delayed2 = scheduler.delayedQueue.toList()
        scheduler.delayedQueue.clear()
        delayed2.forEach { it.second.invoke() }
        assertEquals(3, refreshCalls)

        scheduler.nowNanos += 2_000_000L
        dispatcher.enqueue("4")
        assertEquals(1, scheduler.delayedQueue.size)
        assertEquals(32, scheduler.delayedQueue[0].first)

        scheduler.nowNanos += 32_000_000L
        scheduler.delayedQueue.toList().also { scheduler.delayedQueue.clear() }.forEach { it.second.invoke() }
        assertEquals(listOf("1", "2", "3", "4"), delivered)
    }

    @Test
    fun `zmodem in-place prefix matching handles all edge positions`() {
        val prefix = charArrayOf('*', '*', '\u0018')
        assertEquals(0, ZModemPtyConnectorAdaptor.indexOf("**\u0018B00".toCharArray(), 6, prefix))
        assertEquals(3, ZModemPtyConnectorAdaptor.indexOf("abc**\u0018".toCharArray(), 6, prefix))
        assertEquals(1, ZModemPtyConnectorAdaptor.indexOf("***\u0018".toCharArray(), 4, prefix))
        assertEquals(-1, ZModemPtyConnectorAdaptor.indexOf("hello**\u0018".toCharArray(), 7, prefix))
        assertEquals(-1, ZModemPtyConnectorAdaptor.indexOf("**".toCharArray(), 2, prefix))
    }

    @Test
    fun `terminal blink ticks only when enabled and past reset window`() {
        var enabled = false
        val terminal = VisualTerminal()
        val blink = TerminalBlink.createForTest(terminal) { enabled }

        assertTrue(blink.cursorBlink)
        assertFalse(blink.tickCursorBlink(System.nanoTime() + 1_000_000_000L))

        enabled = true
        // 刚刚触发写入 reset，500ms 内应保持显示
        terminal.write("x")
        assertFalse(blink.tickCursorBlink(System.nanoTime() + 100_000_000L))
        assertTrue(blink.cursorBlink)

        // 超过 500ms 后应翻转状态
        assertTrue(blink.tickCursorBlink(System.nanoTime() + 600_000_000L))
        assertFalse(blink.cursorBlink)
        assertTrue(blink.tickCursorBlink(System.nanoTime() + 1_100_000_000L))
        assertTrue(blink.cursorBlink)
        blink.dispose()
    }

    @Test
    fun `high throughput parser benchmark completes cleanly`() {
        val terminal = VisualTerminal()
        terminal.getTerminalModel().resize(40, 120)
        val line = "\u001b[32m2026-12-13 INFO\u001b[0m processing item #12345 status=OK elapsed=3ms\r\n"
        val chunk = line.repeat(200)
        val ms = measureTimeMillis {
            repeat(50) {
                terminal.write(chunk)
            }
        }
        println("Parsed 10,000 colored lines in ${ms}ms")
        assertTrue(terminal.getDocument().getLineCount() > 0)
    }

    @Test
    @DisplayName("单次写入 128 KiB 无换行长行不发生平方级临时内存分配")
    fun testLongUnwrappedLineWriteAvoidsQuadraticAllocation() {
        val terminal = VisualTerminal()
        terminal.getTerminalModel().resize(40, 80)

        // 预热延迟初始化组件
        terminal.write("A".repeat(2048))
        terminal.getDocument().eraseInDisplay(2)
        terminal.getDocument().eraseInDisplay(3)
        terminal.getCursorModel().move(1, 1)

        val payload = "B".repeat(128 * 1024)
        val threadBean = ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean
        val tid = Thread.currentThread().threadId()
        val beforeBytes = threadBean?.getThreadAllocatedBytes(tid) ?: -1L

        terminal.write(payload)

        val afterBytes = threadBean?.getThreadAllocatedBytes(tid) ?: -1L
        val doc = terminal.getDocument()
        assertEquals(1639, doc.getLineCount())
        assertEquals("B".repeat(80), doc.getLine(1).getText())
        assertEquals("B".repeat(32), doc.getLine(1639).getText())
        assertEquals(Position(x = 33, y = 40), terminal.getCursorModel().getPosition())
        if (beforeBytes >= 0 && afterBytes >= beforeBytes) {
            val allocated = afterBytes - beforeBytes
            assertTrue(
                allocated < 32L * 1024L * 1024L,
                "Expected linear allocation < 32 MiB for 128 KiB write, actual=${allocated / (1024 * 1024)} MiB"
            )
        }
    }
}
