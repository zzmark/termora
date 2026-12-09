package app.termora.plugin.internal.ssh

import app.termora.*
import app.termora.OptionsPane.Companion.FORM_MARGIN
import app.termora.database.DatabaseManager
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
import java.awt.event.ItemEvent
import javax.swing.*
import javax.swing.event.DocumentEvent
import javax.swing.text.JTextComponent

internal class SshSettingsOption : JPanel(BorderLayout()), OptionsPane.Option {

    private val sshSettings get() = DatabaseManager.getInstance().ssh
    private val agentComboBox = OutlineComboBox<String>()
    private val algorithmsEditor = SshAlgorithmsEditorPanel(
        showVersionSelector = false,
        customizedLabel = I18n.getString("termora.settings.ssh.algorithms-customized"),
        customizedDescription = I18n.getString("termora.settings.ssh.algorithms-customized-description"),
        basePolicyProvider = { SshAlgorithms.catalog(it).defaultPolicy() },
        resetTooltip = I18n.getString("termora.new-host.ssh.restore-defaults"),
        onChange = { persistAlgorithms() },
    )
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

        add(agentPanel, BorderLayout.NORTH)
        add(algorithmsEditor, BorderLayout.CENTER)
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
