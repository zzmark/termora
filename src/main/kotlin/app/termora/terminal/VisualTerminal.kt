package app.termora.terminal

import org.slf4j.LoggerFactory
import kotlin.math.max
import app.termora.terminal.document.Document
import app.termora.terminal.document.DocumentImpl
import app.termora.terminal.input.KeyEncoder
import app.termora.terminal.input.KeyEncoderImpl
import app.termora.terminal.model.TerminalModel
import app.termora.terminal.model.TerminalModelImpl
import app.termora.terminal.model.CursorModel
import app.termora.terminal.model.CursorModelImpl
import app.termora.terminal.model.ScrollingModel
import app.termora.terminal.model.ScrollingModelImpl
import app.termora.terminal.model.SelectionModel
import app.termora.terminal.model.SelectionModelImpl
import app.termora.terminal.model.MarkupModel
import app.termora.terminal.model.MarkupModelImpl
import app.termora.terminal.model.FindModel
import app.termora.terminal.model.FindModelImpl
import app.termora.terminal.model.Tabulator
import app.termora.terminal.model.TabulatorImpl
import app.termora.terminal.parser.TerminalReader
import app.termora.terminal.parser.TerminalStreamProcessor

open class VisualTerminal : Terminal {

    private val terminalModel by lazy { TerminalModelImpl(this) }
    private val document by lazy { DocumentImpl(this) }
    private val selectionModel by lazy { SelectionModelImpl(this) }
    private val cursorModel by lazy { CursorModelImpl(this) }
    private val scrollingModel by lazy { ScrollingModelImpl(this) }
    private val markupModel by lazy { MarkupModelImpl(this) }
    private val keyEncoder by lazy { KeyEncoderImpl(this) }
    private val findModel by lazy { FindModelImpl(this) }
    private val tabulator by lazy { TabulatorImpl(this) }

    private var listeners = listOf<TerminalListener>()

    /**
     * 读取器
     */
    private val reader = TerminalReader()
    private var trailingHighSurrogate: Char? = null

    /**
     * 处理器
     */
    @get:JvmName("get_processor")
    private val processor by lazy { TerminalStreamProcessor(this, reader) }


    companion object {

        private val log = LoggerFactory.getLogger(VisualTerminal::class.java)
        val Written = DataKey(String::class)

    }

    override fun write(text: String) {
        // Reader 可以恰好在代理对中间返回。等到下一批再把完整码点交给解析器。
        if (text.isNotEmpty()) {
            trailingHighSurrogate?.let { reader.addLast(it) }
            trailingHighSurrogate = text.last().takeIf { it.isHighSurrogate() }
            reader.addLast(if (trailingHighSurrogate == null) text else text.dropLast(1))
        }
        scrollingModel.beginBatch()
        try {
            while (reader.isNotEmpty()) {
                try {
                    val c = reader.read()
                    getProcessor().process(c)
                } catch (e: Exception) {
                    if (log.isWarnEnabled) {
                        log.warn(e.message ?: e.toString(), e)
                    }
                    continue
                }
            }
        } finally {
            scrollingModel.endBatch()
        }
        getTerminalModel().setData(Written, text)
    }

    private fun getProcessor(): TerminalStreamProcessor {
        return processor
    }


    override fun getTabulator(): Tabulator {
        return tabulator
    }

    override fun getDocument(): Document {
        return document
    }

    override fun getFindModel(): FindModel {
        return findModel
    }


    override fun getTerminalModel(): TerminalModel {
        return terminalModel
    }

    override fun getSelectionModel(): SelectionModel {
        return selectionModel
    }

    override fun getCursorModel(): CursorModel {
        return cursorModel
    }

    override fun getMarkupModel(): MarkupModel {
        return markupModel
    }

    override fun getScrollingModel(): ScrollingModel {
        return scrollingModel
    }


    override fun getKeyEncoder(): KeyEncoder {
        return keyEncoder
    }

    override fun close() {
        getTerminalListeners().forEach { it.onClose(this) }
    }


    override fun addTerminalListener(listener: TerminalListener) {
        listeners = listeners.toMutableList()
            .apply { add(listener) }.toList()
    }

    override fun getTerminalListeners(): List<TerminalListener> {
        return listeners
    }

    override fun removeTerminalListener(listener: TerminalListener) {
        listeners = listeners.toMutableList()
            .apply { remove(listener) }.toList()
    }


}
