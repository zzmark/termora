package app.termora.split

import app.termora.ApplicationScope
import app.termora.Disposable
import app.termora.Disposer
import app.termora.DynamicColor
import app.termora.GlassPaneExtension
import app.termora.MyTabbedPane
import app.termora.TerminalTab
import app.termora.TerminalTabbed
import app.termora.TermoraFrame
import app.termora.TermoraFrameManager
import app.termora.actions.AnActionEvent
import app.termora.actions.DataProviders
import app.termora.plugin.internal.extension.DynamicExtensionHandler
import org.apache.commons.lang3.StringUtils
import java.awt.AWTEvent
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.Frame
import java.awt.KeyEventDispatcher
import java.awt.KeyboardFocusManager
import java.awt.Point
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.Toolkit
import java.awt.Window
import java.awt.event.AWTEventListener
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import java.util.EventObject
import javax.swing.AbstractButton
import javax.swing.BorderFactory
import javax.swing.ImageIcon
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JToolBar
import javax.swing.JWindow
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.UIManager
import kotlin.math.abs

internal sealed class DropTarget {
    open val frame: TermoraFrame? get() = null

    data class TopTabBarTarget(
        override val frame: TermoraFrame,
        val tabbed: TerminalTabbed,
        val insertIndex: Int,
        val indicatorScreenRect: Rectangle,
    ) : DropTarget()

    data class WorkspaceTabTarget(
        override val frame: TermoraFrame,
        val tabbed: TerminalTabbed,
        val container: SplitContainerTab,
        val tabScreenRect: Rectangle,
    ) : DropTarget()

    data class SplitPaneTarget(
        override val frame: TermoraFrame,
        val container: SplitContainerTab,
        val paneId: String?,
        val zone: DockZone,
        val regionScreenRect: Rectangle,
        val isSwap: Boolean = false,
    ) : DropTarget()

    data class ConvertTabToSplitTarget(
        override val frame: TermoraFrame,
        val tabbed: TerminalTabbed,
        val existingTab: TerminalTab,
        val zone: DockZone,
        val regionScreenRect: Rectangle,
    ) : DropTarget()

    data class NewWindowTarget(
        val screenPoint: Point,
    ) : DropTarget()
}

/**
 * Unified drag-and-drop coordinator across top-level tabs, workspace tabs,
 * split pane headers, and [TermoraFrame] windows.
 */
class TabDragManager private constructor() : Disposable {

    companion object {
        private const val DRAG_THRESHOLD_PX = 5
        private const val WORKSPACE_HOVER_SELECT_DELAY_MS = 300
        private const val INSTALLED_CLIENT_KEY = "TabDragManager.installed"
        private const val PANE_DRAG_SPEC_KEY = "TabDragManager.paneDragSpec"

        fun getInstance(): TabDragManager {
            return ApplicationScope.forApplicationScope().getOrCreate(TabDragManager::class) { TabDragManager() }
        }
    }

    private sealed class DragSource {
        abstract val tab: TerminalTab
        abstract val sourceFrame: TermoraFrame?
        abstract val sourceTabbed: TerminalTabbed
        abstract val sourceComponent: Component

        class TopTab(
            override val sourceFrame: TermoraFrame?,
            override val sourceTabbed: TerminalTabbed,
            val tabbedPane: MyTabbedPane,
            val tabIndex: Int,
            override val tab: TerminalTab,
        ) : DragSource() {
            override val sourceComponent: Component get() = tabbedPane
        }

        class SplitPane(
            override val sourceFrame: TermoraFrame?,
            override val sourceTabbed: TerminalTabbed,
            val container: SplitContainerTab,
            val paneId: String,
            override val tab: TerminalTab,
            override val sourceComponent: Component,
        ) : DragSource()
    }

    private class DragSession(
        val source: DragSource,
        val previewWindow: JWindow,
    ) {
        var activeTarget: DropTarget? = null
        var hoverTabbed: TerminalTabbed? = null
        var hoverWorkspaceTab: SplitContainerTab? = null
        var hoverTimer: Timer? = null
    }

    private class PaneDragSpec(
        val dragHandle: JComponent,
        val containerProvider: () -> SplitContainerTab,
        val paneIdProvider: () -> String,
        val tabProvider: () -> TerminalTab,
    )

    private class PendingPaneDrag(
        val spec: PaneDragSpec,
        val pressedScreenPoint: Point,
    )

    private var activeSession: DragSession? = null
    private var pendingPaneDrag: PendingPaneDrag? = null
    private var paneAwtListenerInstalled = false

    private val keyDispatcher = KeyEventDispatcher { e ->
        if (activeSession != null && e.id == KeyEvent.KEY_PRESSED && e.keyCode == KeyEvent.VK_ESCAPE) {
            cancelDrag()
            true
        } else {
            false
        }
    }

    // Handles child components inside drag handles (e.g., tooltip JLabels) and mid-drag tab switches
    private val awtPaneMouseListener = AWTEventListener { event ->
        if (event !is MouseEvent) return@AWTEventListener
        when (event.id) {
            MouseEvent.MOUSE_PRESSED -> {
                if (!SwingUtilities.isLeftMouseButton(event) || event.isPopupTrigger || event.clickCount > 1 || isDragging()) {
                    pendingPaneDrag = null
                    return@AWTEventListener
                }
                val src = event.component ?: return@AWTEventListener
                val window = (src as? Window) ?: SwingUtilities.getWindowAncestor(src)
                if (window !is TermoraFrame || window === activeSession?.previewWindow) {
                    return@AWTEventListener
                }
                val deepest = if (src is Container) {
                    SwingUtilities.getDeepestComponentAt(src, event.x, event.y) ?: src
                } else {
                    src
                }
                val spec = findPaneDragSpec(deepest) ?: return@AWTEventListener
                pendingPaneDrag = PendingPaneDrag(spec, Point(event.locationOnScreen))
            }

            MouseEvent.MOUSE_DRAGGED -> {
                if (isDragging()) return@AWTEventListener
                val pending = pendingPaneDrag ?: return@AWTEventListener
                if (exceedsDragThreshold(pending.pressedScreenPoint, event.locationOnScreen)) {
                    pendingPaneDrag = null
                    startPaneDrag(
                        dragHandle = pending.spec.dragHandle,
                        container = pending.spec.containerProvider(),
                        paneId = pending.spec.paneIdProvider(),
                        tab = pending.spec.tabProvider(),
                        screenPoint = event.locationOnScreen,
                    )
                }
            }

            MouseEvent.MOUSE_RELEASED -> {
                pendingPaneDrag = null
            }
        }
    }

    // Fallback when child component swallows events or source component hides mid-drag
    private val awtDragFallbackListener = AWTEventListener { event ->
        val session = activeSession ?: return@AWTEventListener
        if (event !is MouseEvent) return@AWTEventListener
        when (event.id) {
            MouseEvent.MOUSE_DRAGGED -> {
                updateDrag(event.locationOnScreen)
            }

            MouseEvent.MOUSE_RELEASED -> {
                if (SwingUtilities.isLeftMouseButton(event)) {
                    val point = Point(event.locationOnScreen)
                    SwingUtilities.invokeLater {
                        if (activeSession === session) {
                            finishDrag(point)
                        }
                    }
                }
            }
        }
    }

    init {
        Disposer.register(
            this,
            DynamicExtensionHandler.getInstance().register(
                GlassPaneExtension::class.java,
                SplitDropOverlay(this),
            ),
        )
    }

    internal fun installTopTabDrag(tabbedPane: MyTabbedPane) {
        if (tabbedPane.getClientProperty(INSTALLED_CLIENT_KEY) == true) return
        tabbedPane.putClientProperty(INSTALLED_CLIENT_KEY, true)

        val adapter = object : MouseAdapter() {
            private var pressedIndex = -1
            private var pressedScreenPoint: Point? = null

            override fun mousePressed(e: MouseEvent) {
                if (!SwingUtilities.isLeftMouseButton(e) || e.isPopupTrigger || isDragging()) {
                    resetPending()
                    return
                }
                val deepest = SwingUtilities.getDeepestComponentAt(tabbedPane, e.x, e.y)
                if (deepest is AbstractButton) {
                    resetPending()
                    return
                }
                val index = tabbedPane.indexAtLocation(e.x, e.y)
                if (index < 0 || !tabbedPane.isTabClosable(index)) {
                    resetPending()
                    return
                }
                pressedIndex = index
                pressedScreenPoint = Point(e.locationOnScreen)
            }

            override fun mouseDragged(e: MouseEvent) {
                val session = activeSession
                if (session != null && session.source.sourceComponent === tabbedPane) {
                    updateDrag(e.locationOnScreen)
                    return
                }
                val startPoint = pressedScreenPoint ?: return
                if (pressedIndex < 0 || isDragging()) return
                if (exceedsDragThreshold(startPoint, e.locationOnScreen)) {
                    val index = pressedIndex
                    resetPending()
                    startTopTabDrag(tabbedPane, index, e.locationOnScreen)
                }
            }

            override fun mouseReleased(e: MouseEvent) {
                resetPending()
                val session = activeSession
                if (session != null && session.source.sourceComponent === tabbedPane) {
                    finishDrag(e.locationOnScreen)
                }
            }

            private fun resetPending() {
                pressedIndex = -1
                pressedScreenPoint = null
            }
        }

        tabbedPane.addMouseListener(adapter)
        tabbedPane.addMouseMotionListener(adapter)
    }

    fun installPaneHeaderDrag(
        dragHandle: JComponent,
        containerProvider: () -> SplitContainerTab,
        paneIdProvider: () -> String,
        tabProvider: () -> TerminalTab,
    ) {
        if (dragHandle.getClientProperty(INSTALLED_CLIENT_KEY) == true) return
        dragHandle.putClientProperty(INSTALLED_CLIENT_KEY, true)
        dragHandle.putClientProperty(
            PANE_DRAG_SPEC_KEY,
            PaneDragSpec(dragHandle, containerProvider, paneIdProvider, tabProvider),
        )
        ensurePaneAwtListenerInstalled()

        val adapter = object : MouseAdapter() {
            private var pending = false
            private var pressedScreenPoint: Point? = null

            override fun mousePressed(e: MouseEvent) {
                if (!SwingUtilities.isLeftMouseButton(e) || e.isPopupTrigger || e.clickCount > 1 || isDragging()) {
                    resetPending()
                    return
                }
                val deepest = SwingUtilities.getDeepestComponentAt(dragHandle, e.x, e.y)
                if (deepest is AbstractButton || deepest is JToolBar) {
                    resetPending()
                    return
                }
                pending = true
                pressedScreenPoint = Point(e.locationOnScreen)
            }

            override fun mouseDragged(e: MouseEvent) {
                val session = activeSession
                if (session != null && session.source.sourceComponent === dragHandle) {
                    resetPending()
                    updateDrag(e.locationOnScreen)
                    return
                }
                val startPoint = pressedScreenPoint ?: return
                if (!pending || isDragging()) {
                    resetPending()
                    return
                }
                if (exceedsDragThreshold(startPoint, e.locationOnScreen)) {
                    resetPending()
                    startPaneDrag(
                        dragHandle = dragHandle,
                        container = containerProvider(),
                        paneId = paneIdProvider(),
                        tab = tabProvider(),
                        screenPoint = e.locationOnScreen,
                    )
                }
            }

            override fun mouseReleased(e: MouseEvent) {
                resetPending()
                val session = activeSession
                if (session != null && session.source.sourceComponent === dragHandle) {
                    finishDrag(e.locationOnScreen)
                }
            }

            private fun resetPending() {
                pending = false
                pressedScreenPoint = null
            }
        }

        dragHandle.addMouseListener(adapter)
        dragHandle.addMouseMotionListener(adapter)
    }

    fun isDragging(): Boolean = activeSession != null

    internal fun getActiveTarget(): DropTarget? = activeSession?.activeTarget

    internal fun findNextSplittableTab(tabbed: TerminalTabbed, sourceTab: TerminalTab): TerminalTab? {
        val tabs = tabbed.getTerminalTabs()
        val sourceIndex = tabs.indexOf(sourceTab)
        if (sourceIndex < 0) return null
        for (i in (sourceIndex + 1) until tabs.size) {
            val candidate = tabs[i]
            if (candidate !== sourceTab && SplitSupport.canSplit(candidate)) {
                return candidate
            }
        }
        for (i in (sourceIndex - 1) downTo 0) {
            val candidate = tabs[i]
            if (candidate !== sourceTab && SplitSupport.canSplit(candidate)) {
                return candidate
            }
        }
        return null
    }

    internal fun computeEdgeDockZone(rect: Rectangle, screenPoint: Point): DockZone? {
        if (!rect.contains(screenPoint)) return null
        val zone = computeDockZone(rect, screenPoint, allowCenterSwap = true)
        return if (zone == DockZone.Center) null else zone
    }

    internal fun hitTestTopTabInContentArea(
        frame: TermoraFrame,
        tabbed: TerminalTabbed,
        tabbedPane: MyTabbedPane,
        tabIndex: Int,
        screenPoint: Point,
    ): DropTarget? {
        val tab = tabbed.getTerminalTabs().getOrNull(tabIndex) ?: return null
        val source = DragSource.TopTab(
            sourceFrame = frame,
            sourceTabbed = tabbed,
            tabbedPane = tabbedPane,
            tabIndex = tabIndex,
            tab = tab,
        )
        return hitTestContentArea(source, frame, tabbed, tabbedPane, screenPoint)
    }

    internal fun commitTopTabDrop(
        frame: TermoraFrame,
        tabbed: TerminalTabbed,
        tabbedPane: MyTabbedPane,
        tabIndex: Int,
        target: DropTarget,
    ) {
        val tab = tabbed.getTerminalTabs().getOrNull(tabIndex) ?: return
        val source = DragSource.TopTab(
            sourceFrame = frame,
            sourceTabbed = tabbed,
            tabbedPane = tabbedPane,
            tabIndex = tabIndex,
            tab = tab,
        )
        commitDrop(source, target)
    }

    override fun dispose() {
        pendingPaneDrag = null
        if (paneAwtListenerInstalled) {
            Toolkit.getDefaultToolkit().removeAWTEventListener(awtPaneMouseListener)
            paneAwtListenerInstalled = false
        }
        cancelDrag()
    }

    private fun ensurePaneAwtListenerInstalled() {
        if (paneAwtListenerInstalled) return
        paneAwtListenerInstalled = true
        Toolkit.getDefaultToolkit().addAWTEventListener(
            awtPaneMouseListener,
            AWTEvent.MOUSE_EVENT_MASK or AWTEvent.MOUSE_MOTION_EVENT_MASK,
        )
    }

    private fun findPaneDragSpec(component: Component?): PaneDragSpec? {
        var current = component
        while (current != null) {
            if (current is AbstractButton || current is JToolBar) {
                return null
            }
            if (current is JComponent) {
                val spec = current.getClientProperty(PANE_DRAG_SPEC_KEY) as? PaneDragSpec
                if (spec != null) return spec
            }
            current = current.parent
        }
        return null
    }

    private fun exceedsDragThreshold(start: Point, current: Point): Boolean {
        return abs(current.x - start.x) >= DRAG_THRESHOLD_PX ||
            abs(current.y - start.y) >= DRAG_THRESHOLD_PX
    }

    private fun startTopTabDrag(tabbedPane: MyTabbedPane, tabIndex: Int, screenPoint: Point) {
        if (isDragging()) return
        val tabbed = resolveTerminalTabbed(tabbedPane) ?: return
        val tabs = tabbed.getTerminalTabs()
        if (tabIndex !in tabs.indices) return
        val tab = tabs[tabIndex]
        if (!tabbedPane.isTabClosable(tabIndex) || !tab.canClose() || Disposer.isDisposed(tab)) return

        val frame = resolveTermoraFrame(tabbedPane)
        val source = DragSource.TopTab(
            sourceFrame = frame,
            sourceTabbed = tabbed,
            tabbedPane = tabbedPane,
            tabIndex = tabIndex,
            tab = tab,
        )
        val preview = createTopTabPreviewWindow(tabbedPane, tabIndex, tab, screenPoint)
        beginSession(source, preview, screenPoint)
    }

    private fun startPaneDrag(
        dragHandle: JComponent,
        container: SplitContainerTab,
        paneId: String,
        tab: TerminalTab,
        screenPoint: Point,
    ) {
        if (isDragging()) return
        if (Disposer.isDisposed(container) || Disposer.isDisposed(tab)) return
        if (!container.containsTab(tab) || container.getPaneId(tab) != paneId) return

        val tabbed = resolveTerminalTabbed(dragHandle)
            ?: resolveTerminalTabbed(container.getJComponent())
            ?: return
        val frame = resolveTermoraFrame(dragHandle) ?: resolveTermoraFrame(container.getJComponent())

        container.setDraggingPaneId(paneId)
        val source = DragSource.SplitPane(
            sourceFrame = frame,
            sourceTabbed = tabbed,
            container = container,
            paneId = paneId,
            tab = tab,
            sourceComponent = dragHandle,
        )
        val preview = createPanePreviewWindow(tab, screenPoint)
        beginSession(source, preview, screenPoint)
    }

    private fun beginSession(source: DragSource, previewWindow: JWindow, screenPoint: Point) {
        val session = DragSession(source, previewWindow)
        activeSession = session

        KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher(keyDispatcher)
        Toolkit.getDefaultToolkit().addAWTEventListener(
            awtDragFallbackListener,
            AWTEvent.MOUSE_EVENT_MASK or AWTEvent.MOUSE_MOTION_EVENT_MASK,
        )

        previewWindow.isVisible = true
        updateDrag(screenPoint)
    }

    private fun updateDrag(screenPoint: Point) {
        val session = activeSession ?: return
        if (isSourceDisposed(session.source)) {
            cancelDrag()
            return
        }

        session.previewWindow.setLocation(screenPoint.x + 12, screenPoint.y + 12)
        val newTarget = hitTest(session, screenPoint)
        setActiveTarget(session, newTarget)
    }

    private fun finishDrag(screenPoint: Point) {
        val session = activeSession ?: return
        if (isSourceDisposed(session.source)) {
            cancelDrag()
            return
        }

        val target = hitTest(session, screenPoint)
        setActiveTarget(session, target)
        cleanupSession(session)

        if (target != null) {
            commitDrop(session.source, target)
        }
    }

    private fun cancelDrag() {
        val session = activeSession ?: return
        cleanupSession(session)
    }

    private fun cleanupSession(session: DragSession) {
        activeSession = null
        cancelHoverTimer(session)

        val previousTarget = session.activeTarget
        session.activeTarget = null
        repaintGlassPane(previousTarget?.frame)

        if (session.source is DragSource.SplitPane && !Disposer.isDisposed(session.source.container)) {
            session.source.container.setDraggingPaneId(null)
        }

        KeyboardFocusManager.getCurrentKeyboardFocusManager().removeKeyEventDispatcher(keyDispatcher)
        Toolkit.getDefaultToolkit().removeAWTEventListener(awtDragFallbackListener)
        session.previewWindow.dispose()
    }

    private fun isSourceDisposed(source: DragSource): Boolean {
        if (Disposer.isDisposed(source.tab) || Disposer.isDisposed(source.sourceTabbed)) return true
        return source is DragSource.SplitPane && Disposer.isDisposed(source.container)
    }

    private fun setActiveTarget(session: DragSession, newTarget: DropTarget?) {
        val oldTarget = session.activeTarget
        if (oldTarget == newTarget) return
        session.activeTarget = newTarget

        val oldFrame = oldTarget?.frame
        val newFrame = newTarget?.frame
        repaintGlassPane(oldFrame)
        if (newFrame !== oldFrame) {
            repaintGlassPane(newFrame)
        }
    }

    private fun repaintGlassPane(frame: TermoraFrame?) {
        frame?.rootPane?.glassPane?.repaint()
    }

    private fun hitTest(session: DragSession, screenPoint: Point): DropTarget? {
        val source = session.source
        val targetFrame = findTargetFrame(session, screenPoint, source.sourceFrame)
            ?: run {
                cancelHoverTimer(session)
                return DropTarget.NewWindowTarget(Point(screenPoint))
            }

        val targetTabbed = targetFrame.getData(DataProviders.TerminalTabbed)
        val targetTabbedPane = targetFrame.getData(DataProviders.TabbedPane)
        if (targetTabbed == null || targetTabbedPane == null) {
            cancelHoverTimer(session)
            return null
        }

        val tabBarBounds = targetTabbedPane.getTabBarBoundsOnScreen()
        if (tabBarBounds != null && tabBarBounds.contains(screenPoint)) {
            return hitTestTabBar(session, targetFrame, targetTabbed, targetTabbedPane, tabBarBounds, screenPoint)
        }

        cancelHoverTimer(session)
        return hitTestContentArea(source, targetFrame, targetTabbed, targetTabbedPane, screenPoint)
    }

    private fun hitTestTabBar(
        session: DragSession,
        targetFrame: TermoraFrame,
        targetTabbed: TerminalTabbed,
        targetTabbedPane: MyTabbedPane,
        tabBarBounds: Rectangle,
        screenPoint: Point,
    ): DropTarget? {
        val source = session.source
        val idx = targetTabbedPane.indexAtScreenLocation(screenPoint)
        val hoveredTab = targetTabbed.getTerminalTabs().getOrNull(idx)
        val isOwnWorkspace = source is DragSource.SplitPane && source.container === hoveredTab

        if (SplitSupport.canSplit(source.tab) && hoveredTab is SplitContainerTab && !isOwnWorkspace) {
            scheduleWorkspaceAutoSelect(session, targetTabbed, hoveredTab)
            val tabRect = targetTabbedPane.getTabBoundsOnScreen(idx) ?: tabBarBounds
            return DropTarget.WorkspaceTabTarget(targetFrame, targetTabbed, hoveredTab, tabRect)
        }

        cancelHoverTimer(session)
        val (insertIndex, indicatorRect) = targetTabbedPane.computeInsertIndex(screenPoint)
        return indicatorRect?.let {
            DropTarget.TopTabBarTarget(targetFrame, targetTabbed, insertIndex, it)
        }
    }

    private fun hitTestContentArea(
        source: DragSource,
        targetFrame: TermoraFrame,
        targetTabbed: TerminalTabbed,
        targetTabbedPane: MyTabbedPane,
        screenPoint: Point,
    ): DropTarget? {
        val selectedTab = targetTabbed.getSelectedTerminalTab()
        val tabbedBounds = getComponentBoundsOnScreen(targetTabbed)

        if (selectedTab == null) {
            if (tabbedBounds != null && tabbedBounds.contains(screenPoint)) {
                val (_, indicatorRect) = targetTabbedPane.computeInsertIndex(screenPoint)
                return indicatorRect?.let {
                    DropTarget.TopTabBarTarget(targetFrame, targetTabbed, 0, it)
                }
            }
            return null
        }

        if (!SplitSupport.canSplit(source.tab)) {
            return null
        }

        if (selectedTab is SplitContainerTab) {
            if (selectedTab.isEmpty()) {
                val contentRect = selectedTab.getContentBoundsOnScreen()
                    ?: getComponentBoundsOnScreen(selectedTab.getJComponent())
                    ?: return null
                if (!contentRect.contains(screenPoint)) return null
                return DropTarget.SplitPaneTarget(
                    frame = targetFrame,
                    container = selectedTab,
                    paneId = null,
                    zone = DockZone.Center,
                    regionScreenRect = contentRect,
                    isSwap = false,
                )
            }

            val (paneId, paneRect) = selectedTab.findPaneAtScreenPoint(screenPoint) ?: return null
            val isSameContainer = source is DragSource.SplitPane && source.container === selectedTab
            if (isSameContainer && source.paneId == paneId) {
                return null
            }

            val zone = computeDockZone(paneRect, screenPoint, allowCenterSwap = isSameContainer)
            val isSwap = isSameContainer && zone == DockZone.Center
            val regionRect = if (isSwap) paneRect else computeHalfRect(paneRect, zone)
            return DropTarget.SplitPaneTarget(
                frame = targetFrame,
                container = selectedTab,
                paneId = paneId,
                zone = zone,
                regionScreenRect = regionRect,
                isSwap = isSwap,
            )
        }

        if (selectedTab !== source.tab && SplitSupport.canSplit(selectedTab)) {
            val contentRect = getComponentBoundsOnScreen(selectedTab.getJComponent()) ?: return null
            if (!contentRect.contains(screenPoint)) return null
            val zone = computeDockZone(contentRect, screenPoint, allowCenterSwap = false)
            val halfRect = computeHalfRect(contentRect, zone)
            return DropTarget.ConvertTabToSplitTarget(
                frame = targetFrame,
                tabbed = targetTabbed,
                existingTab = selectedTab,
                zone = zone,
                regionScreenRect = halfRect,
            )
        }

        if (source is DragSource.TopTab && targetTabbed === source.sourceTabbed && selectedTab === source.tab) {
            val companionTab = findNextSplittableTab(targetTabbed, source.tab) ?: return null
            val contentRect = getComponentBoundsOnScreen(selectedTab.getJComponent()) ?: return null
            val zone = computeEdgeDockZone(contentRect, screenPoint) ?: return null
            val halfRect = computeHalfRect(contentRect, zone)
            return DropTarget.ConvertTabToSplitTarget(
                frame = targetFrame,
                tabbed = targetTabbed,
                existingTab = companionTab,
                zone = zone,
                regionScreenRect = halfRect,
            )
        }

        return null
    }

    private fun scheduleWorkspaceAutoSelect(
        session: DragSession,
        targetTabbed: TerminalTabbed,
        workspaceTab: SplitContainerTab,
    ) {
        if (session.hoverTabbed === targetTabbed && session.hoverWorkspaceTab === workspaceTab) {
            return
        }
        cancelHoverTimer(session)
        session.hoverTabbed = targetTabbed
        session.hoverWorkspaceTab = workspaceTab

        if (targetTabbed.getSelectedTerminalTab() === workspaceTab) {
            return
        }

        val timer = Timer(WORKSPACE_HOVER_SELECT_DELAY_MS) {
            if (activeSession !== session) return@Timer
            if (session.hoverTabbed !== targetTabbed || session.hoverWorkspaceTab !== workspaceTab) return@Timer
            if (Disposer.isDisposed(targetTabbed) || Disposer.isDisposed(workspaceTab)) return@Timer
            if (targetTabbed.getTerminalTabs().contains(workspaceTab)) {
                targetTabbed.setSelectedTerminalTab(workspaceTab)
            }
        }
        timer.isRepeats = false
        session.hoverTimer = timer
        timer.start()
    }

    private fun cancelHoverTimer(session: DragSession) {
        session.hoverTimer?.stop()
        session.hoverTimer = null
        session.hoverTabbed = null
        session.hoverWorkspaceTab = null
    }

    private fun computeDockZone(rect: Rectangle, screenPoint: Point, allowCenterSwap: Boolean): DockZone {
        val rx = ((screenPoint.x - rect.x).toDouble() / rect.width.coerceAtLeast(1)).coerceIn(0.0, 1.0)
        val ry = ((screenPoint.y - rect.y).toDouble() / rect.height.coerceAtLeast(1)).coerceIn(0.0, 1.0)

        if (allowCenterSwap && rx in 0.30..0.70 && ry in 0.30..0.70) {
            return DockZone.Center
        }

        val dLeft = rx
        val dRight = 1.0 - rx
        val dTop = ry
        val dBottom = 1.0 - ry

        return when {
            dLeft <= dRight && dLeft <= dTop && dLeft <= dBottom -> DockZone.Left
            dRight <= dLeft && dRight <= dTop && dRight <= dBottom -> DockZone.Right
            dTop <= dLeft && dTop <= dRight && dTop <= dBottom -> DockZone.Top
            else -> DockZone.Bottom
        }
    }

    private fun computeHalfRect(rect: Rectangle, zone: DockZone): Rectangle {
        val halfW = (rect.width / 2).coerceAtLeast(1)
        val halfH = (rect.height / 2).coerceAtLeast(1)
        return when (zone) {
            DockZone.Left -> Rectangle(rect.x, rect.y, halfW, rect.height)
            DockZone.Right -> Rectangle(rect.x + rect.width - halfW, rect.y, halfW, rect.height)
            DockZone.Top -> Rectangle(rect.x, rect.y, rect.width, halfH)
            DockZone.Bottom -> Rectangle(rect.x, rect.y + rect.height - halfH, rect.width, halfH)
            DockZone.Center -> Rectangle(rect)
        }
    }

    private fun findTargetFrame(session: DragSession, screenPoint: Point, sourceFrame: TermoraFrame?): TermoraFrame? {
        if (sourceFrame != null && isFrameAtPoint(sourceFrame, screenPoint)) {
            return sourceFrame
        }
        val windows = Window.getWindows()
        for (i in windows.indices.reversed()) {
            val window = windows[i]
            if (window === session.previewWindow) continue
            if (window is TermoraFrame && isFrameAtPoint(window, screenPoint)) {
                return window
            }
        }
        return null
    }

    private fun isFrameAtPoint(frame: TermoraFrame, screenPoint: Point): Boolean {
        if (!frame.isVisible || !frame.isShowing) return false
        if ((frame.extendedState and Frame.ICONIFIED) != 0) return false
        if (!frame.bounds.contains(screenPoint)) return false
        val deepest = SwingUtilities.getDeepestComponentAt(
            frame,
            screenPoint.x - frame.x,
            screenPoint.y - frame.y,
        )
        return deepest != null
    }

    private fun commitDrop(source: DragSource, target: DropTarget) {
        if (isSourceDisposed(source)) return

        // 1. Same-container pane move/swap (does not detach or dispose container)
        if (source is DragSource.SplitPane &&
            target is DropTarget.SplitPaneTarget &&
            source.container === target.container &&
            target.paneId != null
        ) {
            if (!Disposer.isDisposed(target.container)) {
                target.container.movePane(source.paneId, target.paneId, target.zone)
                target.container.getPaneId(source.tab)?.let { target.container.focusPane(it) }
                focusAfterDrop(target.frame, source.tab.getJComponent())
            }
            return
        }

        // Validate target before mutating source so failed checks never orphan tabs
        if (!isTargetValid(source, target)) return

        // 2. Detach from source without disposing
        val draggedTab: TerminalTab = when (source) {
            is DragSource.TopTab -> {
                if (target is DropTarget.TopTabBarTarget && target.tabbed === source.sourceTabbed) {
                    val oldIndex = source.sourceTabbed.indexOfTerminalTab(source.tab)
                    if (oldIndex < 0) return
                    var adjustedIndex = target.insertIndex
                    if (oldIndex < adjustedIndex) {
                        adjustedIndex -= 1
                    }
                    val targetTabbedPane = target.frame.getData(DataProviders.TabbedPane)
                    val minIndex = minClosableIndex(targetTabbedPane)
                    val maxIndex = (target.tabbed.getTerminalTabs().size - 1).coerceAtLeast(minIndex)
                    val finalIndex = adjustedIndex.coerceIn(minIndex, maxIndex)
                    if (finalIndex == oldIndex) {
                        target.tabbed.setSelectedTerminalTab(source.tab)
                        focusAfterDrop(target.frame, focusTargetComponent(source.tab))
                        return
                    }
                    if (!source.sourceTabbed.detachTabWithoutDispose(source.tab)) return
                    target.tabbed.addTerminalTab(
                        finalIndex.coerceIn(minIndex, target.tabbed.getTerminalTabs().size),
                        source.tab,
                        true,
                    )
                    focusAfterDrop(target.frame, focusTargetComponent(source.tab))
                    return
                }
                if (!source.sourceTabbed.detachTabWithoutDispose(source.tab)) return
                source.tab
            }

            is DragSource.SplitPane -> {
                source.container.detachPane(source.paneId) ?: return
            }
        }

        // 3. Insert into target (reparents Disposer ownership)
        when (target) {
            is DropTarget.TopTabBarTarget -> {
                val targetTabbedPane = target.frame.getData(DataProviders.TabbedPane)
                val minIndex = minClosableIndex(targetTabbedPane)
                val insertIndex = target.insertIndex.coerceIn(minIndex, target.tabbed.getTerminalTabs().size)
                target.tabbed.addTerminalTab(insertIndex, draggedTab, true)
                focusAfterDrop(target.frame, focusTargetComponent(draggedTab))
            }

            is DropTarget.WorkspaceTabTarget -> {
                target.container.dockTab(draggedTab, target.container.getActivePaneId(), DockZone.Right, focus = true)
                target.tabbed.setSelectedTerminalTab(target.container)
                focusAfterDrop(target.frame, focusTargetComponent(draggedTab))
            }

            is DropTarget.SplitPaneTarget -> {
                target.container.dockTab(draggedTab, target.paneId, target.zone, focus = true)
                focusAfterDrop(target.frame, focusTargetComponent(draggedTab))
            }

            is DropTarget.ConvertTabToSplitTarget -> {
                val direction = when (target.zone) {
                    DockZone.Left, DockZone.Right -> SplitDirection.Horizontal
                    DockZone.Top, DockZone.Bottom, DockZone.Center -> SplitDirection.Vertical
                }
                val placeNewFirst = target.zone == DockZone.Left || target.zone == DockZone.Top
                val container = target.tabbed.splitTab(target.existingTab, draggedTab, direction, placeNewFirst)
                if (container == null) {
                    target.tabbed.addTerminalTab(draggedTab, true)
                }
                focusAfterDrop(target.frame, focusTargetComponent(draggedTab))
            }

            is DropTarget.NewWindowTarget -> {
                val newFrame = TermoraFrameManager.getInstance().createWindow()
                if ((newFrame.extendedState and Frame.MAXIMIZED_BOTH) != 0) {
                    newFrame.extendedState = Frame.NORMAL
                }
                newFrame.location = target.screenPoint
                val newTabbed = newFrame.getData(DataProviders.TerminalTabbed)
                newTabbed?.addTerminalTab(draggedTab, true)
                newFrame.isVisible = true
                focusAfterDrop(newFrame, focusTargetComponent(draggedTab))
            }
        }

        // 4. Close empty source workspace AFTER target owns draggedTab in Disposer
        if (source is DragSource.SplitPane && !Disposer.isDisposed(source.container) && source.container.isEmpty()) {
            source.sourceTabbed.closeTerminalTab(source.container, disposable = true, reconnect = true)
        }
    }

    private fun isTargetValid(source: DragSource, target: DropTarget): Boolean {
        return when (target) {
            is DropTarget.TopTabBarTarget -> !Disposer.isDisposed(target.tabbed)
            is DropTarget.WorkspaceTabTarget -> {
                !Disposer.isDisposed(target.tabbed) && !Disposer.isDisposed(target.container)
            }

            is DropTarget.SplitPaneTarget -> !Disposer.isDisposed(target.container)
            is DropTarget.ConvertTabToSplitTarget -> {
                !Disposer.isDisposed(target.tabbed) &&
                    source.tab !== target.existingTab &&
                    target.tabbed.indexOfTerminalTab(target.existingTab) >= 0
            }

            is DropTarget.NewWindowTarget -> true
        }
    }

    private fun minClosableIndex(tabbedPane: MyTabbedPane?): Int {
        return if (tabbedPane != null && tabbedPane.tabCount > 0 && !tabbedPane.isTabClosable(0)) 1 else 0
    }

    private fun focusTargetComponent(tab: TerminalTab): Component {
        return (tab as? SplitContainerTab)?.getActiveTab()?.getJComponent() ?: tab.getJComponent()
    }

    private fun focusAfterDrop(frame: TermoraFrame?, component: Component?) {
        SwingUtilities.invokeLater {
            if (frame != null && frame.isDisplayable) {
                if (!frame.isFocused) {
                    frame.toFront()
                    frame.requestFocus()
                }
            }
            val target = component?.let { findFocusableComponent(it) ?: it }
            target?.requestFocusInWindow()
        }
    }

    private fun findFocusableComponent(component: Component): Component? {
        if (component.isFocusable && component.isEnabled && component.isVisible) {
            return component
        }
        if (component is Container) {
            for (child in component.components) {
                findFocusableComponent(child)?.let { return it }
            }
        }
        return null
    }

    private fun createTopTabPreviewWindow(
        tabbedPane: MyTabbedPane,
        tabIndex: Int,
        tab: TerminalTab,
        screenPoint: Point,
    ): JWindow {
        val image = createTabSnapshot(tabbedPane, tabIndex) ?: return createPanePreviewWindow(tab, screenPoint)
        val preview = createBasePreviewWindow(screenPoint)
        preview.contentPane.add(JLabel(ImageIcon(image)), BorderLayout.CENTER)
        preview.size = Dimension(image.width, image.height)
        return preview
    }

    private fun createPanePreviewWindow(tab: TerminalTab, screenPoint: Point): JWindow {
        val preview = createBasePreviewWindow(screenPoint)
        val panel = JPanel(BorderLayout(6, 0))
        panel.border = BorderFactory.createCompoundBorder(
            BorderFactory.createLineBorder(DynamicColor.BorderColor, 1),
            BorderFactory.createEmptyBorder(5, 10, 5, 10),
        )
        panel.background = UIManager.getColor("TabbedPane.selectedBackground")
            ?: UIManager.getColor("Panel.background")

        val iconLabel = JLabel(tab.getIcon())
        val titleLabel = JLabel(tab.getTitle()).apply {
            val pref = preferredSize
            if (pref.width > 220) {
                preferredSize = Dimension(220, pref.height)
            }
        }
        panel.add(iconLabel, BorderLayout.WEST)
        panel.add(titleLabel, BorderLayout.CENTER)

        preview.contentPane.add(panel, BorderLayout.CENTER)
        preview.pack()
        return preview
    }

    private fun createBasePreviewWindow(screenPoint: Point): JWindow {
        val preview = JWindow(null as Window?)
        preview.focusableWindowState = false
        preview.isFocusable = false
        preview.isAlwaysOnTop = true
        preview.setLocation(screenPoint.x + 12, screenPoint.y + 12)
        runCatching { preview.opacity = 0.88f }
        return preview
    }

    private fun createTabSnapshot(tabbedPane: MyTabbedPane, index: Int): BufferedImage? {
        val tabBounds = runCatching { tabbedPane.getBoundsAt(index) }.getOrNull() ?: return null
        if (tabBounds.width <= 0 || tabBounds.height <= 0) return null
        val image = BufferedImage(tabBounds.width, tabBounds.height, BufferedImage.TYPE_INT_ARGB)
        val g2 = image.createGraphics()
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g2.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
        g2.translate(-tabBounds.x, -tabBounds.y)
        tabbedPane.paint(g2)
        g2.dispose()
        return image
    }

    private fun getComponentBoundsOnScreen(component: Component): Rectangle? {
        if (!component.isShowing || component.width <= 0 || component.height <= 0) return null
        val origin = runCatching { component.locationOnScreen }.getOrNull() ?: return null
        return Rectangle(origin.x, origin.y, component.width, component.height)
    }

    private fun resolveTerminalTabbed(component: Component): TerminalTabbed? {
        return AnActionEvent(component, StringUtils.EMPTY, EventObject(component))
            .getData(DataProviders.TerminalTabbed)
    }

    private fun resolveTermoraFrame(component: Component): TermoraFrame? {
        return AnActionEvent(component, StringUtils.EMPTY, EventObject(component))
            .getData(DataProviders.TermoraFrame)
            ?: (SwingUtilities.getWindowAncestor(component) as? TermoraFrame)
    }
}
