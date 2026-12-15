package app.termora.terminal.checklist

import app.termora.terminal.DataKey
import app.termora.terminal.VisualTerminal
import app.termora.terminal.document.TextStyle
import app.termora.terminal.input.TerminalKeyEvent
import app.termora.terminal.model.CursorStyle
import app.termora.terminal.model.ScrollingRegion
import app.termora.terminal.panel.TerminalWriter
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.awt.event.KeyEvent
import javax.swing.JComponent
import javax.swing.SwingUtilities
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * 兼容性检查清单（01 PARSE / 02 VT / 03 ANSI）回归测试。
 *
 * 仅断言已确认 Termora 实现的行为；缺失或错误的行为不在此处断言（见检查结果记录）。
 * 全部为无界面（headless）测试：通过 [VisualTerminal] 直接喂入字节流并检查网格、光标与应答。
 */
class ParseVtAnsiChecklistTest {

    private class RecordingWriter : TerminalWriter {
        val writes = mutableListOf<String>()
        override fun onMounted(c: JComponent) {}
        override fun write(request: TerminalWriter.WriteRequest) {
            writes.add(String(request.buffer, Charsets.UTF_8))
        }

        override fun resize(rows: Int, cols: Int) {}
    }

    private fun term(rows: Int = 24, cols: Int = 80): VisualTerminal {
        val t = VisualTerminal()
        t.getTerminalModel().resize(rows, cols)
        return t
    }

    /** 解析器中的查询应答要求在 EDT 上执行，因此统一经 EDT 写入 */
    private fun VisualTerminal.w(s: String) {
        SwingUtilities.invokeAndWait { write(s) }
    }

    private fun VisualTerminal.text(row: Int) = getDocument().getScreenLine(row).getText()
    private fun VisualTerminal.pos() = getCursorModel().getPosition().let { "${it.y};${it.x}" }
    private fun VisualTerminal.rec(): RecordingWriter {
        val r = RecordingWriter()
        getTerminalModel().setData(DataKey.TerminalWriter, r)
        return r
    }

    private fun VisualTerminal.style(row: Int, col: Int): TextStyle = getDocument().getScreenLine(row).styleAt(col)
    private fun grid(t: VisualTerminal, rows: Int) = (1..rows).map { t.text(it) }

    private val e = "\u001b"

    // ---------------------------------------------------------------- 01 PARSE

    @Test
    @DisplayName("PARSE-001 流式解析：整段、逐字符、分片输入结果一致")
    fun parse001ChunkedEqualsWhole() {
        val s = "ab${e}[31;1mX${e}[2;5Hy${e}]2;hello\u0007${e}P\$qm$e\\${e}_Gx$e\\z${e}[1;3\$p"
        val whole = term(); whole.w(s)
        val bytes = term(); s.forEach { bytes.w(it.toString()) }
        val chunks = term(); s.chunked(3).forEach { chunks.w(it) }
        for (t in listOf(whole, bytes, chunks)) {
            assertEquals("abX", t.text(1))
            assertEquals("    yz", t.text(2))
            assertEquals("2;7", t.pos())
            assertEquals("hello", t.getTerminalModel().getData(DataKey.WindowTitle, ""))
        }
    }

    @Test
    @DisplayName("PARSE-002 OSC 字符串以 BEL / ESC \\ / 0x9C 终止")
    fun parse002OscTerminators() {
        for (st in listOf("\u0007", "$e\\", "\u009c")) {
            val t = term()
            t.w("$e]2;T${st}after")
            assertEquals("T", t.getTerminalModel().getData(DataKey.WindowTitle, ""))
            assertEquals("after", t.text(1))
        }
    }

    @Test
    @DisplayName("PARSE-003 基础控制字符：CR / LF / BS / BEL")
    fun parse003BasicC0() {
        val t = term()
        t.w("abc\rX\b\bY\u0007\nQ")
        assertEquals("Ybc", t.text(1))
        assertEquals("Q", t.text(2).trim())
        // HT 在空行（右侧无文本）时跳到下一个制表位
        val u = term(); u.w("abc\tX")
        assertEquals("abc     X", u.text(1))
    }

    @Test
    @DisplayName("PARSE-004 OSC / DCS / APC 被 CAN、SUB 取消后恢复解析")
    fun parse004CancelControlStrings() {
        for (c in listOf("\u0018", "\u001a")) {
            val osc = term(); osc.w("$e]2;abc${c}hi")
            assertEquals("", osc.getTerminalModel().getData(DataKey.WindowTitle, ""))
            assertEquals("hi", osc.text(1))

            val dcs = term(); dcs.w("${e}P\$qm${c}hi")
            assertEquals("hi", dcs.text(1))

            val apc = term(); apc.w("${e}_abc${c}hi")
            assertEquals("hi", apc.text(1))
        }
    }

    @Test
    @DisplayName("PARSE-006 7-bit C1 转义：ESC D / E / H / M / P / [ / 反斜杠")
    fun parse006SevenBitC1() {
        val t = term()
        t.w("$e[5;1H${e}D")
        assertEquals("6;1", t.pos())
        t.w("${e}E")
        assertEquals("7;1", t.pos())
        t.w("$e[1;1H${e}M")
        assertEquals("1;1", t.pos())

        val tab = term(); tab.w("$e[1;4H${e}H\r\tX")
        assertEquals("   X", tab.text(1))

        val dcs = term(); dcs.w("a${e}P>|x$e\\b$e[31mc$e\\d")
        assertEquals("abcd", dcs.text(1))
    }

    @Test
    @DisplayName("PARSE-007 CSI 子参数：冒号形式 SGR 颜色与下划线样式")
    fun parse007ColonSubParameters() {
        val t = term()
        t.w("$e[38:2::10:20:30mA$e[38;2;10;20;30mB$e[4:3mC")
        val a = t.style(1, 0)
        val b = t.style(1, 1)
        assertEquals(a.foreground, b.foreground)
        assertEquals(a.fgRgb, b.fgRgb)
        assertTrue(a.fgRgb)
        assertEquals(0x0A141E, a.foreground)
        assertEquals(TextStyle.UNDERLINE_CURLY, t.style(1, 2).effectiveUnderlineStyle)

        val bg = term(); bg.w("$e[48:2::1:2:3mA$e[48;2;1;2;3mB")
        assertEquals(bg.style(1, 0).background, bg.style(1, 1).background)
    }

    @Test
    @DisplayName("PARSE-008 未知控制序列被安全忽略并继续解析")
    fun parse008UnknownSequencesIgnored() {
        for (seq in listOf("$e[?9999z", "$e[99999x", "$e]9999;foo\u0007", "$e[ 9Z", "$e%X", "$e\u007f", "$e[#Z")) {
            val t = term(); t.w("a${seq}b")
            assertEquals("ab", t.text(1), "序列未被安全忽略: ${seq.replace(e, "ESC")}")
            assertEquals("1;3", t.pos())
        }
    }

    @Test
    @DisplayName("PARSE-009 8-bit C1 字符（CSI / OSC / ST / IND / NEL / RI）在字符层被执行")
    fun parse009C1Characters() {
        val t = term()
        t.w("\u009b2;3Hx")
        assertEquals("2;4", t.pos())
        assertEquals("  x", t.text(2))

        val osc = term(); osc.w("\u009d2;hi\u009c")
        assertEquals("hi", osc.getTerminalModel().getData(DataKey.WindowTitle, ""))

        val c1 = term(); c1.w("ab\u0085cd\u0084ef\u008dgh")
        assertEquals("ab", c1.text(1))
        assertEquals("cd  gh", c1.text(2))
        assertEquals("  ef", c1.text(3))
    }

    @Test
    @DisplayName("PARSE-010 PM / SOS 控制字符串（ESC ^ / ESC X / 0x9E / 0x98）被吞掉并在 ST 处恢复")
    fun parse010PmSos() {
        for (intro in listOf("$e^", "${e}X", "\u009e", "\u0098")) {
            val t = term(); t.w("a${intro}secret$e\\b")
            assertEquals("ab", t.text(1))
            // BEL 不会终止 PM/SOS，ST（0x9C）才终止
            val u = term(); u.w("a${intro}sec\u0007ret\u009cb")
            assertEquals("ab", u.text(1))
        }
    }

    // ---------------------------------------------------------------- 02.01 VT 基础控制

    @Test
    @DisplayName("VT-002 DECSC / DECRC 保存恢复光标位置、SGR 属性与字符集")
    fun vt002SaveRestoreCursor() {
        val ref = term(); ref.w("$e[1;31m")
        val refStyle = ref.getTerminalModel().getData(DataKey.TextStyle)

        val t = term()
        t.w("$e[3;5H$e[1;31m$e(0${e}7$e[1;1H$e[0m$e(B${e}8q")
        assertEquals("    ─", t.text(3))
        assertEquals("3;6", t.pos())
        val st = t.getTerminalModel().getData(DataKey.TextStyle)
        assertTrue(st.bold)
        assertEquals(refStyle.foreground, st.foreground)

        // 保存时的 Origin Mode 随之恢复
        val o = term()
        o.w("$e[?6h$e[2;5r${e}7$e[?6l$e[1;1H${e}8")
        assertTrue(o.getTerminalModel().getData(DataKey.OriginMode, false))
        assertEquals("2;1", o.pos())
    }

    @Test
    @DisplayName("VT-003 DECSTBM 垂直滚动区域：区域内滚动不影响区域外")
    fun vt003ScrollingRegion() {
        val t = term(6, 10)
        t.w("1\r\n2\r\n3\r\n4\r\n5\r\n6$e[2;4r$e[4;1H\nX$e[2;1H${e}MY")
        assertEquals(listOf("1", "Y", "3", "4", "5", "6"), grid(t, 6))
        assertEquals(ScrollingRegion(2, 4), t.getTerminalModel().getData(DataKey.ScrollingRegion))
    }

    @Test
    @DisplayName("VT-004 DECOM Origin Mode：定位相对滚动区域并被限制在区域内")
    fun vt004OriginMode() {
        val t = term(10, 20)
        t.w("$e[3;6r$e[?6h$e[1;1HA$e[99;99HB$e[?6l$e[1;1HC")
        assertEquals("C", t.text(1))
        assertEquals("A", t.text(3))
        assertEquals('B', t.text(6).last())
        assertEquals("1;2", t.pos())
    }

    @Test
    @DisplayName("VT-005 DECAWM 自动换行：末列延迟换行、关闭时覆盖末列")
    fun vt005AutoWrap() {
        val t = term(6, 10)
        t.w("abcdefghij")
        assertEquals("1;10", t.pos())
        assertEquals("abcdefghij", t.text(1))
        t.w("k")
        assertEquals("2;2", t.pos())
        assertEquals("k", t.text(2))

        val off = term(6, 10); off.w("$e[?7labcdefghijk")
        assertEquals("abcdefghik", off.text(1))
        assertEquals("", off.text(2))

        // 待换行状态下 BS 回到倒数第二列
        val bs = term(6, 10); bs.w("abcdefghij\b")
        assertEquals("1;9", bs.pos())
    }

    @Test
    @DisplayName("VT-006 DECTCEM 光标显示/隐藏模式状态与 DECRQM 应答")
    fun vt006CursorVisibility() {
        val t = term(); val r = t.rec()
        t.w("$e[?25l")
        assertFalse(t.getTerminalModel().getData(DataKey.ShowCursor))
        t.w("$e[?25\$p")
        t.w("$e[?25h")
        assertTrue(t.getTerminalModel().getData(DataKey.ShowCursor))
        t.w("$e[?25\$p")
        assertEquals(listOf("$e[?25;2\$y", "$e[?25;1\$y"), r.writes)
    }

    @Test
    @DisplayName("VT-007 DECSCUSR 光标形状：块状 / 下划线 / 竖线（闪烁位未驱动渲染，见检查结果）")
    fun vt007CursorShape() {
        val t = term()
        val expected = mapOf(
            1 to CursorStyle.Block, 2 to CursorStyle.Block,
            3 to CursorStyle.Underline, 4 to CursorStyle.Underline,
            5 to CursorStyle.Bar, 6 to CursorStyle.Bar,
        )
        for ((code, style) in expected) {
            t.w("$e[$code q")
            assertEquals(style, t.getTerminalModel().getData(DataKey.CursorStyle), "DECSCUSR $code")
            assertEquals(code, t.getTerminalModel().getData(DataKey.CursorStyleCode, -1))
        }
    }

    @Test
    @DisplayName("VT-008 DEC Special Graphics：ESC ( 0 启用、ESC ( B 恢复")
    fun vt008DecSpecialGraphics() {
        val t = term()
        t.w("$e(0lqkxmj$e(Bq")
        assertEquals("┌─┐│└┘q", t.text(1))
    }

    @Test
    @DisplayName("VT-009 DECCKM 应用光标键：方向键编码随模式切换")
    fun vt009ApplicationCursorKeys() {
        val t = term()
        val enc = t.getKeyEncoder()
        val up = TerminalKeyEvent(keyCode = KeyEvent.VK_UP)
        assertEquals("$e[A", enc.encode(up))
        t.w("$e[?1h")
        assertEquals("${e}OA", enc.encode(up))
        t.w("$e[?1l")
        assertEquals("$e[A", enc.encode(up))
    }

    @Test
    @DisplayName("VT-011 RIS 完全重置：清屏、归位并复位属性与模式（制表位复位除外）")
    fun vt011FullReset() {
        val t = term()
        t.w("hello$e[2;3r$e[1;31m$e[?6h$e[?25l$e[4h$e(0${e}7${e}c")
        val m = t.getTerminalModel()
        assertEquals("", t.text(1))
        assertEquals("1;1", t.pos())
        assertEquals(TextStyle.Default, m.getData(DataKey.TextStyle))
        assertFalse(m.getData(DataKey.OriginMode, false))
        assertTrue(m.getData(DataKey.ShowCursor))
        assertFalse(m.getData(DataKey.InsertMode, false))
        assertEquals(ScrollingRegion(1, 24), m.getData(DataKey.ScrollingRegion))
        // 字符集也已复位
        t.w("\u000eq")
        assertEquals("q", t.text(1))
    }

    @Test
    @DisplayName("VT-012 DECSTR 软重置：复位模式、属性、边界与字符集，不清屏不移动光标")
    fun vt012SoftReset() {
        val t = term()
        t.w("hello$e[2;3r$e[1;31m$e[?6h$e[?25l$e[4h$e(0$e[3;3H${e}7$e[!p")
        val m = t.getTerminalModel()
        assertEquals("hello", t.text(1))
        assertEquals("3;3", t.pos())
        assertEquals(TextStyle.Default, m.getData(DataKey.TextStyle))
        assertFalse(m.getData(DataKey.OriginMode, false))
        assertTrue(m.getData(DataKey.ShowCursor))
        assertFalse(m.getData(DataKey.InsertMode, false))
        assertEquals(ScrollingRegion(1, 24), m.getData(DataKey.ScrollingRegion))

        val cs = term(); cs.w("$e)0$e[!p\u000eq")
        assertEquals("q", cs.text(1))
    }

    @Test
    @DisplayName("VT-013 DECLRMM / DECSLRM 左右边界：IL、ICH/DCH、换行与滚动限制在边界内")
    fun vt013LeftRightMargins() {
        val il = term(5, 10)
        il.w("abcdefghij\r\nabcdefghij\r\nabcdefghij$e[?69h$e[3;7s$e[2;3H$e[L")
        assertEquals(listOf("abcdefghij", "ab     hij", "abcdefghij", "  cdefg"), grid(il, 4))
        assertEquals("2;3", il.pos())

        val ed = term(5, 10)
        ed.w("$e[?69h$e[3;7s$e[1;3H12345678\r\nzz$e[1;3H$e[2P$e[3@$e[1;7HQ$e[1;8H.")
        assertEquals("     3Q.", ed.text(1))
        assertEquals("  678", ed.text(2))
        assertEquals("  zz", ed.text(3))

        val sc = term(5, 10)
        sc.w("abcdefghij\r\nabcdefghij\r\nabcdefghij\r\nabcdefghij\r\nabcdefghij$e[?69h$e[3;7s$e[5;3H\n")
        assertEquals("ab     hij", sc.text(5))
        assertEquals("abcdefghij", sc.text(4))
    }

    @Test
    @DisplayName("VT-020 DECSCNM 反色屏幕：模式状态与 DECRQM 应答")
    fun vt020ReverseScreen() {
        val t = term(); val r = t.rec()
        t.w("$e[?5h")
        assertTrue(t.getTerminalModel().getData(DataKey.ReverseVideo, false))
        t.w("$e[?5\$p$e[?5l$e[?5\$p")
        assertFalse(t.getTerminalModel().getData(DataKey.ReverseVideo, false))
        assertEquals(listOf("$e[?5;1\$y", "$e[?5;2\$y"), r.writes)
    }

    @Test
    @DisplayName("VT-023 SCS / SI / SO：G0/G1 指定与调用（SO/SI 与文本之间有其他序列时）")
    fun vt023CharsetG0G1() {
        val a = term(); a.w("$e)0\u000e\u000fq")
        assertEquals("q", a.text(1))
        val b = term(); b.w("$e)0\u000elq$e[0m\u000fq")
        assertEquals("┌─q", b.text(1))
        val c = term(); c.w("$e(0q$e(Bq")
        assertEquals("─q", c.text(1))
    }

    @Test
    @DisplayName("VT-024 DECALN 屏幕对齐测试：以 E 填满整个屏幕")
    fun vt024ScreenAlignment() {
        val t = term(6, 10)
        t.w("${e}#8")
        for (row in 1..6) assertEquals("EEEEEEEEEE", t.text(row))
    }

    @Test
    @DisplayName("VT-025 IND / RI：在滚动边界处滚动，区域内移动光标")
    fun vt025IndexReverseIndex() {
        val ind = term(5, 10)
        ind.w("1\r\n2\r\n3\r\n4\r\n5${e}D${e}DX")
        assertEquals(listOf("3", "4", "5", "", " X"), grid(ind, 5))
        assertEquals("5;3", ind.pos())

        val ri = term(5, 10)
        ri.w("1\r\n2\r\n3\r\n4\r\n5$e[1;1H${e}M${e}MX")
        assertEquals(listOf("X", "", "1", "2", "3"), grid(ri, 5))

        val region = term(5, 10)
        region.w("1\r\n2\r\n3\r\n4\r\n5$e[2;4r$e[4;1H${e}D${e}DX$e[2;1H${e}M${e}MY")
        assertEquals(listOf("1", "Y", "", "4", "5"), grid(region, 5))
    }

    @Test
    @DisplayName("VT-028 G2/G3 字符集：ESC * / ESC + 指定，SS2/SS3（7-bit 与 8-bit）与 LS2/LS3 调用")
    fun vt028CharsetG2G3() {
        val a = term(); a.w("$e*0$e+0${e}Nqq${e}Oqq")
        assertEquals("─q─q", a.text(1))
        val ls2 = term(); ls2.w("$e*0${e}nqq")
        assertEquals("──", ls2.text(1))
        val ls3 = term(); ls3.w("$e+0${e}oqq")
        assertEquals("──", ls3.text(1))
        val c1 = term(); c1.w("$e*0\u008e\u008eqq")
        assertEquals("─q", c1.text(1))
    }

    // ---------------------------------------------------------------- 02.02 设备属性与状态查询

    @Test
    @DisplayName("VT-101 DA1：CSI c / CSI 0 c 回复 VT220 级设备属性（含 Sixel）")
    fun vt101PrimaryDeviceAttributes() {
        val t = term(); val r = t.rec()
        t.w("$e[c$e[0c")
        assertEquals(listOf("$e[?62;4c", "$e[?62;4c"), r.writes)
    }

    @Test
    @DisplayName("VT-102 DA2：CSI > c / CSI > 0 c 回复终端类型与版本")
    fun vt102SecondaryDeviceAttributes() {
        val t = term(); val r = t.rec()
        t.w("$e[>c$e[>0c")
        assertEquals(listOf("$e[>0;276;0c", "$e[>0;276;0c"), r.writes)
    }

    @Test
    @DisplayName("VT-104 DSR CSI 5 n 回复设备状态正常")
    fun vt104DeviceStatusReport() {
        val t = term(); val r = t.rec()
        t.w("$e[5n")
        assertEquals(listOf("$e[0n"), r.writes)
    }

    @Test
    @DisplayName("VT-105 CPR CSI 6 n 回复当前光标行列（非 Origin Mode、含待换行末列）")
    fun vt105CursorPositionReport() {
        val t = term(); val r = t.rec()
        t.w("$e[3;4H$e[6n")
        t.w("$e[1;80HX$e[6n")
        assertEquals(listOf("$e[3;4R", "$e[1;80R"), r.writes)
    }

    @Test
    @DisplayName("VT-107 DECRQM 回复 DEC 私有模式的置位 / 复位 / 未识别状态")
    fun vt107DecModeQuery() {
        val t = term(); val r = t.rec()
        for (m in listOf(1, 7, 25, 2004, 9999)) t.w("$e[?$m\$p")
        t.w("$e[?6h$e[?6\$p$e[?2004h$e[?2004\$p")
        assertEquals(
            listOf(
                "$e[?1;2\$y", "$e[?7;1\$y", "$e[?25;1\$y", "$e[?2004;2\$y", "$e[?9999;0\$y",
                "$e[?6;1\$y", "$e[?2004;1\$y",
            ),
            r.writes
        )
    }

    @Test
    @DisplayName("VT-108 ANSI 模式查询 CSI Ps \$ p：IRM / LNM 状态，未识别模式回复 0")
    fun vt108AnsiModeQuery() {
        val t = term(); val r = t.rec()
        t.w("$e[4\$p$e[4h$e[4\$p$e[20\$p$e[99\$p")
        assertEquals(listOf("$e[4;2\$y", "$e[4;1\$y", "$e[20;2\$y", "$e[99;0\$y"), r.writes)
    }

    @Test
    @DisplayName("VT-109 DECRQSS 查询 SGR、DECSTBM、DECSLRM、DECSCUSR，未知查询回复无效")
    fun vt109RequestStatusString() {
        val t = term(); val r = t.rec()
        t.w("$e[1;3;4;31;48;2;1;2;3m${e}P\$qm$e\\")
        t.w("$e[5;10r${e}P\$qr$e\\$e[?69h$e[3;20s${e}P\$qs$e\\$e[5 q${e}P\$q q$e\\")
        t.w("${e}P\$qzz$e\\")
        assertEquals(
            listOf(
                "${e}P1\$r0;1;3;4;31;48:2::1:2:3m$e\\",
                "${e}P1\$r5;10r$e\\",
                "${e}P1\$r3;20s$e\\",
                "${e}P1\$r5 q$e\\",
                "${e}P0\$r$e\\",
            ),
            r.writes
        )
    }

    // ---------------------------------------------------------------- 03 ANSI

    @Test
    @DisplayName("ANSI-001 CUP / HVP / CUU / CUD / CUF / CUB 定位正确且不越界")
    fun ansi001CursorMovement() {
        val t = term(10, 20)
        t.w("$e[5;5H$e[2A"); assertEquals("3;5", t.pos())
        t.w("$e[100A"); assertEquals("1;5", t.pos())
        t.w("$e[3B$e[4C$e[2D"); assertEquals("4;7", t.pos())
        t.w("$e[100B$e[100C"); assertEquals("10;20", t.pos())
        t.w("$e[0A$e[0D"); assertEquals("9;19", t.pos())
        t.w("$e[3;4f"); assertEquals("3;4", t.pos())
        t.w("$e[;7H"); assertEquals("1;7", t.pos())
        t.w("$e[99;99H"); assertEquals("10;20", t.pos())
    }

    @Test
    @DisplayName("ANSI-002 CHA / HPA / VPA 绝对行列定位")
    fun ansi002AbsolutePositioning() {
        val t = term(10, 20)
        t.w("$e[5;5H$e[9G"); assertEquals("5;9", t.pos())
        t.w("$e[3`"); assertEquals("5;3", t.pos())
        t.w("$e[7d"); assertEquals("7;3", t.pos())
        t.w("$e[99G$e[99d"); assertEquals("10;20", t.pos())
        t.w("$e[G$e[d"); assertEquals("1;1", t.pos())
    }

    @Test
    @DisplayName("ANSI-003 ED 0/1/2 屏幕擦除范围正确，ED 2 不移动光标")
    fun ansi003EraseInDisplay() {
        val fill = "aaaaaa\r\nbbbbbb\r\ncccccc\r\ndddddd$e[2;3H"
        val a = term(); a.w("$fill$e[J")
        assertEquals(listOf("aaaaaa", "bb", "", ""), grid(a, 4))
        val b = term(); b.w("$fill$e[1J")
        assertTrue(b.text(1).isBlank())
        assertEquals("bbb", b.text(2).trimStart())
        assertEquals(6, b.text(2).length)
        assertEquals("cccccc", b.text(3))
        val c = term(); c.w("$fill$e[2J")
        assertTrue(grid(c, 4).all { it.isBlank() })
        assertEquals("2;3", c.pos())
    }

    @Test
    @DisplayName("ANSI-004 EL 0/1/2 与 ECH：擦除范围正确且保留背景色（BCE）")
    fun ansi004EraseLineAndChars() {
        val t = term()
        t.w("abcdefgh$e[1;4H$e[K")
        assertEquals("abc", t.text(1))
        t.w("${e}[1;1Habcdefgh$e[1;4H$e[1K")
        assertEquals("efgh", t.text(1).trimStart())
        assertEquals(8, t.text(1).length)
        t.w("$e[1;1Habcdefgh$e[2K")
        assertEquals("", t.text(1))
        t.w("$e[1;1Habcdefgh$e[1;3H$e[3X")
        assertEquals("ab   fgh", t.text(1))
        assertEquals("1;3", t.pos())

        val ref = term(); ref.w("$e[44mx")
        val blue = ref.style(1, 0).background
        assertNotEquals(0, blue)
        t.w("$e[2;1H$e[44mabcdefgh$e[2;3H$e[K$e[2;1H$e[2X$e[0m")
        for (i in 0 until 8) assertEquals(blue, t.style(2, i).background, "col $i")
    }

    @Test
    @DisplayName("ANSI-005 ICH / DCH 插入删除字符并保留属性")
    fun ansi005InsertDeleteChars() {
        val t = term()
        t.w("abcdefgh$e[1;3H$e[2@")
        assertEquals("ab  cdefgh", t.text(1))
        t.w("$e[1;3H$e[3P")
        assertEquals("abdefgh", t.text(1))

        val ref = term(); ref.w("$e[31mx")
        val red = ref.style(1, 0).foreground
        val s = term(); s.w("$e[31mabcdefgh$e[0m$e[1;2H$e[P")
        assertEquals("acdefgh", s.text(1))
        for (i in 0 until 7) assertEquals(red, s.style(1, i).foreground)
    }

    @Test
    @DisplayName("ANSI-006 IL / DL 在滚动区域内移动行（光标位于区域外的情形见检查结果）")
    fun ansi006InsertDeleteLinesInRegion() {
        val t = term(6, 10)
        t.w("1\r\n2\r\n3\r\n4\r\n5\r\n6$e[2;1H$e[2L")
        assertEquals(listOf("1", "", "", "2", "3", "4"), grid(t, 6))
        t.w("$e[M")
        assertEquals(listOf("1", "", "2", "3", "4", ""), grid(t, 6))

        val u = term(6, 10)
        u.w("1\r\n2\r\n3\r\n4\r\n5\r\n6$e[2;5r$e[3;1H$e[L")
        assertEquals(listOf("1", "2", "", "3", "4", "6"), grid(u, 6))
        u.w("$e[2M")
        assertEquals(listOf("1", "2", "4", "", "", "6"), grid(u, 6))
    }

    @Test
    @DisplayName("ANSI-007 SU / SD 上下滚动（含滚动区域与超大计数）")
    fun ansi007ScrollUpDown() {
        val su = term(5, 10); su.w("1\r\n2\r\n3\r\n4\r\n5$e[2S")
        assertEquals(listOf("3", "4", "5", "", ""), grid(su, 5))
        val sd = term(5, 10); sd.w("1\r\n2\r\n3\r\n4\r\n5$e[2T")
        assertEquals(listOf("", "", "1", "2", "3"), grid(sd, 5))
        val region = term(5, 10); region.w("1\r\n2\r\n3\r\n4\r\n5$e[2;4r$e[S")
        assertEquals(listOf("1", "3", "4", "", "5"), grid(region, 5))
        region.w("$e[T")
        assertEquals(listOf("1", "", "3", "4", "5"), grid(region, 5))
        val big = term(5, 10); big.w("1\r\n2\r\n3\r\n4\r\n5$e[3;1H$e[100S")
        assertTrue(grid(big, 5).all { it.isEmpty() })
    }

    @Test
    @DisplayName("ANSI-008 IRM 插入/替换模式切换与 DECRQM 应答")
    fun ansi008InsertMode() {
        val t = term(); val r = t.rec()
        t.w("abcdef$e[1;3H$e[4hXY")
        assertEquals("abXYcdef", t.text(1))
        t.w("$e[4lZ")
        assertEquals("abXYZdef", t.text(1))
        t.w("$e[4h$e[4\$p$e[4l$e[4\$p")
        assertEquals(listOf("$e[4;1\$y", "$e[4;2\$y"), r.writes)
    }

    @Test
    @DisplayName("ANSI-009 制表位：HTS 设置、TBC 清除、CBT 反向制表、HT 在空行跳转（CHT 缺失见检查结果）")
    fun ansi009TabStops() {
        val t = term()
        t.w("$e[3g$e[1;5H${e}H$e[1;12H${e}H$e[1;1H\tA\tB\tC")
        val line = t.text(1)
        assertEquals('A', line[4])
        assertEquals('B', line[11])
        assertEquals('C', line[79])

        val cbt = term(); cbt.w("$e[1;30H$e[Z")
        assertEquals("1;25", cbt.pos())
        cbt.w("$e[2Z")
        assertEquals("1;9", cbt.pos())

        val tbc = term(); tbc.w("$e[1;9H$e[0g$e[1;1H\tX")
        assertEquals('X', tbc.text(1)[16])
    }

    @Test
    @DisplayName("ANSI-010 REP 重复前一个图形字符（含属性与宽字符）")
    fun ansi010RepeatCharacter() {
        val t = term(); t.w("ab$e[3b")
        assertEquals("abbbb", t.text(1))
        val wide = term(); wide.w("中$e[2b")
        assertEquals("中中中", wide.text(1))
        val s = term(); s.w("$e[31mx$e[2b")
        assertEquals("xxx", s.text(1))
        assertEquals(s.style(1, 0).foreground, s.style(1, 2).foreground)
        val none = term(); none.w("$e[3b")
        assertEquals("", none.text(1))
    }

    @Test
    @DisplayName("ANSI-011 HPR / VPR 相对行列移动并限制在屏幕内")
    fun ansi011RelativePositioning() {
        val t = term(10, 20)
        t.w("$e[2;3H$e[4a"); assertEquals("2;7", t.pos())
        t.w("$e[3e"); assertEquals("5;7", t.pos())
        t.w("$e[99a$e[99e"); assertEquals("10;20", t.pos())
    }

    @Test
    @DisplayName("ANSI-012 CNL / CPL 移动到目标行首列")
    fun ansi012NextPreviousLine() {
        val t = term(10, 20)
        t.w("$e[5;7H$e[2E"); assertEquals("7;1", t.pos())
        t.w("$e[3F"); assertEquals("4;1", t.pos())
        t.w("$e[99E"); assertEquals("10;1", t.pos())
        t.w("$e[99F"); assertEquals("1;1", t.pos())
    }
}
