package app.termora

import org.apache.commons.io.FileUtils
import java.awt.Dimension
import java.awt.Font
import java.awt.Insets
import java.awt.Window
import javax.swing.AbstractAction
import javax.swing.JComponent
import javax.swing.JScrollPane
import javax.swing.JTextArea
import javax.swing.UIManager

internal object LicenseNotices {
    private const val RESOURCE_PREFIX = "/app/termora/notices/"

    fun load(name: String): String {
        val stream = LicenseNotices::class.java.getResourceAsStream("$RESOURCE_PREFIX$name")
        if (stream != null) {
            return stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        }
        val fallback = FileUtils.getFile(name)
        if (fallback.isFile) {
            return fallback.readText(Charsets.UTF_8)
        }
        return "Notice file not found: $name"
    }
}

internal class LicenseNoticeDialog(
    owner: Window?,
    dialogTitle: String,
    private val content: String,
) : DialogWrapper(owner) {

    init {
        size = Dimension(720, 520)
        isModal = true
        isResizable = true
        controlsVisible = false
        title = dialogTitle
        setLocationRelativeTo(owner)
        init()
    }

    override fun createCenterPanel(): JComponent {
        val textArea = JTextArea(content).apply {
            isEditable = false
            font = Font(Font.MONOSPACED, Font.PLAIN, UIManager.getFont("TextArea.font")?.size ?: 13)
            margin = Insets(8, 10, 8, 10)
            caretPosition = 0
        }
        return JScrollPane(textArea)
    }

    override fun createActions(): List<AbstractAction> {
        return listOf(createOkAction())
    }
}
