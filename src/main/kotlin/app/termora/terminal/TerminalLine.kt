package app.termora.terminal

import java.text.BreakIterator
import kotlin.math.max


internal class RenderedCell(
    val text: String,
    val style: TextStyle,
    val width: Int,
)

class TerminalLine {

    companion object {
        private val characterBreakIterator = ThreadLocal.withInitial { BreakIterator.getCharacterInstance() }
        private const val BLINK_MASK = 1L shl 5

        fun createBlank(cols: Int, attr: TextStyle = TextStyle.Default): TerminalLine {
            val line = TerminalLine()
            line.fill(cols, Char.Null, attr)
            return line
        }
    }

    private val chars = TCharArrayList()
    private val styles = TTextStyleArrayList()
    private var _version: Long = 0L
    private var cachedAsciiOnly: Byte = -1
    private var cachedHasBlink: Byte = -1
    private var cachedEffectiveLen: Int = -1
    private var cachedGraphemes: Array<RenderedCell>? = null

    val version: Long get() = _version

    var wrapped = false
        set(value) {
            if (field != value) {
                field = value
                markDirty()
            }
        }

    constructor()
    constructor(chars: List<Pair<Char, TextStyle>>) {
        addChars(chars)
    }

    private fun markDirty() {
        _version++
        cachedAsciiOnly = -1
        cachedHasBlink = -1
        cachedEffectiveLen = -1
        cachedGraphemes = null
    }

    fun size(): Int = chars.size()

    fun charAt(index: Int): Char = chars.get(index)

    fun styleAt(index: Int): TextStyle = styles.getTextStyle(index)

    fun styleValueAt(index: Int): Long = styles.get(index)

    fun fill(count: Int, ch: Char, style: TextStyle) {
        if (count <= 0) return
        chars.fill(count, ch)
        styles.fill(count, style.value)
        markDirty()
    }

    fun addChar(char: Pair<Char, TextStyle>) {
        chars.add(char.first)
        styles.add(char.second)
        markDirty()
    }

    fun addChars(chars: List<Pair<Char, TextStyle>>) {
        if (chars.isEmpty()) return
        for (e in chars) {
            this.chars.add(e.first)
            this.styles.add(e.second)
        }
        markDirty()
    }

    fun chars(): List<Pair<Char, TextStyle>> {
        val list = ArrayList<Pair<Char, TextStyle>>(this.chars.size())
        for (i in 0 until this.chars.size()) {
            list.add(Pair(this.chars.get(i), this.styles.getTextStyle(i)))
        }
        return list
    }

    fun getText(): String {
        val sb = StringBuilder()

        if (chars.isEmpty() || chars.get(0).isNull) {
            return sb.toString()
        }

        for (i in chars.size() - 1 downTo 0) {
            if (chars.get(i).isNull) {
                continue
            }

            for (j in 0..i) {
                val ch = chars.get(j)
                if (ch.isNull) {
                    sb.append(Char.Space)
                } else if (ch.isSoftHyphen) {
                    continue
                } else {
                    sb.append(ch)
                }
            }

            break
        }

        return sb.toString()
    }


    /**
     * 写入字符
     */
    fun write(offset: Int, buffer: CharBuffer) {
        modifyChars(
            offset,
            buffer.size,
            buffer
        )
    }


    /**
     * @param offset 从哪一个元素的哪一个下标开始
     */
    private fun modifyChars(offset: Int, count: Int, buffer: CharBuffer) {
        for (i in 0 until offset) {
            if (chars.size() > i) {
                if (chars.get(i).isNull) {
                    chars.set(i, Char.Space)
                }
            } else {
                break
            }
        }

        for (i in 0 until count) {
            val index = offset + i
            if (index >= chars.size()) {
                chars.add(buffer.chars[i])
                styles.add(buffer.style)
            } else {
                chars.set(index, buffer.chars[i])
                styles.set(index, buffer.style)
            }
        }
        markDirty()
    }

    internal fun effectiveLength(): Int {
        val cached = cachedEffectiveLen
        if (cached >= 0) return cached
        var end = chars.size()
        while (end > 0) {
            val idx = end - 1
            if (chars.get(idx) == Char.Null && styles.get(idx) == 0L) {
                end--
            } else {
                break
            }
        }
        cachedEffectiveLen = end
        return end
    }

    fun isAsciiOnly(): Boolean {
        val cached = cachedAsciiOnly
        if (cached >= 0) return cached == 1.toByte()
        val len = effectiveLength()
        var ascii = true
        for (i in 0 until len) {
            val c = chars.get(i)
            if (c != Char.Null && c.code !in 0x20..0x7E) {
                ascii = false
                break
            }
        }
        cachedAsciiOnly = if (ascii) 1 else 0
        return ascii
    }

    fun hasBlink(): Boolean {
        val cached = cachedHasBlink
        if (cached >= 0) return cached == 1.toByte()
        val len = effectiveLength()
        var blink = false
        for (i in 0 until len) {
            if ((styles.get(i) and BLINK_MASK) != 0L) {
                blink = true
                break
            }
        }
        cachedHasBlink = if (blink) 1 else 0
        return blink
    }

    internal fun renderedCells(): Array<RenderedCell> {
        cachedGraphemes?.let { return it }
        val len = effectiveLength()
        if (len == 0) {
            val empty = emptyArray<RenderedCell>()
            cachedGraphemes = empty
            return empty
        }
        val result = ArrayList<RenderedCell>(len)
        val breakIterator = characterBreakIterator.get()
        val sb = StringBuilder()
        var i = 0
        while (i < len) {
            val segStyle = styles.get(i)
            sb.setLength(0)
            while (i < len && styles.get(i) == segStyle) {
                val ch = chars.get(i)
                sb.append(if (ch.isNull) Char.Space else ch)
                i++
            }
            val segmentText = sb.toString()
            val textStyle = TextStyle(segStyle)
            breakIterator.setText(segmentText)
            var start = breakIterator.first()
            var end = breakIterator.next()
            while (end != BreakIterator.DONE) {
                val raw = segmentText.substring(start, end)
                val grapheme = if (raw.isNotEmpty() && raw[0] == Char.SoftHyphen) {
                    raw.dropWhile { it == Char.SoftHyphen }
                } else {
                    raw
                }
                if (grapheme.isNotEmpty()) {
                    var width = 0
                    for (k in 0 until grapheme.length) {
                        width += max(1, mk_wcwidth(grapheme[k]))
                    }
                    result.add(RenderedCell(grapheme, textStyle, width))
                }
                start = end
                end = breakIterator.next()
            }
        }
        val array = result.toTypedArray()
        cachedGraphemes = array
        return array
    }

    fun characters(): MutableList<Triple<String, TextStyle, Int>> {
        val cells = renderedCells()
        val trailing = chars.size() - effectiveLength()
        val characters = ArrayList<Triple<String, TextStyle, Int>>(cells.size + trailing)
        for (cell in cells) {
            characters.add(Triple(cell.text, cell.style, cell.width))
        }
        for (k in 0 until trailing) {
            characters.add(Triple(" ", TextStyle.Default, 1))
        }
        return characters
    }

    /**
     * 删除字符，删除字符之后，后面的元素会向前推进。
     *
     * @see [eraseChars]
     */
    fun deleteChars(offset: Int, count: Int, c: Pair<Char, TextStyle>) {
        if (count <= 0) return
        for (i in 0 until count) {
            chars.remove(offset)
            styles.remove(offset)

            chars.add(c.first)
            styles.add(c.second)
        }
        markDirty()
    }

    /**
     * 擦除字符，如果擦除的字符原本有字符那么就用空格代替。如果一旦超出原有的字符的长度，那么只保留样式
     */
    fun eraseChars(offset: Int, count: Int, attr: TextStyle) {
        eraseChars(
            offset,
            count,
            if (count >= actualCount()) Char.Null else Char.Space,
            attr
        )
    }

    /**
     * 擦除字符，如果擦除的字符原本有字符那么就用空格代替。如果一旦超出原有的字符的长度，那么只保留样式
     */
    fun eraseChars(offset: Int, count: Int, c: Pair<Char, TextStyle>) {
        eraseChars(offset, count, c.first, c.second)
    }

    /**
     * 擦除字符，如果擦除的字符原本有字符那么就用空格代替。如果一旦超出原有的字符的长度，那么只保留样式
     */
    fun eraseChars(offset: Int, count: Int, ch: Char, style: TextStyle) {
        var modified = false
        for (i in 0 until count) {
            val idx = offset + i
            if (idx >= chars.size()) {
                break
            }
            chars.set(idx, ch)
            styles.set(idx, style.value)
            modified = true
        }
        if (modified) {
            markDirty()
        }
    }

    /**
     * 插入字符
     */
    fun insertChars(offset: Int, cols: Int, buffer: CharBuffer) {
        if (buffer.size <= 0) return
        for (i in 0 until buffer.size) {
            chars.insert(i + offset, buffer.chars[i])
            styles.insert(i + offset, buffer.style)
            if (chars.size() > cols) {
                chars.remove(chars.size() - 1)
                styles.remove(styles.size() - 1)
            }
        }
        markDirty()
    }

    fun actualCount(): Int {
        for (i in chars.size() - 1 downTo 0) {
            if (!chars.get(i).isNull) {
                return i + 1
            }
        }
        return 0
    }

    override fun toString(): String {
        return getText()
    }

}

class CharBuffer : Iterable<Char> {

    companion object {
        private val breakIterator = ThreadLocal.withInitial { BreakIterator.getCharacterInstance() }

        private fun isAsciiPrintable(text: String): Boolean {
            for (i in 0 until text.length) {
                val code = text[i].code
                if (code !in 0x20..0x7E) {
                    return false
                }
            }
            return true
        }
    }

    val size get() = chars.size
    val chars: CharArray
    val style: TextStyle

    constructor(chars: CharArray, style: TextStyle) {
        this.style = style
        this.chars = chars
    }

    constructor(text: String, style: TextStyle) {
        this.style = style
        if (isAsciiPrintable(text)) {
            this.chars = text.toCharArray()
        } else {
            val out = TCharArrayList()
            val it = breakIterator.get()
            it.setText(text)
            var start = it.first()
            var end = it.next()
            while (end != BreakIterator.DONE) {
                val len = end - start
                for (i in start until end) {
                    out.add(text[i])
                }
                if (len == 1 && mk_wcwidth(text[start]) == 2) {
                    out.add(Char.SoftHyphen)
                }
                start = end
                end = it.next()
            }
            this.chars = out.toCharArray()
        }
    }

    fun chunked(offset: Int, length: Int): CharBuffer {
        return CharBuffer(chars.copyOfRange(offset, offset + length), style)
    }

    fun isEmpty(): Boolean {
        return size == 0
    }

    override fun iterator(): Iterator<Char> {
        return chars.iterator()
    }

}
