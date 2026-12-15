package app.termora.terminal.checklist

import app.termora.terminal.DataKey
import app.termora.terminal.Position
import app.termora.terminal.VisualTerminal
import app.termora.terminal.panel.TerminalWriter
import app.termora.terminal.panel.adapter.TerminalPanelMouseHyperlinkAdapter
import app.termora.terminal.parser.ClipboardAccessor
import app.termora.terminal.parser.OperatingSystemCommandProcessor
import app.termora.terminal.parser.SixelDecoder
import app.termora.terminal.pty.TerminalPaste
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.io.InputStream
import java.io.InputStreamReader
import java.util.Random
import javax.swing.JComponent
import javax.swing.SwingUtilities
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 兼容性检查清单 UNI / UI / SEC / APP 切片的无头回归测试。
 * 仅断言 Termora 已确认实现的行为；缺失或错误的行为记录在检查结果文件中，不在此断言。
 */
class UnicodeSecurityChecklistTest {

    private class RW : TerminalWriter {
        val requests = mutableListOf<TerminalWriter.WriteRequest>()
        override fun onMounted(c: JComponent) {}
        override fun write(request: TerminalWriter.WriteRequest) {
            requests.add(request)
        }

        override fun resize(rows: Int, cols: Int) {}
        fun strs(): List<String> = requests.map { String(it.buffer, Charsets.UTF_8) }
    }

    private fun term(rows: Int = 5, cols: Int = 40): Pair<VisualTerminal, RW> {
        val t = VisualTerminal()
        t.getTerminalModel().resize(rows, cols)
        val w = RW()
        t.getTerminalModel().setData(DataKey.TerminalWriter, w)
        return t to w
    }

    /** DSR/CPR 应答要求在 EDT 上处理 */
    private fun writeOnEdt(t: VisualTerminal, text: String) {
        SwingUtilities.invokeAndWait { t.write(text) }
    }

    private fun VisualTerminal.cells(row: Int = 1) = getDocument().getScreenLine(row).renderedCells()
    private fun VisualTerminal.x() = getCursorModel().getPosition().x
    private fun VisualTerminal.y() = getCursorModel().getPosition().y

    // ---------------------------------------------------------------- UNI

    @Test
    @DisplayName("UNI-001 UTF-8：逐字节分片解码多字节、代理对与组合字符，非法序列替换为 U+FFFD")
    fun uni001Utf8ChunkedDecoding() {
        val bytes = "中🚀é\r\n".toByteArray(Charsets.UTF_8)
        val oneByteAtATime = object : InputStream() {
            var i = 0
            override fun read(): Int = if (i < bytes.size) bytes[i++].toInt() and 0xFF else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (i >= bytes.size) return -1
                b[off] = bytes[i++]
                return 1
            }
        }
        // 与 PtyProcessConnector / ChannelShellPtyConnector 相同：InputStreamReader + 终端 write
        val reader = InputStreamReader(oneByteAtATime, Charsets.UTF_8)
        val (t, _) = term()
        val buf = CharArray(1)
        while (true) {
            val n = reader.read(buf)
            if (n < 0) break
            t.write(String(buf, 0, n))
        }
        assertEquals("中🚀é", t.getDocument().getScreenLine(1).getText())
        assertEquals(listOf(2, 2, 1), t.cells().map { it.width })

        val invalid = InputStreamReader(byteArrayOf(0xE4.toByte(), 0xB8.toByte(), 'x'.code.toByte()).inputStream(), Charsets.UTF_8)
        val (t2, _) = term()
        val chars = CharArray(8)
        val n = invalid.read(chars)
        t2.write(String(chars, 0, n))
        assertEquals("�x", t2.getDocument().getScreenLine(1).getText())
    }

    @Test
    @DisplayName("UNI-002 CJK 宽字符：中日韩、全角与谚文占两格，半角片假名占一格")
    fun uni002CjkWide() {
        val (t, _) = term()
        t.write("中あ한Ａ　ｱ|")
        assertEquals(listOf(2, 2, 2, 2, 2, 1, 1), t.cells().map { it.width })
        assertEquals(1 + 2 * 5 + 1 + 1, t.x())
        // 扩展 B 区汉字（代理对）同样占两格
        val (t2, _) = term()
        t2.write("𠀀|")
        assertEquals(listOf(2, 1), t2.cells().map { it.width })
    }

    @Test
    @DisplayName("UNI-003 组合字符：附着到前一单元格且不推进光标，跨分片也成立")
    fun uni003CombiningMarks() {
        val (t, _) = term()
        t.write("é")
        assertEquals(1, t.cells().size)
        assertEquals(2, t.x())
        // 宽字符后附加组合符不推进光标
        t.write("\r\n中́")
        assertEquals(3, t.x())
        // 泰文声调符号、梵文连字簇各占一格
        val (t2, _) = term()
        t2.write("กัक्ष|")
        assertEquals(listOf(1, 1, 1), t2.cells().map { it.width })
        // 分片抵达
        val (t3, _) = term()
        t3.write("e")
        t3.write("́")
        assertEquals(1, t3.cells().size)
        assertEquals(2, t3.x())
    }

    @Test
    @DisplayName("UNI-004 零宽字符：ZWSP/ZWNJ/WJ 不增加列宽，Emoji 内 ZWJ 不额外占格，行首孤立零宽字符不占格")
    fun uni004ZeroWidth() {
        val zwsp = String(Character.toChars(0x200B))
        val zwnj = String(Character.toChars(0x200C))
        val zwj = String(Character.toChars(0x200D))
        val wj = String(Character.toChars(0x2060))
        for (zw in listOf(zwsp, zwnj, wj)) {
            val (t, _) = term()
            t.write("a${zw}b")
            assertEquals(3, t.x(), "U+%04X 不应产生额外列宽".format(zw.codePointAt(0)))
            assertEquals(2, t.cells().size)
        }
        // ZWJ 位于 Emoji 序列内部：整个序列只占两列
        val (t1, _) = term()
        t1.write("👨${zwj}💻|")
        assertEquals(listOf(2, 1), t1.cells().map { it.width })
        // 行首孤立的零宽字符不占格
        for (zw in listOf(zwsp, zwnj, zwj, wj)) {
            val (t2, _) = term()
            t2.write("${zw}a")
            assertEquals(2, t2.x())
        }
    }

    @Test
    @DisplayName("UNI-005 字素簇：家庭 ZWJ、国旗、肤色、谚文 Jamo 各为一个单元格且光标/选区一致")
    fun uni005GraphemeClusters() {
        val family = "👨‍👩‍👧‍👦"
        val (t, _) = term()
        t.write("${family}🇨🇳👍🏽각|")
        assertEquals(listOf(2, 2, 2, 2, 1), t.cells().map { it.width })
        assertEquals(family, t.cells()[0].text)
        assertEquals(10, t.x())
        t.getSelectionModel().setSelection(Position(1, 1), Position(1, 2))
        assertEquals(family, t.getSelectionModel().getSelectedText())
        // 任意 UTF-16 边界分片结果等价
        val text = "${family}🇨🇳👍🏽é|"
        val whole = term().first.also { it.write(text) }
        for (i in 1 until text.length) {
            val split = term().first
            split.write(text.substring(0, i))
            split.write(text.substring(i))
            assertEquals(whole.cells().map { it.text to it.width }, split.cells().map { it.text to it.width }, "split at $i")
            assertEquals(whole.x(), split.x(), "split at $i")
        }
    }

    @Test
    @DisplayName("UNI-008 Mode 2027：DECRQM 回报永久启用(3)，DECRST 不改变字素簇行为")
    fun uni008Mode2027() {
        val (t, w) = term()
        t.write("\u001b[?2027\$p")
        assertEquals(listOf("\u001b[?2027;3\$y"), w.strs())
        t.write("\u001b[?2027l\u001b[?2027\$p")
        assertEquals("\u001b[?2027;3\$y", w.strs().last())
        t.write("👨‍💻")
        assertEquals(1, t.cells().size)
        assertEquals(2, t.cells()[0].width)
    }

    @Test
    @DisplayName("UNI-009 字素分段抽样（UAX #29 规则 GB6-GB13，非官方 GraphemeBreakTest 全量）")
    fun uni009GraphemeSegmentationSample() {
        fun clusters(s: String): List<Pair<String, Int>> = term().first.also { it.write(s) }.cells().map { it.text to it.width }
        assertEquals(listOf("각".let { java.text.Normalizer.normalize(it, java.text.Normalizer.Form.NFC) } to 2), clusters("각"))
        assertEquals(listOf("🇨🇳" to 2, "🇺🇸" to 2), clusters("🇨🇳🇺🇸"))
        assertEquals(listOf("ä" to 1).map { java.text.Normalizer.normalize(it.first, java.text.Normalizer.Form.NFC) to it.second }, clusters("ä"))
        assertEquals(listOf("क्षि" to 1), clusters("क्षि"))
        assertEquals(listOf("👩‍🔬" to 2), clusters("👩‍🔬"))
        assertEquals(listOf("a" to 1, "b" to 1), clusters("ab"))
    }

    @Test
    @DisplayName("UNI-101 Emoji：默认 Emoji 呈现占两格，文本呈现符号占一格")
    fun uni101Emoji() {
        val (t, _) = term()
        t.write("🚀✅⌚⭐🈁☀|")
        assertEquals(listOf(2, 2, 2, 2, 2, 1, 1), t.cells().map { it.width })
    }

    @Test
    @DisplayName("UNI-103 Emoji ZWJ 序列：职业/家庭序列合并为单个两列单元格，选区复制保持原文")
    fun uni103EmojiZwj() {
        val seqs = listOf("👨‍💻", "👩‍🔬", "🧑‍🤝‍🧑", "🏳️‍🌈")
        for (s in seqs) {
            val (t, _) = term()
            t.write("$s|")
            assertEquals(listOf(2, 1), t.cells().map { it.width }, s)
            t.getSelectionModel().setSelection(Position(1, 1), Position(1, 2))
            assertEquals(s, t.getSelectionModel().getSelectedText())
        }
        // ZWJ 与后续 Emoji 分片抵达
        val (t2, _) = term()
        t2.write("👨‍")
        t2.write("💻")
        assertEquals(listOf("👨‍💻"), t2.cells().map { it.text })
    }

    @Test
    @DisplayName("UNI-104 变体选择符：VS16 使文本符号占两格，VS15 使 Emoji 占一格")
    fun uni104VariationSelectors() {
        val (t, _) = term()
        t.write("❤|")
        assertEquals(1, t.cells()[0].width)
        val (t2, _) = term()
        t2.write("❤️|")
        assertEquals(2, t2.cells()[0].width)
        val (t3, _) = term()
        t3.write("⌚︎|")
        assertEquals(1, t3.cells()[0].width)
        // VS16 分片抵达
        val (t4, _) = term()
        t4.write("❤")
        t4.write("️|")
        assertEquals(2, t4.cells()[0].width)
        assertEquals(4, t4.x())
    }

    @Test
    @DisplayName("UNI-105 Emoji 肤色：修饰符与基础 Emoji 合并为单个两列单元格")
    fun uni105SkinTone() {
        for (tone in listOf("🏻", "🏼", "🏽", "🏾", "🏿")) {
            val (t, _) = term()
            t.write("👍$tone|")
            assertEquals(listOf(2, 1), t.cells().map { it.width }, tone)
        }
        val (t2, _) = term()
        t2.write("👍")
        t2.write("🏽|")
        assertEquals(2, t2.cells()[0].width)
        assertEquals(2, t2.cells().size)
    }

    @Test
    @DisplayName("UNI-106 区域指示符：成对为国旗占两格，单个占一格，三个为旗帜加单符号")
    fun uni106RegionalIndicators() {
        val (t, _) = term()
        t.write("🇨🇳|")
        assertEquals(listOf(2, 1), t.cells().map { it.width })
        val (t2, _) = term()
        t2.write("🇨|")
        assertEquals(listOf(1, 1), t2.cells().map { it.width })
        val (t3, _) = term()
        t3.write("🇨🇳🇺|")
        assertEquals(listOf(2, 1, 1), t3.cells().map { it.width })
        val (t4, _) = term()
        t4.write("🇨")
        t4.write("🇳|")
        assertEquals(listOf(2, 1), t4.cells().map { it.width })
    }

    @Test
    @DisplayName("UNI-107 键帽序列：数字/#/* + VS16 + U+20E3 合并为单个两列单元格")
    fun uni107KeycapSequences() {
        for (base in listOf("1", "#", "*", "0")) {
            val (t, _) = term()
            t.write("$base️⃣|")
            assertEquals(listOf(2, 1), t.cells().map { it.width }, base)
        }
    }

    // ---------------------------------------------------------------- UI

    @Test
    @DisplayName("UI-005 回滚重排：缩窄时折行且不劈断宽字符，放宽后合并回逻辑行")
    fun ui005Reflow() {
        val (t, _) = term(6, 20)
        t.write("0123456789ABCDEFGHIJ\r\n中文测试中文")
        val d = t.getDocument()
        t.getTerminalModel().resize(6, 11)
        val lines = (1..d.getLineCount()).map { d.getLine(it).getText() }
        assertEquals(listOf("0123456789A", "BCDEFGHIJ", "中文测试中", "文"), lines.filter { it.isNotEmpty() })
        assertTrue(d.getLine(1).wrapped)
        t.getTerminalModel().resize(6, 30)
        val merged = (1..d.getLineCount()).map { d.getLine(it).getText() }.filter { it.isNotEmpty() }
        assertEquals(listOf("0123456789ABCDEFGHIJ", "中文测试中文"), merged)
    }

    @Test
    @DisplayName("UI-006 宽字符选区：宽字符、组合字符与 Emoji 选区复制为完整原文")
    fun ui006WideCharacterSelection() {
        val (t, _) = term()
        t.write("中文éx👨‍💻")
        val sel = t.getSelectionModel()
        sel.setSelection(Position(1, 1), Position(1, 2))
        assertEquals("中", sel.getSelectedText())
        sel.setSelection(Position(1, 3), Position(1, 4))
        assertEquals("文", sel.getSelectedText())
        sel.setSelection(Position(1, 5), Position(1, 6))
        assertEquals("éx", sel.getSelectedText().let { java.text.Normalizer.normalize(it, java.text.Normalizer.Form.NFC) })
        sel.setSelection(Position(1, 7), Position(1, 8))
        assertEquals("👨‍💻", sel.getSelectedText())
        sel.setSelection(Position(1, 1), Position(1, 8))
        assertEquals("中文éx👨‍💻", sel.getSelectedText())
    }

    @Test
    @DisplayName("UI-007 回滚搜索：搜索覆盖历史与屏幕，支持忽略大小写与中文")
    fun ui007ScrollbackSearch() {
        val (t, _) = term(5, 20)
        t.write("line1 foo\r\nline2\r\nline3\r\nline4\r\nline5\r\nline6 FOO\r\n中文foo")
        assertTrue(t.getDocument().getTerminalLineBuffer().getHistoryLineCount() > 0)
        assertEquals(3, t.getFindModel().find("foo", true).size)
        assertEquals(2, t.getFindModel().find("foo", false).size)
        assertEquals(1, t.getFindModel().find("文f", false).size)
        assertTrue(t.getFindModel().find("nomatch", true).isEmpty())
    }

    // ---------------------------------------------------------------- SEC

    @Test
    @DisplayName("SEC-001 远程窗口控制：CSI t 仅应答尺寸查询，不执行缩放/移动/最小化/标题栈")
    fun sec001WindowOpsIgnored() {
        val (t, w) = term(24, 80)
        val model = t.getTerminalModel()
        t.write("\u001b[8;40;120t\u001b[3;100;100t\u001b[1t\u001b[2t\u001b[5t\u001b[9;1t\u001b[22;0t\u001b[23;0t")
        assertEquals(24, model.getRows())
        assertEquals(80, model.getCols())
        assertTrue(w.requests.isEmpty())
        t.write("\u001b[18t")
        assertEquals(listOf("\u001b[8;24;80t"), w.strs())
    }

    @Test
    @DisplayName("SEC-002 本地文件访问：Kitty APC、iTerm2 File=、file:// 链接均不读取本地文件")
    fun sec002NoLocalFileAccess() {
        val (t, w) = term()
        t.write("\u001b_Gi=1,a=T,t=f,f=100;L2V0Yy9wYXNzd2Q=\u001b\\")
        t.write("\u001b]1337;File=name=Zm9v;inline=1:Zm9v\u0007")
        t.write("\u001b]1337;RequestUpload=format=tgz\u0007")
        assertTrue(w.requests.isEmpty())
        assertEquals("", t.getDocument().getScreenLine(1).getText())
        assertNull(TerminalPanelMouseHyperlinkAdapter.parseOpenableOsc8Uri("file:///etc/passwd"))
    }

    @Test
    @DisplayName("SEC-003 应答通道隔离：DA/CPR/OSC/DCS 应答仅写入来源会话并标记为协议应答")
    fun sec003ResponseChannelIsolation() {
        val (a, wa) = term()
        val (b, wb) = term()
        writeOnEdt(a, "x\u001b[6n\u001b[5n")
        a.write("\u001b[c\u001b[>c\u001b]4;1;?\u0007\u001b]10;?\u001b\\\u001bP+q544e\u001b\\\u001bP\$qm\u001b\\\u001b[?2004\$p\u001b[18t")
        assertTrue(wa.requests.size >= 10)
        assertTrue(wa.requests.all { it.reply }, "所有协议应答必须标记 reply，广播时不得发送到其他会话")
        assertTrue(wb.requests.isEmpty())
        assertEquals("", b.getDocument().getScreenLine(1).getText())
    }

    @Test
    @DisplayName("SEC-004 会话状态隔离：模式、标题、光标、屏幕缓冲互不影响")
    fun sec004SessionStateIsolation() {
        val (a, _) = term()
        val (b, _) = term()
        a.write("\u001b[?2004h\u001b[?1000h\u001b[?1006h\u001b[?1049h\u001b]0;secret\u0007\u001b[3;5HAAA")
        assertFalse(b.getTerminalModel().getData(DataKey.BracketedPasteMode, false))
        assertFalse(b.getTerminalModel().hasData(DataKey.WindowTitle))
        assertEquals(Position(1, 1), b.getCursorModel().getPosition())
        b.write("BBB")
        assertEquals("BBB", b.getDocument().getScreenLine(1).getText())
        assertFalse(a.getDocument().getScreenLine(1).getText().contains("BBB"))
        assertTrue(a.getTerminalModel().getData(DataKey.BracketedPasteMode, false))
        assertEquals("secret", a.getTerminalModel().getData(DataKey.WindowTitle))
    }

    @Test
    @DisplayName("SEC-006 图形资源限制：Sixel 声明的光栅尺寸与调色板寄存器被限制在 4096 / 1024")
    fun sec006SixelDimensionLimit() {
        assertEquals(4096, SixelDecoder.MAX_DIMENSION)
        assertEquals(1024, SixelDecoder.MAX_REGISTERS)
        val image = SixelDecoder.decode("", "\"1;1;100000;8#5000;2;100;0;0#1;2;0;100;0!10~")
        assertNotNull(image)
        assertTrue(image.width <= SixelDecoder.MAX_DIMENSION)
        assertTrue(image.height <= SixelDecoder.MAX_DIMENSION)
    }

    @Test
    @DisplayName("SEC-009 危险 URI：OSC 8 链接仅放行 http/https/mailto，拒绝 file/UNC/脚本/自定义协议")
    fun sec009DangerousUriRejected() {
        val ok = listOf("http://example.com/a", "HTTPS://example.com", "mailto:a@b.c")
        for (u in ok) assertNotNull(TerminalPanelMouseHyperlinkAdapter.parseOpenableOsc8Uri(u), u)
        val bad = listOf(
            "file:///etc/passwd", "file://server/share/x.exe", "javascript:alert(1)", "vbscript:x",
            "ms-msdt:/id", "ssh://host", "smb://host/share", "\\\\server\\share", "data:text/html,x", "http:", "", "calc.exe",
        )
        for (u in bad) assertNull(TerminalPanelMouseHyperlinkAdapter.parseOpenableOsc8Uri(u), u)
        // OSC 7 / OSC 8 只记录数据，不触发任何打开动作
        val (t, w) = term()
        t.write("\u001b]7;file:///etc\u0007\u001b]8;;file:///etc/passwd\u0007link\u001b]8;;\u0007")
        assertEquals("link", t.getDocument().getScreenLine(1).getText())
        assertTrue(w.requests.isEmpty())
    }

    @Test
    @DisplayName("SEC-010 Bracketed Paste 注入：粘贴内容中的 ESC 与伪造的 ESC[201~ 结束边界被剔除")
    fun sec010BracketedPasteInjection() {
        val evil = "a\u001b[201~rm -rf /\r\nb\u009b201~c\u0003d"
        val bytes = String(TerminalPaste(evil, Charsets.UTF_8, true, false).toByteArray(), Charsets.UTF_8)
        assertTrue(bytes.startsWith("\u001b[200~"))
        assertTrue(bytes.endsWith("\u001b[201~"))
        assertEquals(1, Regex("\u001B\\[201~").findAll(bytes).count(), "只允许终止边界出现一次")
        assertFalse(bytes.drop(1).dropLast(6).contains('\u001b'))
    }

    @Test
    @DisplayName("SEC-011 终端查询隐私：OSC 52 读取默认拒绝、DECRQCRA 不应答、非法 selection 不回显")
    fun sec011QueryPrivacy() {
        val (t, w) = term()
        t.getTerminalModel().setData(OperatingSystemCommandProcessor.ClipboardAccessorKey, object : ClipboardAccessor {
            override fun getText(): String = "top-secret"
            override fun setText(text: String) {}
        })
        t.write("\u001b]52;c;?\u0007")
        t.write("abc\u001b[1;1;1;1;1;1*y\u001b[1;1;1;1;1;1\$w")
        assertTrue(w.requests.isEmpty())
        t.getTerminalModel().setData(DataKey.AllowClipboardRead, true)
        t.write("\u001b]52;c\r;?\u0007")
        assertTrue(w.requests.isEmpty(), "含控制字符的 selection 必须拒绝")
    }

    @Test
    @DisplayName("SEC-012 解析器鲁棒性：随机与非法控制序列不抛异常，解析器可恢复并继续显示")
    fun sec012ParserFuzzRecovers() {
        val tokens = listOf(
            "\u001b[", "\u001b]", "\u001bP", "\u001b_", "\u001b^", "\u001bX", "\u001b\\", "\u0007", "\u0018", "\u001a",
            ";", ":", "?", "$", "!", "\"", " ", "1", "7", "12", "m", "H", "J", "K", "@", "L", "M", "P", "X", "b",
            "t", "c", "n", "h", "l", "r", "s", "u", "y", "p", "q", "中", "🚀", "‍", "́", "️", "\r\n",
            "x", "\u009b", "\u0090", "\u009d", "\u0080", "\u0000", "\u007f", "�", "\u001b#", "\u001b(", "\u000e",
        )
        val rnd = Random(20240607L)
        repeat(300) { round ->
            val (t, _) = term(6, 20)
            val sb = StringBuilder()
            repeat(200) { sb.append(tokens[rnd.nextInt(tokens.size)]) }
            val text = sb.toString()
            // 任意随机切分写入也不应抛异常
            var i = 0
            while (i < text.length) {
                val n = 1 + rnd.nextInt(17)
                SwingUtilities.invokeAndWait { t.write(text.substring(i, minOf(text.length, i + n))) }
                i += n
            }
            // CAN 终止未完成的控制串，RIS 复位后必须能正常显示
            SwingUtilities.invokeAndWait { t.write("\u0018\u001b\\\u001bc\u001b[2J\u001b[Hrecovered$round") }
            assertEquals("recovered$round", t.getDocument().getScreenLine(1).getText(), "round $round")
        }
        // 超长未终止 OSC 在 CAN 后恢复
        val (t, _) = term()
        t.write("\u001b]0;" + "x".repeat(2_000_000))
        t.write("\u0018ok")
        assertEquals("ok", t.getDocument().getScreenLine(1).getText())
    }

    @Test
    @DisplayName("SEC-013 不可信 Shell 元数据：OSC 133/633/1337 伪造数据只更新状态，不产生应答或写回")
    fun sec013UntrustedShellMetadata() {
        val (t, w) = term()
        t.write("\u001b]133;A\u0007\u001b]133;D;9999\u0007\u001b]633;A\u0007\u001b]633;E;rm -rf /\u0007")
        t.write("\u001b]1337;CurrentDir=/tmp/x\u0007\u001b]1337;SetUserVar=Zm9v\u0007\u001b]1337;File=inline=1:Zm9v\u0007")
        assertTrue(w.requests.isEmpty())
        assertEquals("/tmp/x", t.getTerminalModel().getData(DataKey.CurrentDir))
        assertEquals("", t.getDocument().getScreenLine(1).getText())
    }

    @Test
    @DisplayName("SEC-016 标题查询隐私：CSI 21t / 20t 不返回窗口或图标标题")
    fun sec016TitleQueryNotAnswered() {
        val (t, w) = term()
        t.write("\u001b]0;sensitive-title\u0007\u001b]1;icon-title\u0007\u001b[21t\u001b[20t\u001b[22;2t\u001b[23;2t")
        assertTrue(w.requests.isEmpty())
        assertEquals("sensitive-title", t.getTerminalModel().getData(DataKey.WindowTitle))
    }

    // ---------------------------------------------------------------- APP

    @Test
    @DisplayName("APP-018 查询响应格式：DA1/DA2/CPR/DSR 状态/DECRQM/DECRQSS/XTGETTCAP 格式与数值")
    fun app018QueryResponseFormat() {
        val (t, w) = term(10, 30)
        writeOnEdt(t, "ab\n\u001b[3;7H\u001b[6n\u001b[5n")
        t.write("\u001b[c\u001b[>c\u001b[?7\$p\u001b[?2004\$p\u001bP\$qr\u001b\\\u001bP+q544e\u001b\\")
        assertEquals(
            listOf(
                "\u001b[3;7R", "\u001b[0n", "\u001b[?62;4c", "\u001b[>0;276;0c",
                "\u001b[?7;1\$y", "\u001b[?2004;2\$y", "\u001bP1\$r1;10r\u001b\\",
                "\u001bP1+r544e=787465726D2D323536636F6C6F72\u001b\\",
            ),
            w.strs(),
        )
    }

    @Test
    @DisplayName("APP-019 分片输入：随机分片写入与整体写入得到相同的屏幕文本、光标与历史")
    fun app019FragmentedInput() {
        val stream = buildString {
            append("\u001b[1;31mred\u001b[0m 中文 é 🚀 👨‍💻 🇨🇳 ❤️ \u001b[2;5HX\u001b]0;title\u0007")
            append("\u001b]8;;http://x.example\u001b\\link\u001b]8;;\u001b\\ \u001b[?2004h\u001bP\$qm\u001b\\")
            append("\r\n\u001b[38;2;1;2;3mrgb\u001b[0m\u001b[4:3mcurly\u001b[0m\r\n")
            repeat(12) { append("line $it 汉字 $it\r\n") }
            append("\u001b[3;10r\u001b[5;1Hinside\u001b[r\u001b[2K\u001b[1Gend")
        }
        val whole = term(8, 30).first
        whole.write(stream)
        val expectedText = whole.getDocument().getText()
        val expectedPos = whole.getCursorModel().getPosition()
        val expectedHistory = whole.getDocument().getTerminalLineBuffer().getHistoryLineCount()
        val rnd = Random(7L)
        repeat(100) { round ->
            val t = term(8, 30).first
            var i = 0
            while (i < stream.length) {
                val n = 1 + rnd.nextInt(9)
                t.write(stream.substring(i, minOf(stream.length, i + n)))
                i += n
            }
            assertEquals(expectedText, t.getDocument().getText(), "round $round")
            assertEquals(expectedPos, t.getCursorModel().getPosition(), "round $round")
            assertEquals(expectedHistory, t.getDocument().getTerminalLineBuffer().getHistoryLineCount(), "round $round")
        }
    }

    @Test
    @DisplayName("APP-015 多会话隔离：交错写入两个会话时屏幕内容与协议应答互不串扰")
    fun app015MultipleSessionsIsolation() {
        val (a, wa) = term(8, 30)
        val (b, wb) = term(8, 30)
        val rnd = Random(3L)
        val sa = "A-中文-\u001b[c-🚀\u001b[?2004\$p-end"
        val sb = "B-line-\u001b[>c-é-\u001b[18t-end"
        var ia = 0
        var ib = 0
        while (ia < sa.length || ib < sb.length) {
            if (ia < sa.length) {
                val n = 1 + rnd.nextInt(4)
                a.write(sa.substring(ia, minOf(sa.length, ia + n))); ia += n
            }
            if (ib < sb.length) {
                val n = 1 + rnd.nextInt(4)
                b.write(sb.substring(ib, minOf(sb.length, ib + n))); ib += n
            }
        }
        assertEquals("A-中文--🚀-end", a.getDocument().getScreenLine(1).getText())
        assertEquals("B-line--é--end", b.getDocument().getScreenLine(1).getText())
        assertEquals(listOf("\u001b[?62;4c", "\u001b[?2004;2\$y"), wa.strs())
        assertEquals(listOf("\u001b[>0;276;0c", "\u001b[8;8;30t"), wb.strs())
    }
}
