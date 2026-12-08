package app.termora.plugin.internal.rdp

import app.termora.Disposer
import app.termora.Host
import app.termora.HostTerminalTab
import app.termora.WindowScope
import javax.swing.Icon
import javax.swing.JComponent

internal class RDPTerminalTab(windowScope: WindowScope, host: Host) : HostTerminalTab(windowScope, host) {
    private val panel = RDPActiveXPanel(host, windowScope.window) {
        terminalTabbedManager?.setSelectedTerminalTab(this)
    }

    override fun getJComponent(): JComponent {
        return panel
    }

    override fun getIcon(): Icon {
        return RDPProtocolProvider.instance.getIcon()
    }

    override fun canReconnect(): Boolean {
        return false
    }

    fun canShowConnectionInfo(): Boolean {
        return panel.canShowConnectionInfo()
    }

    fun showConnectionInfo() {
        terminalTabbedManager?.setSelectedTerminalTab(this)
        panel.showConnectionInfo()
    }

    fun canEnterFullScreen(): Boolean {
        return panel.canEnterFullScreen()
    }

    fun isInSeparateWindow(): Boolean {
        return panel.isInSeparateWindow
    }

    fun enterFullScreen() {
        terminalTabbedManager?.setSelectedTerminalTab(this)
        panel.enterFullScreen()
    }

    override fun onGrabFocus() {
        super.onGrabFocus()
        panel.requestRdpFocus()
    }

    override fun beforeClose() {
        panel.disconnect()
    }

    override fun dispose() {
        Disposer.dispose(panel)
        super.dispose()
    }
}
