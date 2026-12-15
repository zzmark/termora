package app.termora.terminal.checklist

import app.termora.terminal.DataKey
import app.termora.terminal.VisualTerminal
import app.termora.terminal.color.TerminalColor
import app.termora.terminal.input.TerminalEvent
import app.termora.terminal.input.TerminalKeyEvent
import app.termora.terminal.model.SemanticPromptStage
import app.termora.terminal.model.TerminalModel
import app.termora.terminal.model.TerminalModelImpl
import app.termora.terminal.model.TerminalProgress
import app.termora.terminal.model.TerminalProgressState
import app.termora.terminal.model.TerminalSize
import app.termora.terminal.panel.TerminalWriter
import app.termora.terminal.parser.ClipboardAccessor
import app.termora.terminal.parser.OperatingSystemCommandProcessor
import app.termora.terminal.panel.adapter.TerminalPanelMouseHyperlinkAdapter
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.awt.event.KeyEvent
import java.util.Base64
import javax.swing.JComponent
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 兼容性检查清单 06 OSC / 07 EXT / 08 SIXEL / 09 KITTY / 10 ITERM / 11 MS / 12 CONEMU / 13 SHELL 切片。
 * 仅断言 Termora 已确认实现的行为；缺失功能见结果文件。
 */
class OscExtGraphicsChecklistTest {

    private class RecordingWriter : TerminalWriter {
        val writes = mutableListOf<ByteArray>()
        override fun onMounted(c: JComponent) {}
        override fun getCharset(): java.nio.charset.Charset = Charsets.UTF_8
        override fun write(request: TerminalWriter.WriteRequest) {
            writes.add(request.buffer)
        }

        override fun resize(rows: Int, cols: Int) {}
        fun strings(): List<String> = writes.map { String(it, Charsets.UTF_8) }
    }

    private fun newTerminal(rows: Int = 24, cols: Int = 80): Pair<VisualTerminal, RecordingWriter> {
        val terminal = object : VisualTerminal() {
            private val self = this
            private val model = object : TerminalModelImpl(self) {
                override fun getMaxRows(): Int = 200
            }

            override fun getTerminalModel(): TerminalModel = model
        }
        terminal.getTerminalModel().resize(rows, cols)
        val writer = RecordingWriter()
        terminal.getTerminalModel().setData(DataKey.TerminalWriter, writer)
        return terminal to writer
    }

    private fun b64(s: String) = Base64.getEncoder().encodeToString(s.toByteArray(Charsets.UTF_8))

    // ---------------- 06 OSC ----------------

    @Test
    @DisplayName("OSC-101/102/109 OSC 4 与 OSC 104 动态调色板，单条序列多个颜色")
    fun osc4AndOsc104MultiplePaletteEntries() {
        val (t, _) = newTerminal()
        val palette = t.getTerminalModel().getColorPalette()
        val orig5 = palette.getPaletteColor(5)
        t.write("\u001b]4;1;rgb:11/22/33;5;#aabbcc;200;rgb:ff/00/00\u0007")
        assertEquals(0x112233, palette.getPaletteColor(1))
        assertEquals(0xaabbcc, palette.getPaletteColor(5))
        assertEquals(0xff0000, palette.getPaletteColor(200))
        t.write("\u001b]104;1;200\u0007")
        assertEquals(0xaabbcc, palette.getPaletteColor(5))
        t.write("\u001b]104\u0007")
        assertEquals(orig5, palette.getPaletteColor(5))
    }

    @Test
    @DisplayName("OSC-104/105/106/108 OSC 10/11/12 设置、查询与 110/111/112 恢复")
    fun osc101112SetQueryReset() {
        val (t, w) = newTerminal()
        val palette = t.getTerminalModel().getColorPalette()
        val fg = palette.getColor(TerminalColor.Basic.FOREGROUND)
        t.write("\u001b]10;#123456\u0007")
        assertEquals(0x123456, palette.getColor(TerminalColor.Basic.FOREGROUND))
        t.write("\u001b]10;?\u001b\\\u001b]11;?\u0007")
        assertEquals(2, w.strings().size)
        assertTrue(w.strings()[0].startsWith("\u001b]10;rgb:1212/3434/5656"))
        assertTrue(w.strings()[0].endsWith("\u001b\\"))
        assertTrue(w.strings()[1].endsWith("\u0007"))
        t.write("\u001b]110\u0007")
        assertEquals(fg, palette.getColor(TerminalColor.Basic.FOREGROUND))
        t.write("\u001b]12;#ff00ff\u0007")
        assertEquals(0xff00ff, palette.getColor(TerminalColor.Cursor.BACKGROUND))
        t.write("\u001b]112\u0007")
        assertFalse(palette.getColor(TerminalColor.Cursor.BACKGROUND) == 0xff00ff)
    }

    @Test
    @DisplayName("OSC-201 OSC 8 超链接创建与结束，并仅放行安全 scheme")
    fun osc8HyperlinkAndSchemeAllowList() {
        val (t, _) = newTerminal()
        t.write("\u001b]8;;https://termora.app/x\u001b\\Link\u001b]8;;\u001b\\End")
        val line = t.getDocument().getScreenLine(1)
        assertEquals("https://termora.app/x", line.hyperlinkAt(0))
        assertEquals("https://termora.app/x", line.hyperlinkAt(3))
        assertTrue(line.hyperlinkAt(4).isNullOrEmpty())
        // OSC-203：scheme 白名单
        assertNotNull(TerminalPanelMouseHyperlinkAdapter.parseOpenableOsc8Uri("https://a.example/"))
        assertNotNull(TerminalPanelMouseHyperlinkAdapter.parseOpenableOsc8Uri("mailto:a@b.c"))
        assertNull(TerminalPanelMouseHyperlinkAdapter.parseOpenableOsc8Uri("file:///etc/passwd"))
        assertNull(TerminalPanelMouseHyperlinkAdapter.parseOpenableOsc8Uri("\\\\evil\\share"))
        assertNull(TerminalPanelMouseHyperlinkAdapter.parseOpenableOsc8Uri("javascript:alert(1)"))
    }

    @Test
    @DisplayName("OSC-301/303/304 OSC 52 写入、清空与 UTF-8 Base64；OSC-302 读取默认禁用")
    fun osc52WriteClearEncodingAndReadGated() {
        val (t, w) = newTerminal()
        val model = t.getTerminalModel()
        var clip: String? = "init"
        model.setData(OperatingSystemCommandProcessor.ClipboardAccessorKey, object : ClipboardAccessor {
            override fun getText(): String? = clip
            override fun setText(text: String) {
                clip = text
            }
        })
        t.write("\u001b]52;c;${b64("你好 world")}\u0007")
        assertEquals("你好 world", clip)
        t.write("\u001b]52;c;\u0007")
        assertEquals("", clip)
        clip = "secret"
        t.write("\u001b]52;c;?\u0007")
        assertTrue(w.writes.isEmpty())
        // 读写权限相互独立
        model.setData(DataKey.AllowClipboardWrite, false)
        t.write("\u001b]52;c;${b64("blocked")}\u0007")
        assertEquals("secret", clip)
    }

    // ---------------- 07 EXT ----------------

    @Test
    @DisplayName("EXT-001 CSI u：disambiguate 下修饰组合键以 CSI codepoint;mods u 编码")
    fun csiUDisambiguate() {
        val (t, _) = newTerminal()
        val enc = t.getKeyEncoder()
        t.write("\u001b[>1u")
        assertEquals("\u001b[105;5u", enc.encode(TerminalKeyEvent(KeyEvent.VK_I, TerminalEvent.CTRL_MASK)))
        assertEquals("\u001b[109;5u", enc.encode(TerminalKeyEvent(KeyEvent.VK_M, TerminalEvent.CTRL_MASK)))
        assertEquals("\u001b[27u", enc.encode(TerminalKeyEvent(KeyEvent.VK_ESCAPE, 0)))
        assertEquals("\u001b[9;2u", enc.encode(TerminalKeyEvent(KeyEvent.VK_TAB, TerminalEvent.SHIFT_MASK)))
        assertEquals("\u001b[97;3u", enc.encode(TerminalKeyEvent(KeyEvent.VK_A, TerminalEvent.ALT_MASK)))
    }

    @Test
    @DisplayName("EXT-002 Mode 2026 同步输出：置位、DECRQM 查询与复位")
    fun synchronizedOutputModeState() {
        val (t, w) = newTerminal()
        t.write("\u001b[?2026\$p")
        t.write("\u001b[?2026h\u001b[?2026\$p")
        t.write("\u001b[?2026l\u001b[?2026\$p")
        assertEquals(
            listOf("\u001b[?2026;2\$y", "\u001b[?2026;1\$y", "\u001b[?2026;2\$y"),
            w.strings()
        )
        // RIS 会复位同步输出，避免异常序列后一直处于同步状态
        t.write("\u001b[?2026h\u001bc")
        assertFalse(t.getTerminalModel().getData(DataKey.SynchronizedOutput, false))
    }

    // ---------------- 08 SIXEL ----------------

    @Test
    @DisplayName("SIXEL-001/002/006 DCS q 解码、RGB/HLS 调色板与透明背景")
    fun sixelDecodeColorsAndTransparency() {
        val (t, _) = newTerminal(6, 20)
        t.getTerminalModel().setData(DataKey.CellSize, TerminalSize(rows = 16, cols = 8))
        t.write("\u001bP0;1;0q#1;2;100;0;0!16~-!16~-!16~\u001b\\")
        val doc = t.getDocument()
        assertTrue(doc.getScreenLine(1).hasImages())
        assertTrue(doc.getScreenLine(2).hasImages())
        val img = app.termora.terminal.parser.SixelDecoder.decode("0;1;0", "#1;1;120;50;100~#2;1;240;50;100~")
        assertNotNull(img)
        assertEquals(0xFF0000, img.getRGB(0, 0) and 0xFFFFFF)
        assertEquals(0x00FF00, img.getRGB(1, 0) and 0xFFFFFF)
        val transparent = app.termora.terminal.parser.SixelDecoder.decode("0;1;0", "\"1;1;4;6#1;2;100;0;0@")
        assertNotNull(transparent)
        assertEquals(0, (transparent.getRGB(3, 5) ushr 24) and 0xFF)
        val opaque = app.termora.terminal.parser.SixelDecoder.decode("0;0;0", "\"1;1;4;6#1;2;100;0;0@")
        assertNotNull(opaque)
        assertEquals(255, (opaque.getRGB(3, 5) ushr 24) and 0xFF)
    }

    @Test
    @DisplayName("SIXEL-004 Mode 80 DECSDM：置位后从左上角绘制且不滚动，可 DECRQM 查询")
    fun sixelDisplayModeDecsdm() {
        val (t, w) = newTerminal(4, 20)
        t.getTerminalModel().setData(DataKey.CellSize, TerminalSize(rows = 16, cols = 8))
        t.write("\u001b[?80\$p\u001b[?80h\u001b[?80\$p")
        assertEquals(listOf("\u001b[?80;2\$y", "\u001b[?80;1\$y"), w.strings())
        t.write("\u001b[3;5H")
        t.write("\u001bP0;1;0q#1;2;100;0;0!16~\u001b\\")
        // 置位时图像从 (1,1) 开始
        assertTrue(t.getDocument().getScreenLine(1).hasImages())
        assertFalse(t.getDocument().getScreenLine(3).hasImages())
        t.write("\u001b[?80l\u001b[?80\$p")
        assertEquals("\u001b[?80;2\$y", w.strings().last())
    }

    @Test
    @DisplayName("SIXEL-005 Sixel 图像按单元格切片，随滚动进入回滚区、被擦除时清理")
    fun sixelSlicesScrollAndErase() {
        val (t, _) = newTerminal(5, 20)
        t.getTerminalModel().setData(DataKey.CellSize, TerminalSize(rows = 16, cols = 8))
        val doc = t.getDocument()
        t.write("\u001bP0;1;0q#1;2;100;0;0!16~\u001b\\")
        assertTrue(doc.getScreenLine(1).hasImages())
        t.write("\u001b[5;1H")
        for (i in 1..8) t.write("\r\nrow-$i")
        val lb = doc.getCurrentTerminalLineBuffer()
        var found = false
        for (i in 0 until lb.getHistoryLineCount()) if (lb.getLineAt(i).hasImages()) found = true
        assertTrue(found)
        t.write("\u001bP0;1;0q#1;2;100;0;0!16~\u001b\\")
        t.write("\u001b[2J")
        for (r in 1..5) assertFalse(doc.getScreenLine(r).hasImages())
    }

    @Test
    @DisplayName("SIXEL-008 XTSMGRAPHICS 查询颜色寄存器与 Sixel 图形尺寸")
    fun xtsmgraphicsQuery() {
        val (t, w) = newTerminal(6, 20)
        t.getTerminalModel().setData(DataKey.CellSize, TerminalSize(rows = 16, cols = 8))
        t.write("\u001b[?1;1;0S\u001b[?2;1;0S")
        assertEquals(listOf("\u001b[?1;0;1024S", "\u001b[?2;0;160;96S"), w.strings())
    }

    // ---------------- 09 KITTY ----------------

    @Test
    @DisplayName("KITTY-001/002 键盘模式查询、设置与主/备用屏独立栈")
    fun kittyKeyboardModeManagementAndStack() {
        val (t, w) = newTerminal()
        t.write("\u001b[?u")
        t.write("\u001b[>1u\u001b[?u")
        t.write("\u001b[>1u\u001b[<u\u001b[?u")
        t.write("\u001b[=1;3u\u001b[?u")
        t.write("\u001b[=1;2u\u001b[?u")
        t.write("\u001b[?1049h\u001b[?u")
        t.write("\u001b[?1049l\u001b[?u")
        assertEquals(
            listOf("\u001b[?0u", "\u001b[?1u", "\u001b[?1u", "\u001b[?0u", "\u001b[?1u", "\u001b[?0u", "\u001b[?1u"),
            w.strings()
        )
        t.write("\u001b[<5u\u001b[?u")
        assertEquals("\u001b[?0u", w.strings().last())
    }

    @Test
    @DisplayName("KITTY-003 Flag 1 disambiguate：Esc 与修饰组合键使用 CSI u，纯 Enter/Tab 保持传统编码")
    fun kittyDisambiguateEscapeCodes() {
        val (t, _) = newTerminal()
        val enc = t.getKeyEncoder()
        t.write("\u001b[>1u")
        assertEquals("\u001b[27u", enc.encode(TerminalKeyEvent(KeyEvent.VK_ESCAPE, 0)))
        assertEquals("\r", enc.encode(TerminalKeyEvent(KeyEvent.VK_ENTER, 0)))
        assertEquals("\u001b[13;5u", enc.encode(TerminalKeyEvent(KeyEvent.VK_ENTER, TerminalEvent.CTRL_MASK)))
        assertEquals("\u001b[99;6u", enc.encode(TerminalKeyEvent(KeyEvent.VK_C, TerminalEvent.CTRL_MASK or TerminalEvent.SHIFT_MASK)))
    }

    @Test
    @DisplayName("KITTY-004..007 Flag 2/4/8/16 未实现：设置后查询仅保留 Flag 1")
    fun kittyUnsupportedFlagsAreMasked() {
        val (t, w) = newTerminal()
        t.write("\u001b[>30u\u001b[?u")
        assertEquals(listOf("\u001b[?0u"), w.strings())
    }

    @Test
    @DisplayName("KITTY-101..122 Kitty 图形 APC G 被静默吞并，不回复、不影响后续输出")
    fun kittyGraphicsApcIsSwallowed() {
        val (t, w) = newTerminal()
        t.write("\u001b_Gi=31,s=1,v=1,a=q,t=d,f=24;AAAA\u001b\\ok")
        assertTrue(w.writes.isEmpty())
        assertEquals('o', t.getDocument().getScreenLine(1).charAt(0))
        assertEquals('k', t.getDocument().getScreenLine(1).charAt(1))
    }

    // ---------------- 10 ITERM ----------------

    @Test
    @DisplayName("ITERM-006 OSC 1337;CurrentDir 更新当前工作目录")
    fun iterm2CurrentDir() {
        val (t, _) = newTerminal()
        t.write("\u001b]1337;CurrentDir=/home/user/proj\u0007")
        assertEquals("/home/user/proj", t.getTerminalModel().getData(DataKey.CurrentDir))
        t.write("\u001b]1337;CurrentDir=/tmp/a b\u001b\\")
        assertEquals("/tmp/a b", t.getTerminalModel().getData(DataKey.CurrentDir))
    }

    // ---------------- 12 CONEMU ----------------

    @Test
    @DisplayName("CONEMU-001 OSC 9;4 进度状态：正常/错误/不确定/暂停/隐藏及百分比限幅")
    fun conemuProgress() {
        val (t, _) = newTerminal()
        val m = t.getTerminalModel()
        t.write("\u001b]9;4;1;50\u0007")
        assertEquals(TerminalProgress(TerminalProgressState.NORMAL, 50), m.getData(DataKey.Progress))
        t.write("\u001b]9;4;2;80\u0007")
        assertEquals(TerminalProgress(TerminalProgressState.ERROR, 80), m.getData(DataKey.Progress))
        t.write("\u001b]9;4;3\u0007")
        assertEquals(TerminalProgress(TerminalProgressState.INDETERMINATE, 0), m.getData(DataKey.Progress))
        t.write("\u001b]9;4;4;30\u0007")
        assertEquals(TerminalProgress(TerminalProgressState.PAUSED, 30), m.getData(DataKey.Progress))
        t.write("\u001b]9;4;1;250\u0007")
        assertEquals(100, m.getData(DataKey.Progress).progress)
        t.write("\u001b]9;4;0\u0007")
        assertEquals(TerminalProgressState.HIDDEN, m.getData(DataKey.Progress).state)
    }

    // ---------------- 13 SHELL ----------------

    @Test
    @DisplayName("SHELL-001..004 OSC 133 A/B/C/D 标记提示符各阶段并记录退出码")
    fun osc133Marks() {
        val (t, _) = newTerminal()
        t.write("\u001b]133;A\u0007$ \u001b]133;B\u0007ls\u001b]133;C\u0007\r\nout\r\n\u001b]133;D;7\u001b\\")
        val tracker = t.getTerminalModel().getData(DataKey.SemanticPrompts)
        val marks = tracker.getMarks()
        assertEquals(
            listOf(
                SemanticPromptStage.PROMPT_START,
                SemanticPromptStage.COMMAND_INPUT,
                SemanticPromptStage.COMMAND_START,
                SemanticPromptStage.COMMAND_FINISHED,
            ),
            marks.map { it.stage }
        )
        assertEquals(0, marks[0].line)
        assertEquals(3, marks[1].col)
        assertEquals(7, marks[3].exitCode)
        assertNull(marks[0].exitCode)
    }
}
