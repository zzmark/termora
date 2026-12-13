package app.termora

import app.termora.account.AccountManager
import app.termora.actions.*
import app.termora.database.DatabaseChangedExtension
import app.termora.database.DatabaseManager
import app.termora.database.DataType
import app.termora.findeverywhere.BasicFilterFindEverywhereProvider
import app.termora.findeverywhere.FindEverywhereProvider
import app.termora.findeverywhere.FindEverywhereProviderExtension
import app.termora.findeverywhere.FindEverywhereResult
import app.termora.plugin.ExtensionManager
import app.termora.plugin.internal.extension.DynamicExtensionHandler
import app.termora.split.SplitContainerTab
import app.termora.split.SplitDirection
import app.termora.split.SplitPreset
import app.termora.split.SplitSupport
import app.termora.terminal.DataKey
import com.formdev.flatlaf.FlatLaf
import com.formdev.flatlaf.extras.components.FlatPopupMenu
import com.formdev.flatlaf.extras.components.FlatTabbedPane
import org.apache.commons.lang3.StringUtils
import java.awt.*
import java.awt.event.ActionEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.beans.PropertyChangeListener
import java.util.EventObject
import javax.swing.*
import javax.swing.JTabbedPane.SCROLL_TAB_LAYOUT
import kotlin.math.min

class TerminalTabbed(
    private val windowScope: WindowScope,
    private val tabbedPane: FlatTabbedPane,
    private val layout: TermoraLayout,
) : JPanel(BorderLayout()), Disposable, TerminalTabbedManager, DataProvider {
    private val tabs = mutableListOf<TerminalTab>()
    private val actionManager = ActionManager.getInstance()
    private val dataProviderSupport = DataProviderSupport()
    private val appearance get() = DatabaseManager.getInstance().appearance
    private val titleProperty = randomUUID()
    private var isMutatingTabs = false
    private val iconListener = PropertyChangeListener { e ->
        val source = e.source
        if (source is TerminalTab) {
            val index = tabs.indexOf(source)
            if (index >= 0) {
                if (e.propertyName == "icon") {
                    tabbedPane.setIconAt(index, source.getIcon())
                } else if (e.propertyName == "title" && source is SplitContainerTab) {
                    val newTitle = source.getTitle()
                    tabbedPane.setTitleAt(index, newTitle)
                    source.getJComponent().putClientProperty(titleProperty, newTitle)
                }
            }
        }
    }


    init {
        initView()
        initEvents()
    }

    private fun initView() {
        tabbedPane.tabLayoutPolicy = SCROLL_TAB_LAYOUT
        tabbedPane.isTabsClosable = true
        tabbedPane.tabType = FlatTabbedPane.TabType.card

        add(tabbedPane, BorderLayout.CENTER)

        windowScope.getOrCreate(TerminalTabbedManager::class) { this }

        dataProviderSupport.addData(DataProviders.TerminalTabbed, this)
        dataProviderSupport.addData(DataProviders.TerminalTabbedManager, this)
        dataProviderSupport.addData(DataProviders.WindowScope, windowScope)
    }


    private fun initEvents() {

        // 关闭 tab
        tabbedPane.setTabCloseCallback { _, i -> removeTabAt(i, true) }

        // 选中变动
        tabbedPane.addPropertyChangeListener("selectedIndex") { evt ->
            if (isMutatingTabs) return@addPropertyChangeListener
            val oldIndex = evt.oldValue as? Int ?: -1
            val newIndex = evt.newValue as? Int ?: -1

            if (oldIndex in tabs.indices && oldIndex != newIndex) {
                tabs[oldIndex].onLostFocus()
            }

            if (newIndex in 0 until tabbedPane.tabCount) {
                tabbedPane.getComponentAt(newIndex)?.requestFocusInWindow()
            }

            if (newIndex in tabs.indices) {
                tabs[newIndex].onGrabFocus()
            }
        }


        // 标签页鼠标操作
        tabbedPane.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                val index = tabbedPane.indexAtLocation(e.x, e.y)
                if (index < 0) return

                if (SwingUtilities.isMiddleMouseButton(e)) {
                    if (tabbedPane.isTabClosable(index)) {
                        tabbedPane.tabCloseCallback?.accept(tabbedPane, index)
                        e.consume()
                    }
                    return
                }

                if (SwingUtilities.isRightMouseButton(e)) {
                    showContextMenu(index, e)
                }
            }
        })

        // 注册全局搜索
        DynamicExtensionHandler.getInstance()
            .register(FindEverywhereProviderExtension::class.java, object : FindEverywhereProviderExtension {
                val provider = BasicFilterFindEverywhereProvider(object : FindEverywhereProvider {
                    override fun find(pattern: String, scope: Scope): List<FindEverywhereResult> {
                        if (scope != windowScope) return emptyList()
                        val results = mutableListOf<FindEverywhereResult>()
                        for (i in 0 until tabbedPane.tabCount) {
                            val c = tabbedPane.getComponentAt(i)
                            if (c is JComponent && c.getClientProperty(FindEverywhereProvider.SKIP_FIND_EVERYWHERE) != null) {
                                continue
                            }
                            val tab = tabs.getOrNull(i)
                            if (tab is SplitContainerTab) {
                                val innerTabs = tab.getTabs()
                                if (innerTabs.isEmpty()) {
                                    results.add(
                                        SwitchFindEverywhereResult(
                                            tabbedPane.getTitleAt(i),
                                            tabbedPane.getIconAt(i),
                                            c,
                                            tab,
                                        )
                                    )
                                } else {
                                    for (childTab in innerTabs) {
                                        val childComp = childTab.getJComponent()
                                        if (childComp.getClientProperty(FindEverywhereProvider.SKIP_FIND_EVERYWHERE) != null) {
                                            continue
                                        }
                                        val paneId = tab.getPaneId(childTab)
                                        val title = if (paneId != null) {
                                            tab.getPaneTitle(paneId)
                                        } else {
                                            childTab.getTitle()
                                        }
                                        results.add(
                                            SwitchFindEverywhereResult(
                                                title,
                                                childTab.getIcon(),
                                                childComp,
                                                childTab,
                                            )
                                        )
                                    }
                                }
                            } else {
                                results.add(
                                    SwitchFindEverywhereResult(
                                        tabbedPane.getTitleAt(i),
                                        tabbedPane.getIconAt(i),
                                        c,
                                        tab,
                                    )
                                )
                            }
                        }
                        return results
                    }

                    override fun group(): String {
                        return I18n.getString("termora.find-everywhere.groups.opened-hosts")
                    }

                    override fun order(): Int {
                        return Integer.MIN_VALUE + 1
                    }
                })

                override fun getFindEverywhereProvider(): FindEverywhereProvider {
                    return provider
                }
            }).let { Disposer.register(this, it) }

        DynamicExtensionHandler.getInstance()
            .register(DatabaseChangedExtension::class.java, object : DatabaseChangedExtension {
                override fun onDataChanged(
                    id: String,
                    type: String,
                    action: DatabaseChangedExtension.Action,
                    source: DatabaseChangedExtension.Source,
                ) {
                    if (type == DataType.Host.name && getAllTerminalTabs().any { it is HostTerminalTab && it.host.id == id }) {
                        refreshTerminalTabs()
                    }
                }
            }).let { Disposer.register(this, it) }

    }

    private fun removeTabAt(index: Int, disposable: Boolean = true, reconnect: Boolean = false) {
        if (index !in tabs.indices) return
        if (tabbedPane.isTabClosable(index)) {
            val tab = tabs[index]

            // 询问是否可以关闭
            if (disposable) {
                // 如果是重连接，那么直接关闭不进行任何形式的询问
                if (reconnect.not()) {
                    if (tab is SplitContainerTab && tab.paneCount() > 1) {
                        if (!tab.willBeClose()) {
                            return
                        }
                    } else if (appearance.confirmTabClose) {
                        // 如果开启了关闭确认，那么直接询问用户
                        if (OptionPane.showConfirmDialog(
                                windowScope.window,
                                I18n.getString("termora.tabbed.tab.close-prompt"),
                                messageType = JOptionPane.QUESTION_MESSAGE,
                                optionType = JOptionPane.OK_CANCEL_OPTION
                            ) != JOptionPane.OK_OPTION
                        ) {
                            return
                        }
                    } else if (!tab.willBeClose()) { // 如果没有开启则询问用户
                        return
                    }
                }
            }

            // 通知即将关闭
            if (disposable) {
                try {
                    tab.beforeClose()
                } catch (_: Exception) {
                    return
                }
            }

            val wasSelected = tabbedPane.selectedIndex == index
            if (wasSelected) {
                tab.onLostFocus()
            }
            tab.removePropertyChangeListener(iconListener)

            isMutatingTabs = true
            try {
                // remove tab
                tabbedPane.removeTabAt(index)

                // remove ele
                tabs.removeAt(index)
            } finally {
                isMutatingTabs = false
            }

            if (wasSelected && tabbedPane.tabCount > 0 && tabbedPane.selectedIndex in tabs.indices) {
                // 新的真正获取焦点
                tabbedPane.getComponentAt(tabbedPane.selectedIndex)?.requestFocusInWindow()

                // 新的获取到焦点
                tabs[tabbedPane.selectedIndex].onGrabFocus()
            }

            if (disposable) {
                Disposer.dispose(tab)
            }
        }
    }

    private fun showContextMenu(tabIndex: Int, e: MouseEvent) {
        val c = tabbedPane.getComponentAt(tabIndex) as JComponent
        val tab = tabs[tabIndex]
        val popupMenu = FlatPopupMenu()

        // 修改名称
        val rename = popupMenu.add(I18n.getString("termora.tabbed.contextmenu.rename"))
        rename.addActionListener {
            if (tab.canClose()) {
                val text = OptionPane.showInputDialog(
                    SwingUtilities.getWindowAncestor(this),
                    title = rename.text,
                    value = tabbedPane.getTitleAt(tabIndex)
                )
                if (!text.isNullOrBlank()) {
                    tabbedPane.setTitleAt(tabIndex, text)
                    c.putClientProperty(titleProperty, text)
                    if (tab is SplitContainerTab) {
                        tab.setWorkspaceTitle(text)
                    }
                }
            }
        }

        // 克隆
        val clone = popupMenu.add(I18n.getString("termora.copy"))
        clone.addActionListener { evt ->
            if (tab is HostTerminalTab) {
                actionManager
                    .getAction(OpenHostAction.OPEN_HOST)
                    ?.actionPerformed(OpenHostActionEvent(this, tab.host, evt, tabIndex + 1))
            }
        }

        // 编辑
        val edit = createEditHostMenuItem(tab)
        popupMenu.add(edit)

        val colorMenu = createHostColorMenuItem(tab)
        popupMenu.add(colorMenu)

        // 在新窗口中打开
        val openInNewWindow = popupMenu.add(I18n.getString("termora.tabbed.contextmenu.open-in-new-window"))
        openInNewWindow.addActionListener(object : AnAction() {
            override fun actionPerformed(evt: AnActionEvent) {
                val owner = evt.getData(DataProviders.TermoraFrame)
                    ?: (windowScope.window as? TermoraFrame)
                    ?: return
                if (tab.canClose() && tab !is SplitContainerTab) {
                    val title = tabbedPane.getTitleAt(tabIndex)
                    removeTabAt(tabIndex, false)
                    val dialog = TerminalTabDialog(
                        owner = owner,
                        terminalTab = tab,
                        size = Dimension(min(size.width, 1280), min(size.height, 800))
                    )
                    dialog.title = title
                    Disposer.register(dialog, tab)
                    Disposer.register(this@TerminalTabbed, dialog)
                    dialog.isVisible = true
                }
            }
        })

        if (tab is SplitContainerTab) {
            popupMenu.addSeparator()
            popupMenu.add(createLayoutPresetMenu(tab))

            val broadcastItem = JCheckBoxMenuItem(I18n.getString("termora.split.broadcast"), tab.broadcastEnabled)
            broadcastItem.addActionListener {
                tab.broadcastEnabled = broadcastItem.isSelected
            }
            popupMenu.add(broadcastItem)
        } else if (SplitSupport.canSplit(tab)) {
            popupMenu.addSeparator()
            popupMenu.add(I18n.getString("termora.split.split-right")).addActionListener { evt ->
                openSplitFromTopTab(tab, OpenHostTarget.SplitRight, evt)
            }
            popupMenu.add(I18n.getString("termora.split.split-down")).addActionListener { evt ->
                openSplitFromTopTab(tab, OpenHostTarget.SplitDown, evt)
            }

            val moveToWorkspaceMenu = JMenu(I18n.getString("termora.split.move-to-workspace"))
            val workspaces = tabs.filterIsInstance<SplitContainerTab>()
            for (workspace in workspaces) {
                val wsIndex = tabs.indexOf(workspace)
                val wsTitle = if (wsIndex >= 0) tabbedPane.getTitleAt(wsIndex) else workspace.getTitle()
                moveToWorkspaceMenu.add("$wsTitle (${workspace.paneCount()})").addActionListener {
                    if (detachTabWithoutDispose(tab)) {
                        workspace.addTab(tab, focus = true)
                        setSelectedTerminalTab(workspace)
                    }
                }
            }
            if (workspaces.isNotEmpty()) {
                moveToWorkspaceMenu.addSeparator()
            }
            moveToWorkspaceMenu.add(I18n.getString("termora.split.new-workspace")).addActionListener {
                wrapInWorkspace(tab)
            }
            popupMenu.add(moveToWorkspaceMenu)
        }

        if (tab !is SplitContainerTab) {
            addExtensionMenuItems(popupMenu, tab)
        }

        popupMenu.addSeparator()

        // 关闭
        val close = popupMenu.add(I18n.getString("termora.tabbed.contextmenu.close"))
        close.addActionListener { tabbedPane.tabCloseCallback?.accept(tabbedPane, tabIndex) }

        // 关闭其他标签页
        popupMenu.add(I18n.getString("termora.tabbed.contextmenu.close-other-tabs")).addActionListener {
            for (i in tabbedPane.tabCount - 1 downTo tabIndex + 1) {
                tabbedPane.tabCloseCallback?.accept(tabbedPane, i)
            }
            for (i in 1 until tabIndex) {
                tabbedPane.tabCloseCallback?.accept(tabbedPane, tabIndex - i)
            }
        }

        // 关闭所有标签页
        popupMenu.add(I18n.getString("termora.tabbed.contextmenu.close-all-tabs")).addActionListener {
            for (i in 0 until tabbedPane.tabCount) {
                tabbedPane.tabCloseCallback?.accept(tabbedPane, tabbedPane.tabCount - 1)
            }
        }


        close.isEnabled = tab.canClose()
        rename.isEnabled = close.isEnabled
        clone.isEnabled = tab !is SplitContainerTab && close.isEnabled && tab.canClone()
        openInNewWindow.isEnabled = tab !is SplitContainerTab && close.isEnabled

        if (close.isEnabled && tab !is SplitContainerTab) {
            popupMenu.addSeparator()
            val reconnect = popupMenu.add(I18n.getString("termora.tabbed.contextmenu.reconnect"))
            reconnect.addActionListener { tabs[tabIndex].reconnect() }
            reconnect.isEnabled = tabs[tabIndex].canReconnect()
        }

        popupMenu.show(this, e.x, e.y)
    }

    fun showPaneContextMenu(
        container: SplitContainerTab,
        paneId: String,
        tab: TerminalTab,
        invoker: Component,
        x: Int,
        y: Int,
    ) {
        val popupMenu = FlatPopupMenu()

        val rename = popupMenu.add(I18n.getString("termora.tabbed.contextmenu.rename"))
        rename.isEnabled = tab.canClose()
        rename.addActionListener {
            val text = OptionPane.showInputDialog(
                SwingUtilities.getWindowAncestor(invoker) ?: windowScope.window,
                title = rename.text,
                value = container.getPaneTitle(paneId)
            )
            if (!text.isNullOrBlank()) {
                container.setPaneTitle(paneId, text)
            }
        }

        val clone = popupMenu.add(I18n.getString("termora.copy"))
        clone.isEnabled = tab is HostTerminalTab && tab.canClose() && tab.canClone()
        clone.addActionListener { evt ->
            if (tab is HostTerminalTab) {
                actionManager
                    .getAction(OpenHostAction.OPEN_HOST)
                    ?.actionPerformed(
                        OpenHostActionEvent(
                            this,
                            tab.host,
                            evt,
                            target = OpenHostTarget.SplitRight,
                            targetContainer = container,
                            targetPaneId = paneId,
                        )
                    )
            }
        }

        popupMenu.add(createEditHostMenuItem(tab))
        popupMenu.add(createHostColorMenuItem(tab) { container.refreshPanes() })

        val extractToTab = popupMenu.add(I18n.getString("termora.split.extract-to-tab"))
        extractToTab.isEnabled = tab.canClose()
        extractToTab.addActionListener {
            val detached = container.detachPane(paneId) ?: return@addActionListener
            val containerIndex = tabs.indexOf(container)
            if (containerIndex >= 0) {
                addTerminalTab(containerIndex + 1, detached, true)
            } else {
                addTerminalTab(detached, true)
            }
            if (container.isEmpty()) {
                closeTerminalTab(container, disposable = true, reconnect = true)
            }
        }

        val openInNewWindow = popupMenu.add(I18n.getString("termora.tabbed.contextmenu.open-in-new-window"))
        openInNewWindow.isEnabled = tab.canClose()
        openInNewWindow.addActionListener(object : AnAction() {
            override fun actionPerformed(evt: AnActionEvent) {
                val owner = evt.getData(DataProviders.TermoraFrame)
                    ?: (windowScope.window as? TermoraFrame)
                    ?: return
                val title = container.getPaneTitle(paneId)
                val detached = container.detachPane(paneId) ?: return
                val dialog = TerminalTabDialog(
                    owner = owner,
                    terminalTab = detached,
                    size = Dimension(min(size.width, 1280), min(size.height, 800))
                )
                dialog.title = title
                Disposer.register(dialog, detached)
                Disposer.register(this@TerminalTabbed, dialog)
                if (container.isEmpty()) {
                    closeTerminalTab(container, disposable = true, reconnect = true)
                }
                dialog.isVisible = true
            }
        })

        addExtensionMenuItems(popupMenu, tab)

        popupMenu.addSeparator()

        val close = popupMenu.add(I18n.getString("termora.tabbed.contextmenu.close"))
        close.isEnabled = tab.canClose()
        close.addActionListener { container.closePane(paneId, true) }

        if (close.isEnabled) {
            popupMenu.addSeparator()
            val reconnect = popupMenu.add(I18n.getString("termora.tabbed.contextmenu.reconnect"))
            reconnect.addActionListener { tab.reconnect() }
            reconnect.isEnabled = tab.canReconnect()
        }

        popupMenu.show(invoker, x, y)
    }

    private fun createEditHostMenuItem(tab: TerminalTab): JMenuItem {
        val edit = JMenuItem(I18n.getString("termora.keymgr.edit"))
        edit.isEnabled = tab is HostTerminalTab && tab.host.id != "local" && tab.host.isTemporary.not()
        edit.addActionListener(object : AnAction() {
            private val hostManager get() = HostManager.getInstance()
            private val accountManager get() = AccountManager.getInstance()

            override fun actionPerformed(evt: AnActionEvent) {
                if (tab is HostTerminalTab) {
                    val host = hostManager.getHost(tab.host.id) ?: return
                    val dialog = NewHostDialogV2(
                        evt.window, host,
                        accountManager.getOwners().first { it.id == host.ownerId },
                    )
                    dialog.setLocationRelativeTo(evt.window)
                    dialog.isVisible = true

                    // Sync 模式，触发 reload
                    hostManager.addHost(dialog.host ?: return, DatabaseChangedExtension.Source.Sync)
                }
            }
        })
        return edit
    }

    private fun createHostColorMenuItem(tab: TerminalTab, onUpdated: () -> Unit = {}): JMenu {
        val persistedHost = (tab as? HostTerminalTab)?.let { HostManager.getInstance().getHost(it.host.id) }
        val colorMenu = createHostColorMenu(windowScope.window, persistedHost?.options?.color.orEmpty()) { color ->
            val host = (tab as? HostTerminalTab)?.let { HostManager.getInstance().getHost(it.host.id) }
                ?: return@createHostColorMenu
            HostManager.getInstance().addHost(
                host.copy(
                    options = host.options.copy(color = color),
                    updateDate = System.currentTimeMillis(),
                )
            )
            onUpdated()
        }
        colorMenu.isEnabled = persistedHost != null
        return colorMenu
    }

    private fun addExtensionMenuItems(popupMenu: FlatPopupMenu, tab: TerminalTab) {
        val extensions = ExtensionManager.getInstance().getExtensions(TerminalTabbedContextMenuExtension::class.java)
        val menuItems = mutableListOf<JMenuItem>()
        for (extension in extensions) {
            try {
                menuItems.add(extension.createJMenuItem(windowScope, tab))
            } catch (_: UnsupportedOperationException) {
                continue
            }
        }
        if (menuItems.isNotEmpty()) {
            popupMenu.addSeparator()
            for (item in menuItems) {
                popupMenu.add(item)
            }
        }
    }

    private fun createLayoutPresetMenu(container: SplitContainerTab): JMenu {
        val menu = JMenu(I18n.getString("termora.split.layouts"))
        val presets = listOf(
            "termora.split.layout.two-columns" to SplitPreset.TwoColumns,
            "termora.split.layout.three-columns" to SplitPreset.ThreeColumns,
            "termora.split.layout.two-rows" to SplitPreset.TwoRows,
            "termora.split.layout.grid-2x2" to SplitPreset.Grid2x2,
            "termora.split.layout.one-left-two-right" to SplitPreset.OneLeftTwoRight,
            "termora.split.layout.one-top-two-bottom" to SplitPreset.OneTopTwoBottom,
        )
        for ((key, preset) in presets) {
            menu.add(I18n.getString(key)).addActionListener {
                container.applyPreset(preset)
            }
        }
        return menu
    }

    private fun openSplitFromTopTab(tab: TerminalTab, target: OpenHostTarget, evt: EventObject) {
        setSelectedTerminalTab(tab)
        val host = (tab as? HostTerminalTab)?.host ?: Host(
            id = "local",
            name = I18n.getString("termora.find-everywhere.quick-command.local-terminal"),
            protocol = "Local",
        )
        actionManager.getAction(OpenHostAction.OPEN_HOST)
            ?.actionPerformed(OpenHostActionEvent(this, host, evt, target = target))
    }


    private fun addTab(index: Int, tab: TerminalTab, selected: Boolean) {
        val c = tab.getJComponent()
        val title = (c.getClientProperty(titleProperty) ?: tab.getTitle()).toString()
        val prevSelected = getSelectedTerminalTab()

        isMutatingTabs = true
        try {
            tabbedPane.insertTab(title, tab.getIcon(), c, StringUtils.EMPTY, index)
            refreshTabBackground(index, tab)

            // 设置标题
            c.putClientProperty(titleProperty, title)
            // 监听 icons 变化
            tab.addPropertyChangeListener(iconListener)

            tabs.add(index, tab)
            tabbedPane.setTabClosable(index, tab.canClose())
            Disposer.register(this, tab)
        } finally {
            isMutatingTabs = false
        }

        if (selected || prevSelected == null) {
            if (tabbedPane.selectedIndex != index) {
                tabbedPane.selectedIndex = index
            } else {
                if (prevSelected != null && prevSelected != tab) {
                    prevSelected.onLostFocus()
                }
                c.requestFocusInWindow()
                tab.onGrabFocus()
            }
        }
    }

    override fun refreshTerminalTabs() {
        val count = min(tabbedPane.tabCount, tabs.size)
        for (i in 0 until count) {
            val tab = tabs[i]
            tabbedPane.setTabClosable(i, tab.canClose())
            refreshTabBackground(i, tab)
            if (tab is SplitContainerTab) {
                tab.refreshPanes()
            }
        }
    }

    private fun refreshTabBackground(index: Int, tab: TerminalTab) {
        val host = if (tab is HostTerminalTab) {
            HostManager.getInstance().getHost(tab.host.id) ?: tab.host
        } else {
            null
        }
        val background = host?.let {
            HostTabColor.resolve(it.options.color, tabbedPane.background)
        } ?: tabbedPane.background
        tabbedPane.setBackgroundAt(index, background)
    }

    override fun indexOfTerminalTab(tab: TerminalTab): Int {
        return tabbedPane.indexOfComponent(tab.getJComponent())
    }

    internal fun broadcastTargetName(target: TerminalTab): String {
        for ((index, tab) in tabs.withIndex()) {
            if (tab === target) return "#${index + 1} ${tabbedPane.getTitleAt(index)}"
            if (tab is SplitContainerTab) {
                val id = tab.getPaneId(target) ?: continue
                val pane = tab.getTabs().indexOf(target) + 1
                return "#${index + 1}.$pane ${tab.getPaneTitle(id)}"
            }
        }
        return target.getTitle()
    }

    private inner class SwitchFindEverywhereResult(
        private val title: String,
        private val icon: Icon?,
        private val c: Component,
        private val targetTab: TerminalTab? = null,
    ) : FindEverywhereResult {

        override fun actionPerformed(e: ActionEvent) {
            if (targetTab != null) {
                setSelectedTerminalTab(targetTab)
            } else {
                tabbedPane.selectedComponent = c
            }
        }

        override fun getIcon(isSelected: Boolean): Icon {
            if (isSelected) {
                if (!FlatLaf.isLafDark()) {
                    if (icon is DynamicIcon) {
                        return icon.dark
                    }
                }
            }
            return icon ?: super.getIcon(isSelected)
        }

        override fun toString(): String {
            return title
        }
    }

    override fun paint(g: Graphics) {
        super.paint(g)
    }

    private val border = BorderFactory.createMatteBorder(1, 0, 0, 0, DynamicColor.BorderColor)
    private val banner = BannerPanel(fontSize = 13).apply {
        foreground = UIManager.getColor("textInactiveText")
    }

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)

        if (layout == TermoraLayout.Fence) {
            if (g is Graphics2D) {
                if (tabbedPane.tabCount < 1) {
                    border.paintBorder(this, g, 0, tabbedPane.tabHeight, width, tabbedPane.tabHeight)
                    banner.setBounds(0, 0, width, height)
                    g.save()
                    g.translate(0, 180)
                    banner.paintComponent(g)
                    g.restore()
                }
            }
        }
    }


    override fun dispose() {
    }

    override fun addTerminalTab(tab: TerminalTab, selected: Boolean) {
        addTab(tabs.size, tab, selected)
    }

    override fun addTerminalTab(index: Int, tab: TerminalTab, selected: Boolean) {
        addTab(index, tab, selected)
    }

    override fun getSelectedTerminalTab(): TerminalTab? {
        val index = tabbedPane.selectedIndex
        if (index !in tabs.indices) {
            return null
        }

        return tabs[index]
    }

    override fun getTerminalTabs(): List<TerminalTab> {
        return tabs
    }

    override fun getActiveTerminalTab(): TerminalTab? {
        val selected = getSelectedTerminalTab() ?: return null
        if (selected is SplitContainerTab) {
            return selected.getActiveTab() ?: selected
        }
        return selected
    }

    override fun getAllTerminalTabs(): List<TerminalTab> {
        return tabs.flatMap { tab ->
            if (tab is SplitContainerTab) tab.getTabs() else listOf(tab)
        }
    }

    override fun replaceTerminalTab(oldTab: TerminalTab, newTab: TerminalTab): Boolean {
        val index = tabs.indexOf(oldTab)
        if (index >= 0) {
            val wasSelected = tabbedPane.selectedIndex == index
            addTerminalTab(index, newTab, wasSelected)
            closeTerminalTab(oldTab, disposable = true, reconnect = true)
            return true
        }
        for (tab in tabs) {
            if (tab is SplitContainerTab && tab.replaceTab(oldTab, newTab)) {
                return true
            }
        }
        return false
    }

    fun createWorkspaceTab(
        initialTabs: List<TerminalTab> = emptyList(),
        selected: Boolean = true,
    ): SplitContainerTab {
        val container = SplitContainerTab(windowScope)
        for ((index, tab) in initialTabs.withIndex()) {
            container.addTab(tab, direction = SplitDirection.Horizontal, focus = index == 0)
        }
        addTerminalTab(container, selected)
        return container
    }

    fun detachTabWithoutDispose(tab: TerminalTab): Boolean {
        val index = tabs.indexOf(tab)
        if (index < 0) return false

        val wasSelected = tabbedPane.selectedIndex == index
        if (wasSelected) {
            tab.onLostFocus()
        }
        tab.removePropertyChangeListener(iconListener)

        isMutatingTabs = true
        try {
            tabbedPane.removeTabAt(index)
            tabs.removeAt(index)
        } finally {
            isMutatingTabs = false
        }

        if (wasSelected && tabbedPane.tabCount > 0 && tabbedPane.selectedIndex in tabs.indices) {
            tabbedPane.getComponentAt(tabbedPane.selectedIndex)?.requestFocusInWindow()
            tabs[tabbedPane.selectedIndex].onGrabFocus()
        }
        return true
    }

    fun wrapInWorkspace(tab: TerminalTab): SplitContainerTab? {
        if (!SplitSupport.canSplit(tab)) return null
        val index = tabs.indexOf(tab)
        if (index < 0) return null
        if (!detachTabWithoutDispose(tab)) return null

        val container = SplitContainerTab(windowScope)
        container.addTab(tab, direction = SplitDirection.Horizontal, focus = true)
        addTerminalTab(index, container, true)
        return container
    }

    fun splitTab(
        targetTab: TerminalTab,
        newTab: TerminalTab,
        direction: SplitDirection = SplitDirection.Horizontal,
        placeNewFirst: Boolean = false,
    ): SplitContainerTab? {
        if (!SplitSupport.canSplit(newTab)) return null

        for (candidate in tabs) {
            if (candidate is SplitContainerTab && candidate.containsTab(targetTab)) {
                candidate.addTab(newTab, candidate.getPaneId(targetTab), direction, placeNewFirst, focus = true)
                setSelectedTerminalTab(candidate)
                return candidate
            }
        }

        if (targetTab is SplitContainerTab) {
            targetTab.addTab(newTab, targetTab.getActivePaneId(), direction, placeNewFirst, focus = true)
            setSelectedTerminalTab(targetTab)
            return targetTab
        }

        val container = wrapInWorkspace(targetTab) ?: return null
        container.addTab(
            newTab,
            container.getPaneId(targetTab) ?: container.getActivePaneId(),
            direction,
            placeNewFirst,
            focus = true,
        )
        return container
    }

    override fun setSelectedTerminalTab(tab: TerminalTab) {
        for (index in tabs.indices) {
            val candidate = tabs[index]
            if (candidate == tab) {
                tabbedPane.selectedIndex = index
                return
            }
            if (candidate is SplitContainerTab && candidate.containsTab(tab)) {
                tabbedPane.selectedIndex = index
                candidate.focusTab(tab)
                return
            }
        }
    }

    override fun closeTerminalTab(tab: TerminalTab, disposable: Boolean, reconnect: Boolean) {
        for (i in tabs.indices) {
            val candidate = tabs[i]
            if (candidate == tab) {
                removeTabAt(i, disposable, reconnect)
                return
            }
            if (candidate is SplitContainerTab && candidate.containsTab(tab)) {
                candidate.closePane(tab, disposable, reconnect)
                return
            }
        }
    }

    override fun <T : Any> getData(dataKey: DataKey<T>): T? {
        if (dataKey == DataProviders.TerminalTab) {
            dataProviderSupport.removeData(dataKey)
            getActiveTerminalTab()?.let {
                dataProviderSupport.addData(dataKey, it)
            }
        }
        return dataProviderSupport.getData(dataKey)
    }


}
