package app.termora.plugin.internal.ssh

import app.termora.I18n
import app.termora.Icons
import app.termora.OptionsPane.Companion.FORM_MARGIN
import com.formdev.flatlaf.FlatClientProperties
import com.formdev.flatlaf.extras.components.FlatComboBox
import com.jgoodies.forms.builder.FormBuilder
import com.jgoodies.forms.layout.FormLayout
import org.apache.commons.lang3.StringUtils
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Font
import java.awt.Window
import javax.swing.*

internal sealed interface AlgorithmListEntry {
    data class Algorithm(val name: String) : AlgorithmListEntry
    data object WarnMarker : AlgorithmListEntry
    data object DisabledMarker : AlgorithmListEntry
}

internal class AlgorithmOrderPanel(
    private val catalog: SshAlgorithmCatalog,
    private val resetPolicyProvider: () -> SshAlgorithmPolicy = { catalog.defaultPolicy() },
    resetTooltip: String = I18n.getString("termora.new-host.ssh.restore-defaults"),
    private val onChanged: () -> Unit = {},
) : JPanel(BorderLayout()) {
    private val model = DefaultListModel<AlgorithmListEntry>()
    private val list = JList(model)
    private val upButton = JButton(Icons.up)
    private val downButton = JButton(Icons.down)
    private val resetButton = JButton(Icons.revert)
    private var customizationEnabled = false

    init {
        list.selectionMode = ListSelectionModel.SINGLE_SELECTION
        list.fixedCellHeight = UIManager.getInt("List.rowHeight").takeIf { it > 0 }
            ?: UIManager.getInt("Tree.rowHeight")
        list.cellRenderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(
                list: JList<*>?,
                value: Any?,
                index: Int,
                isSelected: Boolean,
                cellHasFocus: Boolean,
            ): Component {
                val text = when (value) {
                    AlgorithmListEntry.WarnMarker -> "== warn below =="
                    AlgorithmListEntry.DisabledMarker -> "== disabled below =="
                    is AlgorithmListEntry.Algorithm -> algorithmText(value)
                    else -> StringUtils.EMPTY
                }
                val component = super.getListCellRendererComponent(
                    list,
                    text,
                    index,
                    isSelected,
                    cellHasFocus,
                )
                if (value is AlgorithmListEntry.Algorithm && value.name !in catalog.available && !isSelected) {
                    foreground = UIManager.getColor("Label.disabledForeground")
                }
                if ((value === AlgorithmListEntry.WarnMarker || value === AlgorithmListEntry.DisabledMarker) &&
                    !isSelected
                ) {
                    font = font.deriveFont(Font.BOLD)
                }
                return component
            }
        }
        setPolicy(catalog.defaultPolicy())

        upButton.toolTipText = I18n.getString("termora.new-host.ssh.move-up")
        downButton.toolTipText = I18n.getString("termora.new-host.ssh.move-down")
        resetButton.toolTipText = resetTooltip
        upButton.isFocusable = false
        downButton.isFocusable = false
        resetButton.isFocusable = false

        list.addListSelectionListener { updateButtons() }
        upButton.addActionListener { moveSelected(-1) }
        downButton.addActionListener { moveSelected(1) }
        resetButton.addActionListener {
            setPolicy(resetPolicyProvider())
            onChanged()
        }

        val toolbar = JToolBar(JToolBar.VERTICAL)
        toolbar.isFloatable = false
        toolbar.add(upButton)
        toolbar.add(downButton)
        toolbar.addSeparator()
        toolbar.add(resetButton)

        border = BorderFactory.createEmptyBorder(8, 0, 0, 0)
        add(JScrollPane(list), BorderLayout.CENTER)
        add(toolbar, BorderLayout.EAST)
    }

    fun getPolicy(): SshAlgorithmPolicy {
        val entries = (0 until model.size()).map(model::getElementAt)
        val warnIndex = entries.indexOf(AlgorithmListEntry.WarnMarker)
        val disabledIndex = entries.indexOf(AlgorithmListEntry.DisabledMarker)
        return SshAlgorithmPolicy(
            normal = entries.subList(0, warnIndex).filterIsInstance<AlgorithmListEntry.Algorithm>().map { it.name },
            warn = entries.subList(warnIndex + 1, disabledIndex)
                .filterIsInstance<AlgorithmListEntry.Algorithm>().map { it.name },
            disabled = entries.subList(disabledIndex + 1, entries.size)
                .filterIsInstance<AlgorithmListEntry.Algorithm>().map { it.name },
        ).normalized(catalog.available)
    }

    fun setPolicy(policy: SshAlgorithmPolicy) {
        val normalized = policy.normalized(catalog.available)
        model.removeAllElements()
        normalized.normal.map(AlgorithmListEntry::Algorithm).forEach(model::addElement)
        model.addElement(AlgorithmListEntry.WarnMarker)
        normalized.warn.map(AlgorithmListEntry::Algorithm).forEach(model::addElement)
        model.addElement(AlgorithmListEntry.DisabledMarker)
        normalized.disabled.map(AlgorithmListEntry::Algorithm).forEach(model::addElement)
        list.clearSelection()
        updateButtons()
    }

    fun setCustomizationEnabled(enabled: Boolean) {
        customizationEnabled = enabled
        list.isEnabled = enabled
        resetButton.isEnabled = enabled
        updateButtons()
    }

    internal fun entryCount(): Int = model.size()

    internal fun indexOfAlgorithm(name: String): Int {
        for (i in 0 until model.size()) {
            val entry = model.getElementAt(i)
            if (entry is AlgorithmListEntry.Algorithm && entry.name == name) {
                return i
            }
        }
        return -1
    }

    internal fun indexOfDisabledMarker(): Int = model.indexOf(AlgorithmListEntry.DisabledMarker)

    internal fun canMoveForTest(source: Int, target: Int): Boolean = canMove(source, target)

    private fun algorithmText(value: AlgorithmListEntry.Algorithm): String {
        if (value.name !in catalog.available) {
            return "${value.name} (${I18n.getString("termora.new-host.ssh.unavailable")})"
        }
        return value.name
    }

    private fun moveSelected(offset: Int) {
        val source = list.selectedIndex
        val target = source + offset
        if (!canMove(source, target)) {
            return
        }
        val value = model.remove(source)
        model.add(target, value)
        list.selectedIndex = target
        list.ensureIndexIsVisible(target)
        onChanged()
    }

    private fun canMove(source: Int, target: Int): Boolean {
        if (!customizationEnabled || source < 0 || target !in 0 until model.size()) return false
        val sourceValue = model.getElementAt(source)
        val targetValue = model.getElementAt(target)
        if ((sourceValue === AlgorithmListEntry.WarnMarker && targetValue === AlgorithmListEntry.DisabledMarker) ||
            (sourceValue === AlgorithmListEntry.DisabledMarker && targetValue === AlgorithmListEntry.WarnMarker)
        ) {
            return false
        }
        val simulated = (0 until model.size()).map(model::getElementAt).toMutableList()
        val moved = simulated.removeAt(source)
        simulated.add(target, moved)
        val disabledIndex = simulated.indexOf(AlgorithmListEntry.DisabledMarker)
        val enabledEntries = if (disabledIndex >= 0) simulated.subList(0, disabledIndex) else simulated
        return enabledEntries.filterIsInstance<AlgorithmListEntry.Algorithm>().any { it.name in catalog.available }
    }

    private fun updateButtons() {
        upButton.isEnabled = canMove(list.selectedIndex, list.selectedIndex - 1)
        downButton.isEnabled = canMove(list.selectedIndex, list.selectedIndex + 1)
    }
}

internal class SshAlgorithmsEditorPanel(
    private val showVersionSelector: Boolean,
    customizedLabel: String,
    customizedDescription: String,
    private val basePolicyProvider: (SshAlgorithmCategory) -> SshAlgorithmPolicy = {
        SshAlgorithms.catalog(it).defaultPolicy()
    },
    resetTooltip: String = I18n.getString("termora.new-host.ssh.restore-defaults"),
    private val onChange: () -> Unit = {},
) : JPanel(BorderLayout()) {

    private val versionComboBox = FlatComboBox<SshVersion>()
    private val customizedCheckBox = JCheckBox(customizedLabel)
    private val tabs = JTabbedPane()
    private val algorithmLists = SshAlgorithmCategory.entries.associateWith { category ->
        AlgorithmOrderPanel(
            catalog = SshAlgorithms.catalog(category),
            resetPolicyProvider = { basePolicyProvider(category) },
            resetTooltip = resetTooltip,
            onChanged = { notifyChange() },
        )
    }
    private var savedCustomPolicies: Map<SshAlgorithmCategory, SshAlgorithmPolicy> = emptyMap()
    private var currentGlobalExtras: Map<String, String> = emptyMap()
    private var loading = false

    init {
        versionComboBox.addItem(SshVersion.Auto)
        versionComboBox.addItem(SshVersion.V1)
        versionComboBox.addItem(SshVersion.V2)
        versionComboBox.renderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(
                list: JList<*>?,
                value: Any?,
                index: Int,
                isSelected: Boolean,
                cellHasFocus: Boolean,
            ): Component {
                val key = when (value) {
                    SshVersion.V1 -> "termora.new-host.ssh.version-v1"
                    SshVersion.V2 -> "termora.new-host.ssh.version-v2"
                    else -> "termora.new-host.ssh.version-auto"
                }
                return super.getListCellRendererComponent(
                    list,
                    I18n.getString(key),
                    index,
                    isSelected,
                    cellHasFocus,
                )
            }
        }

        customizedCheckBox.toolTipText = customizedDescription
        customizedCheckBox.addActionListener { onCustomizedToggled() }

        val topPanel = if (showVersionSelector) {
            FormBuilder.create()
                .layout(FormLayout("left:pref, $FORM_MARGIN, default:grow", "pref, $FORM_MARGIN, pref"))
                .add("${I18n.getString("termora.new-host.ssh.version")}:").xy(1, 1)
                .add(versionComboBox).xy(3, 1)
                .add(customizedCheckBox).xyw(1, 3, 3)
                .build()
        } else {
            FormBuilder.create()
                .layout(FormLayout("default:grow", "pref"))
                .add(customizedCheckBox).xy(1, 1)
                .build()
        }

        for (category in SshAlgorithmCategory.entries) {
            tabs.addTab(categoryTitle(category), algorithmLists.getValue(category))
        }

        border = BorderFactory.createEmptyBorder(8, 0, 0, 0)
        add(topPanel, BorderLayout.NORTH)
        add(tabs, BorderLayout.CENTER)
        updateCustomizedState()
    }

    fun load(extras: Map<String, String>, globalExtras: Map<String, String> = emptyMap()) {
        loading = true
        try {
            currentGlobalExtras = globalExtras
            if (showVersionSelector) {
                versionComboBox.selectedItem = SshAlgorithms.version(extras)
            }
            savedCustomPolicies = SshAlgorithms.savedCustomPolicies(extras, globalExtras)
            for ((category, panel) in algorithmLists) {
                panel.setPolicy(SshAlgorithms.policy(category, extras, globalExtras))
            }
            customizedCheckBox.isSelected = SshAlgorithms.isCustomized(extras)
            updateCustomizedState()
        } finally {
            loading = false
        }
    }

    fun getExtras(globalExtras: Map<String, String> = currentGlobalExtras): Map<String, String> {
        val extras = mutableMapOf(
            SshAlgorithms.CUSTOMIZED_KEY to customizedCheckBox.isSelected.toString(),
        )
        if (showVersionSelector) {
            extras[SshAlgorithms.VERSION_KEY] = (versionComboBox.selectedItem as SshVersion).name
        }
        val policiesToSave = if (customizedCheckBox.isSelected) {
            SshAlgorithms.filterCustomPolicies(
                algorithmLists.mapValues { (_, panel) -> panel.getPolicy() },
                globalExtras,
            )
        } else {
            savedCustomPolicies
        }
        for ((category, policy) in policiesToSave) {
            extras[category.policyKey] = SshAlgorithms.encodePolicy(policy)
        }
        return extras
    }

    fun validateConfiguration(owner: Window?, selectComponent: (JComponent) -> Unit): Boolean {
        if (showVersionSelector) {
            versionComboBox.putClientProperty(FlatClientProperties.OUTLINE, null)
            if (versionComboBox.selectedItem == SshVersion.V1) {
                selectComponent(versionComboBox)
                versionComboBox.putClientProperty(FlatClientProperties.OUTLINE, FlatClientProperties.OUTLINE_ERROR)
                versionComboBox.requestFocusInWindow()
                JOptionPane.showMessageDialog(
                    owner,
                    I18n.getString("termora.new-host.ssh.version-v1-unsupported"),
                    I18n.getString("termora.new-host.ssh"),
                    JOptionPane.WARNING_MESSAGE,
                )
                return false
            }
        }

        if (!customizedCheckBox.isSelected) return true
        for ((category, panel) in algorithmLists) {
            if (SshAlgorithms.hasAvailableEnabledAlgorithms(category, panel.getPolicy())) continue
            selectComponent(panel)
            tabs.selectedComponent = panel
            JOptionPane.showMessageDialog(
                owner,
                I18n.getString("termora.new-host.ssh.no-enabled-algorithms", categoryTitle(category)),
                I18n.getString("termora.new-host.ssh"),
                JOptionPane.WARNING_MESSAGE,
            )
            return false
        }
        return true
    }

    fun categoryTitle(category: SshAlgorithmCategory): String {
        val key = when (category) {
            SshAlgorithmCategory.KeyExchange -> "termora.new-host.ssh.key-exchange"
            SshAlgorithmCategory.HostKey -> "termora.new-host.ssh.host-key"
            SshAlgorithmCategory.Cipher -> "termora.new-host.ssh.cipher"
            SshAlgorithmCategory.Mac -> "termora.new-host.ssh.mac"
            SshAlgorithmCategory.Compression -> "termora.new-host.ssh.compression"
        }
        return I18n.getString(key)
    }

    private fun onCustomizedToggled() {
        if (customizedCheckBox.isSelected) {
            for ((category, panel) in algorithmLists) {
                panel.setPolicy(savedCustomPolicies[category] ?: basePolicyProvider(category))
            }
        } else {
            savedCustomPolicies = SshAlgorithms.filterCustomPolicies(
                algorithmLists.mapValues { (_, panel) -> panel.getPolicy() },
                currentGlobalExtras,
            )
            for ((category, panel) in algorithmLists) {
                panel.setPolicy(basePolicyProvider(category))
            }
        }
        updateCustomizedState()
        notifyChange()
    }

    private fun updateCustomizedState() {
        algorithmLists.values.forEach { it.setCustomizationEnabled(customizedCheckBox.isSelected) }
    }

    private fun notifyChange() {
        if (!loading) {
            onChange()
        }
    }
}
