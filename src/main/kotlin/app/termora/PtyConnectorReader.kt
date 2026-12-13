package app.termora

import app.termora.terminal.pty.PtyConnector
import app.termora.terminal.Terminal
import app.termora.tlog.TerminalLoggerDataListener
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import org.slf4j.LoggerFactory
import java.awt.Component
import java.awt.DisplayMode
import java.awt.GraphicsEnvironment
import java.beans.PropertyChangeListener
import javax.swing.SwingUtilities
import javax.swing.Timer
import kotlin.time.Duration.Companion.milliseconds

internal const val MIN_PTY_REFRESH_RATE_HZ = 30
internal const val MAX_PTY_REFRESH_RATE_HZ = 144
internal const val DEFAULT_PTY_REFRESH_RATE_HZ = 60
internal const val REFRESH_RATE_RECHECK_INTERVAL_NANOS = 2_000_000_000L

internal fun frameIntervalNanosForRefreshRate(refreshRateHz: Int): Long {
    val effectiveHz = if (refreshRateHz <= 0) {
        DEFAULT_PTY_REFRESH_RATE_HZ
    } else {
        refreshRateHz.coerceIn(MIN_PTY_REFRESH_RATE_HZ, MAX_PTY_REFRESH_RATE_HZ)
    }
    return 1_000_000_000L / effectiveHz
}

internal val DEFAULT_PTY_FRAME_INTERVAL_NANOS =
    frameIntervalNanosForRefreshRate(DEFAULT_PTY_REFRESH_RATE_HZ)

internal interface PtyFrameIntervalProvider {
    fun currentFrameIntervalNanos(): Long
    fun refreshOnEdtIfStale(nowNanos: Long) {}
}

internal class FixedFrameIntervalProvider(
    private val intervalNanos: Long,
) : PtyFrameIntervalProvider {
    override fun currentFrameIntervalNanos(): Long = intervalNanos
}

private fun readComponentRefreshRateHz(component: Component): Int {
    val gc = component.graphicsConfiguration
    if (gc != null) {
        return gc.device?.displayMode?.refreshRate ?: DisplayMode.REFRESH_RATE_UNKNOWN
    }
    if (GraphicsEnvironment.isHeadless()) {
        return DisplayMode.REFRESH_RATE_UNKNOWN
    }
    return GraphicsEnvironment.getLocalGraphicsEnvironment().defaultScreenDevice.displayMode.refreshRate
}

/**
 * 追踪组件所在显示器的刷新率，将输出帧间隔钳位到 30Hz–144Hz（未知或 headless 时回退 60Hz），
 * 通过 `@Volatile` 缓存供 IO 线程无锁读取，并在 EDT 定时复检以兜底刷新率热切换。
 */
internal class DisplayFrameIntervalTracker(
    private val component: Component,
    private val refreshRateReader: () -> Int = { readComponentRefreshRateHz(component) },
    private val nanoTimeProvider: () -> Long = System::nanoTime,
    private val recheckIntervalNanos: Long = REFRESH_RATE_RECHECK_INTERVAL_NANOS,
) : PtyFrameIntervalProvider, Disposable {

    @Volatile
    private var cachedFrameIntervalNanos: Long

    @Volatile
    private var lastRefreshNanos: Long

    @Volatile
    private var disposed = false

    private val propertyChangeListener = PropertyChangeListener {
        refreshNow(nanoTimeProvider())
    }

    init {
        lastRefreshNanos = nanoTimeProvider()
        cachedFrameIntervalNanos = frameIntervalNanosForRefreshRate(safeReadRefreshRate())
        component.addPropertyChangeListener("graphicsConfiguration", propertyChangeListener)
    }

    private fun safeReadRefreshRate(): Int {
        return try {
            refreshRateReader()
        } catch (_: Throwable) {
            DisplayMode.REFRESH_RATE_UNKNOWN
        }
    }

    private fun refreshNow(nowNanos: Long) {
        if (disposed) return
        cachedFrameIntervalNanos = frameIntervalNanosForRefreshRate(safeReadRefreshRate())
        lastRefreshNanos = nowNanos
    }

    override fun currentFrameIntervalNanos(): Long = cachedFrameIntervalNanos

    override fun refreshOnEdtIfStale(nowNanos: Long) {
        if (disposed) return
        if (nowNanos - lastRefreshNanos >= recheckIntervalNanos) {
            refreshNow(nowNanos)
        }
    }

    override fun dispose() {
        disposed = true
        component.removePropertyChangeListener("graphicsConfiguration", propertyChangeListener)
    }
}

internal interface PtyOutputScheduler {
    fun nanoTime(): Long
    fun invokeLater(task: () -> Unit)
    fun scheduleDelayed(delayMs: Int, task: () -> Unit): CancellableHandle
}

internal interface CancellableHandle {
    fun cancel()
}

private object SwingPtyOutputScheduler : PtyOutputScheduler {
    override fun nanoTime(): Long = System.nanoTime()

    override fun invokeLater(task: () -> Unit) {
        SwingUtilities.invokeLater(task)
    }

    override fun scheduleDelayed(delayMs: Int, task: () -> Unit): CancellableHandle {
        val timer = Timer(delayMs) { task() }
        timer.isRepeats = false
        timer.start()
        return object : CancellableHandle {
            override fun cancel() {
                timer.stop()
            }
        }
    }
}

/**
 * 带背压与自适应刷新率合批的 PTY 输出调度器：
 * - 空闲时首包立即投递 EDT（0ms 回显延迟）
 * - 高吞吐刷屏时按当前显示器刷新率（30Hz–144Hz，未知回退 60Hz）窗口合批写入并限制单帧字符数，避免堵死 EDT
 */
internal class PtyOutputDispatcher(
    private val scheduler: PtyOutputScheduler = SwingPtyOutputScheduler,
    private val frameIntervalProvider: PtyFrameIntervalProvider = FixedFrameIntervalProvider(
        DEFAULT_PTY_FRAME_INTERVAL_NANOS
    ),
    private val maxPendingChars: Int = 256 * 1024,
    private val maxDrainCharsPerFrame: Int = 128 * 1024,
    private val onBatch: (String) -> Unit,
) {
    private val lock = Any()
    private val pending = ArrayDeque<String>()
    private var pendingChars = 0
    private var scheduled = false
    private var cancelled = false
    private var eofReached = false
    private var hasDrained = false
    private var lastDrainNanos = 0L
    private var spaceAvailable: CompletableDeferred<Unit>? = null
    private var pendingTimerHandle: CancellableHandle? = null

    private fun currentFrameIntervalNanos(): Long {
        return frameIntervalProvider.currentFrameIntervalNanos().coerceAtLeast(1_000_000L)
    }

    suspend fun enqueue(text: String) {
        if (text.isEmpty()) return

        while (true) {
            var waitDeferred: CompletableDeferred<Unit>? = null
            var scheduleAction = 0 // 0=none, 1=invokeLater, 2=delayed
            var delayMs = 0

            synchronized(lock) {
                if (cancelled) return
                if (pendingChars >= maxPendingChars && pending.isNotEmpty()) {
                    val existing = spaceAvailable
                    waitDeferred = if (existing != null && !existing.isCompleted) {
                        existing
                    } else {
                        CompletableDeferred<Unit>().also { spaceAvailable = it }
                    }
                } else {
                    pending.addLast(text)
                    pendingChars += text.length
                    if (!scheduled) {
                        scheduled = true
                        val frameIntervalNanos = currentFrameIntervalNanos()
                        val elapsed = scheduler.nanoTime() - lastDrainNanos
                        if (!hasDrained || elapsed >= frameIntervalNanos) {
                            scheduleAction = 1
                        } else {
                            scheduleAction = 2
                            delayMs = ((frameIntervalNanos - elapsed + 999_999L) / 1_000_000L)
                                .toInt().coerceAtLeast(1)
                        }
                    }
                }
            }

            val wait = waitDeferred
            if (wait != null) {
                wait.await()
                continue
            }

            when (scheduleAction) {
                1 -> scheduler.invokeLater { drainOnEdt() }
                2 -> {
                    val handle = scheduler.scheduleDelayed(delayMs) { drainOnEdt() }
                    synchronized(lock) {
                        if (cancelled || !scheduled) {
                            handle.cancel()
                        } else {
                            pendingTimerHandle?.cancel()
                            pendingTimerHandle = handle
                        }
                    }
                }
            }
            return
        }
    }

    fun drainOnEdt() {
        var batch: String? = null
        var oldTimer: CancellableHandle? = null
        val frameStartNanos = scheduler.nanoTime()
        frameIntervalProvider.refreshOnEdtIfStale(frameStartNanos)

        synchronized(lock) {
            oldTimer = pendingTimerHandle
            pendingTimerHandle = null
            if (cancelled || pending.isEmpty()) {
                scheduled = false
                spaceAvailable?.complete(Unit)
                spaceAvailable = null
                return@synchronized
            }
            batch = popBatchLocked(drainAll = eofReached)
            hasDrained = true
            lastDrainNanos = frameStartNanos
            if (pendingChars < maxPendingChars) {
                spaceAvailable?.complete(Unit)
                spaceAvailable = null
            }
        }
        oldTimer?.cancel()

        val text = batch ?: return
        try {
            onBatch(text)
        } finally {
            var nextAction = 0
            var nextDelayMs = 0
            synchronized(lock) {
                if (cancelled) {
                    scheduled = false
                    pending.clear()
                    pendingChars = 0
                    spaceAvailable?.complete(Unit)
                    spaceAvailable = null
                } else if (pending.isEmpty()) {
                    scheduled = false
                } else {
                    scheduled = true
                    val frameIntervalNanos = currentFrameIntervalNanos()
                    val elapsed = scheduler.nanoTime() - frameStartNanos
                    if (eofReached || elapsed >= frameIntervalNanos) {
                        nextAction = 1
                    } else {
                        nextAction = 2
                        nextDelayMs = ((frameIntervalNanos - elapsed + 999_999L) / 1_000_000L)
                            .toInt().coerceAtLeast(1)
                    }
                }
            }

            when (nextAction) {
                1 -> scheduler.invokeLater { drainOnEdt() }
                2 -> {
                    val handle = scheduler.scheduleDelayed(nextDelayMs) { drainOnEdt() }
                    synchronized(lock) {
                        if (cancelled || !scheduled) {
                            handle.cancel()
                        } else {
                            pendingTimerHandle?.cancel()
                            pendingTimerHandle = handle
                        }
                    }
                }
            }
        }
    }

    private fun popBatchLocked(drainAll: Boolean): String? {
        if (pending.isEmpty()) return null
        val first = pending.removeFirst()
        pendingChars -= first.length
        if (pending.isEmpty() || (!drainAll && first.length >= maxDrainCharsPerFrame)) {
            return first
        }

        val sb = StringBuilder(first.length + minOf(pendingChars, maxDrainCharsPerFrame))
        sb.append(first)
        while (pending.isNotEmpty() && (drainAll || sb.length < maxDrainCharsPerFrame)) {
            val next = pending.removeFirst()
            pendingChars -= next.length
            sb.append(next)
        }
        return sb.toString()
    }

    fun flushOnEof() {
        var timerToCancel: CancellableHandle? = null
        var needInvokeLater = false
        synchronized(lock) {
            if (cancelled) return
            eofReached = true
            timerToCancel = pendingTimerHandle
            pendingTimerHandle = null
            if (pending.isNotEmpty()) {
                scheduled = true
                needInvokeLater = true
            }
        }
        timerToCancel?.cancel()
        if (needInvokeLater) {
            scheduler.invokeLater { drainOnEdt() }
        }
    }

    fun cancel() {
        var timerToCancel: CancellableHandle? = null
        var waiter: CompletableDeferred<Unit>? = null
        synchronized(lock) {
            cancelled = true
            scheduled = false
            pending.clear()
            pendingChars = 0
            timerToCancel = pendingTimerHandle
            pendingTimerHandle = null
            waiter = spaceAvailable
            spaceAvailable = null
        }
        timerToCancel?.cancel()
        waiter?.cancel()
    }
}

class PtyConnectorReader internal constructor(
    private val ptyConnector: PtyConnector,
    private val terminal: Terminal,
    private val frameIntervalProvider: PtyFrameIntervalProvider,
) {

    constructor(
        ptyConnector: PtyConnector,
        terminal: Terminal,
    ) : this(
        ptyConnector = ptyConnector,
        terminal = terminal,
        frameIntervalProvider = FixedFrameIntervalProvider(DEFAULT_PTY_FRAME_INTERVAL_NANOS),
    )

    companion object {
        private val log = LoggerFactory.getLogger(PtyConnectorReader::class.java)
        private const val READ_BUFFER_SIZE = 16 * 1024
    }

    suspend fun start() {
        val dispatcher = PtyOutputDispatcher(
            frameIntervalProvider = frameIntervalProvider,
        ) { batch ->
            TerminalLoggerDataListener.forTerminal(terminal)?.onOutput(batch)
            terminal.write(batch)
        }

        var i: Int
        val buffer = CharArray(READ_BUFFER_SIZE)

        try {
            while ((ptyConnector.read(buffer).also { i = it }) != -1) {
                if (i == 0) {
                    delay(10.milliseconds)
                    continue
                }
                dispatcher.enqueue(String(buffer, 0, i))
            }

            if (currentCoroutineContext().isActive) {
                dispatcher.flushOnEof()
            } else {
                dispatcher.cancel()
            }
        } catch (e: CancellationException) {
            dispatcher.cancel()
            throw e
        } catch (e: Throwable) {
            if (!currentCoroutineContext().isActive) {
                dispatcher.cancel()
            } else {
                dispatcher.flushOnEof()
            }
            throw e
        }

        if (log.isDebugEnabled) {
            log.debug("PtyConnectorReader stopped")
        }
    }

}