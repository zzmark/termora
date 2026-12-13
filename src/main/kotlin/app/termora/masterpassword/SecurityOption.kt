package app.termora.masterpassword

import app.termora.Icons
import app.termora.I18n
import app.termora.OptionsPane
import app.termora.YesOrNoComboBox
import app.termora.fido2.Fido2Operation
import app.termora.fido2.Fido2ProviderCapabilities
import app.termora.fido2.Fido2Service
import app.termora.fido2.Fido2Source
import app.termora.ssh.sk.SshSkDisplay
import com.jgoodies.forms.builder.FormBuilder
import com.jgoodies.forms.layout.FormLayout
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dialog
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Window
import java.awt.event.ItemEvent
import java.awt.event.MouseEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.util.Arrays
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicReference
import javax.swing.*
import javax.swing.event.AncestorEvent
import javax.swing.event.AncestorListener
import javax.swing.table.AbstractTableModel

/**
 * 「安全」全局设置页：
 * - 启用 / 关闭启动主密码，以及修改主密码（保留已绑定的硬件 / SSH 槽位）；
 * - 管理多解锁槽位列表（添加 FIDO2 `hmac-secret`、添加 SSH Agent、测试、设为启动默认、删除）。
 */
class SecurityOption(
    private val serviceProvider: () -> MasterPasswordService = { MasterPasswordService.forApp() },
) : JPanel(BorderLayout()), OptionsPane.Option {

    private val service get() = serviceProvider()

    private val masterPasswordBox = YesOrNoComboBox()
    private val changePasswordButton = JButton(I18n.getString("termora.masterpassword.change"))

    private val slotTableModel = SlotTableModel()
    private val slotTable = object : JTable(slotTableModel) {
        override fun getToolTipText(e: MouseEvent): String? {
            val row = rowAtPoint(e.point)
            val col = columnAtPoint(e.point)
            if (row < 0 || col < 0) return null
            val modelRow = convertRowIndexToModel(row)
            val modelCol = convertColumnIndexToModel(col)
            val displayText = getValueAt(row, col)?.toString().orEmpty()
            val fullText = slotTableModel.fullTextAt(modelRow, modelCol)
            if (fullText.isBlank()) return null

            val renderer = prepareRenderer(getCellRenderer(row, col), row, col)
            val cellRect = getCellRect(row, col, false)
            val isOverflowing = renderer.preferredSize.width > cellRect.width || fullText != displayText
            return if (isOverflowing) formatTooltipText(fullText) else null
        }
    }.apply {
        setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
        fillsViewportHeight = true
        rowHeight = 26
        tableHeader.reorderingAllowed = false
    }

    private val addFido2Button = JButton(I18n.getString("termora.masterpassword.slot.add-fido2"))
    private val addSshButton = JButton(I18n.getString("termora.masterpassword.slot.add-ssh"))
    private val testSlotButton = JButton(I18n.getString("termora.masterpassword.test"))
    private val defaultSlotButton = JButton(I18n.getString("termora.masterpassword.slot.set-default"))
    private val removeSlotButton = JButton(I18n.getString("termora.masterpassword.slot.remove"))

    private val owner get() = SwingUtilities.getWindowAncestor(this)
    private var updating = false
    private var defaultUnlockSlotId: String? = null

    init {
        initView()
        initEvents()
    }

    private fun initView() {
        val topForm = FormBuilder.create()
            .layout(FormLayout("left:pref, 7dlu, default:grow, 7dlu, pref", "pref"))
            .add(I18n.getString("termora.masterpassword.enable") + ":").xy(1, 1)
            .add(masterPasswordBox).xy(3, 1)
            .add(changePasswordButton).xy(5, 1)
            .build()

        val slotsHeader = JLabel(I18n.getString("termora.masterpassword.slots.title")).apply {
            border = BorderFactory.createEmptyBorder(12, 0, 6, 0)
        }

        val scrollPane = JScrollPane(slotTable).apply {
            preferredSize = Dimension(480, 170)
        }

        val addRow = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
            alignmentX = Component.LEFT_ALIGNMENT
            add(addFido2Button)
            add(addSshButton)
        }
        val manageRow = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
            alignmentX = Component.LEFT_ALIGNMENT
            add(testSlotButton)
            add(defaultSlotButton)
            add(removeSlotButton)
        }
        val actionsPanel = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = BorderFactory.createEmptyBorder(8, 0, 0, 0)
            add(addRow)
            add(Box.createVerticalStrut(4))
            add(manageRow)
        }

        val slotsPanel = JPanel(BorderLayout()).apply {
            add(slotsHeader, BorderLayout.NORTH)
            add(scrollPane, BorderLayout.CENTER)
            add(actionsPanel, BorderLayout.SOUTH)
        }

        val container = JPanel(BorderLayout()).apply {
            add(topForm, BorderLayout.NORTH)
            add(slotsPanel, BorderLayout.CENTER)
        }
        add(container, BorderLayout.CENTER)

        updating = true
        masterPasswordBox.selectedItem = service.isEnabled()
        updating = false
        reloadSlots()
    }

    private fun initEvents() {
        masterPasswordBox.addItemListener {
            if (updating || it.stateChange != ItemEvent.SELECTED) return@addItemListener
            val enabled = masterPasswordBox.selectedItem == true
            if (enabled) {
                val pwd = askNewPassword(
                    title = I18n.getString("termora.masterpassword.set"),
                    message = I18n.getString("termora.masterpassword.set-warn"),
                )
                if (pwd == null) {
                    revert(masterPasswordBox, false)
                    return@addItemListener
                }
                try {
                    service.enable(pwd)
                } finally {
                    Arrays.fill(pwd, 0.toChar())
                }
            } else {
                val pwd = askSinglePassword(
                    title = I18n.getString("termora.masterpassword.disable"),
                    message = I18n.getString("termora.masterpassword.enter-current"),
                )
                if (pwd == null) {
                    revert(masterPasswordBox, true)
                    return@addItemListener
                }
                val ok = try {
                    service.disable(pwd)
                } finally {
                    Arrays.fill(pwd, 0.toChar())
                }
                if (!ok) {
                    JOptionPane.showMessageDialog(
                        owner,
                        I18n.getString("termora.masterpassword.wrong"),
                        I18n.getString("termora.masterpassword.disable"),
                        JOptionPane.WARNING_MESSAGE,
                    )
                    revert(masterPasswordBox, true)
                    return@addItemListener
                }
            }
            reloadSlots()
        }

        changePasswordButton.addActionListener {
            if (!service.isEnabled()) return@addActionListener
            onChangeMainPassword()
        }

        slotTable.selectionModel.addListSelectionListener {
            if (!it.valueIsAdjusting) {
                refreshButtons()
            }
        }

        addFido2Button.addActionListener { onAddFido2Slot() }
        addSshButton.addActionListener { onAddSshSlot() }
        testSlotButton.addActionListener { onTestSelectedSlot() }
        defaultSlotButton.addActionListener { onToggleDefaultSlot() }
        removeSlotButton.addActionListener { onRemoveSelectedSlot() }
    }

    private fun onChangeMainPassword() {
        val currentPanel = JPanel(FormLayout("left:pref, 7dlu, default:grow", "pref, 5dlu, pref, 5dlu, pref"))
        val currentField = JPasswordField(22)
        val newField = JPasswordField(22)
        val confirmField = JPasswordField(22)
        installFocusOnOpen(currentField)

        val form = FormBuilder.create()
            .layout(FormLayout("left:pref, 7dlu, default:grow", "pref, 5dlu, pref, 5dlu, pref"))
            .add(I18n.getString("termora.masterpassword.enter-current") + ":").xy(1, 1).add(currentField).xy(3, 1)
            .add(I18n.getString("termora.masterpassword.new-password") + ":").xy(1, 3).add(newField).xy(3, 3)
            .add(I18n.getString("termora.masterpassword.confirm-password") + ":").xy(1, 5).add(confirmField).xy(3, 5)
            .build()
        currentPanel.layout = BorderLayout()
        currentPanel.add(form, BorderLayout.CENTER)

        val choice = JOptionPane.showConfirmDialog(
            owner,
            currentPanel,
            I18n.getString("termora.masterpassword.change"),
            JOptionPane.OK_CANCEL_OPTION,
            JOptionPane.PLAIN_MESSAGE,
        )
        val curPwd = currentField.password
        val newPwd = newField.password
        val confirmPwd = confirmField.password
        try {
            if (choice != JOptionPane.OK_OPTION) return
            if (newPwd.isEmpty()) return
            if (!Arrays.equals(newPwd, confirmPwd)) {
                JOptionPane.showMessageDialog(
                    owner,
                    I18n.getString("termora.masterpassword.password-mismatch"),
                    I18n.getString("termora.masterpassword.change"),
                    JOptionPane.WARNING_MESSAGE,
                )
                return
            }
            val ok = service.changeMainPassword(curPwd, newPwd)
            if (ok) {
                JOptionPane.showMessageDialog(
                    owner,
                    I18n.getString("termora.masterpassword.change-success"),
                    I18n.getString("termora.masterpassword.change"),
                    JOptionPane.INFORMATION_MESSAGE,
                )
            } else {
                JOptionPane.showMessageDialog(
                    owner,
                    I18n.getString("termora.masterpassword.wrong"),
                    I18n.getString("termora.masterpassword.change"),
                    JOptionPane.WARNING_MESSAGE,
                )
            }
        } finally {
            Arrays.fill(curPwd, 0.toChar())
            Arrays.fill(newPwd, 0.toChar())
            Arrays.fill(confirmPwd, 0.toChar())
        }
    }

    private fun onAddFido2Slot() {
        if (!service.isEnabled()) return
        val caps = Fido2Service.getInstance().probeAll(forceRefresh = false)
        if (caps.isEmpty()) {
            JOptionPane.showMessageDialog(
                owner,
                I18n.getString("termora.keymgr.fido2.no-source"),
                I18n.getString("termora.masterpassword.slot.add-fido2"),
                JOptionPane.WARNING_MESSAGE,
            )
            return
        }

        val labelField = JTextField(24)
        val sourceCombo = JComboBox<Fido2ProviderCapabilities>(caps.toTypedArray())
        val uvCheckBox = JCheckBox(I18n.getString("termora.masterpassword.fido2.require-uv"))
        val defaultCheckBox = JCheckBox(
            I18n.getString("termora.masterpassword.slot.as-default"),
            defaultUnlockSlotId == null,
        )
        val statusHint = JLabel(" ").apply {
            foreground = UIManager.getColor("Component.error.focusedBorderColor")
                ?: UIManager.getColor("Label.disabledForeground")
        }

        sourceCombo.renderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(
                list: JList<*>?,
                value: Any?,
                index: Int,
                isSelected: Boolean,
                cellHasFocus: Boolean,
            ): Component {
                val text = if (value is Fido2ProviderCapabilities) {
                    val name = SshSkDisplay.sourceLabel(value.source)
                    val ok = value.available && value.supports(Fido2Operation.HMAC_SECRET)
                    if (ok) name else "$name (${I18n.getString("termora.fido2.status.unavailable")})"
                } else {
                    value?.toString().orEmpty()
                }
                return super.getListCellRendererComponent(list, text, index, isSelected, cellHasFocus)
            }
        }

        val firstUsable = caps.indexOfFirst { it.available && it.supports(Fido2Operation.HMAC_SECRET) }
        if (firstUsable >= 0) {
            sourceCombo.selectedIndex = firstUsable
        }

        fun syncSourceControls() {
            val selected = sourceCombo.selectedItem as? Fido2ProviderCapabilities
            if (selected == null) {
                statusHint.text = I18n.getString("termora.keymgr.fido2.no-source")
                uvCheckBox.isEnabled = false
                return
            }
            if (selected.source == Fido2Source.WINDOWS_HELLO) {
                uvCheckBox.isSelected = true
                uvCheckBox.isEnabled = false
            } else {
                uvCheckBox.isEnabled = true
            }
            val opStatus = selected.operationStatus(Fido2Operation.HMAC_SECRET)
            statusHint.text = when {
                !selected.available -> SshSkDisplay.statusDetail(selected.status)
                !opStatus.available -> SshSkDisplay.statusDetail(opStatus)
                else -> " "
            }
        }

        sourceCombo.addActionListener { syncSourceControls() }
        syncSourceControls()
        installFocusOnOpen(labelField)

        val form = FormBuilder.create()
            .layout(FormLayout("left:pref, 7dlu, default:grow", "pref, 6dlu, pref, 6dlu, pref, 6dlu, pref, 6dlu, pref"))
            .add(I18n.getString("termora.masterpassword.slot.col.name") + ":").xy(1, 1).add(labelField).xy(3, 1)
            .add(I18n.getString("termora.keymgr.fido2.source") + ":").xy(1, 3).add(sourceCombo).xy(3, 3)
            .add(uvCheckBox).xyw(1, 5, 3)
            .add(defaultCheckBox).xyw(1, 7, 3)
            .add(statusHint).xyw(1, 9, 3)
            .build()

        val choice = JOptionPane.showConfirmDialog(
            owner,
            form,
            I18n.getString("termora.masterpassword.slot.add-fido2"),
            JOptionPane.OK_CANCEL_OPTION,
            JOptionPane.PLAIN_MESSAGE,
        )
        if (choice != JOptionPane.OK_OPTION) return

        val cap = sourceCombo.selectedItem as? Fido2ProviderCapabilities ?: return
        if (!cap.available || !cap.supports(Fido2Operation.HMAC_SECRET)) {
            JOptionPane.showMessageDialog(
                owner,
                statusHint.text.ifBlank { I18n.getString("termora.masterpassword.fido2.unsupported") },
                I18n.getString("termora.masterpassword.slot.add-fido2"),
                JOptionPane.WARNING_MESSAGE,
            )
            return
        }

        val slotLabel = labelField.text.trim()
        val requireUv = uvCheckBox.isSelected
        val setDefault = defaultCheckBox.isSelected

        runCancellableOperation(
            title = I18n.getString("termora.masterpassword.slot.add-fido2"),
            initialStatus = I18n.getString("termora.masterpassword.fido2.step1"),
            work = { updateStatus, setCancelAction, gate ->
                service.addFido2HmacSlot(
                    source = cap.source,
                    label = slotLabel,
                    requireUserVerification = requireUv,
                    setAsDefault = setDefault,
                    owner = owner,
                    onStatus = updateStatus,
                    onCancelReady = setCancelAction,
                    isCancelled = gate::isCancelled,
                    commitGate = gate,
                )
            },
            onSuccess = {
                reloadSlots()
                JOptionPane.showMessageDialog(
                    owner,
                    I18n.getString("termora.masterpassword.fido2.add-success"),
                    I18n.getString("termora.masterpassword.slot.add-fido2"),
                    JOptionPane.INFORMATION_MESSAGE,
                )
            },
        )
    }

    private fun onAddSshSlot() {
        if (!service.isEnabled()) return
        val labelField = JTextField(28)
        val publicKeyField = JTextField(32)
        val defaultCheckBox = JCheckBox(
            I18n.getString("termora.masterpassword.slot.as-default"),
            defaultUnlockSlotId == null,
        )
        installFocusOnOpen(publicKeyField)

        val form = FormBuilder.create()
            .layout(FormLayout("left:pref, 7dlu, default:grow", "pref, 6dlu, pref, 6dlu, pref"))
            .add(I18n.getString("termora.masterpassword.slot.col.name") + ":").xy(1, 1).add(labelField).xy(3, 1)
            .add(I18n.getString("termora.masterpassword.publickey") + ":").xy(1, 3).add(publicKeyField).xy(3, 3)
            .add(defaultCheckBox).xyw(1, 5, 3)
            .build()

        val choice = JOptionPane.showConfirmDialog(
            owner,
            form,
            I18n.getString("termora.masterpassword.slot.add-ssh"),
            JOptionPane.OK_CANCEL_OPTION,
            JOptionPane.PLAIN_MESSAGE,
        )
        if (choice != JOptionPane.OK_OPTION) return

        val pub = publicKeyField.text.trim()
        if (pub.isEmpty()) return
        val slotLabel = labelField.text.trim()
        val setDefault = defaultCheckBox.isSelected

        runCancellableOperation(
            title = I18n.getString("termora.masterpassword.slot.add-ssh"),
            initialStatus = I18n.getString("termora.masterpassword.unlock.ssh-progress"),
            work = { _, setCancelAction, gate ->
                service.addSshAgentSlot(
                    publicKeyText = pub,
                    label = slotLabel,
                    setAsDefault = setDefault,
                    onCancelReady = setCancelAction,
                    isCancelled = gate::isCancelled,
                    commitGate = gate,
                )
            },
            onSuccess = {
                reloadSlots()
                JOptionPane.showMessageDialog(
                    owner,
                    I18n.getString("termora.masterpassword.test-success"),
                    I18n.getString("termora.masterpassword.slot.add-ssh"),
                    JOptionPane.INFORMATION_MESSAGE,
                )
            },
        )
    }

    private fun onTestSelectedSlot() {
        val slot = selectedSlot() ?: return
        runCancellableOperation(
            title = I18n.getString("termora.masterpassword.test"),
            initialStatus = I18n.getString("termora.masterpassword.unlock.slot-progress", slotLabelOrType(slot)),
            work = { updateStatus, setCancelAction, gate ->
                service.testSlotDetailed(
                    slotId = slot.id,
                    owner = owner,
                    onStatus = updateStatus,
                    onCancelReady = setCancelAction,
                    isCancelled = gate::isCancelled,
                )
            },
            onSuccess = { res ->
                when (res) {
                    is SlotUnlockResult.Success -> {
                        JOptionPane.showMessageDialog(
                            owner,
                            I18n.getString("termora.masterpassword.test-success-generic"),
                            I18n.getString("termora.masterpassword.test"),
                            JOptionPane.INFORMATION_MESSAGE,
                        )
                    }

                    is SlotUnlockResult.Failed -> {
                        if (!res.cancelled) {
                            JOptionPane.showMessageDialog(
                                owner,
                                res.reason,
                                I18n.getString("termora.masterpassword.test"),
                                JOptionPane.WARNING_MESSAGE,
                            )
                        }
                    }
                }
            },
        )
    }

    private fun onToggleDefaultSlot() {
        val slot = selectedSlot() ?: return
        if (slot.id == defaultUnlockSlotId) {
            service.setDefaultUnlockSlot(null)
        } else {
            service.setDefaultUnlockSlot(slot.id)
        }
        reloadSlots()
    }

    private fun onRemoveSelectedSlot() {
        val slot = selectedSlot() ?: return
        val confirm = JOptionPane.showConfirmDialog(
            owner,
            I18n.getString("termora.masterpassword.slot.remove-confirm", slotLabelOrType(slot)),
            I18n.getString("termora.masterpassword.slot.remove"),
            JOptionPane.YES_NO_OPTION,
            JOptionPane.WARNING_MESSAGE,
        )
        if (confirm == JOptionPane.YES_OPTION) {
            service.removeSlot(slot.id)
            reloadSlots()
        }
    }

    private fun <T> runCancellableOperation(
        title: String,
        initialStatus: String,
        cancellable: Boolean = true,
        work: (
            updateStatus: (String) -> Unit,
            setCancelAction: ((() -> Unit) -> Unit),
            gate: SlotOperationGate,
        ) -> T,
        onSuccess: (T) -> Unit,
    ) {
        val dialog = JDialog(owner, title, Dialog.ModalityType.APPLICATION_MODAL).apply {
            isResizable = false
            defaultCloseOperation = JDialog.DO_NOTHING_ON_CLOSE
        }
        val statusLabel = JLabel(initialStatus)
        val progressBar = JProgressBar().apply { isIndeterminate = true }
        val gate = SlotOperationGate()
        val cancelRef = AtomicReference<(() -> Unit)?>(null)
        lateinit var cancelButton: JButton

        fun triggerCancel() {
            if (!cancellable) return
            if (gate.isCancelled()) return
            // 后台已开始写库时取消无效：保持弹窗直至 done() 展示真实结果，避免「显示已取消、实际已落盘」
            if (!gate.cancel()) {
                cancelButton.isEnabled = false
                return
            }
            cancelButton.isEnabled = false
            cancelRef.getAndSet(null)?.let { runCatching { it() } }
            dialog.isVisible = false
            dialog.dispose()
        }

        cancelButton = JButton(I18n.getString("termora.cancel")).apply {
            isEnabled = cancellable
            addActionListener { triggerCancel() }
        }
        if (cancellable) {
            dialog.addWindowListener(object : WindowAdapter() {
                override fun windowClosing(e: WindowEvent?) {
                    triggerCancel()
                }
            })
        }

        val content = JPanel(BorderLayout(8, 10)).apply {
            border = BorderFactory.createEmptyBorder(16, 20, 14, 20)
            add(statusLabel, BorderLayout.NORTH)
            add(progressBar, BorderLayout.CENTER)
            if (cancellable) {
                val btnRow = JPanel(FlowLayout(FlowLayout.RIGHT, 0, 0))
                btnRow.add(cancelButton)
                add(btnRow, BorderLayout.SOUTH)
            }
        }
        dialog.contentPane = content
        dialog.pack()
        dialog.size = Dimension(maxOf(360, dialog.size.width), dialog.size.height)
        dialog.setLocationRelativeTo(owner)

        val worker = object : SwingWorker<T, Unit>() {
            override fun doInBackground(): T {
                return work(
                    { msg ->
                        SwingUtilities.invokeLater {
                            if (msg.isNotBlank()) statusLabel.text = msg
                        }
                    },
                    { fn ->
                        cancelRef.set(fn)
                        if (gate.isCancelled()) {
                            cancelRef.getAndSet(null)?.let { runCatching { it() } }
                        }
                    },
                    gate,
                )
            }

            override fun done() {
                if (dialog.isDisplayable) {
                    dialog.isVisible = false
                    dialog.dispose()
                }
                if (gate.isCancelled()) {
                    return
                }
                try {
                    onSuccess(get())
                } catch (e: ExecutionException) {
                    val cause = e.cause ?: e
                    if (cause is app.termora.fido2.Fido2Exception.Cancelled || cause is SshAgentCancelledException) {
                        return
                    }
                    JOptionPane.showMessageDialog(
                        owner,
                        SshSkDisplay.formatException(cause),
                        title,
                        JOptionPane.WARNING_MESSAGE,
                    )
                } catch (e: Exception) {
                    JOptionPane.showMessageDialog(
                        owner,
                        SshSkDisplay.formatException(e),
                        title,
                        JOptionPane.WARNING_MESSAGE,
                    )
                }
            }
        }

        worker.execute()
        dialog.isVisible = true
    }

    private fun reloadSlots() {
        val enabled = service.isEnabled()
        val vault = if (enabled) service.loadOrMigrateVault() else null
        defaultUnlockSlotId = vault?.defaultUnlockSlotId
        val nonPassword = vault?.slots?.filter { it.type != KeySlotTypes.PASSWORD }.orEmpty()
        slotTableModel.update(nonPassword, defaultUnlockSlotId)
        if (nonPassword.isNotEmpty() && slotTable.selectedRow < 0) {
            slotTable.setRowSelectionInterval(0, 0)
        }
        refreshButtons()
    }

    private fun refreshButtons() {
        val enabled = service.isEnabled()
        changePasswordButton.isEnabled = enabled
        slotTable.isEnabled = enabled
        addFido2Button.isEnabled = enabled
        addSshButton.isEnabled = enabled

        val selected = if (enabled) selectedSlot() else null
        val avail = selected?.let { service.availabilityFor(it) }
        testSlotButton.isEnabled = selected != null && avail?.available == true
        removeSlotButton.isEnabled = selected != null

        val isDefault = selected != null && selected.id == defaultUnlockSlotId
        defaultSlotButton.text = if (isDefault) {
            I18n.getString("termora.masterpassword.slot.clear-default")
        } else {
            I18n.getString("termora.masterpassword.slot.set-default")
        }
        defaultSlotButton.isEnabled = selected != null && (isDefault || avail?.available == true)
    }

    private fun selectedSlot(): KeySlotRecord? {
        val row = slotTable.selectedRow
        if (row < 0) return null
        return slotTableModel.slotAt(row)
    }

    private fun revert(box: JComboBox<*>, value: Boolean) {
        updating = true
        box.selectedItem = value
        updating = false
    }

    private fun askSinglePassword(title: String, message: String): CharArray? {
        val field = JPasswordField(24)
        installFocusOnOpen(field)
        val panel = JPanel(BorderLayout(0, 6)).apply {
            add(JLabel(message), BorderLayout.NORTH)
            add(field, BorderLayout.CENTER)
        }
        val choice = JOptionPane.showConfirmDialog(
            owner,
            panel,
            title,
            JOptionPane.OK_CANCEL_OPTION,
            JOptionPane.PLAIN_MESSAGE,
        )
        val pwd = field.password
        if (choice != JOptionPane.OK_OPTION || pwd.isEmpty()) {
            Arrays.fill(pwd, 0.toChar())
            return null
        }
        return pwd
    }

    private fun askNewPassword(title: String, message: String): CharArray? {
        val pwdField = JPasswordField(24)
        val confirmField = JPasswordField(24)
        installFocusOnOpen(pwdField)

        val form = FormBuilder.create()
            .layout(FormLayout("left:pref, 7dlu, default:grow", "pref, 6dlu, pref, 5dlu, pref"))
            .add(message).xyw(1, 1, 3)
            .add(I18n.getString("termora.masterpassword.new-password") + ":").xy(1, 3).add(pwdField).xy(3, 3)
            .add(I18n.getString("termora.masterpassword.confirm-password") + ":").xy(1, 5).add(confirmField).xy(3, 5)
            .build()

        val choice = JOptionPane.showConfirmDialog(
            owner,
            form,
            title,
            JOptionPane.OK_CANCEL_OPTION,
            JOptionPane.PLAIN_MESSAGE,
        )
        val pwd = pwdField.password
        val confirm = confirmField.password
        try {
            if (choice != JOptionPane.OK_OPTION || pwd.isEmpty()) {
                Arrays.fill(pwd, 0.toChar())
                return null
            }
            if (!Arrays.equals(pwd, confirm)) {
                Arrays.fill(pwd, 0.toChar())
                JOptionPane.showMessageDialog(
                    owner,
                    I18n.getString("termora.masterpassword.password-mismatch"),
                    title,
                    JOptionPane.WARNING_MESSAGE,
                )
                return null
            }
            return pwd
        } finally {
            Arrays.fill(confirm, 0.toChar())
        }
    }

    private fun installFocusOnOpen(component: JComponent) {
        component.addAncestorListener(object : AncestorListener {
            override fun ancestorAdded(event: AncestorEvent) {
                SwingUtilities.invokeLater { component.requestFocusInWindow() }
            }

            override fun ancestorRemoved(event: AncestorEvent) = Unit
            override fun ancestorMoved(event: AncestorEvent) = Unit
        })
    }

    private fun formatTooltipText(text: String): String {
        if (text.length <= 80) return text
        val escaped = text
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
        return "<html>${escaped.chunked(80).joinToString("<br>")}</html>"
    }

    private fun slotLabelOrType(slot: KeySlotRecord): String {
        return slot.label.ifBlank { slotTypeDisplay(slot.type) }
    }

    private fun slotTypeDisplay(type: String): String = when (type) {
        KeySlotTypes.FIDO2_HMAC -> I18n.getString("termora.masterpassword.slot.type.fido2")
        KeySlotTypes.SSH_AGENT -> I18n.getString("termora.masterpassword.slot.type.ssh")
        else -> I18n.getString("termora.masterpassword.slot.type.unknown", type)
    }

    private inner class SlotTableModel : AbstractTableModel() {
        private var items: List<KeySlotRecord> = emptyList()
        private var defaultId: String? = null

        private val columns = arrayOf(
            I18n.getString("termora.masterpassword.slot.col.name"),
            I18n.getString("termora.masterpassword.slot.col.type"),
            I18n.getString("termora.masterpassword.slot.col.detail"),
            I18n.getString("termora.masterpassword.slot.col.default"),
        )

        fun update(slots: List<KeySlotRecord>, defaultSlotId: String?) {
            items = slots
            defaultId = defaultSlotId
            fireTableDataChanged()
        }

        fun slotAt(row: Int): KeySlotRecord? = items.getOrNull(row)

        override fun getRowCount(): Int = items.size
        override fun getColumnCount(): Int = columns.size
        override fun getColumnName(column: Int): String = columns[column]

        override fun getValueAt(rowIndex: Int, columnIndex: Int): Any {
            val slot = items[rowIndex]
            return when (columnIndex) {
                0 -> slotLabelOrType(slot)
                1 -> slotTypeDisplay(slot.type)
                2 -> formatDetail(slot)
                3 -> if (slot.id == defaultId) I18n.getString("termora.masterpassword.slot.default-badge") else ""
                else -> ""
            }
        }

        fun fullTextAt(rowIndex: Int, columnIndex: Int): String {
            val slot = items.getOrNull(rowIndex) ?: return ""
            if (columnIndex == 2 && slot.type == KeySlotTypes.SSH_AGENT) {
                val avail = service.availabilityFor(slot)
                val pub = slot.params[SshAgentSlotProvider.PARAM_PUBLIC_KEY].orEmpty().trim()
                return appendAvailabilityReason(pub.ifBlank { slot.type }, avail)
            }
            return getValueAt(rowIndex, columnIndex).toString()
        }

        private fun formatDetail(slot: KeySlotRecord): String {
            val avail = service.availabilityFor(slot)
            val base = when (slot.type) {
                KeySlotTypes.FIDO2_HMAC -> {
                    val sourceLabel = slot.params[Fido2HmacSlotProvider.PARAM_SOURCE]
                        ?.let { runCatching { Fido2Source.valueOf(it) }.getOrNull() }
                        ?.let(SshSkDisplay::sourceLabel)
                        ?: "FIDO2"
                    val uv = slot.params[Fido2HmacSlotProvider.PARAM_UV]?.toBooleanStrictOrNull() == true
                    val uvText = if (uv) "PIN/UV" else "UP"
                    "$sourceLabel ($uvText)"
                }

                KeySlotTypes.SSH_AGENT -> {
                    val pub = slot.params[SshAgentSlotProvider.PARAM_PUBLIC_KEY].orEmpty().trim()
                    val algo = pub.substringBefore(' ', "ssh")
                    val payload = pub.substringAfter(' ', "").trim()
                    val digest = if (payload.length > 24) "${payload.take(24)}..." else payload
                    if (digest.isNotEmpty()) "$algo · $digest" else algo
                }

                else -> slot.type
            }
            return appendAvailabilityReason(base, avail)
        }

        private fun appendAvailabilityReason(base: String, avail: SlotAvailability): String {
            return if (!avail.available || !avail.autoAttemptAllowed) {
                val reason = avail.reason.orEmpty()
                if (reason.isNotBlank()) "$base · $reason" else base
            } else {
                base
            }
        }
    }

    override fun getIcon(isSelected: Boolean): Icon = Icons.locked
    override fun getTitle(): String = I18n.getString("termora.settings.security")
    override fun getIdentifier(): String = "Security"
    override fun getAnchor(): OptionsPane.Anchor = OptionsPane.Anchor.After("Appearance")
    override fun getJComponent(): JComponent = this
}
