package app.termora.plugin.internal.rdp

import app.termora.I18n
import app.termora.TerminalTab
import app.termora.TerminalTabbedContextMenuExtension
import app.termora.WindowScope
import javax.swing.JMenuItem

internal class RDPFullScreenContextMenuExtension private constructor() : TerminalTabbedContextMenuExtension {
    companion object {
        val instance = RDPFullScreenContextMenuExtension()
    }

    override fun createJMenuItem(windowScope: WindowScope, tab: TerminalTab): JMenuItem {
        if (tab !is RDPTerminalTab) throw UnsupportedOperationException()
        val key = if (tab.isInSeparateWindow()) "termora.rdp.activate" else "termora.rdp.fullscreen"
        return JMenuItem(I18n.getString(key)).apply {
            isEnabled = tab.canEnterFullScreen()
            addActionListener { tab.enterFullScreen() }
        }
    }
}
