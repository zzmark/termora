package app.termora.split

import app.termora.Disposable
import app.termora.Disposer
import app.termora.DynamicColor
import app.termora.TerminalTab
import app.termora.actions.DataProvider
import app.termora.actions.DataProviders
import app.termora.terminal.DataKey
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import javax.swing.BorderFactory
import javax.swing.JPanel
import javax.swing.UIManager

/**
 * Wraps a single [TerminalTab] inside a split workspace pane along with its [SplitPaneHeader],
 * active focus border, drag-source dimming overlay, and [DataProvider] context.
 */
class SplitPaneWrapper(
    val container: SplitContainerTab,
    val paneId: String,
    val tab: TerminalTab,
) : JPanel(BorderLayout()), DataProvider, Disposable {

    val header = SplitPaneHeader(container, paneId, tab)

    private var uiInitialized = false
    private var isActivePane = false

    var isDragSource: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                repaint()
            }
        }

    init {
        uiInitialized = true
        minimumSize = Dimension(80, 60)
        add(header, BorderLayout.NORTH)
        add(tab.getJComponent(), BorderLayout.CENTER)
        updateBorder()
    }

    fun setActive(active: Boolean) {
        isActivePane = active
        header.setActive(active)
        updateBorder()
    }

    fun refresh() {
        header.refresh()
        updateBorder()
    }

    fun detachContent() {
        remove(tab.getJComponent())
    }

    override fun updateUI() {
        super.updateUI()
        if (uiInitialized) {
            updateBorder()
            header.refresh()
        }
    }

    private fun updateBorder() {
        val borderColor = if (isActivePane) {
            UIManager.getColor("TabbedPane.underlineColor")
                ?: UIManager.getColor("Component.focusColor")
                ?: DynamicColor.BorderColor
        } else {
            DynamicColor.BorderColor
        }
        border = BorderFactory.createLineBorder(borderColor, 1)
    }

    override fun paint(g: Graphics) {
        super.paint(g)
        if (isDragSource && g is Graphics2D) {
            val g2 = g.create() as Graphics2D
            try {
                val base = background ?: UIManager.getColor("Panel.background") ?: Color.GRAY
                g2.color = Color(base.red, base.green, base.blue, 140)
                g2.fillRect(0, 0, width, height)
            } finally {
                g2.dispose()
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    override fun <T : Any> getData(dataKey: DataKey<T>): T? {
        return when (dataKey) {
            DataProviders.TerminalTab -> tab as T
            SplitContainerTab.SplitPaneKey -> paneId as T
            SplitContainerTab.SplitContainerKey -> container as T
            else -> tab.getData(dataKey)
        }
    }

    override fun dispose() {
        Disposer.dispose(header)
    }
}
