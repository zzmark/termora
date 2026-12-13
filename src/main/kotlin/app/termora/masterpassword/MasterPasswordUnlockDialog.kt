package app.termora.masterpassword

import app.termora.I18n
import app.termora.ssh.sk.SshSkDisplay
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Component
import java.awt.Dialog
import java.awt.Dimension
import java.awt.Window
import java.util.Arrays
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.swing.*
import kotlin.system.exitProcess

/**
 * 启动解锁 UI（多槽位事件驱动）：
 *
 * - 构造阶段只接收已预加载/迁移完成的内存态 [MasterPasswordVault]，绝不在 EDT 内触碰数据库。
 * - 若配置了 `defaultUnlockSlotId` 且当前环境允许自动尝试，则先进入进度卡片在后台触发该槽位解锁；
 *   用户可随时点击「使用主密码」取消当前硬件验证并切换至主卡片。
 * - 主卡片支持手动选择任一可用非口令槽位重试解锁，或随时输入主密码解锁（连续 [MAX_ATTEMPTS] 次密码错误或用户退出则终止进程）。
 */
class MasterPasswordUnlockDialog(
    owner: Window?,
    private val service: MasterPasswordService,
    private val vault: MasterPasswordVault,
) : JDialog(owner, Dialog.ModalityType.APPLICATION_MODAL) {

    private val nonPasswordSlots: List<KeySlotRecord> =
        vault.slots.filter { it.type != KeySlotTypes.PASSWORD }

    private val slotAvailabilities: Map<String, SlotAvailability> =
        nonPasswordSlots.associate { it.id to service.availabilityFor(it) }

    private val cardLayout = CardLayout()
    private val cards = JPanel(cardLayout)

    private val progressLabel = JLabel(" ")
    private val usePasswordButton = JButton(I18n.getString("termora.masterpassword.unlock.use-password"))

    private val slotComboBox = JComboBox<KeySlotRecord>()
    private val unlockWithSlotButton = JButton(I18n.getString("termora.masterpassword.unlock.use-key"))
    private val passwordField = JPasswordField(24)
    private val errorLabel = JLabel(" ")
    private val okButton = JButton(I18n.getString("termora.masterpassword.unlock.ok"))

    private val attemptSeq = AtomicLong(0L)
    private val activeCancelAction = AtomicReference<(() -> Unit)?>(null)

    @Volatile
    private var result: DbSecret? = null

    /** 已尝试次数（仅统计口令阶段；硬件取消或失败不计入）。达到 [MAX_ATTEMPTS] 即退出进程。 */
    private var attempts = 0

    init {
        title = I18n.getString("termora.masterpassword.unlock.title")
        isResizable = false
        defaultCloseOperation = DO_NOTHING_ON_CLOSE

        cards.add(buildProgressCard(), CARD_PROGRESS)
        cards.add(buildMainCard(), CARD_MAIN)

        add(cards, BorderLayout.CENTER)
        pack()
        size = Dimension(maxOf(400, size.width), size.height)
        setLocationRelativeTo(owner)
    }

    private fun buildProgressCard(): JPanel {
        val panel = JPanel(BorderLayout(10, 12))
        panel.border = BorderFactory.createEmptyBorder(20, 20, 16, 20)

        val progressBar = JProgressBar().apply { isIndeterminate = true }
        val centerBox = JPanel(BorderLayout(8, 8))
        centerBox.add(progressLabel, BorderLayout.NORTH)
        centerBox.add(progressBar, BorderLayout.CENTER)
        panel.add(centerBox, BorderLayout.CENTER)

        val cancelExitButton = JButton(I18n.getString("termora.masterpassword.unlock.cancel"))
        usePasswordButton.addActionListener { abortSlotAttemptAndSwitchToMain() }
        cancelExitButton.addActionListener { exitWithCleanup() }

        val south = JPanel()
        south.add(usePasswordButton)
        south.add(cancelExitButton)
        panel.add(south, BorderLayout.SOUTH)
        return panel
    }

    private fun buildMainCard(): JPanel {
        val mainPanel = JPanel(BorderLayout(8, 8))
        mainPanel.border = BorderFactory.createEmptyBorder(16, 16, 12, 16)

        val contentBox = JPanel()
        contentBox.layout = BoxLayout(contentBox, BoxLayout.Y_AXIS)

        if (nonPasswordSlots.isNotEmpty()) {
            val slotPanel = JPanel(BorderLayout(8, 6)).apply {
                alignmentX = Component.LEFT_ALIGNMENT
            }
            slotPanel.add(
                JLabel(I18n.getString("termora.masterpassword.unlock.slot-label")),
                BorderLayout.NORTH,
            )

            nonPasswordSlots.forEach { slotComboBox.addItem(it) }
            slotComboBox.renderer = object : DefaultListCellRenderer() {
                override fun getListCellRendererComponent(
                    list: JList<*>?,
                    value: Any?,
                    index: Int,
                    isSelected: Boolean,
                    cellHasFocus: Boolean,
                ): Component {
                    val text = if (value is KeySlotRecord) formatSlotChoice(value) else value?.toString().orEmpty()
                    return super.getListCellRendererComponent(list, text, index, isSelected, cellHasFocus)
                }
            }

            val defaultIdx = nonPasswordSlots.indexOfFirst { it.id == vault.defaultUnlockSlotId }
            val firstAvailIdx = nonPasswordSlots.indexOfFirst { slotAvailabilities[it.id]?.available == true }
            slotComboBox.selectedIndex = when {
                defaultIdx >= 0 -> defaultIdx
                firstAvailIdx >= 0 -> firstAvailIdx
                else -> 0
            }

            val row = JPanel(BorderLayout(8, 0))
            row.add(slotComboBox, BorderLayout.CENTER)
            row.add(unlockWithSlotButton, BorderLayout.EAST)
            slotPanel.add(row, BorderLayout.CENTER)

            slotComboBox.addActionListener { refreshSlotUnlockButton() }
            unlockWithSlotButton.addActionListener {
                val selected = slotComboBox.selectedItem as? KeySlotRecord ?: return@addActionListener
                startSlotUnlock(selected)
            }
            refreshSlotUnlockButton()

            contentBox.add(slotPanel)
            contentBox.add(Box.createVerticalStrut(10))
            contentBox.add(JSeparator().apply { alignmentX = Component.LEFT_ALIGNMENT })
            contentBox.add(Box.createVerticalStrut(10))
        }

        val pwdPanel = JPanel(BorderLayout(8, 6)).apply {
            alignmentX = Component.LEFT_ALIGNMENT
        }
        pwdPanel.add(JLabel(I18n.getString("termora.masterpassword.unlock.prompt")), BorderLayout.NORTH)
        pwdPanel.add(passwordField, BorderLayout.CENTER)
        errorLabel.foreground = UIManager.getColor("Component.error.focusedBorderColor")
            ?: UIManager.getColor("Actions.Red")
            ?: errorLabel.foreground
        pwdPanel.add(errorLabel, BorderLayout.SOUTH)
        contentBox.add(pwdPanel)

        val south = JPanel()
        val exitButton = JButton(I18n.getString("termora.masterpassword.unlock.cancel"))
        south.add(okButton)
        south.add(exitButton)

        okButton.addActionListener { tryPasswordUnlock() }
        exitButton.addActionListener { exitWithCleanup() }
        passwordField.addActionListener { tryPasswordUnlock() }

        mainPanel.add(contentBox, BorderLayout.CENTER)
        mainPanel.add(south, BorderLayout.SOUTH)
        return mainPanel
    }

    /**
     * 驱动多槽位启动解锁流程并模态阻塞调用线程。
     * 返回解锁出的 [DbSecret]，若用户放弃则返回 null（调用方退出）。
     */
    fun unlock(): DbSecret? {
        val autoSlot = nonPasswordSlots.firstOrNull { slot ->
            slot.id == vault.defaultUnlockSlotId &&
                slotAvailabilities[slot.id]?.let { it.available && it.autoAttemptAllowed } == true
        }
        if (autoSlot != null) {
            startSlotUnlock(autoSlot)
        } else {
            switchToMainPanel()
        }

        // 解锁窗口只在启动阶段使用，隐藏后必须释放原生 peer（规避 macOS 首帧假死）。
        return try {
            isVisible = true
            result
        } finally {
            attemptSeq.incrementAndGet()
            activeCancelAction.getAndSet(null)?.let { runCatching { it() } }
            dispose()
        }
    }

    private fun startSlotUnlock(slot: KeySlotRecord) {
        val avail = slotAvailabilities[slot.id]
        if (avail == null || !avail.available) {
            switchToMainPanel(avail?.reason ?: I18n.getString("termora.masterpassword.unlock.slot-failed"))
            return
        }

        val seq = attemptSeq.incrementAndGet()
        activeCancelAction.set(null)
        errorLabel.text = " "
        progressLabel.text = I18n.getString("termora.masterpassword.unlock.slot-progress", slotDisplayTitle(slot))
        cardLayout.show(cards, CARD_PROGRESS)
        rootPane.defaultButton = null

        Thread({
            val res = service.unlockWithSlotDetailed(
                slot = slot,
                owner = this,
                onStatus = { statusMsg ->
                    SwingUtilities.invokeLater {
                        if (attemptSeq.get() == seq && statusMsg.isNotBlank()) {
                            progressLabel.text = statusMsg
                        }
                    }
                },
                onCancelReady = { cancelFn ->
                    if (attemptSeq.get() == seq) {
                        activeCancelAction.set(cancelFn)
                    } else {
                        runCatching { cancelFn() }
                    }
                },
                isCancelled = { attemptSeq.get() != seq },
            )
            SwingUtilities.invokeLater {
                if (attemptSeq.get() != seq) {
                    return@invokeLater
                }
                activeCancelAction.set(null)
                when (res) {
                    is SlotUnlockResult.Success -> {
                        result = res.secret
                        isVisible = false
                    }

                    is SlotUnlockResult.Failed -> {
                        switchToMainPanel(if (res.cancelled) null else res.reason)
                    }
                }
            }
        }, "termora-masterpassword-slot").start()
    }

    private fun abortSlotAttemptAndSwitchToMain() {
        attemptSeq.incrementAndGet()
        activeCancelAction.getAndSet(null)?.let { cancelFn ->
            runCatching { cancelFn() }
        }
        switchToMainPanel()
    }

    private fun switchToMainPanel(errorMessage: String? = null) {
        errorLabel.text = errorMessage?.takeIf { it.isNotBlank() } ?: " "
        cardLayout.show(cards, CARD_MAIN)
        rootPane.defaultButton = okButton
        passwordField.requestFocusInWindow()
    }

    private fun refreshSlotUnlockButton() {
        val selected = slotComboBox.selectedItem as? KeySlotRecord
        val avail = selected?.let { slotAvailabilities[it.id] }
        unlockWithSlotButton.isEnabled = avail?.available == true
        unlockWithSlotButton.toolTipText = avail?.reason
    }

    private fun formatSlotChoice(slot: KeySlotRecord): String {
        val base = slotDisplayTitle(slot)
        val avail = slotAvailabilities[slot.id]
        val suffix = avail?.reason?.takeIf { !avail.available || !avail.autoAttemptAllowed }
        return if (suffix != null) "$base ($suffix)" else base
    }

    private fun slotDisplayTitle(slot: KeySlotRecord): String {
        val typeLabel = when (slot.type) {
            KeySlotTypes.FIDO2_HMAC -> I18n.getString("termora.masterpassword.slot.type.fido2")
            KeySlotTypes.SSH_AGENT -> I18n.getString("termora.masterpassword.slot.type.ssh")
            else -> slot.type
        }
        val name = slot.label.ifBlank { typeLabel }
        return if (slot.type == KeySlotTypes.FIDO2_HMAC) {
            val sourceName = slot.params[Fido2HmacSlotProvider.PARAM_SOURCE]
                ?.let { runCatching { app.termora.fido2.Fido2Source.valueOf(it) }.getOrNull() }
                ?.let(SshSkDisplay::sourceLabel)
            if (sourceName != null && !name.equals(sourceName, ignoreCase = true)) {
                "$name · $sourceName"
            } else {
                "$name [$typeLabel]"
            }
        } else {
            "$name [$typeLabel]"
        }
    }

    private fun tryPasswordUnlock() {
        val pwd = passwordField.password
        try {
            val secret = service.unlockWithPassword(vault, pwd)
            if (secret != null) {
                result = secret
                isVisible = false
                return
            }
            attempts++
            if (attempts >= MAX_ATTEMPTS) {
                exitProcess(1)
            }
            errorLabel.text = I18n.getString("termora.masterpassword.unlock.wrong")
            passwordField.selectAll()
            passwordField.requestFocusInWindow()
        } finally {
            Arrays.fill(pwd, 0.toChar())
        }
    }

    private fun exitWithCleanup() {
        attemptSeq.incrementAndGet()
        activeCancelAction.getAndSet(null)?.let { runCatching { it() } }
        exitProcess(1)
    }

    private companion object {
        const val MAX_ATTEMPTS = 3
        const val CARD_PROGRESS = "progress"
        const val CARD_MAIN = "main"
    }
}
