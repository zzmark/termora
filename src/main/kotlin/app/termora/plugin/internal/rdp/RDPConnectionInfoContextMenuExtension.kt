package app.termora.plugin.internal.rdp

import app.termora.I18n
import app.termora.Icons
import app.termora.TerminalTab
import app.termora.TerminalTabbedContextMenuExtension
import app.termora.WindowScope
import javax.swing.JMenuItem

internal class RDPConnectionInfoContextMenuExtension private constructor() : TerminalTabbedContextMenuExtension {
    companion object {
        val instance = RDPConnectionInfoContextMenuExtension()
    }

    override fun createJMenuItem(windowScope: WindowScope, tab: TerminalTab): JMenuItem {
        if (tab !is RDPTerminalTab) throw UnsupportedOperationException()
        return JMenuItem(I18n.getString("termora.rdp.info.title"), Icons.infoOutline).apply {
            isEnabled = tab.canShowConnectionInfo()
            addActionListener { tab.showConnectionInfo() }
        }
    }
}
