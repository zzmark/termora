package app.termora.fido2.ui

import app.termora.DialogWrapper
import app.termora.fido2.Fido2DeviceInfo
import app.termora.fido2.Fido2Interaction
import app.termora.fido2.Fido2WaitPrompt
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.GraphicsEnvironment
import java.awt.KeyboardFocusManager
import java.awt.Window
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.swing.AbstractAction
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.DefaultListCellRenderer
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JPasswordField
import javax.swing.JProgressBar
import javax.swing.JScrollPane
import javax.swing.ListSelectionModel
import javax.swing.SwingUtilities
import kotlin.math.max

/**
 * Default Swing implementation of [Fido2Interaction].
 *
 * Behavior by prompt type:
 * - When [Fido2WaitPrompt.usesSystemDialog] is `true` (Windows `webauthn.dll`, macOS Touch ID),
 *   [onWaiting] ONLY emits status updates through [onStatus] and does NOT pop a redundant Swing
 *   waiting modal dialog.
 * - When [Fido2WaitPrompt.usesSystemDialog] is `false` (external `libfido2` USB/NFC tokens),
 *   [onWaiting] emits [onStatus] AND displays a cancellable Swing waiting dialog on the EDT.
 */
internal class SwingFido2Interaction(
    private val owner: Window? = null,
    private val onStatus: ((String) -> Unit)? = null,
    private val isHeadless: () -> Boolean = { GraphicsEnvironment.isHeadless() },
    private val onCancelReady: ((() -> Unit) -> Unit)? = null,
) : Fido2Interaction {

    private val waitingClosed = AtomicBoolean(true)
    private val activeWaitingDialog = AtomicReference<WaitingDialog?>(null)

    override fun ownerWindow(): Window? {
        if (owner != null) return owner
        if (isHeadless()) return null
        return runCatching {
            KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow
        }.getOrNull()
    }

    override fun onWaiting(prompt: Fido2WaitPrompt, cancel: () -> Unit) {
        onCancelReady?.invoke(cancel)
        onStatus?.invoke(prompt.message)
        if (prompt.usesSystemDialog || isHeadless()) {
            return
        }

        waitingClosed.set(false)
        val parentWindow = ownerWindow()
        SwingUtilities.invokeLater {
            if (waitingClosed.get()) {
                return@invokeLater
            }
            val dialog = WaitingDialog(parentWindow, prompt, cancel)
            val previous = activeWaitingDialog.getAndSet(dialog)
            previous?.closeProgrammatically()
            if (waitingClosed.get()) {
                activeWaitingDialog.compareAndSet(dialog, null)
                dialog.closeProgrammatically()
                return@invokeLater
            }
            dialog.isVisible = true
        }
    }

    override fun onWaitingDone() {
        onCancelReady?.invoke {}
        waitingClosed.set(true)
        val dialog = activeWaitingDialog.getAndSet(null) ?: return
        if (SwingUtilities.isEventDispatchThread()) {
            dialog.closeProgrammatically()
        } else {
            SwingUtilities.invokeLater { dialog.closeProgrammatically() }
        }
    }

    override fun requestPin(retriesRemaining: Int?): CharArray? {
        if (isHeadless()) return null
        val parentWindow = ownerWindow()
        return invokeOnEdtAndWait {
            val dialog = PinInputDialog(parentWindow, retriesRemaining)
            try {
                dialog.isVisible = true
                dialog.enteredPin
            } finally {
                dialog.dispose()
            }
        }
    }

    override fun selectDevice(devices: List<Fido2DeviceInfo>): Fido2DeviceInfo? {
        if (devices.isEmpty()) return null
        if (devices.size == 1 || isHeadless()) return devices.first()
        val parentWindow = ownerWindow()
        return invokeOnEdtAndWait {
            val dialog = DeviceSelectionDialog(parentWindow, devices)
            try {
                dialog.isVisible = true
                dialog.selectedDevice
            } finally {
                dialog.dispose()
            }
        }
    }

    private fun <T> invokeOnEdtAndWait(block: () -> T): T {
        if (SwingUtilities.isEventDispatchThread()) {
            return block()
        }
        val result = AtomicReference<T>()
        val error = AtomicReference<Throwable?>()
        SwingUtilities.invokeAndWait {
            try {
                result.set(block())
            } catch (t: Throwable) {
                error.set(t)
            }
        }
        error.get()?.let { throw it }
        return result.get()
    }

    private class WaitingDialog(
        owner: Window?,
        private val prompt: Fido2WaitPrompt,
        private val onCancel: () -> Unit,
    ) : DialogWrapper(owner) {

        private val closedProgrammatically = AtomicBoolean(false)
        private val cancelTriggered = AtomicBoolean(false)

        init {
            isModal = true
            title = "Security Key Verification"
            controlsVisible = false
            escapeDispose = prompt.cancellable

            init()
            // 不可取消的等待：关闭窗口、Ctrl+W 等路径都不得取消底层操作
            if (!prompt.cancellable) {
                defaultCloseOperation = DO_NOTHING_ON_CLOSE
            }
            pack()
            size = Dimension(max(360, size.width), size.height)
            setLocationRelativeTo(owner)

            addWindowListener(object : WindowAdapter() {
                override fun windowClosing(e: WindowEvent) {
                    notifyUserCancelled()
                }
            })
        }

        override fun createCenterPanel(): JComponent {
            val panel = JPanel()
            panel.layout = BoxLayout(panel, BoxLayout.Y_AXIS)
            panel.border = BorderFactory.createEmptyBorder(16, 16, 16, 16)

            val label = JLabel(prompt.message)
            label.alignmentX = Component.LEFT_ALIGNMENT
            panel.add(label)
            panel.add(Box.createVerticalStrut(12))

            val progress = JProgressBar().apply {
                isIndeterminate = true
                alignmentX = Component.LEFT_ALIGNMENT
            }
            panel.add(progress)
            return panel
        }

        override fun createActions(): List<AbstractAction> {
            return if (prompt.cancellable) listOf(createCancelAction()) else emptyList()
        }

        override fun doCancelAction() {
            // DialogWrapper 无论 escapeDispose 都会把 Ctrl+W 绑定到 close -> doCancelAction
            if (!prompt.cancellable) return
            notifyUserCancelled()
            super.doCancelAction()
        }

        fun closeProgrammatically() {
            closedProgrammatically.set(true)
            isVisible = false
            dispose()
        }

        private fun notifyUserCancelled() {
            if (!prompt.cancellable) return
            if (!closedProgrammatically.get() && cancelTriggered.compareAndSet(false, true)) {
                runCatching { onCancel() }
            }
        }
    }

    private class PinInputDialog(
        owner: Window?,
        private val retriesRemaining: Int?,
    ) : DialogWrapper(owner) {

        private val passwordField = JPasswordField(20)
        var enteredPin: CharArray? = null
            private set

        init {
            isModal = true
            title = "Security Key PIN"
            controlsVisible = false

            init()
            pack()
            size = Dimension(max(360, size.width), size.height)
            setLocationRelativeTo(owner)

            addWindowListener(object : WindowAdapter() {
                override fun windowOpened(e: WindowEvent) {
                    passwordField.requestFocusInWindow()
                }
            })
        }

        override fun createCenterPanel(): JComponent {
            val panel = JPanel()
            panel.layout = BoxLayout(panel, BoxLayout.Y_AXIS)
            panel.border = BorderFactory.createEmptyBorder(14, 16, 14, 16)

            val promptText = if (retriesRemaining != null) {
                "Enter your FIDO2 security key PIN ($retriesRemaining attempts remaining):"
            } else {
                "Enter your FIDO2 security key PIN:"
            }
            val label = JLabel(promptText)
            label.alignmentX = Component.LEFT_ALIGNMENT
            panel.add(label)
            panel.add(Box.createVerticalStrut(8))

            passwordField.alignmentX = Component.LEFT_ALIGNMENT
            panel.add(passwordField)
            return panel
        }

        override fun doOKAction() {
            enteredPin = passwordField.password
            wipePasswordField()
            super.doOKAction()
        }

        override fun doCancelAction() {
            enteredPin = null
            wipePasswordField()
            super.doCancelAction()
        }

        /**
         * 清除密码框文档中的 PIN 明文。先删除再写入同长度的填充字符覆盖 GapContent 中残留的旧字符，
         * 否则对话框关闭后 PIN 仍留在堆中直到被回收。
         */
        private fun wipePasswordField() {
            val doc = passwordField.document
            val len = doc.length
            if (len == 0) return
            runCatching {
                doc.remove(0, len)
                doc.insertString(0, "\u0000".repeat(len), null)
                doc.remove(0, len)
            }
        }
    }

    private class DeviceSelectionDialog(
        owner: Window?,
        devices: List<Fido2DeviceInfo>,
    ) : DialogWrapper(owner) {

        private val deviceList = JList(devices.toTypedArray()).apply {
            selectionMode = ListSelectionModel.SINGLE_SELECTION
            selectedIndex = 0
            cellRenderer = object : DefaultListCellRenderer() {
                override fun getListCellRendererComponent(
                    list: JList<*>?,
                    value: Any?,
                    index: Int,
                    isSelected: Boolean,
                    cellHasFocus: Boolean,
                ): Component {
                    val text = if (value is Fido2DeviceInfo) {
                        val display = listOf(value.manufacturer, value.productName)
                            .filter { it.isNotBlank() }
                            .joinToString(" ")
                        if (display.isNotBlank()) "$display (${value.path})" else value.path
                    } else {
                        value?.toString().orEmpty()
                    }
                    return super.getListCellRendererComponent(list, text, index, isSelected, cellHasFocus)
                }
            }
        }

        var selectedDevice: Fido2DeviceInfo? = null
            private set

        init {
            isModal = true
            title = "Select Security Key"
            controlsVisible = false

            init()
            pack()
            size = Dimension(max(400, size.width), max(220, size.height))
            setLocationRelativeTo(owner)
        }

        override fun createCenterPanel(): JComponent {
            val panel = JPanel(BorderLayout(0, 8))
            panel.border = BorderFactory.createEmptyBorder(14, 16, 14, 16)
            panel.add(JLabel("Multiple FIDO2 security keys detected. Select one to continue:"), BorderLayout.NORTH)
            panel.add(JScrollPane(deviceList), BorderLayout.CENTER)
            return panel
        }

        override fun doOKAction() {
            selectedDevice = deviceList.selectedValue
            super.doOKAction()
        }

        override fun doCancelAction() {
            selectedDevice = null
            super.doCancelAction()
        }
    }
}
