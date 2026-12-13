package app.termora.terminal.panel.vw

import app.termora.Disposable
import app.termora.Disposer
import app.termora.I18n
import app.termora.Icons
import app.termora.plugin.internal.ssh.*
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.Font
import java.awt.datatransfer.StringSelection
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.*
import javax.swing.table.DefaultTableCellRenderer
import javax.swing.table.DefaultTableModel
import app.termora.terminal.Position

internal class ConnectionInfoVisualWindow(tab: SSHTerminalTab, visualWindowManager: VisualWindowManager) :
    SSHVisualWindow(tab, "ConnectionInformation", visualWindowManager) {

    private val model = object : DefaultTableModel() {
        override fun isCellEditable(row: Int, column: Int) = false
    }
    private val table = JTable(model)
    private val stateLabel = JLabel()
    private val refreshBtn = JButton(Icons.refresh)
    private val copyBtn = JButton(Icons.copy)
    private val refreshScheduled = AtomicBoolean(false)
    private val refreshTimer = Timer(2000) { refresh() }
    private var rows: List<SshConnectionInfoRow> = emptyList()
    private var currentSnapshot: SshConnectionInfoSnapshot = tab.getConnectionInfoSnapshot()

    init {
        title = I18n.getString("termora.visual-window.connection-information")

        refreshBtn.toolTipText = I18n.getString("termora.visual-window.connection-information.refresh")
        refreshBtn.addActionListener { refresh() }
        copyBtn.toolTipText = I18n.getString("termora.copy")
        copyBtn.addActionListener { copyToClipboard(formatConnectionInfoText(currentSnapshot)) }

        model.addColumn(I18n.getString("termora.visual-window.connection-information.item"))
        model.addColumn(I18n.getString("termora.visual-window.connection-information.value"))

        table.fillsViewportHeight = true
        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
        table.tableHeader.reorderingAllowed = false
        table.setDefaultRenderer(Any::class.java, ConnectionInfoCellRenderer())
        table.columnModel.getColumn(0).apply {
            preferredWidth = 130
            minWidth = 95
            maxWidth = 180
        }
        installPopupMenu()

        val scrollPane = JScrollPane(table).apply {
            preferredSize = Dimension(420, 240)
        }
        val content = JPanel(BorderLayout(6, 6))
        content.border = BorderFactory.createEmptyBorder(6, 6, 6, 6)
        content.add(scrollPane, BorderLayout.CENTER)
        content.add(stateLabel, BorderLayout.SOUTH)
        add(content, BorderLayout.CENTER)

        val tabSubscription = tab.addConnectionInfoListener(::scheduleRefresh)
        val poolSubscription = SshSessionPool.addChangeListener(::scheduleRefresh)
        Disposer.register(this, tabSubscription)
        Disposer.register(this, poolSubscription)
        Disposer.register(this, object : Disposable {
            override fun dispose() {
                refreshTimer.stop()
            }
        })
        Disposer.register(tab, this)

        initVisualWindowPanel()

        val savedWidth = properties.getString("VisualWindow.${id}.location.width", "-1").toIntOrNull() ?: -1
        val savedHeight = properties.getString("VisualWindow.${id}.location.height", "-1").toIntOrNull() ?: -1
        if (savedWidth <= 0 || savedHeight <= 0) {
            setSize(460, 320)
        }

        refresh()
        refreshTimer.start()
    }

    override fun toolbarButtons(): List<Pair<JButton, Position>> {
        return listOf(
            refreshBtn to Position.Right,
            copyBtn to Position.Right,
        )
    }

    override fun dispose() {
        refreshTimer.stop()
        super.dispose()
    }

    private fun installPopupMenu() {
        val popupMenu = JPopupMenu()
        val copyValueItem = JMenuItem(I18n.getString("termora.visual-window.connection-information.copy-value"))
        copyValueItem.addActionListener {
            val row = table.selectedRow
            if (row in 0 until table.rowCount) {
                copyToClipboard(table.getValueAt(row, 1)?.toString().orEmpty())
            }
        }
        val copyAllItem = JMenuItem(I18n.getString("termora.visual-window.connection-information.copy-all"))
        copyAllItem.addActionListener {
            copyToClipboard(formatConnectionInfoText(currentSnapshot))
        }
        popupMenu.add(copyValueItem)
        popupMenu.add(copyAllItem)

        val listener = object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                maybeShowPopup(e)
            }

            override fun mouseReleased(e: MouseEvent) {
                maybeShowPopup(e)
            }

            private fun maybeShowPopup(e: MouseEvent) {
                if (!e.isPopupTrigger) return
                val row = table.rowAtPoint(e.point)
                if (row in 0 until table.rowCount) {
                    table.setRowSelectionInterval(row, row)
                }
                copyValueItem.isEnabled = table.selectedRow in 0 until table.rowCount
                popupMenu.show(e.component, e.x, e.y)
            }
        }
        table.addMouseListener(listener)
    }

    private fun scheduleRefresh() {
        if (refreshScheduled.compareAndSet(false, true)) {
            SwingUtilities.invokeLater {
                refreshScheduled.set(false)
                refresh()
            }
        }
    }

    private fun refresh() {
        val snapshot = tab.getConnectionInfoSnapshot()
        currentSnapshot = snapshot
        val newRows = buildConnectionInfoRows(snapshot)
        val previousSelected = table.selectedRow
        rows = newRows
        model.rowCount = 0
        for (row in newRows) {
            model.addRow(arrayOf(row.label, row.value))
        }
        if (previousSelected in 0 until newRows.size) {
            table.setRowSelectionInterval(previousSelected, previousSelected)
        }
        stateLabel.text = when (snapshot.state) {
            SshConnectionState.Connecting -> I18n.getString("termora.visual-window.connection-information.state.connecting")
            SshConnectionState.Connected -> I18n.getString("termora.visual-window.connection-information.state.connected")
            SshConnectionState.Disconnected -> I18n.getString("termora.visual-window.connection-information.state.disconnected")
        }
    }

    private fun copyToClipboard(text: String) {
        if (text.isBlank()) return
        toolkit.systemClipboard.setContents(StringSelection(text), null)
    }

    private inner class ConnectionInfoCellRenderer : DefaultTableCellRenderer() {
        override fun getTableCellRendererComponent(
            table: JTable,
            value: Any?,
            isSelected: Boolean,
            hasFocus: Boolean,
            row: Int,
            column: Int,
        ): Component {
            val component = super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column)
            val infoRow = rows.getOrNull(row)
            val isSection = infoRow?.isSectionHeader == true
            font = if (isSection) table.font.deriveFont(Font.BOLD) else table.font
            if (!isSelected) {
                background = if (isSection) {
                    UIManager.getColor("TableHeader.background") ?: table.background
                } else {
                    table.background
                }
                foreground = table.foreground
            }
            toolTipText = value?.toString()?.takeIf { it.isNotBlank() }
            return component
        }
    }
}
