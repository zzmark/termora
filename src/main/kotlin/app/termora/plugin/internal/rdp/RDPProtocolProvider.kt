package app.termora.plugin.internal.rdp

import app.termora.*
import app.termora.actions.DataProvider
import app.termora.protocol.GenericProtocolProvider
import com.formdev.flatlaf.util.SystemInfo
import com.sun.jna.platform.win32.Crypt32Util
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.future.await
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.apache.commons.io.FileUtils
import org.apache.commons.text.StringEscapeUtils
import java.util.HexFormat
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.JOptionPane
import javax.swing.SwingUtilities

internal class RDPProtocolProvider private constructor() : GenericProtocolProvider {
    companion object {
        val instance by lazy { RDPProtocolProvider() }
        const val PROTOCOL = "RDP"
    }

    override fun getProtocol(): String {
        return PROTOCOL
    }

    override fun createTerminalTab(dataProvider: DataProvider, windowScope: WindowScope, host: Host): TerminalTab {
        return RDPTerminalTab(windowScope, host)
    }

    override fun getIcon(width: Int, height: Int): DynamicIcon {
        return Icons.microsoftWindows
    }

    override fun canCreateTerminalTab(dataProvider: DataProvider, windowScope: WindowScope, host: Host): Boolean {
        if (SystemInfo.isWindows) {
            val settings = RDPSettings.fromExtras(host.options.extras)
            if (settings.connectionMethod == RDPConnectionMethod.MSTSCAX) return true
            launchMstsc(windowScope, host, settings)
        } else if (SystemInfo.isMacOS) {
            FreeRDPClient.getInstance().launch(host, windowScope.window)
        } else {
            OptionPane.showMessageDialog(
                windowScope.window,
                "Linux cannot connect to Windows Remote Server, Supported only for macOS and Windows",
                messageType = JOptionPane.WARNING_MESSAGE
            )
        }
        return false
    }

    private fun launchMstsc(windowScope: WindowScope, host: Host, settings: RDPSettings) {
        swingCoroutineScope.launch(Dispatchers.IO) {
            val failureShown = AtomicBoolean()
            fun reportFailure(e: Exception) {
                if (!failureShown.compareAndSet(false, true)) return
                SwingUtilities.invokeLater {
                    OptionPane.showMessageDialog(
                        windowScope.window,
                        StringEscapeUtils.escapeHtml4(e.localizedMessage ?: e.javaClass.simpleName),
                        title = I18n.getString("termora.rdp.error.startup"),
                        messageType = JOptionPane.ERROR_MESSAGE
                    )
                }
            }
            try {
                RDPConnection.open(host, windowScope.window, { !isActive }, ::reportFailure).use { connection ->
                    openMstsc(host, settings, connection)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportFailure(e)
            }
        }
    }

    internal fun buildMstscConfiguration(
        host: Host,
        settings: RDPSettings,
        address: String,
        port: Int,
        isForwarded: Boolean,
        passwordEncryptor: (ByteArray) -> ByteArray? = { password ->
            runCatching { Crypt32Util.cryptProtectData(password) }.getOrNull()
        },
    ): String {
        require(listOf(host.host, host.username, address).none { '\r' in it || '\n' in it || '\u0000' in it }) {
            I18n.getString("termora.new-host.rdp.invalid-address")
        }
        val normalizedAddress = address.let { if (':' in it) "[${it.removeSurrounding("[", "]")}]" else it }
        return buildString {
            appendLine("full address:s:$normalizedAddress:$port")
            appendLine("username:s:${host.username}")
            if (isForwarded) {
                appendLine("authentication level:i:2")
                appendLine("gatewayprofileusagemethod:i:1")
                appendLine("gatewayusagemethod:i:0")
            }
            settings.appendMstscProperties(this)
            if (host.authentication.type == AuthenticationType.Password && host.authentication.password.isNotEmpty()) {
                val password = host.authentication.password.toByteArray(Charsets.UTF_16LE)
                val encrypted = try {
                    passwordEncryptor(password)
                } finally {
                    password.fill(0)
                }
                if (encrypted != null) {
                    appendLine("password 51:b:${HexFormat.of().formatHex(encrypted)}")
                }
            }
        }
    }

    private suspend fun openMstsc(host: Host, settings: RDPSettings, connection: RDPConnection) {
        val configuration = buildMstscConfiguration(
            host = host,
            settings = settings,
            address = connection.address,
            port = connection.port,
            isForwarded = connection.isForwarded,
        )
        val file = FileUtils.getFile(Application.getTemporaryDir(), randomUUID() + ".rdp")
        try {
            file.writeText("\uFEFF" + configuration.replace("\n", "\r\n"), Charsets.UTF_16LE)
            val mstsc = FileUtils.getFile(System.getenv("WINDIR") ?: "C:\\Windows", "System32", "mstsc.exe")
            val process = ProcessBuilder(mstsc.absolutePath, file.absolutePath).start()
            if (connection.isForwarded) {
                process.onExit().await()
                FileUtils.deleteQuietly(file)
            }
        } catch (e: Exception) {
            FileUtils.deleteQuietly(file)
            throw e
        }
    }

}
