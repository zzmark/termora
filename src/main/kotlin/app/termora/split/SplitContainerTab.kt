package app.termora.split

import app.termora.Disposer
import app.termora.Host
import app.termora.I18n
import app.termora.Icons
import app.termora.OpenHostActionEvent
import app.termora.OpenHostTarget
import app.termora.OptionPane
import app.termora.PropertyTerminalTab
import app.termora.RememberFocusTerminalTab
import app.termora.TerminalPanelFactory
import app.termora.TerminalTab
import app.termora.WindowScope
import app.termora.actions.ActionManager
import app.termora.actions.AnActionEvent
import app.termora.actions.DataProvider
import app.termora.actions.DataProviders
import app.termora.actions.OpenHostAction
import app.termora.database.DatabaseManager
import app.termora.terminal.DataKey
import org.apache.commons.lang3.StringUtils
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Container
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.KeyboardFocusManager
import java.awt.Point
import java.awt.Rectangle
import java.beans.PropertyChangeEvent
import java.beans.PropertyChangeListener
import java.util.EventObject
import javax.swing.Icon
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.SwingUtilities
import javax.swing.UIManager

/**
 * Top-level workspace tab containing a tree of split [TerminalTab] panes.
 */
class SplitContainerTab(
    private val initialWindowScope: WindowScope,
    initialTitle: String? = null,
) : PropertyTerminalTab(), DataProvider {

    companion object {
        val SplitContainerKey = DataKey(SplitContainerTab::class)
        val SplitPaneKey = DataKey(String::class)
    }

    val treeModel = SplitTreeModel()

    var broadcastEnabled: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            updateAllHeaders()
            TerminalPanelFactory.getInstance().repaintAll()
        }

    val isMaximized: Boolean
        get() = maximizedPaneId != null

    private var customWorkspaceTitle: String? = initialTitle?.takeIf { it.isNotBlank() }
    private var activePaneId: String? = null
    private var maximizedPaneId: String? = null
    private var draggingPaneId: String? = null
    private val paneTitles = mutableMapOf<String, String>()
    private val paneWrappers = LinkedHashMap<String, SplitPaneWrapper>()

    private val rootPanel: JPanel = object : JPanel(BorderLayout()), DataProvider {
        override fun requestFocusInWindow(): Boolean {
            val active = getActiveTab()
            if (active != null && active.getJComponent() !== this) {
                return requestFocusOnTab(active)
            }
            return super.requestFocusInWindow()
        }

        override fun <T : Any> getData(dataKey: DataKey<T>): T? {
            return this@SplitContainerTab.getData(dataKey)
        }
    }

    private val emptyPlaceholder: JPanel by lazy { createEmptyPlaceholder() }

    private val focusOwnerListener = PropertyChangeListener { evt ->
        val newOwner = evt.newValue as? Component ?: return@PropertyChangeListener
        if (!SwingUtilities.isDescendingFrom(newOwner, rootPanel)) return@PropertyChangeListener

        val matchedEntry = paneWrappers.entries.firstOrNull { (_, wrapper) ->
            SwingUtilities.isDescendingFrom(newOwner, wrapper)
        } ?: return@PropertyChangeListener

        val matchedPaneId = matchedEntry.key
        if (activePaneId != matchedPaneId) {
            val previousTab = activePaneId?.let { treeModel.findPaneById(it)?.tab }
            activePaneId = matchedPaneId
            if (previousTab != null && previousTab !== matchedEntry.value.tab) {
                previousTab.onLostFocus()
            }
            if (matchedEntry.value.tab !is RememberFocusTerminalTab) {
                matchedEntry.value.tab.onGrabFocus()
            }
            updateAllHeaders()
        }
    }

    init {
        KeyboardFocusManager.getCurrentKeyboardFocusManager()
            .addPropertyChangeListener("permanentFocusOwner", focusOwnerListener)
        rebuildLayout()
    }

    fun getWindowScope(): WindowScope {
        return AnActionEvent(rootPanel, StringUtils.EMPTY, EventObject(rootPanel))
            .getData(DataProviders.WindowScope) ?: initialWindowScope
    }

    fun isEmpty(): Boolean = treeModel.isEmpty()

    fun paneCount(): Int = treeModel.paneCount()

    fun getTabs(): List<TerminalTab> = treeModel.panes().map { it.tab }

    fun getActiveTab(): TerminalTab? {
        return getActivePaneId()?.let { treeModel.findPaneById(it)?.tab }
    }

    fun getActivePaneId(): String? {
        val current = activePaneId
        if (current != null && treeModel.findPaneById(current) != null) {
            return current
        }
        return treeModel.panes().firstOrNull()?.id
    }

    fun getPaneId(tab: TerminalTab): String? = treeModel.findPane(tab)?.id

    fun containsTab(tab: TerminalTab): Boolean = treeModel.findPane(tab) != null

    fun setPaneTitle(paneId: String, title: String) {
        if (title.isBlank()) {
            paneTitles.remove(paneId)
        } else {
            paneTitles[paneId] = title
        }
        paneWrappers[paneId]?.refresh()
    }

    fun getPaneTitle(paneId: String): String {
        return paneTitles[paneId] ?: treeModel.findPaneById(paneId)?.tab?.getTitle() ?: StringUtils.EMPTY
    }

    fun setWorkspaceTitle(title: String) {
        val oldTitle = getTitle()
        customWorkspaceTitle = title.takeIf { it.isNotBlank() }
        val newTitle = getTitle()
        if (oldTitle != newTitle) {
            firePropertyChange(PropertyChangeEvent(this, "title", oldTitle, newTitle))
        }
    }

    fun addTab(
        tab: TerminalTab,
        targetPaneId: String? = getActivePaneId(),
        direction: SplitDirection = SplitDirection.Horizontal,
        placeNewFirst: Boolean = false,
        focus: Boolean = true,
    ): PaneNode {
        treeModel.findPane(tab)?.let { existing ->
            if (focus) {
                focusPane(existing.id)
            }
            return existing
        }

        val oldTitle = getTitle()
        maximizedPaneId = null
        Disposer.register(this, tab)

        val resolvedTarget = targetPaneId?.takeIf { treeModel.findPaneById(it) != null } ?: getActivePaneId()
        val node = treeModel.addOrSplit(
            tab = tab,
            targetPaneId = resolvedTarget,
            direction = direction,
            placeNewFirst = placeNewFirst,
        )

        if (activePaneId == null) {
            activePaneId = node.id
        }

        rebuildLayout()
        if (focus) {
            focusPane(node.id)
        }

        val newTitle = getTitle()
        if (oldTitle != newTitle) {
            firePropertyChange(PropertyChangeEvent(this, "title", oldTitle, newTitle))
        }
        return node
    }

    fun dockTab(
        tab: TerminalTab,
        targetPaneId: String?,
        zone: DockZone,
        focus: Boolean = true,
    ): PaneNode {
        if (treeModel.isEmpty()) {
            return addTab(tab, null, SplitDirection.Horizontal, false, focus)
        }

        treeModel.findPane(tab)?.let { existing ->
            val updatedPane = if (targetPaneId != null && existing.id != targetPaneId) {
                movePane(existing.id, targetPaneId, zone)
                treeModel.findPane(tab) ?: existing
            } else {
                existing
            }
            if (focus) {
                focusPane(updatedPane.id)
            }
            return updatedPane
        }

        val oldTitle = getTitle()
        maximizedPaneId = null
        Disposer.register(this, tab)

        val (direction, placeNewFirst) = when (zone) {
            DockZone.Left -> SplitDirection.Horizontal to true
            DockZone.Right -> SplitDirection.Horizontal to false
            DockZone.Top -> SplitDirection.Vertical to true
            DockZone.Bottom -> SplitDirection.Vertical to false
            DockZone.Center -> SplitDirection.Horizontal to false
        }

        val resolvedTarget = targetPaneId?.takeIf { treeModel.findPaneById(it) != null }
        val node = treeModel.addOrSplit(
            tab = tab,
            targetPaneId = resolvedTarget,
            direction = direction,
            placeNewFirst = placeNewFirst,
        )

        if (activePaneId == null) {
            activePaneId = node.id
        }

        rebuildLayout()
        if (focus) {
            focusPane(node.id)
        }

        val newTitle = getTitle()
        if (oldTitle != newTitle) {
            firePropertyChange(PropertyChangeEvent(this, "title", oldTitle, newTitle))
        }
        return node
    }

    fun movePane(sourcePaneId: String, targetPaneId: String, zone: DockZone): Boolean {
        if (sourcePaneId == targetPaneId) return false

        if (zone == DockZone.Center) {
            val sourceTitle = paneTitles.remove(sourcePaneId)
            val targetTitle = paneTitles.remove(targetPaneId)
            val swapped = treeModel.movePane(sourcePaneId, targetPaneId, zone)
            if (!swapped) {
                if (sourceTitle != null) paneTitles[sourcePaneId] = sourceTitle
                if (targetTitle != null) paneTitles[targetPaneId] = targetTitle
                return false
            }
            if (sourceTitle != null) paneTitles[targetPaneId] = sourceTitle
            if (targetTitle != null) paneTitles[sourcePaneId] = targetTitle

            val nextFocusId = when (activePaneId) {
                sourcePaneId -> targetPaneId
                targetPaneId -> sourcePaneId
                else -> targetPaneId
            }
            rebuildLayout()
            focusPane(nextFocusId)
            return true
        }

        maximizedPaneId = null
        if (!treeModel.movePane(sourcePaneId, targetPaneId, zone)) {
            return false
        }

        rebuildLayout()
        focusPane(sourcePaneId)
        return true
    }

    fun detachPane(paneId: String): TerminalTab? {
        val pane = treeModel.findPaneById(paneId) ?: return null
        val tab = pane.tab
        val oldTitle = getTitle()

        if (activePaneId == paneId) {
            tab.onLostFocus()
        }

        paneTitles.remove(paneId)
        paneWrappers.remove(paneId)?.let { wrapper ->
            wrapper.detachContent()
            Disposer.dispose(wrapper)
        }

        treeModel.removePane(paneId)
        if (maximizedPaneId == paneId || treeModel.paneCount() <= 1) {
            maximizedPaneId = null
        }
        if (activePaneId == paneId) {
            activePaneId = treeModel.panes().firstOrNull()?.id
        }
        if (draggingPaneId == paneId) {
            draggingPaneId = null
        }

        rebuildLayout()
        if (hasFocus) {
            activePaneId?.let { focusPane(it) }
        }

        val newTitle = getTitle()
        if (oldTitle != newTitle) {
            firePropertyChange(PropertyChangeEvent(this, "title", oldTitle, newTitle))
        }
        return tab
    }

    fun closePane(paneId: String, disposable: Boolean = true, reconnect: Boolean = false): Boolean {
        val pane = treeModel.findPaneById(paneId) ?: return false
        val tab = pane.tab

        if (!reconnect && !tab.canClose()) {
            return false
        }

        if (disposable && !reconnect) {
            if (DatabaseManager.getInstance().appearance.confirmTabClose) {
                if (OptionPane.showConfirmDialog(
                        getWindowScope().window,
                        I18n.getString("termora.tabbed.tab.close-prompt"),
                        messageType = JOptionPane.QUESTION_MESSAGE,
                        optionType = JOptionPane.OK_CANCEL_OPTION,
                    ) != JOptionPane.OK_OPTION
                ) {
                    return false
                }
            } else if (!tab.willBeClose()) {
                return false
            }
        }

        if (disposable) {
            try {
                tab.beforeClose()
            } catch (_: Exception) {
                return false
            }
        }

        val oldTitle = getTitle()
        tab.onLostFocus()
        paneTitles.remove(paneId)
        paneWrappers.remove(paneId)?.let { wrapper ->
            wrapper.detachContent()
            Disposer.dispose(wrapper)
        }

        treeModel.removePane(paneId)
        if (maximizedPaneId == paneId || treeModel.paneCount() <= 1) {
            maximizedPaneId = null
        }
        if (activePaneId == paneId) {
            activePaneId = treeModel.panes().firstOrNull()?.id
        }
        if (draggingPaneId == paneId) {
            draggingPaneId = null
        }

        rebuildLayout()

        if (disposable) {
            Disposer.dispose(tab)
        }

        val newTitle = getTitle()
        if (oldTitle != newTitle) {
            firePropertyChange(PropertyChangeEvent(this, "title", oldTitle, newTitle))
        }

        if (treeModel.isEmpty()) {
            val manager = AnActionEvent(rootPanel, StringUtils.EMPTY, EventObject(rootPanel))
                .getData(DataProviders.TerminalTabbedManager)
            manager?.closeTerminalTab(this, disposable = true, reconnect = true)
        } else {
            activePaneId?.let { focusPane(it) }
        }

        return true
    }

    fun closePane(tab: TerminalTab, disposable: Boolean = true, reconnect: Boolean = false): Boolean {
        val pane = treeModel.findPane(tab) ?: return false
        return closePane(pane.id, disposable, reconnect)
    }

    fun replaceTab(oldTab: TerminalTab, newTab: TerminalTab): Boolean {
        val pane = treeModel.findPane(oldTab) ?: return false
        val wasActive = activePaneId == pane.id || getActivePaneId() == pane.id
        val oldTitle = getTitle()

        if (wasActive) {
            oldTab.onLostFocus()
        }

        Disposer.register(this, newTab)
        treeModel.replaceTab(pane.id, newTab)

        paneWrappers.remove(pane.id)?.let { wrapper ->
            wrapper.detachContent()
            Disposer.dispose(wrapper)
        }

        rebuildLayout()
        Disposer.dispose(oldTab)

        if (wasActive) {
            focusPane(pane.id)
        }

        val newTitle = getTitle()
        if (oldTitle != newTitle) {
            firePropertyChange(PropertyChangeEvent(this, "title", oldTitle, newTitle))
        }
        return true
    }

    fun focusTab(tab: TerminalTab): Boolean {
        val pane = treeModel.findPane(tab) ?: return false
        return focusPane(pane.id)
    }

    fun focusPane(paneId: String): Boolean {
        val pane = treeModel.findPaneById(paneId) ?: return false

        if (isMaximized && maximizedPaneId != paneId) {
            maximizedPaneId = paneId
            rebuildLayout()
        }

        val previousTab = activePaneId?.let { treeModel.findPaneById(it)?.tab }
        activePaneId = paneId
        if (previousTab != null && previousTab !== pane.tab) {
            previousTab.onLostFocus()
        }

        updateAllHeaders()
        pane.tab.onGrabFocus()
        requestFocusOnTab(pane.tab)
        return true
    }

    fun focusNextPane() {
        val allPanes = treeModel.panes()
        if (allPanes.size <= 1) return
        val currentId = getActivePaneId()
        val currentIndex = allPanes.indexOfFirst { it.id == currentId }
        val nextIndex = if (currentIndex < 0) 0 else (currentIndex + 1) % allPanes.size
        focusPane(allPanes[nextIndex].id)
    }

    fun toggleMaximize(paneId: String? = getActivePaneId()) {
        if (isMaximized) {
            exitMaximize()
            return
        }
        if (treeModel.paneCount() <= 1) return

        val targetId = paneId?.takeIf { treeModel.findPaneById(it) != null } ?: getActivePaneId() ?: return
        maximizedPaneId = targetId
        rebuildLayout()
        focusPane(targetId)
    }

    fun exitMaximize() {
        if (!isMaximized) return
        val targetId = activePaneId ?: maximizedPaneId
        maximizedPaneId = null
        rebuildLayout()
        if (targetId != null) {
            focusPane(targetId)
        }
    }

    fun applyPreset(preset: SplitPreset) {
        if (treeModel.paneCount() <= 1) return
        maximizedPaneId = null
        treeModel.applyPreset(preset)
        rebuildLayout()
        getActivePaneId()?.let { focusPane(it) }
    }

    fun refreshPanes() {
        for ((id, wrapper) in paneWrappers) {
            wrapper.setActive(id == getActivePaneId())
            wrapper.refresh()
        }
    }

    fun setDraggingPaneId(paneId: String?) {
        if (draggingPaneId == paneId) return
        draggingPaneId = paneId
        for ((id, wrapper) in paneWrappers) {
            wrapper.isDragSource = (id == paneId)
        }
    }

    fun findPaneAtScreenPoint(screenPoint: Point): Pair<String, Rectangle>? {
        if (!rootPanel.isShowing) return null

        if (isMaximized) {
            val maxId = maximizedPaneId ?: return null
            val wrapper = paneWrappers[maxId] ?: return null
            if (!wrapper.isShowing || wrapper.width <= 0 || wrapper.height <= 0) return null
            val bounds = Rectangle(wrapper.locationOnScreen, wrapper.size)
            return if (bounds.contains(screenPoint)) maxId to bounds else null
        }

        for (pane in treeModel.panes()) {
            val wrapper = paneWrappers[pane.id] ?: continue
            if (!wrapper.isShowing || wrapper.width <= 0 || wrapper.height <= 0) continue
            val bounds = Rectangle(wrapper.locationOnScreen, wrapper.size)
            if (bounds.contains(screenPoint)) {
                return pane.id to bounds
            }
        }
        return null
    }

    fun getContentBoundsOnScreen(): Rectangle? {
        if (!rootPanel.isShowing || rootPanel.width <= 0 || rootPanel.height <= 0) {
            return null
        }
        return Rectangle(rootPanel.locationOnScreen, rootPanel.size)
    }

    override fun getTitle(): String {
        customWorkspaceTitle?.let { return it }
        if (treeModel.isEmpty()) {
            return I18n.getString("termora.split.workspace")
        }
        val panes = treeModel.panes()
        if (panes.size == 1) {
            return getPaneTitle(panes.first().id)
        }
        val activeTitle = getActivePaneId()?.let { getPaneTitle(it) } ?: panes.first().tab.getTitle()
        return "$activeTitle (+${panes.size - 1})"
    }

    override fun getIcon(): Icon = Icons.split

    override fun getJComponent(): JComponent = rootPanel

    override fun canClone(): Boolean = false

    override fun canReconnect(): Boolean = false

    override fun onGrabFocus() {
        super.onGrabFocus()
        val tab = getActiveTab() ?: return
        tab.onGrabFocus()
        requestFocusOnTab(tab)
    }

    override fun onLostFocus() {
        super.onLostFocus()
        getActiveTab()?.onLostFocus()
    }

    override fun willBeClose(): Boolean {
        val count = paneCount()
        if (count > 1) {
            return OptionPane.showConfirmDialog(
                getWindowScope().window,
                I18n.getString("termora.split.close-workspace-prompt", count),
                messageType = JOptionPane.QUESTION_MESSAGE,
                optionType = JOptionPane.OK_CANCEL_OPTION,
            ) == JOptionPane.OK_OPTION
        }
        return getTabs().all { it.willBeClose() }
    }

    override fun beforeClose() {
        for (tab in getTabs()) {
            runCatching { tab.beforeClose() }
        }
    }

    @Suppress("UNCHECKED_CAST")
    override fun <T : Any> getData(dataKey: DataKey<T>): T? {
        if (dataKey == SplitContainerKey) {
            return this as T
        }
        val activeId = getActivePaneId()
        if (dataKey == SplitPaneKey) {
            return activeId as T?
        }
        val activeTab = activeId?.let { treeModel.findPaneById(it)?.tab }
        if (dataKey == DataProviders.TerminalTab) {
            return (activeTab ?: this) as T
        }
        if (activeTab != null && (
                    dataKey == DataProviders.TerminalPanel ||
                        dataKey == DataProviders.Terminal ||
                        dataKey == DataProviders.TerminalWriter
                    )
        ) {
            return activeTab.getData(dataKey)
        }
        return activeTab?.getData(dataKey)
    }

    override fun dispose() {
        KeyboardFocusManager.getCurrentKeyboardFocusManager()
            .removePropertyChangeListener("permanentFocusOwner", focusOwnerListener)

        for (wrapper in paneWrappers.values) {
            wrapper.detachContent()
            Disposer.dispose(wrapper)
        }
        paneWrappers.clear()
        super.dispose()
    }

    private fun rebuildLayout() {
        val currentPanes = treeModel.panes().associateBy { it.id }

        if (activePaneId == null || !currentPanes.containsKey(activePaneId)) {
            activePaneId = currentPanes.keys.firstOrNull()
        }
        if (maximizedPaneId != null && !currentPanes.containsKey(maximizedPaneId)) {
            maximizedPaneId = null
        }

        val iterator = paneWrappers.entries.iterator()
        while (iterator.hasNext()) {
            val (id, wrapper) = iterator.next()
            val pane = currentPanes[id]
            if (pane == null || pane.tab !== wrapper.tab) {
                wrapper.detachContent()
                Disposer.dispose(wrapper)
                iterator.remove()
            }
        }

        rootPanel.removeAll()

        val currentRoot = treeModel.root
        if (currentRoot == null) {
            rootPanel.add(emptyPlaceholder, BorderLayout.CENTER)
        } else if (isMaximized && maximizedPaneId != null) {
            val maxPane = currentPanes[maximizedPaneId]
            if (maxPane != null) {
                rootPanel.add(getOrCreateWrapper(maxPane), BorderLayout.CENTER)
            } else {
                maximizedPaneId = null
                rootPanel.add(buildComponent(currentRoot), BorderLayout.CENTER)
            }
        } else {
            rootPanel.add(buildComponent(currentRoot), BorderLayout.CENTER)
        }

        updateAllHeaders()
        rootPanel.revalidate()
        rootPanel.repaint()
    }

    private fun buildComponent(node: SplitNode): JComponent {
        return when (node) {
            is PaneNode -> getOrCreateWrapper(node)
            is BranchNode -> ProportionalSplitPane(
                branch = node,
                firstComponent = buildComponent(node.first),
                secondComponent = buildComponent(node.second),
            )
        }
    }

    private fun getOrCreateWrapper(pane: PaneNode): SplitPaneWrapper {
        val existing = paneWrappers[pane.id]
        if (existing != null && existing.tab === pane.tab) {
            existing.isDragSource = (pane.id == draggingPaneId)
            return existing
        }
        existing?.let {
            it.detachContent()
            Disposer.dispose(it)
        }
        return SplitPaneWrapper(this, pane.id, pane.tab).also {
            it.isDragSource = (pane.id == draggingPaneId)
            paneWrappers[pane.id] = it
        }
    }

    private fun updateAllHeaders() {
        val currentActiveId = getActivePaneId()
        for ((id, wrapper) in paneWrappers) {
            wrapper.setActive(id == currentActiveId)
            wrapper.refresh()
        }
    }

    private fun requestFocusOnTab(tab: TerminalTab): Boolean {
        val component = tab.getJComponent()
        if (component === rootPanel) return false
        if (component.isFocusable) {
            return component.requestFocusInWindow()
        }
        return findFirstFocusable(component)?.requestFocusInWindow() ?: component.requestFocusInWindow()
    }

    private fun findFirstFocusable(container: Component): Component? {
        if (container.isFocusable && container.isEnabled && container.isVisible) {
            return container
        }
        if (container is Container) {
            for (child in container.components) {
                val match = findFirstFocusable(child)
                if (match != null) return match
            }
        }
        return null
    }

    private fun createEmptyPlaceholder(): JPanel {
        val panel = JPanel(GridBagLayout())
        val content = JPanel(GridBagLayout())
        content.isOpaque = false

        val iconLabel = JLabel(Icons.split)
        val hintLabel = JLabel(I18n.getString("termora.split.empty-hint")).apply {
            foreground = UIManager.getColor("textInactiveText")
        }
        val localButton = JButton(
            I18n.getString("termora.find-everywhere.quick-command.local-terminal"),
            Icons.terminal,
        ).apply {
            isFocusable = false
            addActionListener { evt ->
                val localHost = Host(
                    id = "local",
                    name = I18n.getString("termora.find-everywhere.quick-command.local-terminal"),
                    protocol = "Local",
                )
                ActionManager.getInstance().getAction(OpenHostAction.OPEN_HOST)?.actionPerformed(
                    OpenHostActionEvent(
                        source = rootPanel,
                        host = localHost,
                        event = evt,
                        target = OpenHostTarget.Workspace,
                        targetContainer = this@SplitContainerTab,
                    )
                )
            }
        }

        val gbc = GridBagConstraints()
        gbc.gridx = 0
        gbc.anchor = GridBagConstraints.CENTER

        gbc.gridy = 0
        gbc.insets = Insets(0, 0, 8, 0)
        content.add(iconLabel, gbc)

        gbc.gridy = 1
        gbc.insets = Insets(0, 0, 12, 0)
        content.add(hintLabel, gbc)

        gbc.gridy = 2
        gbc.insets = Insets(0, 0, 0, 0)
        content.add(localButton, gbc)

        panel.add(content)
        return panel
    }
}
