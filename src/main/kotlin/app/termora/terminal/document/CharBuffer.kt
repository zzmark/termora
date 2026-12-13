package app.termora.terminal.document

import java.text.BreakIterator
import java.util.Locale

class CharBuffer : Iterable<Char> {

    companion object {
        private val breakIterator = ThreadLocal.withInitial { BreakIterator.getCharacterInstance(Locale.ROOT) }

        /** 由同一个字素分段器决定新批次有多少 UTF-16 单元属于上一格。 */
        internal fun continuationLength(previous: String, text: String): Int {
            val iterator = breakIterator.get()
            iterator.setText(previous + text)
            iterator.first()
            return (iterator.next() - previous.length).coerceAtLeast(0)
        }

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
    val underlineColor: Int
    val hyperlink: String
    internal val complexTexts: HashMap<Int, String>?
    internal val lastGrapheme: String

    private constructor(
        chars: CharArray,
        style: TextStyle,
        underlineColor: Int,
        hyperlink: String,
        complexTexts: HashMap<Int, String>?,
        lastGrapheme: String,
    ) {
        this.chars = chars
        this.style = style
        this.underlineColor = underlineColor
        this.hyperlink = hyperlink
        this.complexTexts = complexTexts
        this.lastGrapheme = lastGrapheme
    }

    constructor(chars: CharArray, style: TextStyle) : this(chars, style, -1, "", null, "")

    @JvmOverloads
    constructor(
        text: String,
        style: TextStyle,
        underlineColor: Int = -1,
        hyperlink: String = "",
    ) {
        this.style = style
        this.underlineColor = underlineColor
        this.hyperlink = hyperlink
        if (isAsciiPrintable(text)) {
            this.chars = text.toCharArray()
            this.complexTexts = null
            this.lastGrapheme = if (text.isEmpty()) "" else text[text.length - 1].toString()
        } else {
            val out = TCharArrayList()
            var map: HashMap<Int, String>? = null
            var prevCellStart = -1
            var lastG = ""
            val it = breakIterator.get()
            it.setText(text)
            var start = it.first()
            var end = it.next()
            while (end != BreakIterator.DONE) {
                val g = text.substring(start, end)
                val w = graphemeDisplayWidth(g)
                if (w == 0) {
                    if (prevCellStart >= 0) {
                        val base = if (out.get(prevCellStart).isComplexCell) {
                            map?.get(prevCellStart) ?: ""
                        } else {
                            out.get(prevCellStart).toString()
                        }
                        val combined = base + g
                        out.set(prevCellStart, Char.ComplexCell)
                        if (map == null) map = HashMap()
                        map[prevCellStart] = combined
                        val newW = graphemeDisplayWidth(combined)
                        val nextIdx = prevCellStart + 1
                        if (newW == 2 && (nextIdx >= out.size() || !out.get(nextIdx).isSoftHyphen)) {
                            out.insert(nextIdx, Char.SoftHyphen)
                        }
                        lastG = combined
                    }
                    start = end
                    end = it.next()
                    continue
                }

                val cellIdx = out.size()
                prevCellStart = cellIdx
                lastG = g
                if (g.length == 1 && !g[0].isComplexCell && !g[0].isSoftHyphen && !g[0].isNull) {
                    out.add(g[0])
                } else {
                    out.add(Char.ComplexCell)
                    if (map == null) map = HashMap()
                    map[cellIdx] = g
                }
                if (w == 2) {
                    out.add(Char.SoftHyphen)
                }
                start = end
                end = it.next()
            }
            this.chars = out.toCharArray()
            this.complexTexts = map
            this.lastGrapheme = lastG
        }
    }

    fun chunked(offset: Int, length: Int): CharBuffer {
        var subMap: HashMap<Int, String>? = null
        val srcMap = complexTexts
        if (srcMap != null && length > 0) {
            val end = offset + length
            for ((k, v) in srcMap) {
                if (k in offset until end) {
                    if (subMap == null) subMap = HashMap()
                    subMap[k - offset] = v
                }
            }
        }
        return CharBuffer(
            chars = chars.copyOfRange(offset, offset + length),
            style = style,
            underlineColor = underlineColor,
            hyperlink = hyperlink,
            complexTexts = subMap,
            lastGrapheme = lastGrapheme,
        )
    }

    fun isEmpty(): Boolean {
        return size == 0
    }

    override fun iterator(): Iterator<Char> {
        return chars.iterator()
    }

}
