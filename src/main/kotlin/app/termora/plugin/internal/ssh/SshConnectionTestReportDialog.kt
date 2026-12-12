package app.termora.plugin.internal.ssh

import app.termora.DialogWrapper
import app.termora.DynamicColor
import app.termora.I18n
import app.termora.Icons
import app.termora.transfer.ScaleIcon
import java.awt.*
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.*

internal class SshConnectionTestReportDialog(
    owner: Window?,
    private val report: SshConnectionTestReport,
) : DialogWrapper(owner) {

    init {
        title = I18n.getString("termora.ssh.test-report.title")
        isModal = true
        isResizable = true
        init()
        pack()
        val targetWidth = maxOf(preferredSize.width, 540).coerceAtMost(640)
        setSize(targetWidth, 560)
        validate()
        size = Dimension(targetWidth, preferredSize.height.coerceAtMost(560))
        if (owner != null) {
            setLocationRelativeTo(owner)
        }
    }

    override fun addNotify() {
        super.addNotify()
        controlsVisible = false
    }

    override fun createActions(): List<AbstractAction> {
        return listOf(createOkAction())
    }

    override fun createCenterPanel(): JComponent {
        val root = JPanel(BorderLayout())
        root.add(createSummaryPanel(), BorderLayout.NORTH)
        root.add(createReportScrollPane(), BorderLayout.CENTER)
        return root
    }

    private fun createSummaryPanel(): JComponent {
        val panel = JPanel(BorderLayout(12, 0))
        panel.border = BorderFactory.createCompoundBorder(
            BorderFactory.createMatteBorder(0, 0, 1, 0, DynamicColor.BorderColor),
            BorderFactory.createEmptyBorder(12, 16, 12, 16),
        )

        val iconLabel = JLabel(ScaleIcon(if (report.success) Icons.success else Icons.error, 20)).apply {
            verticalAlignment = SwingConstants.CENTER
        }
        panel.add(iconLabel, BorderLayout.WEST)

        val titleRow = JPanel(BorderLayout(8, 0)).apply { isOpaque = false }
        val statusTitle = JLabel(
            if (report.success) {
                I18n.getString("termora.new-host.test-connection-successful")
            } else {
                I18n.getString("termora.ssh.test-report.failed")
            }
        ).apply {
            font = font.deriveFont(Font.BOLD, font.size2D + 1f)
        }
        val endpointLabel = JLabel(report.targetEndpoint).apply {
            foreground = mutedColor()
        }
        val leftGroup = JPanel(BorderLayout(8, 0)).apply {
            isOpaque = false
            add(statusTitle, BorderLayout.WEST)
            add(endpointLabel, BorderLayout.CENTER)
        }
        val durationLabel = JLabel("${report.totalDurationMs} ms").apply {
            foreground = mutedColor()
        }
        titleRow.add(leftGroup, BorderLayout.CENTER)
        titleRow.add(durationLabel, BorderLayout.EAST)

        panel.add(titleRow, BorderLayout.CENTER)
        return panel
    }

    private fun createReportScrollPane(): JComponent {
        val content = VerticalScrollablePanel().apply {
            layout = GridBagLayout()
            border = BorderFactory.createEmptyBorder(12, 16, 12, 16)
        }

        val gbc = GridBagConstraints().apply {
            gridx = 0
            gridy = 0
            weightx = 1.0
            fill = GridBagConstraints.HORIZONTAL
            anchor = GridBagConstraints.NORTHWEST
        }

        val hasJumpHost = report.hops.any { it.isJumpHost }
        if (!hasJumpHost && report.hops.size == 1) {
            content.add(createStepsPanel(report.hops[0].steps, insetPadding = false), gbc)
        } else {
            report.hops.forEachIndexed { index, hop ->
                gbc.gridy = index
                gbc.insets = Insets(0, 0, if (index < report.hops.lastIndex) 8 else 0, 0)
                content.add(createHopCard(hop), gbc)
            }
        }

        gbc.gridy = report.hops.size.coerceAtLeast(1)
        gbc.weighty = 1.0
        gbc.fill = GridBagConstraints.BOTH
        gbc.insets = Insets(0, 0, 0, 0)
        content.add(JPanel().apply { isOpaque = false }, gbc)

        return JScrollPane(content).apply {
            border = BorderFactory.createEmptyBorder()
            horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
            verticalScrollBar.unitIncrement = 16
        }
    }

    private fun createHopCard(hop: SshTestHopReport): JComponent {
        val card = JPanel(BorderLayout()).apply {
            border = BorderFactory.createLineBorder(DynamicColor.BorderColor, 1)
        }

        val canExpand = hop.steps.isNotEmpty()
        var expanded = if (hop.isJumpHost) {
            hop.status == SshTestStepStatus.Failed
        } else {
            canExpand
        }

        val chevronLabel = if (canExpand) {
            JLabel(if (expanded) Icons.chevronDown else Icons.chevronRight)
        } else {
            JLabel().apply { preferredSize = Dimension(16, 16) }
        }

        val header = JPanel(BorderLayout(8, 0)).apply {
            border = BorderFactory.createEmptyBorder(8, 10, 8, 10)
            if (canExpand) {
                cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            }
        }

        val hopTagText = if (hop.isJumpHost) {
            if (hop.jumpTotal > 1) {
                I18n.getString("termora.ssh.connection.jump-prefix-indexed", hop.jumpIndex.toString(), hop.jumpTotal.toString())
            } else {
                I18n.getString("termora.ssh.connection.jump-prefix")
            }
        } else {
            I18n.getString("termora.ssh.test-report.target")
        }

        val leftBox = Box.createHorizontalBox().apply {
            add(chevronLabel)
            add(Box.createHorizontalStrut(4))
            add(JLabel(statusIcon(hop.status)))
            add(Box.createHorizontalStrut(6))
            add(createTagLabel(hopTagText))
            add(Box.createHorizontalStrut(6))
            add(JLabel(hop.hostName.ifBlank { hop.endpoint }).apply {
                font = font.deriveFont(Font.BOLD)
            })
            if (hop.hostName.isNotBlank() && hop.hostName != hop.endpoint) {
                add(Box.createHorizontalStrut(6))
                add(JLabel(hop.endpoint).apply { foreground = mutedColor() })
            }
            if (!hop.proxyTag.isNullOrBlank()) {
                add(Box.createHorizontalStrut(6))
                add(createTagLabel(hop.proxyTag))
            }
        }

        val rightBox = Box.createHorizontalBox().apply {
            if (hop.durationMs != null) {
                add(JLabel("${hop.durationMs} ms").apply { foreground = mutedColor() })
                add(Box.createHorizontalStrut(8))
            }
            add(JLabel(statusText(hop.status)).apply { foreground = statusColor(hop.status) })
        }

        header.add(leftBox, BorderLayout.CENTER)
        header.add(rightBox, BorderLayout.EAST)
        card.add(header, BorderLayout.NORTH)

        if (canExpand) {
            val bodyWrapper = JPanel(BorderLayout()).apply {
                border = BorderFactory.createMatteBorder(1, 0, 0, 0, DynamicColor.BorderColor)
                isVisible = expanded
                add(createStepsPanel(hop.steps, insetPadding = true), BorderLayout.CENTER)
            }
            card.add(bodyWrapper, BorderLayout.CENTER)

            header.addMouseListener(object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) {
                    if (!SwingUtilities.isLeftMouseButton(e)) return
                    expanded = !expanded
                    bodyWrapper.isVisible = expanded
                    chevronLabel.icon = if (expanded) Icons.chevronDown else Icons.chevronRight
                    refreshLayoutAndGrowIfNeeded()
                }
            })
        }

        return card
    }

    private fun createStepsPanel(steps: List<SshTestStep>, insetPadding: Boolean): JComponent {
        val panel = JPanel(GridBagLayout())
        if (insetPadding) {
            panel.border = BorderFactory.createEmptyBorder(8, 12, 8, 12)
        }
        val gbc = GridBagConstraints().apply {
            gridx = 0
            weightx = 1.0
            fill = GridBagConstraints.HORIZONTAL
            anchor = GridBagConstraints.NORTHWEST
        }
        steps.forEachIndexed { index, step ->
            gbc.gridy = index
            gbc.insets = Insets(0, 0, if (index < steps.lastIndex) 8 else 0, 0)
            panel.add(createStepComponent(step), gbc)
        }
        return panel
    }

    private fun createStepComponent(step: SshTestStep): JComponent {
        val panel = JPanel(BorderLayout(8, 2)).apply { isOpaque = false }
        val iconLabel = JLabel(statusIcon(step.status)).apply {
            verticalAlignment = SwingConstants.TOP
        }
        panel.add(iconLabel, BorderLayout.WEST)

        val body = JPanel(GridBagLayout()).apply { isOpaque = false }
        val gbc = GridBagConstraints().apply {
            gridx = 0
            gridy = 0
            weightx = 1.0
            fill = GridBagConstraints.HORIZONTAL
            anchor = GridBagConstraints.NORTHWEST
        }

        val topRow = JPanel(BorderLayout(8, 0)).apply { isOpaque = false }
        val titleAndDetail = JPanel(BorderLayout(8, 0)).apply { isOpaque = false }
        val titleLabel = JLabel(step.title).apply {
            font = font.deriveFont(Font.BOLD)
            verticalAlignment = SwingConstants.TOP
            if (step.status == SshTestStepStatus.Skipped) {
                foreground = mutedColor()
            }
        }
        val detailComponent = createWrappingText(step.detail, mutedColor())
        titleAndDetail.add(titleLabel, BorderLayout.WEST)
        titleAndDetail.add(detailComponent, BorderLayout.CENTER)
        topRow.add(titleAndDetail, BorderLayout.CENTER)

        val rightMeta = Box.createHorizontalBox()
        var algPanel: JComponent? = null
        if (step.algorithms != null) {
            var algExpanded = false
            val algToggle = JLabel(I18n.getString("termora.ssh.test-report.algorithms.show")).apply {
                foreground = linkColor()
                cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            }
            val details = createAlgorithmPanel(step.algorithms).apply { isVisible = false }
            algPanel = details
            algToggle.addMouseListener(object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) {
                    if (!SwingUtilities.isLeftMouseButton(e)) return
                    algExpanded = !algExpanded
                    details.isVisible = algExpanded
                    algToggle.text = I18n.getString(
                        if (algExpanded) "termora.ssh.test-report.algorithms.hide"
                        else "termora.ssh.test-report.algorithms.show"
                    )
                    refreshLayoutAndGrowIfNeeded()
                }
            })
            rightMeta.add(algToggle)
            if (step.durationMs != null) {
                rightMeta.add(Box.createHorizontalStrut(8))
            }
        }
        if (step.durationMs != null) {
            rightMeta.add(JLabel("${step.durationMs} ms").apply { foreground = mutedColor() })
        }
        topRow.add(rightMeta, BorderLayout.EAST)

        body.add(topRow, gbc)

        if (algPanel != null) {
            gbc.gridy += 1
            gbc.insets = Insets(4, 0, 0, 0)
            body.add(algPanel, gbc)
        }

        if (!step.error.isNullOrBlank()) {
            gbc.gridy += 1
            gbc.insets = Insets(4, 0, 0, 0)
            body.add(createWrappingText(step.error, errorColor()), gbc)
        }

        if (!step.hint.isNullOrBlank()) {
            gbc.gridy += 1
            gbc.insets = Insets(2, 0, 0, 0)
            body.add(createWrappingText(step.hint, mutedColor()), gbc)
        }

        panel.add(body, BorderLayout.CENTER)
        return panel
    }

    private fun createAlgorithmPanel(algorithms: SshTestAlgorithmSummary): JComponent {
        val panel = JPanel(GridBagLayout()).apply {
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(DynamicColor.BorderColor, 1),
                BorderFactory.createEmptyBorder(6, 8, 6, 8),
            )
        }
        val rows = listOf(
            I18n.getString("termora.new-host.ssh.key-exchange") to algorithms.keyExchange,
            I18n.getString("termora.new-host.ssh.host-key") to algorithms.hostKey,
            I18n.getString("termora.new-host.ssh.cipher") to algorithms.cipher,
            I18n.getString("termora.new-host.ssh.mac") to algorithms.mac,
            I18n.getString("termora.new-host.ssh.compression") to algorithms.compression,
        )
        rows.forEachIndexed { index, (label, value) ->
            val keyGbc = GridBagConstraints().apply {
                gridx = 0
                gridy = index
                anchor = GridBagConstraints.WEST
                insets = Insets(0, 0, if (index < rows.lastIndex) 2 else 0, 10)
            }
            val valGbc = GridBagConstraints().apply {
                gridx = 1
                gridy = index
                weightx = 1.0
                fill = GridBagConstraints.HORIZONTAL
                anchor = GridBagConstraints.WEST
                insets = Insets(0, 0, if (index < rows.lastIndex) 2 else 0, 0)
            }
            panel.add(JLabel("$label:").apply { foreground = mutedColor() }, keyGbc)
            panel.add(createWrappingText(value, UIManager.getColor("Label.foreground")), valGbc)
        }
        return panel
    }

    private fun createTagLabel(text: String): JLabel {
        return JLabel(text).apply {
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(DynamicColor.BorderColor, 1),
                BorderFactory.createEmptyBorder(1, 5, 1, 5),
            )
            font = font.deriveFont((font.size2D - 1f).coerceAtLeast(10f))
        }
    }

    private fun createWrappingText(text: String, color: Color?): JTextArea {
        return JTextArea(text).apply {
            isEditable = false
            isFocusable = false
            isOpaque = false
            lineWrap = true
            wrapStyleWord = true
            border = BorderFactory.createEmptyBorder()
            font = UIManager.getFont("Label.font")
            if (color != null) {
                foreground = color
            }
        }
    }

    private fun refreshLayoutAndGrowIfNeeded() {
        rootPane.revalidate()
        rootPane.repaint()
        val targetHeight = preferredSize.height.coerceAtMost(560)
        if (targetHeight > height) {
            setSize(width, targetHeight)
        }
    }

    private fun statusIcon(status: SshTestStepStatus): Icon = when (status) {
        SshTestStepStatus.Success -> Icons.success
        SshTestStepStatus.Failed -> Icons.error
        SshTestStepStatus.Skipped -> SkippedStepIcon
    }

    private fun statusText(status: SshTestStepStatus): String = when (status) {
        SshTestStepStatus.Success -> I18n.getString("termora.ssh.test-report.status.success")
        SshTestStepStatus.Failed -> I18n.getString("termora.ssh.test-report.status.failed")
        SshTestStepStatus.Skipped -> I18n.getString("termora.ssh.test-report.status.skipped")
    }

    private fun statusColor(status: SshTestStepStatus): Color = when (status) {
        SshTestStepStatus.Success -> UIManager.getColor("Actions.Green") ?: Color(0x55, 0xA7, 0x6A)
        SshTestStepStatus.Failed -> errorColor()
        SshTestStepStatus.Skipped -> mutedColor()
    }

    private fun mutedColor(): Color {
        return UIManager.getColor("Label.disabledForeground") ?: Color.GRAY
    }

    private fun errorColor(): Color {
        return UIManager.getColor("Component.error.focusedBorderColor")
            ?: UIManager.getColor("Actions.Red")
            ?: Color(0xE5, 0x57, 0x65)
    }

    private fun linkColor(): Color {
        return UIManager.getColor("Component.linkColor")
            ?: UIManager.getColor("Actions.Blue")
            ?: UIManager.getColor("Label.foreground")
            ?: Color.BLUE
    }

    private class VerticalScrollablePanel : JPanel(), Scrollable {
        override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
        override fun getScrollableUnitIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int = 16
        override fun getScrollableBlockIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int = 48
        override fun getScrollableTracksViewportWidth(): Boolean = true
        override fun getScrollableTracksViewportHeight(): Boolean = false
    }

    private object SkippedStepIcon : Icon {
        override fun getIconWidth(): Int = 16
        override fun getIconHeight(): Int = 16
        override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.color = UIManager.getColor("Label.disabledForeground") ?: Color.GRAY
                g2.drawOval(x + 2, y + 2, 11, 11)
            } finally {
                g2.dispose()
            }
        }
    }
}
