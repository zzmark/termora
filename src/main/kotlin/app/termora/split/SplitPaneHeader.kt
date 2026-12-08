package app.termora.split

import app.termora.ColorIcon
import app.termora.Disposable
import app.termora.DynamicColor
import app.termora.Host
import app.termora.HostManager
import app.termora.HostTabColor
import app.termora.HostTerminalTab
import app.termora.I18n
import app.termora.Icons
import app.termora.OpenHostActionEvent
import app.termora.OpenHostTarget
import app.termora.TerminalTab
import app.termora.actions.ActionManager
import app.termora.actions.AnActionEvent
import app.termora.actions.DataProviders
import app.termora.actions.OpenHostAction
import com.formdev.flatlaf.extras.components.FlatPopupMenu
import org.apache.commons.lang3.StringUtils
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.Font
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.beans.PropertyChangeListener
import java.util.EventObject
import javax.swing.AbstractButton
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JMenu
import javax.swing.JPanel
import javax.swing.JToggleButton
import javax.swing.JToolBar
import javax.swing.SwingUtilities
import javax.swing.UIManager

/**
 * Compact header bar rendered at the top of each split pane.
 */
class SplitPaneHeader(
    private val container: SplitContainerTab,
    private val paneId: String,
    private val tab: TerminalTab,
) : JPanel(BorderLayout()), Disposable {

    companion object {
        private const val HEADER_HEIGHT = 26
        private const val COLOR_DOT_SIZE = 8
    }

    private val leftPanel = JPanel(GridBagLayout())
    private val colorDotLabel = JLabel()
    private val iconLabel = JLabel()
    private val titleLabel = JLabel()

    private val toolBar = JToolBar()
    private val broadcastBtn = JToggleButton(Icons.vcs)
    private val splitBtn = JButton(Icons.split)
    private val maximizeBtn = JButton(Icons.expand)
    private val moreBtn = JButton(Icons.moreHorizontal)
    private val closeBtn = JButton(Icons.closeSmall)

    private var uiInitialized = false
    private var isActivePane = false

    private val tabPropertyListener = PropertyChangeListener { evt ->
        if (evt.propertyName == "icon" || evt.propertyName == "title") {
            refresh()
        }
    }

    init {
        uiInitialized = true
        initView()
        initEvents()
        refresh()
    }

    private fun initView() {
        isOpaque = true
        preferredSize = Dimension(0, HEADER_HEIGHT)
        minimumSize = Dimension(0, HEADER_HEIGHT)
        maximumSize = Dimension(Int.MAX_VALUE, HEADER_HEIGHT)
        border = BorderFactory.createMatteBorder(0, 0, 1, 0, DynamicColor.BorderColor)

        leftPanel.isOpaque = false
        colorDotLabel.isVisible = false
        titleLabel.putClientProperty("html.disable", true)
        titleLabel.minimumSize = Dimension(0, 16)

        val gbc = GridBagConstraints()
        gbc.gridy = 0
        gbc.anchor = GridBagConstraints.WEST

        gbc.gridx = 0
        gbc.weightx = 0.0
        gbc.fill = GridBagConstraints.NONE
        gbc.insets = Insets(0, 6, 0, 0)
        leftPanel.add(colorDotLabel, gbc)

        gbc.gridx = 1
        gbc.weightx = 0.0
        gbc.fill = GridBagConstraints.NONE
        gbc.insets = Insets(0, 6, 0, 4)
        leftPanel.add(iconLabel, gbc)

        gbc.gridx = 2
        gbc.weightx = 1.0
        gbc.fill = GridBagConstraints.HORIZONTAL
        gbc.insets = Insets(0, 0, 0, 4)
        leftPanel.add(titleLabel, gbc)

        toolBar.isFloatable = false
        toolBar.isOpaque = false
        toolBar.border = BorderFactory.createEmptyBorder(0, 2, 0, 2)

        configureButton(broadcastBtn, I18n.getString("termora.split.broadcast"))
        configureButton(splitBtn, I18n.getString("termora.split.layouts"))
        configureButton(maximizeBtn, I18n.getString("termora.split.maximize-pane"))
        configureButton(moreBtn)
        configureButton(closeBtn, I18n.getString("termora.tabbed.contextmenu.close"))
        closeBtn.rolloverIcon = Icons.closeSmallHovered
        closeBtn.pressedIcon = Icons.closeSmallHovered

        toolBar.add(broadcastBtn)
        toolBar.add(splitBtn)
        toolBar.add(maximizeBtn)
        toolBar.add(moreBtn)
        toolBar.add(closeBtn)

        add(leftPanel, BorderLayout.CENTER)
        add(toolBar, BorderLayout.EAST)
    }

    private fun initEvents() {
        tab.addPropertyChangeListener(tabPropertyListener)

        broadcastBtn.addActionListener {
            container.focusPane(paneId)
            container.broadcastEnabled = !container.broadcastEnabled
        }

        splitBtn.addActionListener {
            container.focusPane(paneId)
            showSplitMenu()
        }

        maximizeBtn.addActionListener {
            container.toggleMaximize(paneId)
        }

        moreBtn.addActionListener {
            container.focusPane(paneId)
            showContextMenu(moreBtn, 0, moreBtn.height)
        }

        closeBtn.addActionListener {
            container.closePane(paneId)
        }

        // Keep tooltip working on titleLabel while forwarding clicks/drags to leftPanel.
        val titleForwarder = object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) = forward(e)
            override fun mouseReleased(e: MouseEvent) = forward(e)
            override fun mouseClicked(e: MouseEvent) = forward(e)
            override fun mouseDragged(e: MouseEvent) = forward(e)

            private fun forward(e: MouseEvent) {
                leftPanel.dispatchEvent(SwingUtilities.convertMouseEvent(e.component, e, leftPanel))
            }
        }
        titleLabel.addMouseListener(titleForwarder)
        titleLabel.addMouseMotionListener(titleForwarder)

        val headerMouseAdapter = object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                if (!e.isPopupTrigger && SwingUtilities.isLeftMouseButton(e)) {
                    container.focusPane(paneId)
                }
            }

            override fun mouseClicked(e: MouseEvent) {
                if (TabDragManager.getInstance().isDragging()) return

                if (SwingUtilities.isLeftMouseButton(e)) {
                    if (e.clickCount >= 2) {
                        if (container.paneCount() > 1 || container.isMaximized) {
                            container.toggleMaximize(paneId)
                        }
                    } else {
                        container.focusPane(paneId)
                    }
                    return
                }

                if (SwingUtilities.isMiddleMouseButton(e)) {
                    container.closePane(paneId)
                    e.consume()
                    return
                }

                if (SwingUtilities.isRightMouseButton(e)) {
                    container.focusPane(paneId)
                    showContextMenu(e.component, e.x, e.y)
                    e.consume()
                }
            }
        }
        leftPanel.addMouseListener(headerMouseAdapter)

        TabDragManager.getInstance().installPaneHeaderDrag(
            dragHandle = leftPanel,
            containerProvider = { container },
            paneIdProvider = { paneId },
            tabProvider = { tab },
        )
    }

    private fun configureButton(button: AbstractButton, toolTip: String? = null) {
        button.isFocusable = false
        button.isRequestFocusEnabled = false
        button.isOpaque = false
        button.margin = Insets(2, 3, 2, 3)
        if (toolTip != null) {
            button.toolTipText = toolTip
        }
    }

    private fun showSplitMenu() {
        val popup = FlatPopupMenu()

        popup.add(I18n.getString("termora.split.split-right")).addActionListener { evt ->
            openSplitHost(resolveSplitHost(), OpenHostTarget.SplitRight, evt)
        }
        popup.add(I18n.getString("termora.split.split-down")).addActionListener { evt ->
            openSplitHost(resolveSplitHost(), OpenHostTarget.SplitDown, evt)
        }

        popup.addSeparator()

        popup.add(I18n.getString("termora.split.split-right-local")).addActionListener { evt ->
            openSplitHost(createLocalHost(), OpenHostTarget.SplitRight, evt)
        }
        popup.add(I18n.getString("termora.split.split-down-local")).addActionListener { evt ->
            openSplitHost(createLocalHost(), OpenHostTarget.SplitDown, evt)
        }

        popup.addSeparator()

        val layoutsMenu = JMenu(I18n.getString("termora.split.layouts"))
        layoutsMenu.isEnabled = container.paneCount() > 1
        val presets = listOf(
            SplitPreset.TwoColumns to "termora.split.layout.two-columns",
            SplitPreset.ThreeColumns to "termora.split.layout.three-columns",
            SplitPreset.TwoRows to "termora.split.layout.two-rows",
            SplitPreset.Grid2x2 to "termora.split.layout.grid-2x2",
            SplitPreset.OneLeftTwoRight to "termora.split.layout.one-left-two-right",
            SplitPreset.OneTopTwoBottom to "termora.split.layout.one-top-two-bottom",
        )
        for ((preset, key) in presets) {
            layoutsMenu.add(I18n.getString(key)).addActionListener {
                container.applyPreset(preset)
            }
        }
        popup.add(layoutsMenu)

        popup.show(splitBtn, 0, splitBtn.height)
    }

    private fun openSplitHost(host: Host, target: OpenHostTarget, event: EventObject) {
        ActionManager.getInstance().getAction(OpenHostAction.OPEN_HOST)?.actionPerformed(
            OpenHostActionEvent(
                source = this,
                host = host,
                event = event,
                target = target,
                targetContainer = container,
                targetPaneId = paneId,
            )
        )
    }

    private fun resolveSplitHost(): Host {
        val hostTab = tab as? HostTerminalTab ?: return createLocalHost()
        return runCatching { HostManager.getInstance().getHost(hostTab.host.id) }.getOrNull() ?: hostTab.host
    }

    private fun createLocalHost(): Host {
        return Host(
            id = "local",
            name = I18n.getString("termora.find-everywhere.quick-command.local-terminal"),
            protocol = "Local",
        )
    }

    private fun showContextMenu(invoker: Component, x: Int, y: Int) {
        AnActionEvent(this, StringUtils.EMPTY, EventObject(this))
            .getData(DataProviders.TerminalTabbed)
            ?.showPaneContextMenu(container, paneId, tab, invoker, x, y)
    }

    fun setActive(active: Boolean) {
        isActivePane = active
        updateActiveAppearance()
    }

    fun refresh() {
        val title = container.getPaneTitle(paneId)
        titleLabel.text = title
        titleLabel.toolTipText = title
        iconLabel.icon = tab.getIcon()

        broadcastBtn.isSelected = container.broadcastEnabled
        val canToggleMaximize = container.paneCount() > 1 || container.isMaximized
        maximizeBtn.isEnabled = canToggleMaximize
        maximizeBtn.icon = if (container.isMaximized) Icons.collapse else Icons.expand
        maximizeBtn.toolTipText = I18n.getString(
            if (container.isMaximized) "termora.split.restore-pane" else "termora.split.maximize-pane"
        )
        closeBtn.isEnabled = tab.canClose()

        updateActiveAppearance()
        updateHostColorDot()
        revalidate()
        repaint()
    }

    override fun updateUI() {
        super.updateUI()
        border = BorderFactory.createMatteBorder(0, 0, 1, 0, DynamicColor.BorderColor)
        if (uiInitialized) {
            updateActiveAppearance()
            updateHostColorDot()
        }
    }

    private fun updateActiveAppearance() {
        val baseBackground = UIManager.getColor("Panel.background") ?: super.getBackground()
        val accent = UIManager.getColor("TabbedPane.underlineColor") ?: UIManager.getColor("Component.focusColor")
        background = if (isActivePane && baseBackground != null && accent != null) {
            HostTabColor.blend(baseBackground, accent, 0.08f)
        } else {
            baseBackground
        }

        val baseFont = UIManager.getFont("Label.font") ?: titleLabel.font
        if (baseFont != null) {
            titleLabel.font = baseFont.deriveFont(if (isActivePane) Font.BOLD else Font.PLAIN)
        }
        titleLabel.foreground = if (isActivePane) {
            UIManager.getColor("Label.foreground")
        } else {
            UIManager.getColor("Label.disabledForeground") ?: UIManager.getColor("textInactiveText")
        }
    }

    private fun updateHostColorDot() {
        val color = resolveHostColor()
        if (color != null) {
            colorDotLabel.icon = ColorIcon(
                width = COLOR_DOT_SIZE,
                height = COLOR_DOT_SIZE,
                color = color,
                circle = true,
                borderColor = DynamicColor.BorderColor,
            )
            colorDotLabel.isVisible = true
        } else {
            colorDotLabel.icon = null
            colorDotLabel.isVisible = false
        }
    }

    private fun resolveHostColor(): Color? {
        val hostTab = tab as? HostTerminalTab ?: return null
        val rawColor = runCatching { HostManager.getInstance().getHost(hostTab.host.id)?.options?.color }
            .getOrNull()
            ?: hostTab.host.options.color
        if (rawColor.isBlank()) return null
        val baseBg = background ?: UIManager.getColor("Panel.background") ?: Color.GRAY
        return HostTabColor.resolve(rawColor, baseBg)
    }

    override fun dispose() {
        tab.removePropertyChangeListener(tabPropertyListener)
    }
}
