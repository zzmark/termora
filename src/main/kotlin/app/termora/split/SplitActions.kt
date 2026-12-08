package app.termora.split

import app.termora.Host
import app.termora.HostTerminalTab
import app.termora.I18n
import app.termora.Icons
import app.termora.OpenHostActionEvent
import app.termora.OpenHostTarget
import app.termora.TerminalTabbed
import app.termora.actions.ActionManager
import app.termora.actions.AnAction
import app.termora.actions.AnActionEvent
import app.termora.actions.DataProviders
import app.termora.actions.OpenHostAction
import app.termora.Actions

private fun performSplit(evt: AnActionEvent, target: OpenHostTarget) {
    val terminalTabbedManager = evt.getData(DataProviders.TerminalTabbedManager) ?: return
    val activeTab = terminalTabbedManager.getActiveTerminalTab()
    val host = if (activeTab is HostTerminalTab && SplitSupport.canSplit(activeTab)) {
        activeTab.host
    } else {
        Host(
            id = "local",
            name = I18n.getString("termora.find-everywhere.quick-command.local-terminal"),
            protocol = "Local",
        )
    }
    ActionManager.getInstance().getAction(OpenHostAction.OPEN_HOST)?.actionPerformed(
        OpenHostActionEvent(evt.source, host, evt, target = target)
    )
    evt.consume()
}

private fun resolveSplitContainer(evt: AnActionEvent): SplitContainerTab? {
    return evt.getData(SplitContainerTab.SplitContainerKey)
        ?: (evt.getData(DataProviders.TerminalTabbedManager)?.getSelectedTerminalTab() as? SplitContainerTab)
}

class NewWorkspaceAction : AnAction(
    I18n.getString("termora.split.new-workspace"),
    Icons.split,
) {
    init {
        putValue(ACTION_COMMAND_KEY, Actions.NEW_WORKSPACE)
        putValue(SHORT_DESCRIPTION, I18n.getString("termora.split.new-workspace"))
    }

    override fun actionPerformed(evt: AnActionEvent) {
        val tabbed = evt.getData(DataProviders.TerminalTabbed)
            ?: evt.getData(DataProviders.TerminalTabbedManager) as? TerminalTabbed
            ?: return
        tabbed.createWorkspaceTab(selected = true)
        evt.consume()
    }
}

class SplitRightAction : AnAction() {
    init {
        putValue(ACTION_COMMAND_KEY, Actions.SPLIT_RIGHT)
        putValue(SHORT_DESCRIPTION, I18n.getString("termora.split.split-right"))
    }

    override fun actionPerformed(evt: AnActionEvent) {
        performSplit(evt, OpenHostTarget.SplitRight)
    }
}

class SplitDownAction : AnAction() {
    init {
        putValue(ACTION_COMMAND_KEY, Actions.SPLIT_DOWN)
        putValue(SHORT_DESCRIPTION, I18n.getString("termora.split.split-down"))
    }

    override fun actionPerformed(evt: AnActionEvent) {
        performSplit(evt, OpenHostTarget.SplitDown)
    }
}

class SplitToggleMaximizeAction : AnAction() {
    init {
        putValue(ACTION_COMMAND_KEY, Actions.SPLIT_TOGGLE_MAXIMIZE)
        putValue(SHORT_DESCRIPTION, I18n.getString("termora.split.toggle-maximize"))
    }

    override fun actionPerformed(evt: AnActionEvent) {
        val container = resolveSplitContainer(evt) ?: return
        container.toggleMaximize()
        evt.consume()
    }
}

class SplitSwitchPaneAction : AnAction() {
    init {
        putValue(ACTION_COMMAND_KEY, Actions.SPLIT_SWITCH_PANE)
        putValue(SHORT_DESCRIPTION, I18n.getString("termora.split.switch-pane"))
    }

    override fun actionPerformed(evt: AnActionEvent) {
        val container = resolveSplitContainer(evt) ?: return
        container.focusNextPane()
        evt.consume()
    }
}
