package app.termora.terminal.checklist

import app.termora.terminal.DataKey
import app.termora.terminal.Position
import app.termora.terminal.VisualTerminal
import app.termora.terminal.document.TextStyle
import app.termora.terminal.input.TerminalEvent
import app.termora.terminal.input.TerminalKeyEvent
import app.termora.terminal.model.isAlternateScreenBuffer
import app.termora.terminal.panel.TerminalWriter
import app.termora.terminal.panel.adapter.TerminalPanelMouseTrackingAdapter
import app.termora.terminal.pty.TerminalPaste
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import javax.swing.JComponent
import javax.swing.JPanel
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 兼容性检查清单 04 SGR / 05 XTERM / XTERM-014 的回归测试。
 * 只断言 Termora 已确认实现的行为；缺失或错误的行为记录在检查结果文件中，不在此断言。
 */
class SgrXtermChecklistTest {

    private class RecordingWriter : TerminalWriter {
        val writes = mutableListOf<ByteArray>()
        override fun onMounted(c: JComponent) {}
        override fun write(request: TerminalWriter.WriteRequest) {
            writes.add(request.buffer)
        }

        override fun resize(rows: Int, cols: Int) {}
        fun strings() = writes.map { String(it, Charsets.UTF_8) }
    }

    private fun term(): Pair<VisualTerminal, RecordingWriter> {
        val t = VisualTerminal()
        t.getTerminalModel().resize(24, 80)
        val w = RecordingWriter()
        t.getTerminalModel().setData(DataKey.TerminalWriter, w)
        return t to w
    }

    private fun style(t: VisualTerminal): TextStyle = t.getTerminalModel().getData(DataKey.TextStyle)

    private fun sgr(seq: String): TextStyle {
        val (t, _) = term()
        t.write("\u001b[${seq}m")
        return style(t)
    }

    private fun ulColor(t: VisualTerminal) = t.getTerminalModel().getData(DataKey.UnderlineColor, -1)

    // ---------------------------------------------------------------- 04.01 基础样式

    @Test
    @DisplayName("SGR-001 ANSI 8 色前景与背景 (30-37 / 40-47)")
    fun sgr001() {
        for (i in 0..7) {
            assertEquals(i + 1, sgr("${30 + i}").foreground)
            assertFalse(sgr("${30 + i}").fgRgb)
            assertEquals(i + 1, sgr("${40 + i}").background)
            assertFalse(sgr("${40 + i}").bgRgb)
        }
    }

    @Test
    @DisplayName("SGR-002 亮色前景与背景 (90-97 / 100-107)")
    fun sgr002() {
        for (i in 0..7) {
            assertEquals(i + 9, sgr("${90 + i}").foreground)
            assertEquals(i + 9, sgr("${100 + i}").background)
        }
    }

    @Test
    @DisplayName("SGR-003 256 色 (38;5 / 48;5)：0-15 走调色板索引，16-255 转 RGB")
    fun sgr003() {
        assertEquals(2, sgr("38;5;1").foreground)
        assertEquals(10, sgr("38;5;9").foreground)
        assertEquals(0xFF0000, sgr("38;5;196").foreground)
        assertTrue(sgr("38;5;196").fgRgb)
        assertEquals(0xFF0000, sgr("48;5;196").background)
        assertTrue(sgr("48;5;196").bgRgb)
        assertEquals(0x0000FF, sgr("48;5;21").background)
    }

    @Test
    @DisplayName("SGR-004 TrueColor (38;2 / 48;2)")
    fun sgr004() {
        val s = sgr("38;2;1;2;3;48;2;250;251;252")
        assertEquals(0x010203, s.foreground)
        assertTrue(s.fgRgb)
        assertEquals(0xFAFBFC, s.background)
        assertTrue(s.bgRgb)
    }

    @Test
    @DisplayName("SGR-005 冒号形式颜色参数 (38:2::r:g:b / 38:2:r:g:b / 38:5:n / 48:2::)")
    fun sgr005() {
        assertEquals(0x010203, sgr("38:2::1:2:3").foreground)
        assertTrue(sgr("38:2::1:2:3").fgRgb)
        assertEquals(0x010203, sgr("38:2:1:2:3").foreground)
        assertEquals(0xFF0000, sgr("38:5:196").foreground)
        assertEquals(0xFAFBFC, sgr("48:2::250:251:252").background)
        assertEquals(0xFF0000, sgr("48:5:196").background)
    }

    @Test
    @DisplayName("SGR-006 SGR-007 粗体 / 淡色 设置及 22 复位")
    fun sgr006And007() {
        assertTrue(sgr("1").bold)
        assertTrue(sgr("2").dim)
        val both = sgr("1;2")
        assertTrue(both.bold && both.dim)
        val reset = sgr("1;2;22")
        assertFalse(reset.bold || reset.dim)
    }

    @Test
    @DisplayName("SGR-008 斜体 3 / 23")
    fun sgr008() {
        assertTrue(sgr("3").italic)
        assertFalse(sgr("3;23").italic)
    }

    @Test
    @DisplayName("SGR-009 下划线 4 / 24")
    fun sgr009() {
        assertTrue(sgr("4").underline)
        assertEquals(TextStyle.UNDERLINE_SINGLE, sgr("4").effectiveUnderlineStyle)
        val off = sgr("4;24")
        assertFalse(off.underline)
        assertEquals(TextStyle.UNDERLINE_NONE, off.effectiveUnderlineStyle)
    }

    @Test
    @DisplayName("SGR-010 闪烁 SGR 5 / 25 (SGR 6 快闪未实现，见结果文件)")
    fun sgr010() {
        assertTrue(sgr("5").blink)
        assertFalse(sgr("5;25").blink)
    }

    @Test
    @DisplayName("SGR-011 反显 7 / 27")
    fun sgr011() {
        assertTrue(sgr("7").inverse)
        assertFalse(sgr("7;27").inverse)
    }

    @Test
    @DisplayName("SGR-012 隐藏文本 8 / 28")
    fun sgr012() {
        assertTrue(sgr("8").hidden)
        assertFalse(sgr("8;28").hidden)
    }

    @Test
    @DisplayName("SGR-013 删除线 9 / 29")
    fun sgr013() {
        assertTrue(sgr("9").lineThrough)
        assertFalse(sgr("9;29").lineThrough)
    }

    @Test
    @DisplayName("SGR-014 上划线 53 / 55")
    fun sgr014() {
        assertTrue(sgr("53").overline)
        assertFalse(sgr("53;55").overline)
    }

    @Test
    @DisplayName("SGR-015 SGR 0 / 39 / 49 复位属性与颜色，空参数等同 0")
    fun sgr015() {
        val (t, _) = term()
        t.write("\u001b[1;3;4;5;7;9;53;31;42;58:2::1:2:3m\u001b[0m")
        assertEquals(TextStyle.Default, style(t))
        assertEquals(-1, ulColor(t))
        t.write("\u001b[1;31;42m\u001b[m")
        assertEquals(TextStyle.Default, style(t))
        val fgOnly = sgr("31;42;39")
        assertEquals(0, fgOnly.foreground)
        assertEquals(3, fgOnly.background)
        val bgOnly = sgr("31;42;49")
        assertEquals(2, bgOnly.foreground)
        assertEquals(0, bgOnly.background)
        // 真彩色被 39 / 49 复位后不再是 RGB
        val rgbReset = sgr("38;2;1;2;3;48;2;4;5;6;39;49")
        assertFalse(rgbReset.fgRgb || rgbReset.bgRgb)
    }

    @Test
    @DisplayName("SGR 属性确实写入单元格样式")
    fun sgrAppliedToCells() {
        val (t, _) = term()
        t.write("\u001b[1;31mA\u001b[0mB")
        val line = t.getDocument().getScreenLine(1)
        assertTrue(line.styleAt(0).bold)
        assertEquals(2, line.styleAt(0).foreground)
        assertEquals(TextStyle.Default, line.styleAt(1))
    }

    // ---------------------------------------------------------------- 04.02 扩展样式

    @Test
    @DisplayName("SGR-101 SGR-102 SGR-103 SGR-104 下划线样式 4:2 / 4:3 / 4:4 / 4:5 与 4:0 / 4:1 / 21")
    fun sgr101To104() {
        assertEquals(TextStyle.UNDERLINE_DOUBLE, sgr("4:2").effectiveUnderlineStyle)
        assertEquals(TextStyle.UNDERLINE_CURLY, sgr("4:3").effectiveUnderlineStyle)
        assertEquals(TextStyle.UNDERLINE_DOTTED, sgr("4:4").effectiveUnderlineStyle)
        assertEquals(TextStyle.UNDERLINE_DASHED, sgr("4:5").effectiveUnderlineStyle)
        assertEquals(TextStyle.UNDERLINE_SINGLE, sgr("4:1").effectiveUnderlineStyle)
        assertEquals(TextStyle.UNDERLINE_NONE, sgr("4:3;4:0").effectiveUnderlineStyle)
        assertEquals(TextStyle.UNDERLINE_DOUBLE, sgr("21").effectiveUnderlineStyle)
        assertEquals(TextStyle.UNDERLINE_NONE, sgr("4:3;24").effectiveUnderlineStyle)
    }

    @Test
    @DisplayName("SGR-105 下划线颜色 58 / 59 独立设置与复位，且不影响前景色")
    fun sgr105() {
        val (t, _) = term()
        t.write("\u001b[4;58;2;255;0;0m")
        assertEquals(0xFF0000, ulColor(t))
        assertEquals(0, style(t).foreground)
        t.write("\u001b[58:2::1:2:3m")
        assertEquals(0x010203, ulColor(t))
        t.write("\u001b[58:5:196m")
        assertEquals(0xFF0000, ulColor(t))
        t.write("\u001b[59m")
        assertEquals(-1, ulColor(t))
        t.write("\u001b[58;2;1;2;3;0m")
        assertEquals(-1, ulColor(t))
    }

    @Test
    @DisplayName("SGR-108 DECRQSS m 回复当前 SGR 属性")
    fun sgr108() {
        val (t, w) = term()
        t.write("\u001bP\$qm\u001b\\")
        assertEquals(listOf("\u001bP1\$r0m\u001b\\"), w.strings())
        w.writes.clear()
        t.write("\u001b[1;3;4:3;7;9;53;38:2::10:20:30;44;58:2::1:2:3m\u001bP\$qm\u001b\\")
        assertEquals(
            listOf("\u001bP1\$r0;1;3;4:3;7;9;53;38:2::10:20:30;44;58:2::1:2:3m\u001b\\"),
            w.strings()
        )
    }

    // ---------------------------------------------------------------- 05.01 屏幕及窗口

    @Test
    @DisplayName("XTERM-001 Mode 47 切换备用屏幕，主/备屏内容互相独立")
    fun xterm001() {
        val (t, _) = term()
        t.write("MAINSCR\u001b[?47h")
        assertTrue(t.getTerminalModel().isAlternateScreenBuffer())
        assertFalse(t.getDocument().getScreenLine(1).getText().contains("MAINSCR"))
        t.write("\u001b[HALTSCR")
        t.write("\u001b[?47l")
        assertFalse(t.getTerminalModel().isAlternateScreenBuffer())
        val main = t.getDocument().getScreenLine(1).getText()
        assertTrue(main.contains("MAINSCR"))
        assertFalse(main.contains("ALTSCR"))
        // 47 离开时不清除备用屏
        t.write("\u001b[?47h")
        assertTrue(t.getDocument().getScreenLine(1).getText().contains("ALTSCR"))
    }

    @Test
    @DisplayName("XTERM-002 Mode 1047 切换备用屏幕，离开时清理备用屏")
    fun xterm002() {
        val (t, _) = term()
        t.write("MAINSCR\u001b[?1047h\u001b[HALTSCR")
        assertTrue(t.getTerminalModel().isAlternateScreenBuffer())
        t.write("\u001b[?1047l")
        assertFalse(t.getTerminalModel().isAlternateScreenBuffer())
        assertTrue(t.getDocument().getScreenLine(1).getText().contains("MAINSCR"))
        t.write("\u001b[?1047h")
        assertFalse(t.getDocument().getScreenLine(1).getText().contains("ALTSCR"))
    }

    @Test
    @DisplayName("XTERM-004 Mode 1049 进入保存光标并清屏，退出恢复主屏与光标")
    fun xterm004() {
        val (t, _) = term()
        t.write("\u001b[3;5HMAIN")
        assertEquals(Position(x = 9, y = 3), t.getCursorModel().getPosition())
        t.write("\u001b[?1049h")
        assertTrue(t.getTerminalModel().isAlternateScreenBuffer())
        assertEquals(Position(x = 1, y = 1), t.getCursorModel().getPosition())
        assertEquals("", t.getDocument().getScreenLine(3).getText().trim())
        t.write("\u001b[10;10HALT")
        t.write("\u001b[?1049l")
        assertFalse(t.getTerminalModel().isAlternateScreenBuffer())
        assertEquals(Position(x = 9, y = 3), t.getCursorModel().getPosition())
        assertTrue(t.getDocument().getScreenLine(3).getText().contains("MAIN"))
        // 再次进入时备用屏已被清空
        t.write("\u001b[?1049h")
        assertEquals("", t.getDocument().getScreenLine(10).getText().trim())
    }

    @Test
    @DisplayName("XTERM-005 ED 3 清除回滚历史并保留当前屏幕")
    fun xterm005() {
        val t = VisualTerminal()
        t.getTerminalModel().resize(5, 10)
        for (i in 1..30) t.write("line$i\r\n")
        val lineBuffer = t.getDocument().getCurrentTerminalLineBuffer()
        assertTrue(lineBuffer.getBufferCount() > 0)
        t.write("\u001b[3J")
        assertEquals(0, lineBuffer.getBufferCount())
        assertEquals("line27", t.getDocument().getScreenLine(1).getText().trim())
    }

    @Test
    @DisplayName("XTERM-007 XTERM-008 XTERM-009 CSI 14 t / 16 t / 18 t 回复像素与字符尺寸")
    fun xterm007To009() {
        val (t, w) = term()
        // 无面板时使用默认单元格 16x8 像素
        t.write("\u001b[14t\u001b[16t\u001b[18t")
        assertEquals(listOf("\u001b[4;384;640t", "\u001b[6;16;8t", "\u001b[8;24;80t"), w.strings())
        w.writes.clear()
        t.getTerminalModel().resize(30, 100)
        t.write("\u001b[18t")
        assertEquals(listOf("\u001b[8;30;100t"), w.strings())
    }

    @Test
    @DisplayName("XTERM-014 XTSMGRAPHICS：Sixel 颜色寄存器/几何尺寸查询，非 Sixel (ReGIS) 项回复条目错误")
    fun xterm014() {
        val (t, w) = term()
        t.write("\u001b[?1;1;0S\u001b[?2;1;0S\u001b[?3;1;0S")
        assertEquals(3, w.writes.size)
        assertTrue(w.strings()[0].matches(Regex("\u001b\\[\\?1;0;\\d+S")))
        assertEquals("\u001b[?2;0;640;384S", w.strings()[1])
        assertEquals("\u001b[?3;1;0S", w.strings()[2])
    }

    // ---------------------------------------------------------------- 05.02 键盘协议

    private fun enc(t: VisualTerminal, code: Int, mods: Int = 0, ch: Char = '￿') =
        t.getKeyEncoder().encode(TerminalKeyEvent(code, mods, ch))

    @Test
    @DisplayName("XTERM-101 传统功能键：F1-F12、方向键、导航键与 DECCKM 方向键")
    fun xterm101() {
        val (t, _) = term()
        assertEquals("\u001bOP", enc(t, KeyEvent.VK_F1))
        assertEquals("\u001bOQ", enc(t, KeyEvent.VK_F2))
        assertEquals("\u001bOR", enc(t, KeyEvent.VK_F3))
        assertEquals("\u001bOS", enc(t, KeyEvent.VK_F4))
        val fn = mapOf(
            KeyEvent.VK_F5 to "15", KeyEvent.VK_F6 to "17", KeyEvent.VK_F7 to "18", KeyEvent.VK_F8 to "19",
            KeyEvent.VK_F9 to "20", KeyEvent.VK_F10 to "21", KeyEvent.VK_F11 to "23", KeyEvent.VK_F12 to "24",
        )
        fn.forEach { (k, n) -> assertEquals("\u001b[$n~", enc(t, k)) }
        assertEquals("\u001b[A", enc(t, KeyEvent.VK_UP))
        assertEquals("\u001b[B", enc(t, KeyEvent.VK_DOWN))
        assertEquals("\u001b[C", enc(t, KeyEvent.VK_RIGHT))
        assertEquals("\u001b[D", enc(t, KeyEvent.VK_LEFT))
        assertEquals("\u001b[H", enc(t, KeyEvent.VK_HOME))
        assertEquals("\u001b[F", enc(t, KeyEvent.VK_END))
        assertEquals("\u001b[2~", enc(t, KeyEvent.VK_INSERT))
        assertEquals("\u001b[3~", enc(t, KeyEvent.VK_DELETE))
        assertEquals("\u001b[5~", enc(t, KeyEvent.VK_PAGE_UP))
        assertEquals("\u001b[6~", enc(t, KeyEvent.VK_PAGE_DOWN))
        assertEquals("\u007f", enc(t, KeyEvent.VK_BACK_SPACE))
        assertEquals("\r", enc(t, KeyEvent.VK_ENTER))
        assertEquals("\u001b[Z", enc(t, KeyEvent.VK_TAB, TerminalEvent.SHIFT_MASK))
        // DECCKM：方向键改用 SS3
        t.write("\u001b[?1h")
        assertEquals("\u001bOA", enc(t, KeyEvent.VK_UP))
        assertEquals("\u001bOB", enc(t, KeyEvent.VK_DOWN))
        assertEquals("\u001bOC", enc(t, KeyEvent.VK_RIGHT))
        assertEquals("\u001bOD", enc(t, KeyEvent.VK_LEFT))
        t.write("\u001b[?1l")
        assertEquals("\u001b[A", enc(t, KeyEvent.VK_UP))
    }

    @Test
    @DisplayName("XTERM-102 xterm 修饰键编码 (1;m 与 n;m~)")
    fun xterm102() {
        val (t, _) = term()
        val s = TerminalEvent.SHIFT_MASK
        val c = TerminalEvent.CTRL_MASK
        val a = TerminalEvent.ALT_MASK
        val m = TerminalEvent.META_MASK
        assertEquals("\u001b[1;2A", enc(t, KeyEvent.VK_UP, s))
        assertEquals("\u001b[1;3A", enc(t, KeyEvent.VK_UP, a))
        assertEquals("\u001b[1;5A", enc(t, KeyEvent.VK_UP, c))
        assertEquals("\u001b[1;6A", enc(t, KeyEvent.VK_UP, s or c))
        assertEquals("\u001b[1;7A", enc(t, KeyEvent.VK_UP, a or c))
        assertEquals("\u001b[1;8A", enc(t, KeyEvent.VK_UP, s or a or c))
        assertEquals("\u001b[1;9A", enc(t, KeyEvent.VK_UP, m))
        assertEquals("\u001b[1;2P", enc(t, KeyEvent.VK_F1, s))
        assertEquals("\u001b[1;5S", enc(t, KeyEvent.VK_F4, c))
        assertEquals("\u001b[15;5~", enc(t, KeyEvent.VK_F5, c))
        assertEquals("\u001b[24;2~", enc(t, KeyEvent.VK_F12, s))
        assertEquals("\u001b[3;5~", enc(t, KeyEvent.VK_DELETE, c))
        assertEquals("\u001b[5;3~", enc(t, KeyEvent.VK_PAGE_UP, a))
        assertEquals("\u001b[1;3H", enc(t, KeyEvent.VK_HOME, a))
        // DECCKM 下带修饰键的方向键由 SS3 转为 CSI 1;m
        t.write("\u001b[?1h")
        assertEquals("\u001b[1;5A", enc(t, KeyEvent.VK_UP, c))
    }

    @Test
    @DisplayName("XTERM-103 Alt 组合键的 ESC 前缀编码（编码器部分；主机选项相关路径需人工）")
    fun xterm103EncoderPart() {
        val (t, _) = term()
        assertEquals("\u001b\u007f", enc(t, KeyEvent.VK_BACK_SPACE, TerminalEvent.ALT_MASK))
        assertEquals("\u001b\r", enc(t, KeyEvent.VK_ENTER, TerminalEvent.ALT_MASK))
        // modifyOtherKeys=2 时 Alt+字母以 CSI 27;3;cp~ 发送
        t.write("\u001b[>4;2m")
        assertEquals("\u001b[27;3;97~", enc(t, KeyEvent.VK_A, TerminalEvent.ALT_MASK))
    }

    @Test
    @DisplayName("XTERM-104 modifyOtherKeys CSI > 4;Ps m：Mode 0/1/2 与 CSI ? 4 m 查询")
    fun xterm104() {
        val (t, w) = term()
        val c = TerminalEvent.CTRL_MASK
        val s = TerminalEvent.SHIFT_MASK
        // Mode 0：传统编码，由面板按控制字符发送，编码器返回空
        assertEquals("", enc(t, KeyEvent.VK_C, c))
        assertEquals("\n", enc(t, KeyEvent.VK_ENTER, c))
        t.write("\u001b[>4;1m")
        assertEquals("\u001b[27;5;13~", enc(t, KeyEvent.VK_ENTER, c))
        assertEquals("", enc(t, KeyEvent.VK_C, c))
        assertEquals("\u001b[27;6;67~", enc(t, KeyEvent.VK_C, c or s))
        t.write("\u001b[>4;2m")
        assertEquals("\u001b[27;5;99~", enc(t, KeyEvent.VK_C, c))
        assertEquals("\u001b[27;5;13~", enc(t, KeyEvent.VK_ENTER, c))
        t.write("\u001b[?4m")
        assertEquals(listOf("\u001b[>4;2m"), w.strings())
        t.write("\u001b[>4;0m")
        assertEquals("", enc(t, KeyEvent.VK_C, c))
        assertEquals("\n", enc(t, KeyEvent.VK_ENTER, c))
        // RIS 复位
        t.write("\u001b[>4;2m\u001bc")
        assertEquals("", enc(t, KeyEvent.VK_C, c))
    }

    @Test
    @DisplayName("XTERM-105 Mode 45 反向换行：BS 回到上一行末尾，DECRQM 可查询")
    fun xterm105() {
        val (t, w) = term()
        t.getTerminalModel().resize(5, 10)
        t.write("\u001b[?45h")
        t.write("1234567890X")
        assertEquals(Position(x = 2, y = 2), t.getCursorModel().getPosition())
        t.write("\b\b")
        assertEquals(Position(x = 10, y = 1), t.getCursorModel().getPosition())
        t.write("\u001b[?45\$p")
        assertEquals(listOf("\u001b[?45;1\$y"), w.strings())
        // 关闭后 BS 在行首不再回绕
        t.write("\u001b[?45l\u001b[2;1H\b")
        assertEquals(Position(x = 1, y = 2), t.getCursorModel().getPosition())
    }

    // ---------------------------------------------------------------- 05.03 鼠标协议

    private val dummy by lazy { JPanel() }

    private fun adapterFor(t: VisualTerminal, w: RecordingWriter) =
        TerminalPanelMouseTrackingAdapter(t, w) { pt -> Position(x = (pt.x / 10) + 1, y = (pt.y / 20) + 1) }

    private fun press(a: TerminalPanelMouseTrackingAdapter, x: Int, y: Int, mods: Int = 0, button: Int = MouseEvent.BUTTON1) {
        val mask = when (button) {
            MouseEvent.BUTTON2 -> InputEvent.BUTTON2_DOWN_MASK
            MouseEvent.BUTTON3 -> InputEvent.BUTTON3_DOWN_MASK
            else -> InputEvent.BUTTON1_DOWN_MASK
        }
        a.mousePressed(MouseEvent(dummy, MouseEvent.MOUSE_PRESSED, 0L, mask or mods, x, y, 1, false, button))
    }

    private fun release(a: TerminalPanelMouseTrackingAdapter, x: Int, y: Int, mods: Int = 0, button: Int = MouseEvent.BUTTON1) {
        a.mouseReleased(MouseEvent(dummy, MouseEvent.MOUSE_RELEASED, 0L, mods, x, y, 1, false, button))
    }

    private fun wheel(a: TerminalPanelMouseTrackingAdapter, x: Int, y: Int, rotation: Int, mods: Int = 0) {
        a.mouseWheelMoved(
            MouseWheelEvent(dummy, MouseEvent.MOUSE_WHEEL, 0L, mods, x, y, 0, false, MouseWheelEvent.WHEEL_UNIT_SCROLL, 3, rotation)
        )
    }

    @Test
    @DisplayName("XTERM-202 Mode 1000 普通鼠标跟踪：按下/释放/滚轮（X10 字节编码），拖拽与移动不上报")
    fun xterm202() {
        val (t, _) = term()
        val w = RecordingWriter()
        val a = adapterFor(t, w)
        // 未启用时不上报
        press(a, 45, 65); release(a, 45, 65)
        assertTrue(w.writes.isEmpty())

        t.write("\u001b[?1000h")
        press(a, 45, 65)
        release(a, 45, 65)
        wheel(a, 45, 65, -1)
        wheel(a, 45, 65, 1)
        a.mouseDragged(MouseEvent(dummy, MouseEvent.MOUSE_DRAGGED, 0L, InputEvent.BUTTON1_DOWN_MASK, 95, 125, 0, false))
        a.mouseMoved(MouseEvent(dummy, MouseEvent.MOUSE_MOVED, 0L, 0, 95, 125, 0, false))
        assertEquals(
            listOf(
                "\u001b[M %$",   // 左键按下 (5,4)
                "\u001b[M#%$",   // 释放 cb=3
                "\u001b[M`%$",   // 滚轮上 64
                "\u001b[Ma%$",   // 滚轮下 65
            ),
            w.strings()
        )
        // DECRQM 查询
        val (t2, w2) = term()
        t2.write("\u001b[?1000\$p\u001b[?1000h\u001b[?1000\$p\u001b[?1000l\u001b[?1000\$p")
        assertEquals(listOf("\u001b[?1000;2\$y", "\u001b[?1000;1\$y", "\u001b[?1000;2\$y"), w2.strings())
    }

    @Test
    @DisplayName("XTERM-203 Mode 1002 按钮事件跟踪：拖拽上报 (cb|32)，同格去重")
    fun xterm203() {
        val (t, _) = term()
        val w = RecordingWriter()
        val a = adapterFor(t, w)
        t.write("\u001b[?1002h")
        press(a, 5, 5)
        a.mouseDragged(MouseEvent(dummy, MouseEvent.MOUSE_DRAGGED, 0L, InputEvent.BUTTON1_DOWN_MASK, 6, 6, 0, false))
        a.mouseDragged(MouseEvent(dummy, MouseEvent.MOUSE_DRAGGED, 0L, InputEvent.BUTTON1_DOWN_MASK, 15, 25, 0, false))
        release(a, 15, 25)
        // 无按钮移动不上报
        a.mouseMoved(MouseEvent(dummy, MouseEvent.MOUSE_MOVED, 0L, 0, 35, 45, 0, false))
        assertEquals(
            listOf("\u001b[M !!", "\u001b[M@\"\"", "\u001b[M#\"\""),
            w.strings()
        )
    }

    @Test
    @DisplayName("XTERM-204 Mode 1003 任意事件跟踪：无按钮移动上报 cb=35")
    fun xterm204() {
        val (t, _) = term()
        val w = RecordingWriter()
        val a = adapterFor(t, w)
        t.write("\u001b[?1003h")
        a.mouseMoved(MouseEvent(dummy, MouseEvent.MOUSE_MOVED, 0L, 0, 15, 25, 0, false))
        a.mouseMoved(MouseEvent(dummy, MouseEvent.MOUSE_MOVED, 0L, 0, 16, 26, 0, false))
        a.mouseMoved(MouseEvent(dummy, MouseEvent.MOUSE_MOVED, 0L, 0, 25, 25, 0, false))
        assertEquals(listOf("\u001b[MC\"\"", "\u001b[MC#\""), w.strings())
    }

    @Test
    @DisplayName("XTERM-205 Mode 1005 UTF-8 鼠标坐标：大于 95 的列按 UTF-8 多字节编码")
    fun xterm205() {
        val (t, _) = term()
        val w = RecordingWriter()
        val a = adapterFor(t, w)
        t.write("\u001b[?1000;1005h")
        press(a, 1000, 5)   // x=101, y=1
        assertEquals(1, w.writes.size)
        assertEquals("\u001b[M ${(32 + 101).toChar()}!", String(w.writes[0], Charsets.UTF_8))
        // 多字节：0x85 以 C2 85 编码
        assertTrue(w.writes[0].size > "\u001b[M".length + 3)
    }

    @Test
    @DisplayName("XTERM-206 Mode 1006 SGR 鼠标：扩展坐标、按下 M / 释放 m、修饰键位、滚轮")
    fun xterm206() {
        val (t, _) = term()
        val w = RecordingWriter()
        val a = adapterFor(t, w)
        t.write("\u001b[?1002;1006h")
        press(a, 45, 65)
        release(a, 45, 65)
        press(a, 10, 20, button = MouseEvent.BUTTON2)
        release(a, 10, 20, button = MouseEvent.BUTTON2)
        press(a, 20, 40, button = MouseEvent.BUTTON3)
        release(a, 20, 40, button = MouseEvent.BUTTON3)
        press(a, 0, 0, mods = InputEvent.ALT_DOWN_MASK)
        release(a, 0, 0, mods = InputEvent.ALT_DOWN_MASK)
        press(a, 0, 0, mods = InputEvent.CTRL_DOWN_MASK)
        release(a, 0, 0, mods = InputEvent.CTRL_DOWN_MASK)
        wheel(a, 45, 65, -1)
        wheel(a, 45, 65, 1)
        wheel(a, 45, 65, -1, mods = InputEvent.CTRL_DOWN_MASK)
        // 超出 223 列的坐标在 SGR 下仍可上报
        press(a, 2999, 5)
        // Shift+按下用于本地选择，不上报
        press(a, 0, 0, mods = InputEvent.SHIFT_DOWN_MASK)
        assertEquals(
            listOf(
                "\u001b[<0;5;4M", "\u001b[<0;5;4m",
                "\u001b[<1;2;2M", "\u001b[<1;2;2m",
                "\u001b[<2;3;3M", "\u001b[<2;3;3m",
                "\u001b[<8;1;1M", "\u001b[<8;1;1m",
                "\u001b[<16;1;1M", "\u001b[<16;1;1m",
                "\u001b[<64;5;4M", "\u001b[<65;5;4M", "\u001b[<80;5;4M",
                "\u001b[<0;300;1M",
            ),
            w.strings()
        )
    }

    @Test
    @DisplayName("XTERM-207 Mode 1007 备用屏幕滚轮转方向键，?1007l 关闭，主屏幕不转换")
    fun xterm207() {
        val (t, _) = term()
        val w = RecordingWriter()
        val a = adapterFor(t, w)
        // 主屏幕：不转换
        wheel(a, 5, 5, -1)
        assertTrue(w.writes.isEmpty())
        // 备用屏幕：默认开启
        t.write("\u001b[?1049h")
        wheel(a, 5, 5, -1)
        assertEquals(List(3) { "\u001b[A" }, w.strings())
        w.writes.clear()
        wheel(a, 5, 5, 1)
        assertEquals(List(3) { "\u001b[B" }, w.strings())
        w.writes.clear()
        // DECCKM 下使用 SS3
        t.write("\u001b[?1h")
        wheel(a, 5, 5, -1)
        assertEquals(List(3) { "\u001bOA" }, w.strings())
        w.writes.clear()
        // 关闭
        t.write("\u001b[?1007l")
        wheel(a, 5, 5, -1)
        assertTrue(w.writes.isEmpty())
        // 开启鼠标跟踪后优先上报鼠标
        t.write("\u001b[?1007h\u001b[?1000h")
        wheel(a, 5, 5, -1)
        assertEquals(listOf("\u001b[M`!!"), w.strings())
    }

    @Test
    @DisplayName("XTERM-208 Mode 1015 URXVT 鼠标：十进制编码，释放 cb 低位为 3")
    fun xterm208() {
        val (t, _) = term()
        val w = RecordingWriter()
        val a = adapterFor(t, w)
        t.write("\u001b[?1000;1015h")
        press(a, 45, 65)
        release(a, 45, 65)
        wheel(a, 3000, 65, -1)
        assertEquals(listOf("\u001b[32;5;4M", "\u001b[35;5;4M", "\u001b[96;301;4M"), w.strings())
    }

    // ---------------------------------------------------------------- 05.04 焦点及粘贴

    @Test
    @DisplayName("XTERM-301 Mode 1004 焦点上报的模式启用/禁用/查询/RIS 复位 (CSI I/O 发送由桌面测试覆盖)")
    fun xterm301ModeState() {
        val (t, w) = term()
        val model = t.getTerminalModel()
        assertFalse(model.getData(DataKey.SendFocusInFocusOutEvents, false))
        t.write("\u001b[?1004h")
        assertTrue(model.getData(DataKey.SendFocusInFocusOutEvents, false))
        t.write("\u001b[?1004\$p")
        t.write("\u001b[?1004l")
        assertFalse(model.getData(DataKey.SendFocusInFocusOutEvents, false))
        t.write("\u001b[?1004\$p")
        assertEquals(listOf("\u001b[?1004;1\$y", "\u001b[?1004;2\$y"), w.strings())
        t.write("\u001b[?1004h\u001bc")
        assertFalse(model.getData(DataKey.SendFocusInFocusOutEvents, false))
    }

    @Test
    @DisplayName("XTERM-302 Mode 2004 括号粘贴：模式状态与粘贴边界编码、换行转 CR")
    fun xterm302() {
        val (t, w) = term()
        val model = t.getTerminalModel()
        t.write("\u001b[?2004\$p\u001b[?2004h\u001b[?2004\$p")
        assertTrue(model.getData(DataKey.BracketedPasteMode, false))
        t.write("\u001b[?2004l")
        assertFalse(model.getData(DataKey.BracketedPasteMode, false))
        assertEquals(listOf("\u001b[?2004;2\$y", "\u001b[?2004;1\$y"), w.strings())

        val on = TerminalPaste("a\nb\r\nc", Charsets.UTF_8, bracketed = true, windows = false).toByteArray()
        assertEquals("\u001b[200~a\rb\rc\u001b[201~", String(on, Charsets.UTF_8))
        val off = TerminalPaste("a\nb", Charsets.UTF_8, bracketed = false, windows = false).toByteArray()
        assertEquals("a\rb", String(off, Charsets.UTF_8))
        val cjk = TerminalPaste("中文", Charsets.UTF_8, bracketed = true, windows = false).toByteArray()
        assertEquals("\u001b[200~中文\u001b[201~", String(cjk, Charsets.UTF_8))

        t.write("\u001b[?2004h\u001bc")
        assertFalse(model.getData(DataKey.BracketedPasteMode, false))
    }

    // ---------------------------------------------------------------- 05.05 能力查询

    @Test
    @DisplayName("XTERM-401 XTGETTCAP：已知能力回复十六进制 name=value，未知能力回复 0+r")
    fun xterm401() {
        val (t, w) = term()
        fun hex(s: String) = s.toByteArray().joinToString("") { "%02X".format(it) }
        t.write("\u001bP+q${hex("TN")}\u001b\\")
        t.write("\u001bP+q${hex("colors")}\u001b\\")
        t.write("\u001bP+q${hex("RGB")}\u001b\\")
        t.write("\u001bP+q${hex("nosuchcap")}\u001b\\")
        assertEquals(
            listOf(
                "\u001bP1+r${hex("TN")}=${hex("xterm-256color")}\u001b\\",
                "\u001bP1+r${hex("colors")}=${hex("256")}\u001b\\",
                "\u001bP1+r${hex("RGB")}=${hex("8/8/8")}\u001b\\",
                "\u001bP0+r${hex("nosuchcap")}\u001b\\",
            ),
            w.strings()
        )
        // 一次查询多个名称
        w.writes.clear()
        t.write("\u001bP+q${hex("TN")};${hex("colors")}\u001b\\")
        assertEquals(2, w.writes.size)
    }

    @Test
    @DisplayName("XTERM-402 XTVERSION CSI > q / CSI > 0 q 回复 DCS > | 名称(版本) ST")
    fun xterm402() {
        val (t, w) = term()
        t.write("\u001b[>q\u001b[>0q")
        assertEquals(2, w.writes.size)
        for (r in w.strings()) {
            assertTrue(r.startsWith("\u001bP>|Termora("), r)
            assertTrue(r.endsWith(")\u001b\\"), r)
        }
        assertNotNull(w.strings()[0].removePrefix("\u001bP>|Termora(").removeSuffix(")\u001b\\").takeIf { it.isNotBlank() })
    }
}
