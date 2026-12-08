package app.termora

import app.termora.actions.AnActionEvent
import app.termora.actions.DataProviders
import app.termora.actions.SwitchTabAction
import app.termora.database.DatabaseManager
import app.termora.keymap.KeyShortcut
import app.termora.keymap.KeymapManager
import app.termora.split.TabDragManager
import com.formdev.flatlaf.extras.components.FlatTabbedPane
import com.formdev.flatlaf.ui.FlatTabbedPaneUI
import com.formdev.flatlaf.ui.FlatUIUtils
import org.apache.commons.lang3.StringUtils
import java.awt.*
import java.awt.event.*
import java.util.*
import javax.swing.*

internal class MyTabbedPane : FlatTabbedPane(), Disposable {

    private val terminalTabbedManager
        get() = AnActionEvent(this, StringUtils.EMPTY, EventObject(this))
            .getData(DataProviders.TerminalTabbedManager)
    private val owner
        get() = AnActionEvent(this, StringUtils.EMPTY, EventObject(this))
            .getData(DataProviders.TermoraFrame) as TermoraFrame
    private val keymap get() = KeymapManager.getInstance().getActiveKeymap()
    private val tabOrder get() = DatabaseManager.getInstance().appearance.tabOrder
    private val isScreen get() = TermoraLayout.Layout == TermoraLayout.Screen
    private var isSwitchTabMode = false
        set(value) {
            if (tabOrder == TabOrder.Always.name) {
                if (field.not()) {
                    field = true
                    repaint()
                }
                return
            } else if (tabOrder == TabOrder.Hide.name) {
                if (field) {
                    field = false
                    repaint()
                }
                return
            } else if (tabOrder == TabOrder.AsNeed.name) {
                if (field != value) {
                    field = value
                    repaint()
                }
            }
        }

    init {
        isFocusable = false

        styleMap = mapOf(
            "focusColor" to DynamicColor("TabbedPane.background"),
            "hoverColor" to DynamicColor("TabbedPane.background"),
        )

        initEvents()
    }

    private fun initEvents() {
        TabDragManager.getInstance().installTopTabDrag(this)

        val awtEventListener = MyAWTEventListener()
        toolkit.addAWTEventListener(awtEventListener, AWTEvent.KEY_EVENT_MASK or AWTEvent.WINDOW_EVENT_MASK)

        Disposer.register(this, object : Disposable {
            override fun dispose() {
                toolkit.removeAWTEventListener(awtEventListener)
            }
        })

    }

    override fun processMouseEvent(e: MouseEvent) {
        // Shift + Click ===> close tab
        if (e.id == MouseEvent.MOUSE_CLICKED && SwingUtilities.isLeftMouseButton(e) && isShiftPressedOnly(e.modifiersEx)) {
            val index = indexAtLocation(e.x, e.y)
            if (index >= 0) {
                tabCloseCallback?.accept(this, index)
                return
            }
        } else if (e.id == MouseEvent.MOUSE_PRESSED && isShiftPressedOnly(e.modifiersEx)) {
            val index = indexAtLocation(e.x, e.y)
            if (index >= 0) {
                return
            }
        }
        super.processMouseEvent(e)
    }

    private fun isShiftPressedOnly(modifiersEx: Int): Boolean {
        return (modifiersEx and InputEvent.ALT_DOWN_MASK) == 0
                && (modifiersEx and InputEvent.ALT_GRAPH_DOWN_MASK) == 0
                && (modifiersEx and InputEvent.CTRL_DOWN_MASK) == 0
                && (modifiersEx and InputEvent.SHIFT_DOWN_MASK) != 0
    }

    override fun setSelectedIndex(index: Int) {
        val oldIndex = selectedIndex
        super.setSelectedIndex(index)
        firePropertyChange("selectedIndex", oldIndex, index)
    }

    override fun updateUI() {
        super.updateUI()
        setUI(MyMyTabbedPaneUI())
        SwingUtilities.invokeLater { terminalTabbedManager?.refreshTerminalTabs() }
    }

    private inner class MyAWTEventListener : AWTEventListener {
        override fun eventDispatched(event: AWTEvent) {
            if (event is KeyEvent) {
                if (isSwitchTabMode) isSwitchTabMode = false
                val shortcuts = keymap.getShortcut(SwitchTabAction.SWITCH_TAB)
                if (shortcuts.isEmpty()) return
                val shortcut = shortcuts.first() as KeyShortcut
                val modifiers = KeyStroke.getKeyStroke(event.keyCode, event.modifiersEx).modifiers
                if (shortcut.keyStroke.modifiers != modifiers) return
                if (SwingUtilities.getWindowAncestor(event.component) != owner) return
                if (isSwitchTabMode.not()) isSwitchTabMode = true
            } else if (event is WindowEvent) {
                if (event.id == WindowEvent.WINDOW_LOST_FOCUS || event.id == WindowEvent.WINDOW_DEACTIVATED) {
                    if (isSwitchTabMode) isSwitchTabMode = false
                } else if (event.id == WindowEvent.WINDOW_GAINED_FOCUS || event.id == WindowEvent.WINDOW_ACTIVATED) {
                    // 触发一次刷新
                    isSwitchTabMode = isSwitchTabMode
                }
            }
        }
    }

    private fun getComponentBoundsInSelf(comp: Component?): Rectangle? {
        if (comp == null || !comp.isVisible || comp.width <= 0 || comp.height <= 0) return null
        val parent = comp.parent ?: return null
        if (!SwingUtilities.isDescendingFrom(comp, this)) return null
        return SwingUtilities.convertRectangle(parent, comp.bounds, this)
    }

    internal fun getTabBarBoundsOnScreen(): Rectangle? {
        if (!isShowing || width <= 0 || height <= 0) return null
        val origin = runCatching { locationOnScreen }.getOrNull() ?: return null
        var bottom = 0
        for (i in 0 until tabCount) {
            val bounds = runCatching { getBoundsAt(i) }.getOrNull() ?: continue
            if (bounds.width > 0 && bounds.height > 0) {
                bottom = bounds.y + bounds.height
                break
            }
        }
        if (bottom <= 0) {
            val topInset = tabAreaInsets?.top ?: 0
            val fallbackHeight = maxOf(tabHeight, UIManager.getInt("TabbedPane.tabHeight"), 28)
            bottom = topInset + fallbackHeight
        }
        bottom = bottom.coerceAtMost(height)
        if (bottom <= 0) return null
        return Rectangle(origin.x, origin.y, width, bottom)
    }

    internal fun getTabBoundsOnScreen(index: Int): Rectangle? {
        if (!isShowing || index !in 0 until tabCount) return null
        val origin = runCatching { locationOnScreen }.getOrNull() ?: return null
        val bounds = runCatching { getBoundsAt(index) }.getOrNull() ?: return null
        if (bounds.width <= 0 || bounds.height <= 0) return null

        val minX = getComponentBoundsInSelf(leadingComponent)?.let { it.x + it.width } ?: 0
        val maxX = getComponentBoundsInSelf(trailingComponent)?.x ?: width
        val visibleRect = Rectangle(minX, 0, (maxX - minX).coerceAtLeast(0), height)
        val clipped = bounds.intersection(visibleRect)
        if (clipped.width <= 0 || clipped.height <= 0) return null
        return Rectangle(origin.x + clipped.x, origin.y + clipped.y, clipped.width, clipped.height)
    }

    internal fun indexAtScreenLocation(screenPoint: Point): Int {
        if (!isShowing || tabCount <= 0) return -1
        val localPoint = Point(screenPoint)
        try {
            SwingUtilities.convertPointFromScreen(localPoint, this)
        } catch (_: IllegalComponentStateException) {
            return -1
        }
        if (localPoint.x < 0 || localPoint.y < 0 || localPoint.x >= width || localPoint.y >= height) {
            return -1
        }
        val trailingBounds = getComponentBoundsInSelf(trailingComponent)
        if (trailingBounds != null && trailingBounds.contains(localPoint)) {
            return -1
        }
        val leadingBounds = getComponentBoundsInSelf(leadingComponent)
        if (leadingBounds != null && leadingBounds.contains(localPoint)) {
            return -1
        }
        val index = try {
            indexAtLocation(localPoint.x, localPoint.y)
        } catch (_: Exception) {
            -1
        }
        if (index !in 0 until tabCount) return -1
        val bounds = runCatching { getBoundsAt(index) }.getOrNull() ?: return -1
        return if (bounds.contains(localPoint)) index else -1
    }

    internal fun computeInsertIndex(screenPoint: Point): Pair<Int, Rectangle?> {
        if (!isShowing) return 0 to null
        val origin = runCatching { locationOnScreen }.getOrNull() ?: return 0 to null
        val localPoint = Point(screenPoint.x - origin.x, screenPoint.y - origin.y)
        val minIndex = if (tabCount > 0 && !isTabClosable(0)) 1 else 0
        val minX = getComponentBoundsInSelf(leadingComponent)?.let { it.x + it.width }
            ?: (tabAreaInsets?.left ?: 0)
        val maxX = maxOf(
            minX,
            getComponentBoundsInSelf(trailingComponent)?.x?.minus(2) ?: (width - 2),
        )

        if (tabCount == 0) {
            val topY = (tabAreaInsets?.top ?: 0) + 3
            val h = (maxOf(tabHeight, UIManager.getInt("TabbedPane.tabHeight"), 24) - 6).coerceAtLeast(12)
            return 0 to Rectangle(origin.x + minX, origin.y + topY, 2, h)
        }

        var insertIndex = minIndex
        var indicatorX: Int? = null
        var indicatorY = (tabAreaInsets?.top ?: 0) + 3
        var indicatorH = (maxOf(tabHeight, UIManager.getInt("TabbedPane.tabHeight"), 24) - 6).coerceAtLeast(12)
        var capturedVertical = false
        var lastBounds: Rectangle? = null
        var found = false

        for (i in 0 until tabCount) {
            val bounds = runCatching { getBoundsAt(i) }.getOrNull()
            if (bounds == null || bounds.width <= 0 || bounds.height <= 0) continue
            if (!capturedVertical) {
                capturedVertical = true
                indicatorY = bounds.y + 3
                indicatorH = (bounds.height - 6).coerceAtLeast(12)
            }
            lastBounds = bounds
            if (i < minIndex) continue

            val midX = bounds.x + bounds.width / 2
            if (localPoint.x < midX) {
                insertIndex = i
                indicatorX = bounds.x
                found = true
                break
            }
        }

        if (!found) {
            insertIndex = tabCount.coerceAtLeast(minIndex)
            indicatorX = lastBounds?.let { it.x + it.width } ?: minX
        }

        val clampedX = (indicatorX ?: minX).coerceIn(minX.coerceAtMost(maxX), maxOf(minX, maxX))
        return insertIndex to Rectangle(origin.x + clampedX - 1, origin.y + indicatorY, 2, indicatorH)
    }

    private inner class MyMyTabbedPaneUI : FlatTabbedPaneUI() {
        override fun getTabBackground(tabPlacement: Int, tabIndex: Int, isSelected: Boolean): Color {
            val tabBackground = tabPane.getBackgroundAt(tabIndex)
            if (tabBackground == tabPane.background) {
                return super.getTabBackground(tabPlacement, tabIndex, isSelected)
            }

            val stateBackground = when {
                hoverColor != null && rolloverTab == tabIndex -> hoverColor
                focusColor != null && isSelected && FlatUIUtils.isPermanentFocusOwner(tabPane) -> focusColor
                selectedBackground != null && isSelected -> selectedBackground
                else -> null
            } ?: return tabBackground

            return HostTabColor.blend(
                tabBackground,
                FlatUIUtils.deriveColor(stateBackground, tabPane.background),
                0.2f,
            )
        }

        override fun paintIcon(
            g: Graphics,
            tabPlacement: Int,
            tabIndex: Int,
            icon: Icon,
            iconRect: Rectangle?,
            isSelected: Boolean
        ) {
            super.paintIcon(g, tabPlacement, tabIndex, MyIcon(icon, tabIndex, isSelected), iconRect, isSelected)
        }


        override fun createMoreTabsButton(): JButton {
            return MyMoreTabsButton()
        }

        private inner class MyMoreTabsButton : FlatMoreTabsButton() {
            override fun createTabMenuItem(tabIndex: Int): JMenuItem? {
                val item = super.createTabMenuItem(tabIndex)
                if (tabIndex == 0 && isScreen) {
                    item.text = Application.getName()
                }
                return item
            }
        }
    }


    override fun getIconAt(index: Int): Icon? {
        if (isSwitchTabMode) {
            return MyIcon(super.getIconAt(index), index, selectedIndex == index)
        }
        return super.getIconAt(index)
    }

    private inner class MyIcon(private val icon: Icon, private val tabIndex: Int, private val isSelected: Boolean) :
        Icon {
        override fun paintIcon(c: Component, g: Graphics, x: Int, y: Int) {
            if (isScreen && tabIndex == 0) {
                icon.paintIcon(c, g, x, y)
                return
            }

            if (isSwitchTabMode.not()) {
                icon.paintIcon(c, g, x, y)
                return
            }

            if (g !is Graphics2D) return

            g.save()
            setupAntialiasing(g)

            val fm = g.getFontMetrics(g.font)
            val text = "${tabIndex + 1}"
            val textWidth = fm.stringWidth(text)
            val textHeight = fm.ascent

            val centerX = x + (icon.iconWidth - textWidth) / 2
            val centerY = y + (icon.iconHeight + textHeight) / 2 - 1

            g.color = c.getForeground()
            g.drawString(text, centerX, centerY)

            g.restore()
        }

        override fun getIconWidth(): Int {
            return icon.iconWidth
        }

        override fun getIconHeight(): Int {
            return icon.iconHeight
        }
    }

}
