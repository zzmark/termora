package app.termora.terminal.model

import org.slf4j.LoggerFactory
import kotlin.math.max
import kotlin.math.min
import app.termora.terminal.Terminal
import app.termora.terminal.DataKey
import app.termora.terminal.Position
import app.termora.terminal.document.TextStyle
import app.termora.terminal.parser.Graphic
import app.termora.terminal.parser.GraphicCharacterSet
import app.termora.terminal.parser.CharacterSet

object CursorStoreStores {
    private val log = LoggerFactory.getLogger(CursorStoreStores::class.java)

    fun restore(terminal: Terminal) {
        val terminalModel = terminal.getTerminalModel()
        val cursorStore = if (terminalModel.hasData(DataKey.SaveCursor)) {
            terminalModel.getData(DataKey.SaveCursor)
        } else {
            CursorStore(
                position = Position(1, 1),
                textStyle = TextStyle.Default,
                autoWarpMode = true,
                originMode = false,
                graphicCharacterSet = GraphicCharacterSet(),
                underlineColor = -1
            )
        }

        terminalModel.setData(DataKey.OriginMode, cursorStore.originMode)
        terminalModel.setData(DataKey.TextStyle, cursorStore.textStyle)
        terminalModel.setData(DataKey.UnderlineColor, cursorStore.underlineColor)
        if (cursorStore.autoWarpMode != null) {
            terminalModel.setData(DataKey.AutoWrapMode, cursorStore.autoWarpMode)
        }
        terminalModel.setData(DataKey.GraphicCharacterSet, cursorStore.graphicCharacterSet)

        val region = if (terminalModel.isOriginMode()) terminalModel.getScrollingRegion()
        else ScrollingRegion(top = 1, bottom = terminalModel.getRows())
        var y = cursorStore.position.y
        if (y < region.top) {
            y = region.top
        } else if (y > region.bottom) {
            y = region.bottom
        }
        val x = cursorStore.position.x.coerceIn(1, max(1, terminalModel.getCols()))

        terminal.getCursorModel().move(row = y, col = x)

        if (log.isDebugEnabled) {
            log.debug("Restore Cursor (DECRC). $cursorStore")
        }
    }

    fun store(terminal: Terminal) {
        val terminalModel = terminal.getTerminalModel()

        val graphicCharacterSet = terminalModel.getData(DataKey.GraphicCharacterSet)
        // 避免引用
        val characterSets = mutableMapOf<Graphic, CharacterSet>()
        characterSets.putAll(graphicCharacterSet.characterSets)

        val cursorStore = CursorStore(
            position = terminal.getCursorModel().getPosition(),
            textStyle = terminalModel.getData(DataKey.TextStyle),
            autoWarpMode = if (terminalModel.hasData(DataKey.AutoWrapMode)) terminalModel.getData(DataKey.AutoWrapMode) else null,
            originMode = terminalModel.isOriginMode(),
            graphicCharacterSet = graphicCharacterSet.copy(characterSets = characterSets),
            underlineColor = terminalModel.getData(DataKey.UnderlineColor, -1),
        )

        terminalModel.setData(DataKey.SaveCursor, cursorStore)

        if (log.isDebugEnabled) {
            log.debug("Save Cursor (DECSC). $cursorStore")
        }
    }
}