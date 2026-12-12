package app.termora.keymgr

import app.termora.*
import app.termora.account.AccountOwner
import app.termora.account.TeamRole
import app.termora.actions.AnAction
import app.termora.actions.AnActionEvent
import app.termora.database.OwnerType
import app.termora.fido2.Fido2Credential
import app.termora.fido2.Fido2EnrollRequest
import app.termora.fido2.Fido2Exception
import app.termora.fido2.Fido2Operation
import app.termora.fido2.Fido2ProviderCapabilities
import app.termora.fido2.Fido2Service
import app.termora.fido2.Fido2Source
import app.termora.plugin.internal.ssh.SSHProtocolProvider
import app.termora.ssh.mldsa.MlDsa44Ed25519
import app.termora.ssh.sk.SshSkDisplay
import app.termora.ssh.sk.SshSkKeys
import app.termora.tree.Filter
import app.termora.tree.HostTreeNode
import app.termora.tree.NewHostTreeDialog
import com.formdev.flatlaf.extras.components.FlatComboBox
import com.formdev.flatlaf.extras.components.FlatTable
import com.formdev.flatlaf.extras.components.FlatTextArea
import com.formdev.flatlaf.icons.FlatFileViewFileIcon
import com.formdev.flatlaf.ui.FlatTextBorder
import com.jgoodies.forms.builder.FormBuilder
import com.jgoodies.forms.layout.FormLayout
import org.apache.commons.codec.binary.Base64
import org.apache.commons.io.IOUtils
import org.apache.commons.io.file.PathUtils
import org.apache.commons.lang3.time.DateFormatUtils
import org.apache.sshd.common.config.keys.FilePasswordProvider
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.config.keys.writer.openssh.OpenSSHKeyPairResourceWriter
import org.apache.sshd.common.keyprovider.FileKeyPairProvider
import org.apache.sshd.common.keyprovider.KeyPairProvider
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.Window
import java.awt.event.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.KeyPair
import java.util.*
import java.util.concurrent.ExecutionException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.swing.*
import javax.swing.border.EmptyBorder
import kotlin.io.path.writeText

class KeyManagerPanel(private val accountOwner: AccountOwner) : JPanel(BorderLayout()) {
    val keyPairTable = FlatTable()
    val keyPairTableModel = KeyPairTableModel()

    private val keyManager get() = KeyManager.getInstance()
    private val generateBtn = JButton(I18n.getString("termora.keymgr.generate"))
    private val importBtn = JButton(I18n.getString("termora.keymgr.import"))
    private val readResidentBtn = JButton(I18n.getString("termora.keymgr.fido2.read-resident"))
    private val exportBtn = JButton(I18n.getString("termora.keymgr.export"))
    private val editBtn = JButton(I18n.getString("termora.keymgr.edit"))
    private val deleteBtn = JButton(I18n.getString("termora.remove"))
    private val sshCopyIdBtn = JButton("ssh-copy-id")

    init {
        initView()
        initEvents()
        preventImportantData()
    }


    private fun initView() {

        exportBtn.isEnabled = false
        editBtn.isEnabled = false
        sshCopyIdBtn.isEnabled = false
        deleteBtn.isEnabled = false
        updateReadResidentButtonState()

        keyPairTableModel.addColumn(I18n.getString("termora.keymgr.table.name"))
        keyPairTableModel.addColumn(I18n.getString("termora.keymgr.table.type"))
        keyPairTableModel.addColumn(I18n.getString("termora.keymgr.table.length"))
        keyPairTableModel.addColumn(I18n.getString("termora.keymgr.table.remark"))
        keyPairTable.model = keyPairTableModel
        keyPairTable.fillsViewportHeight = true

        for (pair in keyManager.getOhKeyPairs(accountOwner.id)) {
            keyPairTableModel.addRow(arrayOf(pair))
        }

        val formMargin = "4dlu"
        val layout = FormLayout(
            "default:grow",
            "pref, $formMargin, pref, $formMargin, pref, $formMargin, pref, $formMargin, pref, $formMargin, pref, 16dlu, pref"
        )

        var rows = 1
        val step = 2

        add(JScrollPane(keyPairTable).apply {
            border = BorderFactory.createMatteBorder(1, 1, 1, 1, DynamicColor.BorderColor)
        }, BorderLayout.CENTER)

        if (accountOwner.type == OwnerType.User || (accountOwner.type == OwnerType.Team && accountOwner.role != TeamRole.Visitor.name)) {
            add(
                FormBuilder.create().layout(layout).padding(EmptyBorder(0, 12, 0, 0))
                    .add(generateBtn).xy(1, rows).apply { rows += step }
                    .add(editBtn).xy(1, rows).apply { rows += step }
                    .add(importBtn).xy(1, rows).apply { rows += step }
                    .add(readResidentBtn).xy(1, rows).apply { rows += step }
                    .add(exportBtn).xy(1, rows).apply { rows += step }
                    .add(deleteBtn).xy(1, rows).apply { rows += step }
                    .add(sshCopyIdBtn).xy(1, rows).apply { rows += step }
                    .build(), BorderLayout.EAST)
        }

        border = BorderFactory.createEmptyBorder(12, 12, 12, 12)

    }

    private fun updateReadResidentButtonState() {
        val capabilities = Fido2Service.getInstance().probeAll()
        val residentAvailable = capabilities.any { it.supports(Fido2Operation.LIST_RESIDENT) }
        readResidentBtn.isEnabled = residentAvailable
        if (!residentAvailable) {
            val gateReason = capabilities
                .map { it.operationStatus(Fido2Operation.LIST_RESIDENT) }
                .firstOrNull { !it.available }
                ?.let(SshSkDisplay::statusDetail)
                ?: I18n.getString("termora.keymgr.fido2.no-source")
            readResidentBtn.toolTipText = gateReason
        } else {
            readResidentBtn.toolTipText = null
        }
    }

    private fun initEvents() {
        generateBtn.addActionListener {
            val owner = SwingUtilities.getWindowAncestor(this)
            val dialog = GenerateKeyDialog(owner)
            dialog.setLocationRelativeTo(owner)
            dialog.isVisible = true
            if (dialog.ohKeyPair != OhKeyPair.empty) {
                val keyPair = dialog.ohKeyPair
                keyManager.addOhKeyPair(keyPair, accountOwner)
                keyPairTableModel.addRow(arrayOf(keyPair))
            }
        }

        deleteBtn.addActionListener {
            if (keyPairTable.selectedRowCount > 0) {
                if (OptionPane.showConfirmDialog(
                        SwingUtilities.getWindowAncestor(this),
                        I18n.getString("termora.keymgr.delete-warning"),
                        messageType = JOptionPane.WARNING_MESSAGE
                    ) == JOptionPane.YES_OPTION
                ) {
                    val rows = keyPairTable.selectedRows.sorted().reversed()
                    for (row in rows) {
                        val id = keyPairTableModel.getOhKeyPair(row).id
                        KeyManager.getInstance().removeOhKeyPair(id)
                        keyPairTableModel.removeRow(row)
                    }
                }
            }
        }

        importBtn.addActionListener {
            val dialog = ImportKeyDialog(SwingUtilities.getWindowAncestor(this))
            dialog.isVisible = true
            if (dialog.ohKeyPair != OhKeyPair.empty) {
                keyManager.addOhKeyPair(dialog.ohKeyPair, accountOwner)
                keyPairTableModel.addRow(arrayOf(dialog.ohKeyPair))
            }
        }

        readResidentBtn.addActionListener {
            val owner = SwingUtilities.getWindowAncestor(this) ?: return@addActionListener
            val residentCapabilities = Fido2Service.getInstance().probeAll()
                .filter { it.supports(Fido2Operation.LIST_RESIDENT) }
            if (residentCapabilities.isEmpty()) {
                updateReadResidentButtonState()
                OptionPane.showMessageDialog(
                    owner,
                    readResidentBtn.toolTipText ?: I18n.getString("termora.keymgr.fido2.no-source"),
                    messageType = JOptionPane.WARNING_MESSAGE,
                )
                return@addActionListener
            }
            val dialog = ReadResidentKeysDialog(owner, residentCapabilities)
            dialog.setLocationRelativeTo(owner)
            dialog.isVisible = true
            for (imported in dialog.importedKeyPairs) {
                keyManager.addOhKeyPair(imported, accountOwner)
                keyPairTableModel.addRow(arrayOf(imported))
            }
        }

        editBtn.addActionListener {
            val row = keyPairTable.selectedRow
            if (row >= 0) {
                val owner = SwingUtilities.getWindowAncestor(this)
                var ohKeyPair = keyPairTableModel.getOhKeyPair(row)
                val dialog = GenerateKeyDialog(
                    owner,
                    ohKeyPair,
                    true
                )
                dialog.setLocationRelativeTo(owner)
                dialog.title = ohKeyPair.name
                dialog.isVisible = true
                ohKeyPair = dialog.ohKeyPair

                if (ohKeyPair != OhKeyPair.empty) {
                    keyManager.addOhKeyPair(ohKeyPair, accountOwner)
                    keyPairTableModel.setValueAt(ohKeyPair, row, 0)
                    keyPairTableModel.fireTableRowsUpdated(row, row)
                }
            }
        }

        exportBtn.addActionListener(object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent) {
                val keyPairs = keyPairTable.selectedRows.map { keyPairTableModel.getOhKeyPair(it) }
                if (keyPairs.isEmpty()) {
                    return
                }

                val owner = SwingUtilities.getWindowAncestor(this@KeyManagerPanel)
                val hasPlatformBoundSk = keyPairs.any { kp ->
                    val source = SshSkKeys.inspectMetadata(kp)?.source
                    source == Fido2Source.WINDOWS_HELLO || source == Fido2Source.MAC_SECURE_ENCLAVE
                }
                if (hasPlatformBoundSk) {
                    val choice = OptionPane.showConfirmDialog(
                        owner,
                        I18n.getString("termora.keymgr.fido2.export-platform-warning"),
                        title = I18n.getString("termora.keymgr.export"),
                        messageType = JOptionPane.WARNING_MESSAGE,
                        optionType = JOptionPane.OK_CANCEL_OPTION,
                    )
                    if (choice != JOptionPane.OK_OPTION) {
                        return
                    }
                }

                val fileChooser = FileChooser()
                fileChooser.fileSelectionMode = JFileChooser.FILES_ONLY
                fileChooser.win32Filters.add(Pair("Zip files", listOf("zip")))
                fileChooser.showSaveDialog(owner, "key-export.zip")
                    .thenAccept { file ->
                        if (file != null) {
                            SwingUtilities.invokeLater { exportKeyPairs(file, keyPairs) }
                        }
                    }

            }
        })

        sshCopyIdBtn.addActionListener(object : AnAction() {
            override fun actionPerformed(evt: AnActionEvent) {
                sshCopyId(evt)
            }
        })

        keyPairTable.selectionModel.addListSelectionListener {
            exportBtn.isEnabled = keyPairTable.selectedRowCount > 0
            editBtn.isEnabled = exportBtn.isEnabled
            deleteBtn.isEnabled = exportBtn.isEnabled
            sshCopyIdBtn.isEnabled = exportBtn.isEnabled
        }
    }

    private fun preventImportantData() {
        if (accountOwner.isVisitorMode()) {
            generateBtn.isVisible = false
            editBtn.isVisible = false
            deleteBtn.isVisible = false
            importBtn.isVisible = false
            readResidentBtn.isVisible = false
            exportBtn.isVisible = false
            sshCopyIdBtn.isVisible = false
        }
    }

    private fun sshCopyId(evt: AnActionEvent) {
        val keyPairs = keyPairTable.selectedRows.map { keyPairTableModel.getOhKeyPair(it) }
        val publicKeys = mutableListOf<Pair<String, String>>()
        for (keyPair in keyPairs) {
            val publicKey = OhKeyPairKeyPairProvider.generateKeyPair(keyPair).public
            val baos = ByteArrayOutputStream()
            OpenSSHKeyPairResourceWriter.INSTANCE.writePublicKey(publicKey, keyPair.name, baos)
            publicKeys.add(Pair(keyPair.name, baos.toString(Charsets.UTF_8)))
        }

        if (publicKeys.isEmpty()) {
            return
        }

        val owner = SwingUtilities.getWindowAncestor(this) ?: return
        val hostTreeDialog = NewHostTreeDialog(owner, filter = object : Filter {
            override fun filter(node: Any): Boolean {
                return node is HostTreeNode && node.host.protocol == SSHProtocolProvider.PROTOCOL
            }
        })
        hostTreeDialog.setTreeName("KeyManagerPanel.SSHCopyIdTree")
        hostTreeDialog.isVisible = true
        val hosts = hostTreeDialog.hosts
        if (hosts.isEmpty()) {
            return
        }

        SSHCopyIdDialog(owner, hosts, publicKeys).start()
    }

    private fun exportKeyPairs(file: File, keyPairs: List<OhKeyPair>) {
        file.outputStream().use { fis ->
            val names = mutableMapOf<String, Int>()
            ZipOutputStream(fis).use { zos ->
                for (keyPair in keyPairs) {
                    val pubNameCount = names.getOrPut(keyPair.name + ".pub") { 0 }
                    val priNameCount = names.getOrPut(keyPair.name) { 0 }
                    val kp = OhKeyPairKeyPairProvider.generateKeyPair(keyPair)
                    val publicKey = kp.public
                    val privateKey = kp.private

                    zos.putNextEntry(ZipEntry("${keyPair.name}${if (pubNameCount > 0) ".${pubNameCount}" else String()}.pub"))
                    OpenSSHKeyPairResourceWriter.INSTANCE.writePublicKey(publicKey, null, zos)
                    zos.closeEntry()

                    zos.putNextEntry(ZipEntry("${keyPair.name}${if (priNameCount > 0) ".${priNameCount}" else String()}"))
                    OpenSSHKeyPairResourceWriter.INSTANCE.writePrivateKey(
                        KeyPair(publicKey, privateKey),
                        null,
                        null,
                        zos
                    )
                    zos.closeEntry()


                    names[keyPair.name + ".pub"] = pubNameCount + 1
                    names[keyPair.name] = priNameCount + 1
                }
            }
        }

        OptionPane.openFileInFolder(
            SwingUtilities.getWindowAncestor(this),
            file, I18n.getString("termora.keymgr.export-done-open-folder"),
            I18n.getString("termora.keymgr.export-done")
        )
    }

    private class GenerateKeyDialog(
        owner: Window,
        var ohKeyPair: OhKeyPair = OhKeyPair.empty,
        val editable: Boolean = false,
    ) : DialogWrapper(owner) {
        private val formMargin = "7dlu"
        private val typeComboBox = FlatComboBox<String>()
        private val lengthComboBox = FlatComboBox<Int>()
        private val nameTextField = OutlineTextField(32)
        private val remarkTextField = OutlineTextField()
        private val publicKeyTextArea = FlatTextArea()
        private val savePublicKeyBtn = JButton(I18n.getString("termora.save"))
        private val okAction = super.createOkAction()

        private val fido2Capabilities: List<Fido2ProviderCapabilities> = Fido2Service.getInstance().probeAll()
        private val fido2SourceComboBox = FlatComboBox<Fido2ProviderCapabilities>()
        private val fido2ReadOnlySourceField = OutlineTextField()
        private val fido2ApplicationTextField = OutlineTextField()
        private val fido2VerifyRequiredCheckBox = JCheckBox(I18n.getString("termora.keymgr.fido2.verify-required"))
        private val fido2ResidentKeyCheckBox = JCheckBox(I18n.getString("termora.keymgr.fido2.resident-key"))
        private val fido2StatusLabel = JLabel()
        private val fido2OptionsPanel = JPanel(BorderLayout())

        private var enrollWorker: SwingWorker<Fido2Credential, String>? = null
        private var enrolling = false

        init {
            isModal = true
            title = I18n.getString("termora.keymgr.title")

            typeComboBox.addItem(OhKeyPair.TYPE_RSA)
            typeComboBox.addItem(OhKeyPair.TYPE_ED25519)
            typeComboBox.addItem(OhKeyPair.TYPE_MLDSA44_ED25519)
            typeComboBox.addItem(OhKeyPair.TYPE_ECDSA_SHA2_NISTP256)
            typeComboBox.addItem(OhKeyPair.TYPE_ECDSA_SHA2_NISTP384)
            typeComboBox.addItem(OhKeyPair.TYPE_ECDSA_SHA2_NISTP521)
            typeComboBox.addItem(OhKeyPair.TYPE_ED25519_SK)
            typeComboBox.addItem(OhKeyPair.TYPE_ECDSA_SK)

            // 默认 RSA
            lengthComboBox.addItem(1024)
            lengthComboBox.addItem(1024 * 2)
            lengthComboBox.addItem(1024 * 3)
            lengthComboBox.addItem(1024 * 4)
            lengthComboBox.addItem(1024 * 8)
            lengthComboBox.selectedItem = 1024 * 2

            nameTextField.text = "${typeComboBox.selectedItem}_${lengthComboBox.selectedItem}"

            publicKeyTextArea.rows = 6
            publicKeyTextArea.lineWrap = true
            publicKeyTextArea.wrapStyleWord = false
            publicKeyTextArea.isEditable = false
            publicKeyTextArea.autoscrolls = false
            publicKeyTextArea.border = BorderFactory.createEmptyBorder(4, 4, 4, 4)
            savePublicKeyBtn.isEnabled = false

            fido2ApplicationTextField.text = SshSkKeys.DEFAULT_APPLICATION
            fido2ReadOnlySourceField.isEditable = false
            fido2StatusLabel.font = fido2StatusLabel.font.deriveFont((fido2StatusLabel.font.size2D - 1f).coerceAtLeast(10f))
            fido2SourceComboBox.renderer = object : DefaultListCellRenderer() {
                override fun getListCellRendererComponent(
                    list: JList<*>?,
                    value: Any?,
                    index: Int,
                    isSelected: Boolean,
                    cellHasFocus: Boolean,
                ): Component {
                    val component = super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus)
                    if (value is Fido2ProviderCapabilities) {
                        val label = SshSkDisplay.sourceLabel(value.source)
                        val algo = selectedSkAlgorithm()
                        val unavailable = algo?.let { SshSkDisplay.enrollUnavailableReason(value, it) }
                        text = if (unavailable != null) {
                            val shortReason = value.status.reason
                                ?.takeIf { !value.available || !value.supports(Fido2Operation.ENROLL) }
                                ?.let(SshSkDisplay::reasonLabel)
                                ?: I18n.getString("termora.fido2.status.unavailable")
                            "$label ($shortReason)"
                        } else {
                            label
                        }
                        if (!isSelected && unavailable != null) {
                            foreground = UIManager.getColor("Label.disabledForeground")
                        }
                    }
                    return component
                }
            }
            for (capability in fido2Capabilities) {
                fido2SourceComboBox.addItem(capability)
            }
            buildFido2OptionsPanel()
            fido2OptionsPanel.isVisible = false

            initEvents()

            if (editable) {
                typeComboBox.isEnabled = false
                lengthComboBox.isEnabled = false
                typeComboBox.selectedItem = ohKeyPair.type
                lengthComboBox.selectedItem = ohKeyPair.length
                nameTextField.text = ohKeyPair.name
                remarkTextField.text = ohKeyPair.remark
                val baos = ByteArrayOutputStream()
                val keyPair = OhKeyPairKeyPairProvider.generateKeyPair(ohKeyPair)
                OpenSSHKeyPairResourceWriter.INSTANCE
                    .writePublicKey(keyPair.public, null, baos)
                publicKeyTextArea.text = baos.toString()
                savePublicKeyBtn.isEnabled = true

                if (SshSkKeys.isSkKeyType(ohKeyPair.type)) {
                    val metadata = SshSkKeys.inspectMetadata(ohKeyPair)
                    fido2ReadOnlySourceField.text = metadata?.let { SshSkDisplay.sourceLabel(it.source) }.orEmpty()
                    fido2ApplicationTextField.text = metadata?.application.orEmpty()
                    fido2ApplicationTextField.isEditable = false
                    fido2VerifyRequiredCheckBox.isSelected = metadata?.userVerificationRequired == true
                    fido2VerifyRequiredCheckBox.isEnabled = false
                    fido2ResidentKeyCheckBox.isSelected = metadata?.residentKey == true
                    fido2ResidentKeyCheckBox.isEnabled = false
                    fido2StatusLabel.isVisible = false
                    fido2OptionsPanel.isVisible = true
                }
            } else {
                val itemListener = ItemListener { e ->
                    if (e.stateChange == ItemEvent.SELECTED) {
                        nameTextField.text = "${typeComboBox.selectedItem}_${lengthComboBox.selectedItem}"
                    }
                }
                typeComboBox.addItemListener(itemListener)
                lengthComboBox.addItemListener(itemListener)
                nameTextField.addKeyListener(object : KeyAdapter() {
                    override fun keyTyped(e: KeyEvent) {
                        if (Character.isDefined(e.keyChar)) {
                            typeComboBox.removeItemListener(itemListener)
                            lengthComboBox.removeItemListener(itemListener)
                        }
                    }
                })
            }

            init()

            pack()
            size = Dimension(subDialogWidth(), size.height)

        }

        private fun buildFido2OptionsPanel() {
            val layout = FormLayout(
                "left:pref, $formMargin, 0dlu:grow",
                "pref, $formMargin, pref, 4dlu, pref, 2dlu, pref, 4dlu, pref"
            )
            val sourceControl: JComponent = if (editable) fido2ReadOnlySourceField else fido2SourceComboBox
            val inner = FormBuilder.create().layout(layout)
                .add("${I18n.getString("termora.keymgr.fido2.source")}:").xy(1, 1)
                .add(sourceControl).xy(3, 1)
                .add("${I18n.getString("termora.keymgr.fido2.application")}:").xy(1, 3)
                .add(fido2ApplicationTextField).xy(3, 3)
                .add(fido2VerifyRequiredCheckBox).xy(3, 5)
                .add(fido2ResidentKeyCheckBox).xy(3, 7)
                .add(fido2StatusLabel).xyw(1, 9, 3)
                .build()
            fido2OptionsPanel.add(inner, BorderLayout.CENTER)
        }

        override fun createCenterPanel(): JComponent {
            val layout = FormLayout(
                "left:pref, $formMargin, 0dlu:grow",
                "pref, $formMargin, pref, $formMargin, pref, $formMargin, pref, $formMargin, pref, $formMargin, pref, $formMargin, pref"
            )

            var rows = 1
            val step = 2
            return FormBuilder.create().layout(layout).padding("2dlu, $formMargin, $formMargin, $formMargin")
                .add("${I18n.getString("termora.keymgr.table.type")}:").xy(1, rows)
                .add(typeComboBox).xy(3, rows).apply { rows += step }
                .add("${I18n.getString("termora.keymgr.table.length")}:").xy(1, rows)
                .add(lengthComboBox).xy(3, rows).apply { rows += step }
                .add(fido2OptionsPanel).xyw(1, rows, 3).apply { rows += step }
                .add("${I18n.getString("termora.keymgr.table.name")}:").xy(1, rows)
                .add(nameTextField).xy(3, rows).apply { rows += step }
                .add("${I18n.getString("termora.keymgr.table.remark")}:").xy(1, rows)
                .add(remarkTextField).xy(3, rows).apply { rows += step }
                .add("PublicKey:").xy(1, rows)
                .add(JScrollPane(publicKeyTextArea).apply { border = FlatTextBorder() }).xy(3, rows)
                .apply { rows += step }
                .add(savePublicKeyBtn).xyw(1, rows, 3, "right, fill").apply { rows += step }
                .build()
        }

        private fun selectedSkAlgorithm() =
            (typeComboBox.selectedItem as? String)?.let(SshSkKeys::toFido2Algorithm)

        private fun selectBestFido2SourceFor(algorithm: app.termora.fido2.Fido2Algorithm) {
            val current = fido2SourceComboBox.selectedItem as? Fido2ProviderCapabilities
            if (current != null && SshSkDisplay.enrollUnavailableReason(current, algorithm) == null) {
                return
            }
            val preferred = fido2Capabilities.firstOrNull {
                SshSkDisplay.enrollUnavailableReason(it, algorithm) == null
            } ?: fido2Capabilities.firstOrNull()
            if (preferred != null) {
                fido2SourceComboBox.selectedItem = preferred
            }
        }

        private fun updateFido2OptionsState() {
            if (editable || ohKeyPair != OhKeyPair.empty) return
            val algo = selectedSkAlgorithm()
            if (algo == null) {
                fido2OptionsPanel.isVisible = false
                lengthComboBox.isEnabled = true
                okAction.isEnabled = true
                repackPreservingWidth()
                return
            }

            lengthComboBox.isEnabled = false
            fido2OptionsPanel.isVisible = true
            fido2SourceComboBox.repaint()

            val selectedCap = fido2SourceComboBox.selectedItem as? Fido2ProviderCapabilities
            val unavailableReason = SshSkDisplay.enrollUnavailableReason(selectedCap, algo)

            fido2VerifyRequiredCheckBox.isEnabled =
                !enrolling && unavailableReason == null && selectedCap?.supportsVerifyRequiredOption == true
            if (!fido2VerifyRequiredCheckBox.isEnabled) {
                fido2VerifyRequiredCheckBox.isSelected = false
            }

            fido2ResidentKeyCheckBox.isEnabled =
                !enrolling && unavailableReason == null && selectedCap?.supportsResidentOption == true
            if (!fido2ResidentKeyCheckBox.isEnabled) {
                fido2ResidentKeyCheckBox.isSelected = false
            }

            if (enrolling) {
                okAction.isEnabled = false
            } else if (unavailableReason != null) {
                fido2StatusLabel.foreground = UIManager.getColor("Component.error.focusedBorderColor")
                    ?: UIManager.getColor("Label.disabledForeground")
                fido2StatusLabel.text = "<html><body style='width:${FIDO2_STATUS_WRAP_WIDTH_PX}px'>${escapeHtml(unavailableReason)}</body></html>"
                fido2StatusLabel.isVisible = true
                okAction.isEnabled = false
            } else {
                fido2StatusLabel.text = ""
                fido2StatusLabel.isVisible = false
                okAction.isEnabled = true
            }
            repackPreservingWidth()
        }

        private fun repackPreservingWidth() {
            if (!isDisplayable) return
            val currentWidth = size.width.takeIf { it > 0 } ?: subDialogWidth()
            pack()
            size = Dimension(currentWidth, size.height)
        }

        private fun initEvents() {

            savePublicKeyBtn.addActionListener {
                val fileChooser = FileChooser()
                fileChooser.fileSelectionMode = JFileChooser.FILES_ONLY
                fileChooser.win32Filters.add(Pair("All Files", listOf("*")))
                fileChooser.showSaveDialog(this, "${nameTextField.text}.pub").thenAccept { file ->
                    file?.outputStream()?.use {
                        IOUtils.write(publicKeyTextArea.text, it, StandardCharsets.UTF_8)
                    }
                }
            }

            typeComboBox.addItemListener {
                if (it.stateChange == ItemEvent.SELECTED) {
                    lengthComboBox.removeAllItems()
                    when (typeComboBox.selectedItem) {
                        OhKeyPair.TYPE_ED25519 -> lengthComboBox.addItem(256)
                        OhKeyPair.TYPE_MLDSA44_ED25519 -> lengthComboBox.addItem(MlDsa44Ed25519.KEY_SIZE_BITS)
                        OhKeyPair.TYPE_RSA -> {
                            lengthComboBox.addItem(1024)
                            lengthComboBox.addItem(1024 * 2)
                            lengthComboBox.addItem(1024 * 3)
                            lengthComboBox.addItem(1024 * 4)
                            lengthComboBox.addItem(1024 * 8)
                            lengthComboBox.selectedItem = 1024 * 2
                        }

                        OhKeyPair.TYPE_ECDSA_SHA2_NISTP256 -> lengthComboBox.addItem(256)
                        OhKeyPair.TYPE_ECDSA_SHA2_NISTP384 -> lengthComboBox.addItem(384)
                        OhKeyPair.TYPE_ECDSA_SHA2_NISTP521 -> lengthComboBox.addItem(521)
                        OhKeyPair.TYPE_ED25519_SK,
                        OhKeyPair.TYPE_ECDSA_SK -> {
                            lengthComboBox.addItem(SshSkKeys.KEY_SIZE_BITS)
                            lengthComboBox.selectedItem = SshSkKeys.KEY_SIZE_BITS
                        }
                    }

                    if (!editable && ohKeyPair == OhKeyPair.empty) {
                        selectedSkAlgorithm()?.let(::selectBestFido2SourceFor)
                        updateFido2OptionsState()
                    }
                }
            }

            fido2SourceComboBox.addItemListener {
                if (it.stateChange == ItemEvent.SELECTED && !editable) {
                    updateFido2OptionsState()
                }
            }
        }

        override fun createOkAction(): AbstractAction {
            if (!editable) {
                okAction.putValue(Action.NAME, I18n.getString("termora.keymgr.generate"))
            }
            return okAction
        }

        override fun doCancelAction() {
            enrollWorker?.cancel(true)
            enrollWorker = null
            enrolling = false
            ohKeyPair = OhKeyPair.empty
            super.doCancelAction()
        }

        private fun genKeyPair(): KeyPair {
            val keyType = when (typeComboBox.selectedItem) {
                OhKeyPair.TYPE_ED25519 -> KeyPairProvider.SSH_ED25519
                OhKeyPair.TYPE_MLDSA44_ED25519 -> MlDsa44Ed25519.KEY_TYPE
                OhKeyPair.TYPE_ECDSA_SHA2_NISTP256 -> KeyPairProvider.ECDSA_SHA2_NISTP256
                OhKeyPair.TYPE_ECDSA_SHA2_NISTP384 -> KeyPairProvider.ECDSA_SHA2_NISTP384
                OhKeyPair.TYPE_ECDSA_SHA2_NISTP521 -> KeyPairProvider.ECDSA_SHA2_NISTP521
                else -> KeyPairProvider.SSH_RSA
            }
            return KeyUtils.generateKeyPair(keyType, lengthComboBox.selectedItem as Int)
        }

        private fun startFido2Enrollment() {
            val algorithm = selectedSkAlgorithm() ?: return
            val capability = fido2SourceComboBox.selectedItem as? Fido2ProviderCapabilities
            val unavailableReason = SshSkDisplay.enrollUnavailableReason(capability, algorithm)
            if (unavailableReason != null || capability == null) {
                OptionPane.showMessageDialog(
                    this,
                    unavailableReason ?: I18n.getString("termora.keymgr.fido2.no-source"),
                    messageType = JOptionPane.WARNING_MESSAGE,
                )
                return
            }

            val application = fido2ApplicationTextField.text.trim()
            if (application.isBlank()) {
                fido2ApplicationTextField.outline = "error"
                fido2ApplicationTextField.requestFocusInWindow()
                return
            }

            val keyName = nameTextField.text.trim()
            val remark = remarkTextField.text
            val request = Fido2EnrollRequest(
                source = capability.source,
                algorithm = algorithm,
                application = application,
                userName = keyName.ifBlank { "termora" },
                requireUserPresence = true,
                requireUserVerification = fido2VerifyRequiredCheckBox.isEnabled && fido2VerifyRequiredCheckBox.isSelected,
                residentKey = fido2ResidentKeyCheckBox.isEnabled && fido2ResidentKeyCheckBox.isSelected,
            )

            setEnrollingUiState(true, I18n.getString("termora.keymgr.fido2.enrolling"))

            val worker = object : SwingWorker<Fido2Credential, String>() {
                override fun doInBackground(): Fido2Credential {
                    return Fido2Service.getInstance().enroll(
                        request = request,
                        owner = this@GenerateKeyDialog,
                        onStatus = { status -> publish(status) },
                    )
                }

                override fun process(chunks: MutableList<String>) {
                    val latest = chunks.lastOrNull()?.takeIf { it.isNotBlank() } ?: return
                    if (enrolling) {
                        fido2StatusLabel.text = "<html><body style='width:${FIDO2_STATUS_WRAP_WIDTH_PX}px'>${escapeHtml(latest)}</body></html>"
                        fido2StatusLabel.isVisible = true
                        repackPreservingWidth()
                    }
                }

                override fun done() {
                    enrollWorker = null
                    enrolling = false
                    if (isCancelled || !isDisplayable) {
                        return
                    }
                    try {
                        val credential = get()
                        val created = SshSkKeys.encodeOhKeyPair(
                            credential = credential,
                            name = keyName,
                            remark = remark,
                        )
                        val keyPair = SshSkKeys.decodeKeyPair(created)
                        val baos = ByteArrayOutputStream()
                        OpenSSHKeyPairResourceWriter.INSTANCE.writePublicKey(keyPair.public, null, baos)

                        ohKeyPair = created
                        savePublicKeyBtn.isEnabled = true
                        publicKeyTextArea.text = baos.toString(Charsets.UTF_8)
                        lengthComboBox.isEnabled = false
                        typeComboBox.isEnabled = false
                        fido2SourceComboBox.isEnabled = false
                        fido2ApplicationTextField.isEditable = false
                        fido2VerifyRequiredCheckBox.isEnabled = false
                        fido2ResidentKeyCheckBox.isEnabled = false
                        nameTextField.isEnabled = true
                        remarkTextField.isEnabled = true
                        fido2StatusLabel.text = ""
                        fido2StatusLabel.isVisible = false
                        okAction.putValue(Action.NAME, I18n.getString("termora.confirm"))
                        okAction.isEnabled = true
                        repackPreservingWidth()
                    } catch (e: ExecutionException) {
                        setEnrollingUiState(false, null)
                        val cause = e.cause ?: e
                        if (cause !is Fido2Exception.Cancelled) {
                            OptionPane.showMessageDialog(
                                this@GenerateKeyDialog,
                                SshSkDisplay.formatException(cause),
                                messageType = JOptionPane.ERROR_MESSAGE,
                            )
                        }
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        setEnrollingUiState(false, null)
                    } catch (e: Exception) {
                        setEnrollingUiState(false, null)
                        OptionPane.showMessageDialog(
                            this@GenerateKeyDialog,
                            SshSkDisplay.formatException(e),
                            messageType = JOptionPane.ERROR_MESSAGE,
                        )
                    }
                }
            }
            enrollWorker = worker
            worker.execute()
        }

        private fun setEnrollingUiState(active: Boolean, statusText: String?) {
            enrolling = active
            typeComboBox.isEnabled = !active
            fido2SourceComboBox.isEnabled = !active
            fido2ApplicationTextField.isEditable = !active
            nameTextField.isEnabled = !active
            remarkTextField.isEnabled = !active
            if (active) {
                fido2VerifyRequiredCheckBox.isEnabled = false
                fido2ResidentKeyCheckBox.isEnabled = false
                okAction.isEnabled = false
                fido2StatusLabel.foreground = UIManager.getColor("Label.disabledForeground")
                fido2StatusLabel.text = "<html><body style='width:${FIDO2_STATUS_WRAP_WIDTH_PX}px'>${escapeHtml(statusText.orEmpty())}</body></html>"
                fido2StatusLabel.isVisible = !statusText.isNullOrBlank()
                repackPreservingWidth()
            } else {
                updateFido2OptionsState()
            }
        }

        override fun doOKAction() {
            if (enrolling) return

            if (ohKeyPair == OhKeyPair.empty) {
                if (nameTextField.text.isBlank()) {
                    nameTextField.outline = "error"
                    nameTextField.requestFocusInWindow()
                    return
                }

                val selectedType = typeComboBox.selectedItem as String
                if (SshSkKeys.isSkKeyType(selectedType)) {
                    startFido2Enrollment()
                    return
                }

                val keyPair = genKeyPair()
                ohKeyPair = OhKeyPair(
                    id = randomUUID(),
                    name = nameTextField.text,
                    remark = remarkTextField.text,
                    type = selectedType,
                    length = lengthComboBox.selectedItem as Int,
                    publicKey = Base64.encodeBase64String(keyPair.public.encoded),
                    privateKey = Base64.encodeBase64String(keyPair.private.encoded),
                    sort = System.currentTimeMillis()
                )

                val baos = ByteArrayOutputStream()
                OpenSSHKeyPairResourceWriter.INSTANCE
                    .writePublicKey(keyPair.public, null, baos)

                savePublicKeyBtn.isEnabled = true
                publicKeyTextArea.text = baos.toString()
                lengthComboBox.isEnabled = false
                typeComboBox.isEnabled = false



                okAction.putValue(Action.NAME, I18n.getString("termora.confirm"))
            } else {
                ohKeyPair = ohKeyPair.copy(
                    name = nameTextField.text,
                    remark = remarkTextField.text,
                )

                if (!editable && ohKeyPair.remark.isEmpty()) {
                    ohKeyPair = ohKeyPair.copy(
                        remark = "Create on " + DateFormatUtils.format(Date(), I18n.getString("termora.date-format")),
                    )
                }

                super.doOKAction()
            }
        }
    }

    private class ReadResidentKeysDialog(
        owner: Window,
        private val capabilities: List<Fido2ProviderCapabilities>,
    ) : DialogWrapper(owner) {
        private val formMargin = "7dlu"
        private val sourceComboBox = FlatComboBox<Fido2ProviderCapabilities>()
        private val applicationTextField = OutlineTextField().apply { text = SshSkKeys.DEFAULT_APPLICATION }
        private val loadBtn = JButton(I18n.getString("termora.keymgr.fido2.read-resident.load"))
        private val statusLabel = JLabel()
        private val listModel = DefaultListModel<Fido2Credential>()
        private val credentialList = JList(listModel).apply {
            selectionMode = ListSelectionModel.MULTIPLE_INTERVAL_SELECTION
            visibleRowCount = 6
            cellRenderer = object : DefaultListCellRenderer() {
                override fun getListCellRendererComponent(
                    list: JList<*>?,
                    value: Any?,
                    index: Int,
                    isSelected: Boolean,
                    cellHasFocus: Boolean,
                ): Component {
                    val text = if (value is Fido2Credential) {
                        val algo = SshSkDisplay.algorithmLabel(value.algorithm)
                        val name = value.label.ifBlank { value.application }
                        "$name ($algo · ${value.application})"
                    } else {
                        value?.toString().orEmpty()
                    }
                    return super.getListCellRendererComponent(list, text, index, isSelected, cellHasFocus)
                }
            }
        }
        private val okAction = super.createOkAction()
        private var loadWorker: SwingWorker<List<Fido2Credential>, String>? = null

        var importedKeyPairs: List<OhKeyPair> = emptyList()
            private set

        init {
            isModal = true
            title = I18n.getString("termora.keymgr.fido2.read-resident.title")

            sourceComboBox.renderer = object : DefaultListCellRenderer() {
                override fun getListCellRendererComponent(
                    list: JList<*>?,
                    value: Any?,
                    index: Int,
                    isSelected: Boolean,
                    cellHasFocus: Boolean,
                ): Component {
                    val text = if (value is Fido2ProviderCapabilities) {
                        SshSkDisplay.sourceLabel(value.source)
                    } else {
                        value?.toString().orEmpty()
                    }
                    return super.getListCellRendererComponent(list, text, index, isSelected, cellHasFocus)
                }
            }
            capabilities.forEach { sourceComboBox.addItem(it) }
            statusLabel.foreground = UIManager.getColor("Label.disabledForeground")
            okAction.putValue(Action.NAME, I18n.getString("termora.keymgr.import"))
            okAction.isEnabled = false

            loadBtn.addActionListener { loadResidentCredentials() }
            credentialList.addListSelectionListener {
                okAction.isEnabled = credentialList.selectedIndices.isNotEmpty()
            }

            init()
            pack()
            size = Dimension(subDialogWidth(), size.height)
        }

        override fun createCenterPanel(): JComponent {
            val appRow = JPanel(BorderLayout(6, 0)).apply {
                add(applicationTextField, BorderLayout.CENTER)
                add(loadBtn, BorderLayout.EAST)
            }
            val layout = FormLayout(
                "left:pref, $formMargin, 0dlu:grow",
                "pref, $formMargin, pref, $formMargin, pref, 4dlu, fill:default:grow, 4dlu, pref"
            )
            return FormBuilder.create().layout(layout).padding("2dlu, $formMargin, $formMargin, $formMargin")
                .add("${I18n.getString("termora.keymgr.fido2.source")}:").xy(1, 1)
                .add(sourceComboBox).xy(3, 1)
                .add("${I18n.getString("termora.keymgr.fido2.application")}:").xy(1, 3)
                .add(appRow).xy(3, 3)
                .add(I18n.getString("termora.keymgr.fido2.read-resident.select-hint")).xyw(1, 5, 3)
                .add(JScrollPane(credentialList)).xyw(1, 7, 3)
                .add(statusLabel).xyw(1, 9, 3)
                .build()
        }

        override fun createOkAction(): AbstractAction = okAction

        private fun loadResidentCredentials() {
            val cap = sourceComboBox.selectedItem as? Fido2ProviderCapabilities ?: return
            val application = applicationTextField.text.trim()
            if (application.isBlank()) {
                applicationTextField.outline = "error"
                applicationTextField.requestFocusInWindow()
                return
            }

            loadBtn.isEnabled = false
            sourceComboBox.isEnabled = false
            applicationTextField.isEditable = false
            okAction.isEnabled = false
            listModel.clear()
            statusLabel.text = I18n.getString("termora.keymgr.fido2.read-resident.loading")

            val worker = object : SwingWorker<List<Fido2Credential>, String>() {
                override fun doInBackground(): List<Fido2Credential> {
                    return Fido2Service.getInstance().listResident(
                        source = cap.source,
                        application = application,
                        owner = this@ReadResidentKeysDialog,
                        onStatus = { status -> publish(status) },
                    )
                }

                override fun process(chunks: MutableList<String>) {
                    chunks.lastOrNull()?.takeIf { it.isNotBlank() }?.let { statusLabel.text = it }
                }

                override fun done() {
                    loadWorker = null
                    if (isCancelled || !isDisplayable) return
                    loadBtn.isEnabled = true
                    sourceComboBox.isEnabled = true
                    applicationTextField.isEditable = true
                    try {
                        val credentials = get()
                        listModel.clear()
                        credentials.forEach(listModel::addElement)
                        if (credentials.isEmpty()) {
                            statusLabel.text = I18n.getString("termora.keymgr.fido2.read-resident.empty")
                        } else {
                            statusLabel.text = ""
                            credentialList.setSelectionInterval(0, credentials.size - 1)
                        }
                    } catch (e: ExecutionException) {
                        statusLabel.text = ""
                        val cause = e.cause ?: e
                        if (cause !is Fido2Exception.Cancelled) {
                            OptionPane.showMessageDialog(
                                this@ReadResidentKeysDialog,
                                SshSkDisplay.formatException(cause),
                                messageType = JOptionPane.ERROR_MESSAGE,
                            )
                        }
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        statusLabel.text = ""
                    }
                }
            }
            loadWorker = worker
            worker.execute()
        }

        override fun doCancelAction() {
            loadWorker?.cancel(true)
            loadWorker = null
            importedKeyPairs = emptyList()
            super.doCancelAction()
        }

        override fun doOKAction() {
            val selected = credentialList.selectedValuesList
            if (selected.isEmpty()) return
            val dateText = DateFormatUtils.format(Date(), I18n.getString("termora.date-format"))
            importedKeyPairs = selected.mapIndexed { index, cred ->
                val defaultName = cred.label.ifBlank {
                    "${SshSkDisplay.algorithmLabel(cred.algorithm)}_${index + 1}"
                }
                SshSkKeys.encodeOhKeyPair(
                    credential = cred,
                    name = defaultName,
                    remark = "Import on $dateText",
                )
            }
            super.doOKAction()
        }
    }


    private class ImportKeyDialog(owner: Window) : DialogWrapper(owner) {
        private val formMargin = "7dlu"
        private val fileTextField = OutlineTextField()
        private val typeComboBox = FlatComboBox<String>()
        private val lengthComboBox = FlatComboBox<Int>()
        private val fido2SourceComboBox = FlatComboBox<Fido2Source>()
        private val fido2SourcePanel = JPanel(BorderLayout())
        private val nameTextField = OutlineTextField(32)
        private val remarkTextField = OutlineTextField()
        private val okAction = super.createOkAction()
        private val fileBtn = JButton(FlatFileViewFileIcon())
        private val textBtn = JButton(Icons.dbPrimitive)
        private var lastAutoName = String()
        private var loadedKeyPair: KeyPair? = null

        var ohKeyPair = OhKeyPair.empty

        init {
            size = Dimension(subDialogWidth(), UIManager.getInt("Dialog.height") - 200)
            isModal = true
            title = I18n.getString("termora.keymgr.import")
            setLocationRelativeTo(null)

            typeComboBox.isEnabled = false
            lengthComboBox.isEnabled = false
            fileTextField.isEditable = false
            fido2SourceComboBox.renderer = object : DefaultListCellRenderer() {
                override fun getListCellRendererComponent(
                    list: JList<*>?,
                    value: Any?,
                    index: Int,
                    isSelected: Boolean,
                    cellHasFocus: Boolean,
                ): Component {
                    val text = if (value is Fido2Source) SshSkDisplay.sourceLabel(value) else value?.toString().orEmpty()
                    return super.getListCellRendererComponent(list, text, index, isSelected, cellHasFocus)
                }
            }
            buildFido2SourcePanel()
            fido2SourcePanel.isVisible = false

            init()

            pack()
            size = Dimension(subDialogWidth(), size.height)
            setLocationRelativeTo(null)

        }

        private fun buildFido2SourcePanel() {
            val layout = FormLayout("left:pref, $formMargin, 0dlu:grow", "pref")
            val inner = FormBuilder.create().layout(layout)
                .add("${I18n.getString("termora.keymgr.fido2.source")}:").xy(1, 1)
                .add(fido2SourceComboBox).xy(3, 1)
                .build()
            fido2SourcePanel.add(inner, BorderLayout.CENTER)
        }

        private fun repackPreservingWidth() {
            if (!isDisplayable) return
            val currentWidth = size.width.takeIf { it > 0 } ?: subDialogWidth()
            pack()
            size = Dimension(currentWidth, size.height)
        }

        override fun createCenterPanel(): JComponent {
            val layout = FormLayout(
                "left:pref, $formMargin, 0dlu:grow",
                "pref, $formMargin, pref, $formMargin, pref, $formMargin, pref, $formMargin, pref, $formMargin, pref"
            )

            fileBtn.addActionListener { import() }
            textBtn.addActionListener { importText() }
            val box = JToolBar()
            box.add(textBtn)
            box.add(Box.createHorizontalStrut(2))
            box.add(fileBtn)
            fileTextField.trailingComponent = box

            var rows = 1
            val step = 2
            return FormBuilder.create().layout(layout).padding("2dlu, $formMargin, $formMargin, $formMargin")
                .add("${I18n.getString("termora.file")}:").xy(1, rows)
                .add(fileTextField).xy(3, rows).apply { rows += step }
                .add("${I18n.getString("termora.keymgr.table.type")}:").xy(1, rows)
                .add(typeComboBox).xy(3, rows).apply { rows += step }
                .add("${I18n.getString("termora.keymgr.table.length")}:").xy(1, rows)
                .add(lengthComboBox).xy(3, rows).apply { rows += step }
                .add(fido2SourcePanel).xyw(1, rows, 3).apply { rows += step }
                .add("${I18n.getString("termora.keymgr.table.name")}:").xy(1, rows)
                .add(nameTextField).xy(3, rows).apply { rows += step }
                .add("${I18n.getString("termora.keymgr.table.remark")}:").xy(1, rows)
                .add(remarkTextField).xy(3, rows).apply { rows += step }
                .build()
        }

        private fun import() {
            val fileChooser = FileChooser()
            fileChooser.allowsMultiSelection = false
            fileChooser.fileSelectionMode = JFileChooser.FILES_ONLY
            fileChooser.showOpenDialog(this).thenAccept { files ->
                if (files.isNotEmpty()) {
                    SwingUtilities.invokeLater {
                        importKeyFile(files.first())
                    }
                }
            }
        }

        private fun importText() {
            val textarea = FlatTextArea()
            textarea.rows = 20
            textarea.wrapStyleWord = false
            textarea.lineWrap = true
            textarea.columns = 40
            if (OptionPane.showConfirmDialog(
                    this, object : JScrollPane(textarea) {
                        override fun requestFocusInWindow(): Boolean {
                            return textarea.requestFocusInWindow()
                        }
                    },
                    messageType = JOptionPane.PLAIN_MESSAGE,
                    title = I18n.getString("termora.keymgr.private-key"),
                    optionType = JOptionPane.OK_CANCEL_OPTION
                ) != JOptionPane.OK_OPTION
            ) {
                return
            }

            if (textarea.text.isBlank()) {
                return
            }

            val tmpFile = Files.createTempFile("${Application.getName()}-", String())
            tmpFile.writeText(textarea.text)

            try {
                importKeyFile(tmpFile.toFile())
            } finally {
                PathUtils.deleteFile(tmpFile)
            }
        }

        private fun importKeyFile(file: File) {
            val length = file.length()
            if (file.isDirectory || length < 1 || length >= 1024 * 1024) {
                OptionPane.showMessageDialog(
                    this,
                    I18n.getString("termora.keymgr.import.error"),
                    messageType = JOptionPane.ERROR_MESSAGE
                )
                return
            }

            try {
                val provider = FileKeyPairProvider(file.toPath())
                provider.passwordFinder = FilePasswordProvider { _, _, _ ->
                    OptionPane.showInputDialog(
                        SwingUtilities.getWindowAncestor(this),
                        title = I18n.getString("termora.new-host.general.password"),
                    ) ?: String()
                }
                val keyPair = provider.loadKeys(null).firstOrNull()
                    ?: throw IllegalStateException("Failed to load the key file")

                val useFileName = nameTextField.text.isBlank() || nameTextField.text == lastAutoName
                val importedName = if (useFileName) file.name else nameTextField.text
                val imported = createImportedOhKeyPair(keyPair, importedName, remarkTextField.text)

                nameTextField.text = importedName
                lastAutoName = if (useFileName) file.name else String()
                fileTextField.text = file.absolutePath

                typeComboBox.removeAllItems()
                typeComboBox.addItem(imported.type)
                typeComboBox.selectedItem = imported.type

                lengthComboBox.removeAllItems()
                lengthComboBox.addItem(imported.length)
                lengthComboBox.selectedItem = imported.length

                loadedKeyPair = keyPair
                if (imported.type == OhKeyPair.TYPE_ECDSA_SK) {
                    val sources = importableSkSourcesFor(imported.type)
                    fido2SourceComboBox.removeAllItems()
                    for (source in sources) {
                        fido2SourceComboBox.addItem(source)
                    }
                    fido2SourceComboBox.isEnabled = fido2SourceComboBox.itemCount > 1
                    fido2SourcePanel.isVisible = true
                } else {
                    fido2SourceComboBox.removeAllItems()
                    fido2SourcePanel.isVisible = false
                }
                repackPreservingWidth()

                ohKeyPair = imported
            } catch (e: Exception) {
                OptionPane.showMessageDialog(
                    this,
                    e.message ?: e.toString(),
                    messageType = JOptionPane.ERROR_MESSAGE
                )
            }
        }

        override fun createOkAction(): AbstractAction {
            okAction.putValue(Action.NAME, I18n.getString("termora.keymgr.import"))
            return okAction
        }

        override fun doCancelAction() {
            loadedKeyPair = null
            ohKeyPair = OhKeyPair.empty
            super.doCancelAction()
        }

        override fun doOKAction() {


            if (ohKeyPair == OhKeyPair.empty) {
                import()
                return
            }

            if (nameTextField.text.isBlank()) {
                nameTextField.outline = "error"
                nameTextField.requestFocusInWindow()
                return
            }

            val effectiveRemark = remarkTextField.text.ifEmpty {
                "Import on " + DateFormatUtils.format(Date(), I18n.getString("termora.date-format"))
            }

            val kp = loadedKeyPair
            if (kp != null && ohKeyPair.type == OhKeyPair.TYPE_ECDSA_SK) {
                val chosenSource = fido2SourceComboBox.selectedItem as? Fido2Source ?: Fido2Source.EXTERNAL_USB
                ohKeyPair = createImportedOhKeyPair(
                    keyPair = kp,
                    name = nameTextField.text,
                    remark = effectiveRemark,
                    skSource = chosenSource,
                )
            } else {
                ohKeyPair = ohKeyPair.copy(
                    name = nameTextField.text,
                    remark = effectiveRemark,
                )
            }

            super.doOKAction()
        }
    }

    companion object {
        private const val FIDO2_STATUS_WRAP_WIDTH_PX = 440

        private fun subDialogWidth(): Int = maxOf(UIManager.getInt("Dialog.width") - 150, 480)

        private fun escapeHtml(text: String): String {
            return text
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
        }
    }
}
