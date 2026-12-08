package app.termora.actions

import app.termora.*
import app.termora.protocol.GenericProtocolProvider
import app.termora.protocol.ProtocolProvider
import app.termora.split.SplitContainerTab
import app.termora.split.SplitDirection
import app.termora.split.SplitSupport
import app.termora.transfer.TransferActionEvent
import org.apache.commons.lang3.StringUtils
import javax.swing.JOptionPane

class OpenHostAction : AnAction() {
    companion object {
        /**
         * 打开一个主机
         */
        const val OPEN_HOST = "OpenHostAction"
    }


    override fun actionPerformed(evt: AnActionEvent) {
        if (evt !is OpenHostActionEvent) return
        val terminalTabbedManager = evt.getData(DataProviders.TerminalTabbedManager) ?: return
        val windowScope = evt.getData(DataProviders.WindowScope) ?: return
        val host = evt.host

        var tab: TerminalTab? = null
        var providers = ProtocolProvider.providers

        if (providers.none { StringUtils.equalsIgnoreCase(it.getProtocol(), host.protocol) }) {
            OptionPane.showMessageDialog(
                windowScope.window,
                I18n.getString("termora.protocol.not-supported", host.protocol),
                messageType = JOptionPane.ERROR_MESSAGE,
            )
            return
        }

        // 如果是传输协议
        if (providers.first { StringUtils.equalsIgnoreCase(it.getProtocol(), host.protocol) }
                .isTransfer()) {
            ActionManager.getInstance().getAction(Actions.SFTP)
                .actionPerformed(TransferActionEvent(evt.source, host, evt.event))
            return
        }

        // 只处理通用协议
        providers = providers.filterIsInstance<GenericProtocolProvider>()

        for (provider in providers) {
            if (StringUtils.equalsIgnoreCase(provider.getProtocol(), host.protocol)) {
                if (provider.canCreateTerminalTab(evt, windowScope, host)) {
                    tab = provider.createTerminalTab(evt, windowScope, host)
                    break
                }
            }
        }

        if (tab == null) return

        addTabToTarget(terminalTabbedManager, evt, tab)

        if (tab is PtyHostTerminalTab) {
            tab.start()
        }

    }

    private fun addTabToTarget(
        terminalTabbedManager: TerminalTabbedManager,
        evt: OpenHostActionEvent,
        tab: TerminalTab,
    ) {
        if (!SplitSupport.canSplit(tab)) {
            addAsNormalTab(terminalTabbedManager, evt.tabIndex, tab)
            return
        }

        when (evt.target) {
            OpenHostTarget.NewTab -> {
                if (evt.tabIndex >= 0) {
                    terminalTabbedManager.addTerminalTab(evt.tabIndex, tab)
                } else {
                    val selected = terminalTabbedManager.getSelectedTerminalTab()
                    if (selected is SplitContainerTab && selected.isEmpty()) {
                        selected.addTab(tab)
                    } else {
                        terminalTabbedManager.addTerminalTab(tab)
                    }
                }
            }

            OpenHostTarget.Workspace -> {
                val container = evt.targetContainer
                    ?: (terminalTabbedManager.getSelectedTerminalTab() as? SplitContainerTab)
                    ?: (terminalTabbedManager as? TerminalTabbed)?.createWorkspaceTab(selected = true)
                if (container != null) {
                    container.addTab(
                        tab,
                        evt.targetPaneId ?: container.getActivePaneId(),
                        SplitDirection.Horizontal,
                        focus = true,
                    )
                    terminalTabbedManager.setSelectedTerminalTab(container)
                } else {
                    terminalTabbedManager.addTerminalTab(tab)
                }
            }

            OpenHostTarget.SplitRight, OpenHostTarget.SplitDown -> {
                val direction = if (evt.target == OpenHostTarget.SplitRight) {
                    SplitDirection.Horizontal
                } else {
                    SplitDirection.Vertical
                }
                val targetContainer = evt.targetContainer
                if (targetContainer != null) {
                    targetContainer.addTab(
                        tab,
                        evt.targetPaneId ?: targetContainer.getActivePaneId(),
                        direction,
                        focus = true,
                    )
                    terminalTabbedManager.setSelectedTerminalTab(targetContainer)
                } else {
                    val tabbed = terminalTabbedManager as? TerminalTabbed
                    val selected = terminalTabbedManager.getSelectedTerminalTab()
                    if (selected is SplitContainerTab) {
                        selected.addTab(
                            tab,
                            evt.targetPaneId ?: selected.getActivePaneId(),
                            direction,
                            focus = true,
                        )
                    } else if (selected != null && SplitSupport.canSplit(selected) && tabbed != null) {
                        tabbed.splitTab(selected, tab, direction)
                    } else {
                        terminalTabbedManager.addTerminalTab(tab)
                    }
                }
            }
        }
    }

    private fun addAsNormalTab(
        terminalTabbedManager: TerminalTabbedManager,
        tabIndex: Int,
        tab: TerminalTab,
    ) {
        if (tabIndex >= 0) {
            terminalTabbedManager.addTerminalTab(tabIndex, tab)
        } else {
            terminalTabbedManager.addTerminalTab(tab)
        }
    }


}