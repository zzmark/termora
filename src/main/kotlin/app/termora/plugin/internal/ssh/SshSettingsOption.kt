package app.termora.plugin.internal.ssh

import app.termora.*
import app.termora.OptionsPane.Companion.FORM_MARGIN
import app.termora.database.DatabaseManager
import app.termora.fido2.Fido2Operation
import app.termora.fido2.Fido2ProviderCapabilities
import app.termora.fido2.Fido2Service
import app.termora.ssh.sk.SshSkDisplay
import com.formdev.flatlaf.util.SystemInfo
import com.jgoodies.forms.builder.FormBuilder
import com.jgoodies.forms.layout.FormLayout
import org.apache.commons.io.FileUtils
import org.apache.commons.lang3.StringUtils
import org.eclipse.jgit.internal.transport.sshd.agent.connector.PageantConnector
import org.eclipse.jgit.internal.transport.sshd.agent.connector.UnixDomainSocketConnector
import org.eclipse.jgit.internal.transport.sshd.agent.connector.WinPipeConnector
import org.eclipse.jgit.transport.sshd.agent.ConnectorFactory
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Font
import java.awt.event.ItemEvent
import javax.swing.*
import javax.swing.event.DocumentEvent
import javax.swing.text.JTextComponent

internal class SshSettingsOption : JPanel(BorderLayout()), OptionsPane.Option {

    private val sshSettings get() = DatabaseManager.getInstance().ssh
    private val agentComboBox = OutlineComboBox<String>()
    private val algorithmsEditor = SshAlgorithmsEditorPanel(
        customizedLabel = I18n.getString("termora.settings.ssh.algorithms-customized"),
        customizedDescription = I18n.getString("termora.settings.ssh.algorithms-customized-description"),
        basePolicyProvider = { SshAlgorithms.catalog(it).defaultPolicy() },
        resetTooltip = I18n.getString("termora.new-host.ssh.restore-defaults"),
        onChange = { persistAlgorithms() },
    )
    private val fido2RefreshBtn = JButton(I18n.getString("termora.settings.ssh.fido2.refresh"))
    private val fido2RowsPanel = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        isOpaque = false
    }
    private var loading = false

    init {
        initView()
        initEvents()
    }

    private fun initView() {
        agentComboBox.isEditable = true
        agentComboBox.isEnabled = true

        val defaultLabel = systemDefaultLabel()
        agentComboBox.placeholderText = defaultLabel
        agentComboBox.renderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(
                list: JList<*>?,
                value: Any?,
                index: Int,
                isSelected: Boolean,
                cellHasFocus: Boolean,
            ): Component {
                val text = if (value == null || (value is String && value.isBlank())) {
                    defaultLabel
                } else {
                    value.toString()
                }
                return super.getListCellRendererComponent(list, text, index, isSelected, cellHasFocus)
            }
        }

        agentComboBox.addItem(StringUtils.EMPTY)
        if (SystemInfo.isWindows) {
            agentComboBox.addItem(PageantConnector.DESCRIPTOR.identityAgent)
            agentComboBox.addItem(WinPipeConnector.DESCRIPTOR.identityAgent)
        } else {
            agentComboBox.addItem(UnixDomainSocketConnector.DESCRIPTOR.identityAgent)
        }

        loading = true
        try {
            val savedAgent = SshAgentConfiguration.normalizeExplicit(
                sshSettings.defaultSshAgent,
                SystemInfo.isWindows,
            )
            agentComboBox.selectedItem = savedAgent.orEmpty()
        } finally {
            loading = false
        }

        algorithmsEditor.load(sshSettings.algorithmExtras())

        val agentHintLabel = JLabel(I18n.getString("termora.settings.ssh.agent-description")).apply {
            foreground = UIManager.getColor("Label.disabledForeground")
            font = font.deriveFont((font.size2D - 1f).coerceAtLeast(10f))
        }

        val agentPanel = FormBuilder.create()
            .layout(FormLayout("left:pref, $FORM_MARGIN, default:grow", "pref, 3dlu, pref"))
            .add("${I18n.getString("termora.settings.ssh.agent-default")}:").xy(1, 1)
            .add(agentComboBox).xy(3, 1)
            .add(agentHintLabel).xyw(1, 3, 3)
            .build()

        val fido2Panel = createFido2StatusPanel()
        renderFido2Capabilities(Fido2Service.getInstance().probeAll(forceRefresh = false))

        add(agentPanel, BorderLayout.NORTH)
        add(algorithmsEditor, BorderLayout.CENTER)
        add(fido2Panel, BorderLayout.SOUTH)
    }

    private fun createFido2StatusPanel(): JPanel {
        val header = JPanel(BorderLayout(8, 0)).apply {
            isOpaque = false
            add(
                JLabel(I18n.getString("termora.settings.ssh.fido2.title")).apply {
                    font = font.deriveFont(Font.BOLD)
                },
                BorderLayout.WEST,
            )
            add(fido2RefreshBtn, BorderLayout.EAST)
        }

        return JPanel(BorderLayout(0, 6)).apply {
            isOpaque = false
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createEmptyBorder(10, 0, 0, 0),
                BorderFactory.createCompoundBorder(
                    BorderFactory.createMatteBorder(1, 0, 0, 0, DynamicColor.BorderColor),
                    BorderFactory.createEmptyBorder(8, 0, 0, 0),
                ),
            )
            add(header, BorderLayout.NORTH)
            add(fido2RowsPanel, BorderLayout.CENTER)
        }
    }

    private fun renderFido2Capabilities(capabilities: List<Fido2ProviderCapabilities>) {
        fido2RowsPanel.removeAll()
        val secondaryColor = UIManager.getColor("Label.disabledForeground")
        val errorColor = UIManager.getColor("Component.error.focusedBorderColor") ?: secondaryColor

        if (capabilities.isEmpty()) {
            fido2RowsPanel.add(
                JLabel(I18n.getString("termora.settings.ssh.fido2.empty")).apply {
                    foreground = secondaryColor
                    alignmentX = Component.LEFT_ALIGNMENT
                }
            )
        } else {
            capabilities.forEachIndexed { index, cap ->
                if (index > 0) {
                    fido2RowsPanel.add(Box.createVerticalStrut(6))
                }
                val row = JPanel().apply {
                    layout = BoxLayout(this, BoxLayout.Y_AXIS)
                    isOpaque = false
                    alignmentX = Component.LEFT_ALIGNMENT
                }
                val statusText = if (cap.available) {
                    I18n.getString("termora.fido2.status.available")
                } else {
                    I18n.getString("termora.fido2.status.unavailable")
                }
                val titleLine = JPanel(BorderLayout(8, 0)).apply {
                    isOpaque = false
                    alignmentX = Component.LEFT_ALIGNMENT
                    add(JLabel(SshSkDisplay.sourceLabel(cap.source)), BorderLayout.WEST)
                    add(
                        JLabel(statusText).apply {
                            foreground = if (cap.available) {
                                UIManager.getColor("Actions.Green") ?: UIManager.getColor("Label.foreground")
                            } else {
                                errorColor
                            }
                        },
                        BorderLayout.EAST,
                    )
                }
                row.add(titleLine)

                val detailText = buildFido2CapabilitySummary(cap)
                val detailLabel = JLabel(detailText).apply {
                    foreground = secondaryColor
                    font = font.deriveFont((font.size2D - 1f).coerceAtLeast(10f))
                    alignmentX = Component.LEFT_ALIGNMENT
                    toolTipText = detailText
                }
                row.add(detailLabel)
                fido2RowsPanel.add(row)
            }
        }
        fido2RowsPanel.revalidate()
        fido2RowsPanel.repaint()
    }

    private fun buildFido2CapabilitySummary(cap: Fido2ProviderCapabilities): String {
        if (!cap.available) {
            return SshSkDisplay.statusDetail(cap.status)
        }
        val parts = mutableListOf<String>()
        if (cap.supportedAlgorithms.isNotEmpty()) {
            val algos = cap.supportedAlgorithms.joinToString(", ", transform = SshSkDisplay::algorithmLabel)
            parts += "${I18n.getString("termora.settings.ssh.fido2.algorithms")}: $algos"
        }
        val supportedOps = Fido2Operation.entries
            .filter { cap.supports(it) }
            .joinToString(", ", transform = SshSkDisplay::operationLabel)
        if (supportedOps.isNotEmpty()) {
            parts += "${I18n.getString("termora.settings.ssh.fido2.operations")}: $supportedOps"
        }
        if (cap.apiDetail.isNotBlank()) {
            parts += cap.apiDetail
        }
        return parts.joinToString(" | ")
    }

    private fun refreshFido2Capabilities() {
        fido2RefreshBtn.isEnabled = false
        fido2RefreshBtn.text = I18n.getString("termora.settings.ssh.fido2.checking")
        object : SwingWorker<List<Fido2ProviderCapabilities>, Unit>() {
            override fun doInBackground(): List<Fido2ProviderCapabilities> {
                return Fido2Service.getInstance().probeAll(forceRefresh = true)
            }

            override fun done() {
                fido2RefreshBtn.isEnabled = true
                fido2RefreshBtn.text = I18n.getString("termora.settings.ssh.fido2.refresh")
                runCatching { get() }.onSuccess(::renderFido2Capabilities)
            }
        }.execute()
    }

    private fun initEvents() {
        agentComboBox.addItemListener {
            if (it.stateChange == ItemEvent.SELECTED && !loading) {
                persistAgent()
            }
        }
        val editorComponent = agentComboBox.editor.editorComponent
        if (editorComponent is JTextComponent) {
            editorComponent.document.addDocumentListener(object : DocumentAdaptor() {
                override fun changedUpdate(e: DocumentEvent) {
                    if (!loading) {
                        persistAgent()
                    }
                }
            })
        }
        fido2RefreshBtn.addActionListener {
            refreshFido2Capabilities()
        }
    }

    private fun persistAgent() {
        val raw = (agentComboBox.editor.editorComponent as? JTextComponent)?.text
            ?: agentComboBox.editor.item?.toString()
            ?: agentComboBox.selectedItem?.toString()
        sshSettings.defaultSshAgent = SshAgentConfiguration.persistedValue(raw, SystemInfo.isWindows)
    }

    private fun persistAlgorithms() {
        if (loading) return
        val extras = algorithmsEditor.getExtras()
        sshSettings.algorithmsCustomized =
            extras[SshAlgorithms.CUSTOMIZED_KEY]?.toBooleanStrictOrNull() ?: false
        for (category in SshAlgorithmCategory.entries) {
            sshSettings.setAlgorithmPolicyJson(category, extras[category.policyKey].orEmpty())
        }
    }

    private fun systemDefaultLabel(): String {
        val specialMacSocket = if (SystemInfo.isMacOS) {
            FileUtils.getFile(Application.getBaseDataDir(), "config", "ssh-agent.sock")
                .takeIf { it.exists() }
                ?.absolutePath
        } else {
            null
        }
        val effective = specialMacSocket
            ?: runCatching { ConnectorFactory.getDefault()?.defaultConnector?.identityAgent }.getOrNull()
            ?: if (SystemInfo.isWindows) {
                PageantConnector.DESCRIPTOR.identityAgent
            } else {
                UnixDomainSocketConnector.DESCRIPTOR.identityAgent
            }
        return I18n.getString("termora.settings.ssh.agent-system-default", effective)
    }

    override fun getIcon(isSelected: Boolean): Icon = Icons.ssh

    override fun getTitle(): String = I18n.getString("termora.new-host.ssh")

    override fun getJComponent(): JComponent = this
}
