package app.termora

import app.termora.actions.AnActionEvent
import app.termora.split.SplitContainerTab
import java.util.*

enum class OpenHostTarget {
    NewTab,
    SplitRight,
    SplitDown,
    Workspace,
}

class OpenHostActionEvent @JvmOverloads constructor(
    source: Any,
    val host: Host,
    event: EventObject,
    val tabIndex: Int = -1,
    val target: OpenHostTarget = OpenHostTarget.NewTab,
    val targetContainer: SplitContainerTab? = null,
    val targetPaneId: String? = null,
) : AnActionEvent(source, String(), event)