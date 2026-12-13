package app.termora.plugin.internal.ssh

import app.termora.*
import app.termora.actions.DataProviders
import app.termora.actions.TabReconnectAction
import app.termora.addons.zmodem.ZModemPtyConnectorAdaptor
import app.termora.database.DatabaseManager
import app.termora.database.DatabasePropertiesChangedExtension
import app.termora.plugin.internal.extension.DynamicExtensionHandler
import app.termora.keymap.KeyShortcut
import app.termora.keymap.KeymapManager
import app.termora.plugin.internal.telnet.TelnetHostOptionsPane
import kotlinx.coroutines.*
import kotlinx.coroutines.swing.Swing
import kotlinx.coroutines.sync.Mutex
import org.apache.commons.io.Charsets
import org.apache.sshd.client.SshClient
import org.apache.sshd.client.channel.ChannelShell
import org.apache.sshd.client.session.ClientSession
import org.apache.sshd.common.future.CloseFuture
import org.apache.sshd.common.future.SshFutureListener
import org.apache.sshd.common.kex.KexProposalOption
import org.apache.sshd.common.session.Session
import org.apache.sshd.common.session.SessionListener
import org.slf4j.LoggerFactory
import java.awt.BorderLayout
import java.awt.event.KeyEvent
import java.nio.charset.StandardCharsets
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.CopyOnWriteArrayList
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.SwingUtilities
import app.termora.terminal.DataKey
import app.termora.terminal.input.KeyEncoderImpl
import app.termora.terminal.input.TerminalKeyEvent
import app.termora.terminal.pty.PtyConnector
import app.termora.terminal.parser.ControlCharacters

internal fun sshServerIdentificationMessage(serverVersion: String?): String {
    return if (serverVersion.isNullOrBlank()) {
        I18n.getString("termora.ssh.connection.server-identified")
    } else {
        I18n.getString("termora.ssh.connection.server-version", serverVersion)
    }
}

internal fun sshAuthenticationMethodName(type: AuthenticationType): String = when (type) {
    AuthenticationType.No -> "none"
    AuthenticationType.Password -> "password"
    AuthenticationType.PublicKey -> "publickey"
    AuthenticationType.SSHAgent -> "publickey (ssh-agent)"
    AuthenticationType.KeyboardInteractive -> "keyboard-interactive"
}

internal fun sshFailureReason(error: Throwable): String {
    val rootCause = generateSequence(error) { it.cause }.last()
    return "${rootCause.javaClass.simpleName}: ${rootCause.message ?: rootCause.toString()}"
}

internal fun sshDirectionalAlgorithmDetails(label: String, c2s: String?, s2c: String?): List<String> {
    val clientToServer = c2s.orEmpty()
    val serverToClient = s2c.orEmpty()
    return if (clientToServer == serverToClient) {
        listOf("$label: $clientToServer")
    } else {
        listOf(
            "$label (C2S): $clientToServer",
            "$label (S2C): $serverToClient",
        )
    }
}

private val sshLogTimeFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")

internal fun sshEndpointDisplay(host: String, port: Int, username: String? = null): String {
    val formattedHost = if (host.contains(':') && !host.startsWith('[')) "[$host]" else host
    val endpoint = "$formattedHost:$port"
    return if (username.isNullOrBlank()) endpoint else "$username@$endpoint"
}

internal fun sshConnectionPrefix(hop: SshClients.ConnectionHop = SshClients.ConnectionHop.Direct): String {
    if (!hop.isJumpHost) {
        return "[SSH]"
    }
    val jumpLabel = if (hop.jumpTotal > 1 && hop.jumpIndex > 0) {
        I18n.getString(
            "termora.ssh.connection.jump-prefix-indexed",
            hop.jumpIndex.toString(),
            hop.jumpTotal.toString(),
        )
    } else {
        I18n.getString("termora.ssh.connection.jump-prefix")
    }
    return "[SSH][$jumpLabel]"
}

internal fun formatSshConnectionStatusLine(
    message: String,
    hop: SshClients.ConnectionHop = SshClients.ConnectionHop.Direct,
    timestamp: LocalTime = LocalTime.now(),
): String {
    return "[${timestamp.format(sshLogTimeFormatter)}] ${sshConnectionPrefix(hop)} $message"
}

internal fun sshAgentSigningMessage(): String {
    return I18n.getString("termora.ssh.connection.agent-signing")
}

internal fun sshSecurityKeySigningMessage(): String {
    return I18n.getString("termora.ssh.connection.sk-signing")
}

internal fun sshConnectingAddressMessage(
    host: Host,
    hop: SshClients.ConnectionHop = SshClients.ConnectionHop.Direct,
): String {
    val targetHost = hop.targetHost.ifBlank { host.host }
    val targetPort = (hop.targetPort.takeIf { it > 0 } ?: host.port).toString()
    return I18n.getString(
        "termora.ssh.connection.connecting-address",
        host.name,
        targetHost,
        targetPort,
    )
}

internal fun sshProxyStatusMessage(
    proxy: SshClients.ConnectionProxyInfo,
    hop: SshClients.ConnectionHop = SshClients.ConnectionHop.Direct,
): String {
    if (proxy.active) {
        return I18n.getString(
            "termora.ssh.connection.proxy-active",
            proxy.configuredType.name,
            sshEndpointDisplay(proxy.host, proxy.port, proxy.username),
        )
    }
    return when (proxy.bypassReason) {
        SshClients.ProxyBypassReason.JumpHostForwarding -> I18n.getString(
            "termora.ssh.connection.proxy-bypassed-by-jump",
            hop.viaJumpHost.orEmpty(),
            proxy.configuredType.name,
            sshEndpointDisplay(proxy.host, proxy.port, proxy.username),
        )

        SshClients.ProxyBypassReason.LoopbackTarget -> I18n.getString(
            "termora.ssh.connection.proxy-bypassed-loopback",
            proxy.configuredType.name,
            sshEndpointDisplay(proxy.host, proxy.port, proxy.username),
        )

        null -> {
            val viaJumpHost = hop.viaJumpHost
            if (!viaJumpHost.isNullOrBlank()) {
                I18n.getString("termora.ssh.connection.proxy-none-via-jump", viaJumpHost)
            } else {
                I18n.getString("termora.ssh.connection.proxy-none-direct")
            }
        }
    }
}

class SSHTerminalTab(
    windowScope: WindowScope, host: Host,
    private val handler: SshHandler = SshHandler()
) : PtyHostTerminalTab(windowScope, host) {

    companion object {
        val SSHSession = DataKey(ClientSession::class)
        internal val MySshHandler = DataKey(SshHandler::class)
        private val log = LoggerFactory.getLogger(SSHTerminalTab::class.java)
    }

    private val mutex = Mutex()
    private val owner get() = SwingUtilities.getWindowAncestor(terminalPanel)
    private val tab get() = this
    private val debug get() = DatabaseManager.getInstance().terminal.debug
    internal val systemMonitor = SshSystemMonitor()
    private val connectionInfoListeners = CopyOnWriteArrayList<() -> Unit>()
    @Volatile
    private var connectionState: SshConnectionState = SshConnectionState.Connecting
    @Volatile
    private var lastConnectionSnapshot: SshConnectionInfoSnapshot? = null
    private var connectionSessionListener: Pair<ClientSession, SessionListener>? = null

    init {
        terminalPanel.dropFiles = false
        terminalPanel.dataProviderSupport.addData(DataProviders.TerminalTab, this)
        val statusBar = SshSystemStatusBar(host, systemMonitor)
        statusBar.isVisible = DatabaseManager.getInstance().terminal.systemStatusBar
        systemMonitor.setEnabled(statusBar.isVisible)
        terminalPanel.add(statusBar, BorderLayout.SOUTH)
        Disposer.register(this, systemMonitor)
        Disposer.register(this, statusBar)
        val settingsListener = object : DatabasePropertiesChangedExtension {
            override fun onPropertyChanged(name: String, key: String, value: String) {
                if (name != "Setting.Terminal" || key != "systemStatusBar") return
                statusBar.isVisible = value.toBoolean()
                systemMonitor.setEnabled(statusBar.isVisible)
                terminalPanel.revalidate()
                terminalPanel.repaint()
            }
        }
        Disposer.register(this, DynamicExtensionHandler.getInstance().register(
            DatabasePropertiesChangedExtension::class.java, settingsListener,
        ))
    }

    override fun getJComponent(): JComponent {
        return terminalPanel
    }

    override fun canReconnect(): Boolean {
        return mutex.isLocked.not()
    }

    override fun createReconnectTerminalTab(): TerminalTab {
        return SSHTerminalTab(windowScope, host)
    }

    override suspend fun openPtyConnector(): PtyConnector {
        if (mutex.tryLock()) {
            try {
                return doOpenPtyConnector()
            } finally {
                mutex.unlock()
            }
        }
        throw IllegalStateException("Opening PtyConnector")
    }


    private suspend fun doOpenPtyConnector(): PtyConnector {
        if (handler.session == null) {
            connectionState = SshConnectionState.Connecting
            notifyConnectionInfoChanged()
        }

        // 连接提示
        withContext(Dispatchers.Swing) {
            // clear screen
            terminal.clearScreen()
            // hide cursor
            terminalModel.setData(DataKey.Companion.ShowCursor, false)
            terminal.write("${I18n.getString("termora.ssh.connection.connecting")}\r\n")
        }

        val channel: ChannelShell
        writeConnectionStatus(I18n.getString("termora.ssh.connection.preparing-client"))
        val client = openClient()
        val session = openSession(client)
        writeConnectionStatus(I18n.getString("termora.ssh.connection.opening-channel"))
        channel = openChannel(session)
        // 打开隧道
        if (host.tunnelings.isNotEmpty()) {
            writeConnectionStatus(I18n.getString("termora.ssh.connection.opening-forwarding"))
        }
        openTunnelings(session, host)

        // 隐藏提示
        withContext(Dispatchers.Swing) {
            if (debug) {
                terminal.write("${formatSshConnectionStatusLine(I18n.getString("termora.ssh.connection.connected"))}\r\n\r\n")
            } else {
                terminal.clearScreen()
            }
            // show cursor
            terminalModel.setData(DataKey.ShowCursor, true)

            val encoder = terminal.getKeyEncoder()
            if (encoder is KeyEncoderImpl) {
                val backspace = host.options.extras["backspace"]
                if (backspace == TelnetHostOptionsPane.Backspace.Backspace.name) {
                    encoder.putCode(TerminalKeyEvent(keyCode = KeyEvent.VK_BACK_SPACE), String(byteArrayOf(0x08)))
                } else if (backspace == TelnetHostOptionsPane.Backspace.VT220.name) {
                    encoder.putCode(TerminalKeyEvent(keyCode = KeyEvent.VK_BACK_SPACE), "${ControlCharacters.ESC}[3~")
                }
            }

            systemMonitor.start(session)
            connectionState = SshConnectionState.Connected
            attachConnectionSessionListener(session)
            notifyConnectionInfoChanged()

        }

        return ptyConnectorFactory.decorate(
            ZModemPtyConnectorAdaptor(
                terminal,
                terminalPanel,
                ChannelShellPtyConnector(
                    channel,
                    charset = Charsets.toCharset(host.options.encoding, StandardCharsets.UTF_8)
                )
            )
        )
    }

    private suspend fun openTunnelings(session: ClientSession, host: Host) {
        if (host.tunnelings.isEmpty()) {
            return
        }

        for (tunneling in host.tunnelings) {
            try {
                SshClients.openTunneling(session, host, tunneling)
                withContext(Dispatchers.Swing) {
                    terminal.write(
                        "${formatSshConnectionStatusLine("Start [${tunneling.name}] port forwarding successfully.")}\r\n"
                    )
                }
            } catch (e: Exception) {
                if (log.isErrorEnabled) {
                    log.error("Start [${tunneling.name}] port forwarding failed: {}", e.message, e)
                }
                withContext(Dispatchers.Swing) {
                    terminal.write(
                        "${formatSshConnectionStatusLine("Start [${tunneling.name}] port forwarding failed: ${e.message}")}\r\n"
                    )
                }
            }

        }
    }

    private fun openClient(): SshClient {
        val client = handler.client
        if (client != null) return client
        return SshClients.openClient(host, owner).also { handler.client = it }
    }

    private fun openSession(client: SshClient): ClientSession {
        val session = handler.session
        if (session != null) return SshSessionPool.register(session, client)
        return SshClients.openSession(host, client, ::onConnectionProgress)
            .also { handler.session = SshSessionPool.register(it, client) }
    }

    private fun onConnectionProgress(progress: SshClients.ConnectionProgress) {
        val currentHost = progress.host
        val hop = progress.hop
        when (progress.stage) {
            SshClients.ConnectionStage.Connecting -> {
                val now = LocalTime.now()
                writeConnectionStatus(
                    sshConnectingAddressMessage(currentHost, hop),
                    hop = hop,
                    timestamp = now,
                )
                val proxy = progress.proxy ?: SshClients.resolveConnectionProxy(
                    currentHost,
                    currentHost.host,
                    hop.viaJumpHost != null,
                )
                writeConnectionStatus(
                    sshProxyStatusMessage(proxy, hop),
                    hop = hop,
                    timestamp = now,
                )
            }

            SshClients.ConnectionStage.TransportConnected -> writeConnectionStatus(
                I18n.getString("termora.ssh.connection.transport-connected"),
                hop = hop,
            )

            SshClients.ConnectionStage.ServerIdentified -> {
                val session = progress.session ?: return
                writeConnectionStatus(sshServerIdentificationMessage(session.serverVersion), hop = hop)
            }

            SshClients.ConnectionStage.ClientAlgorithmsOffered -> writeAlgorithmGroup(
                "termora.ssh.connection.client-offered-algorithms",
                progress.algorithms,
                hop,
            )

            SshClients.ConnectionStage.ServerAlgorithmsOffered -> writeAlgorithmGroup(
                "termora.ssh.connection.server-offered-algorithms",
                progress.algorithms,
                hop,
            )

            SshClients.ConnectionStage.AlgorithmsNegotiated -> {
                writeAlgorithmGroup(
                    "termora.ssh.connection.negotiated-algorithms",
                    progress.algorithms,
                    hop,
                )
                notifyConnectionInfoChanged()
            }

            SshClients.ConnectionStage.KeyExchangeFailed -> {
                writeConnectionStatus(I18n.getString("termora.ssh.connection.kex-failed"), hop = hop)
                val reason = progress.error?.let(::sshFailureReason)
                    ?: I18n.getString("termora.ssh.connection.kex-failed")
                writeConnectionStatus(
                    I18n.getString("termora.ssh.connection.kex-failure-reason", reason),
                    hop = hop,
                )
                if (log.isWarnEnabled) {
                    log.warn(
                        "SSH connection [{}] {} key exchange failed: {}",
                        host.name,
                        sshConnectionPrefix(hop),
                        reason,
                        progress.error,
                    )
                }
                notifyConnectionInfoChanged()
            }

            SshClients.ConnectionStage.AlgorithmWarning -> writeConnectionStatus(
                I18n.getString("termora.ssh.connection.algorithm-warning"),
                hop = hop,
            )

            SshClients.ConnectionStage.Authenticating -> {
                writeConnectionStatus(
                    I18n.getString(
                        "termora.ssh.connection.authentication-method",
                        sshAuthenticationMethodName(currentHost.authentication.type),
                    ),
                    hop = hop,
                    debugOnly = true,
                )
                writeConnectionStatus(
                    I18n.getString("termora.ssh.connection.authenticating", currentHost.username),
                    hop = hop,
                )
            }

            SshClients.ConnectionStage.AgentSigning -> writeConnectionStatus(
                sshAgentSigningMessage(),
                hop = hop,
            )

            SshClients.ConnectionStage.SecurityKeySigning -> writeConnectionStatus(
                sshSecurityKeySigningMessage(),
                hop = hop,
            )

            SshClients.ConnectionStage.Authenticated -> {
                writeConnectionStatus(
                    I18n.getString("termora.ssh.connection.authenticated"),
                    hop = hop,
                )
                notifyConnectionInfoChanged()
            }

            SshClients.ConnectionStage.JumpForwarding -> writeConnectionStatus(
                I18n.getString("termora.ssh.connection.jump-forwarding", progress.forwardTarget.orEmpty()),
                hop = hop,
            )
        }
    }

    private fun writeAlgorithmGroup(
        titleKey: String,
        algorithms: Map<KexProposalOption, String>?,
        hop: SshClients.ConnectionHop,
    ) {
        val timestamp = LocalTime.now()
        writeConnectionStatus(
            I18n.getString(titleKey),
            hop = hop,
            debugOnly = true,
            timestamp = timestamp,
        )
        writeAlgorithmDetails(algorithms.orEmpty(), hop, timestamp)
    }

    private fun writeAlgorithmDetails(
        algorithms: Map<KexProposalOption, String>,
        hop: SshClients.ConnectionHop,
        timestamp: LocalTime,
    ) {
        val details = mutableListOf(
            "${I18n.getString("termora.new-host.ssh.key-exchange")}: ${algorithms[KexProposalOption.ALGORITHMS].orEmpty()}",
            "${I18n.getString("termora.new-host.ssh.host-key")}: ${algorithms[KexProposalOption.SERVERKEYS].orEmpty()}",
        )
        details += sshDirectionalAlgorithmDetails(
            I18n.getString("termora.new-host.ssh.cipher"),
            algorithms[KexProposalOption.C2SENC],
            algorithms[KexProposalOption.S2CENC],
        )
        details += sshDirectionalAlgorithmDetails(
            I18n.getString("termora.new-host.ssh.mac"),
            algorithms[KexProposalOption.C2SMAC],
            algorithms[KexProposalOption.S2CMAC],
        )
        details += sshDirectionalAlgorithmDetails(
            I18n.getString("termora.new-host.ssh.compression"),
            algorithms[KexProposalOption.C2SCOMP],
            algorithms[KexProposalOption.S2CCOMP],
        )
        details.forEach { writeConnectionStatus(it, hop = hop, debugOnly = true, timestamp = timestamp) }
    }

    private fun writeConnectionStatus(
        message: String,
        hop: SshClients.ConnectionHop = SshClients.ConnectionHop.Direct,
        debugOnly: Boolean = false,
        timestamp: LocalTime = LocalTime.now(),
    ) {
        if (debugOnly && !debug) {
            return
        }

        val line = formatSshConnectionStatusLine(message, hop, timestamp)
        val write = { terminal.write("$line\r\n") }
        if (SwingUtilities.isEventDispatchThread()) {
            write()
        } else {
            SwingUtilities.invokeAndWait(write)
        }

        if (debug && log.isInfoEnabled) {
            log.info("SSH connection [{}] {}: {}", host.name, sshConnectionPrefix(hop), message)
        }
    }

    private fun openChannel(session: ClientSession): ChannelShell {
        val channel = SshClients.openShell(host, terminalPanel.winSize(), session)
        handler.channel = channel

        channel.addCloseFutureListener(object : SshFutureListener<CloseFuture> {
            private val reconnectShortcut
                get() = KeymapManager.Companion.getInstance().getActiveKeymap()
                    .getShortcut(TabReconnectAction.Companion.RECONNECT_TAB).firstOrNull()
            private val autoCloseTabWhenDisconnected get() = DatabaseManager.getInstance().terminal.autoCloseTabWhenDisconnected

            override fun operationComplete(future: CloseFuture) {
                coroutineScope.launch(Dispatchers.Swing) {
                    terminal.write("\r\n\r\n${ControlCharacters.Companion.ESC}[31m")
                    terminal.write(I18n.getString("termora.terminal.channel-disconnected"))
                    if (reconnectShortcut is KeyShortcut) {
                        terminal.write(
                            I18n.getString(
                                "termora.terminal.channel-reconnect",
                                reconnectShortcut.toString()
                            )
                        )
                    }
                    terminal.write("\r\n")
                    terminal.write("${ControlCharacters.Companion.ESC}[0m")
                    terminalModel.setData(DataKey.Companion.ShowCursor, false)

                    if (autoCloseTabWhenDisconnected) {
                        terminalTabbedManager?.let { manager ->
                            SwingUtilities.invokeLater {
                                manager.closeTerminalTab(tab, true)
                            }
                        }
                    }

                    // stop
                    stop()
                }
            }
        })

        return channel
    }

    @Suppress("UNCHECKED_CAST")
    override fun <T : Any> getData(dataKey: DataKey<T>): T? {
        if (dataKey == SSHSession) {
            return handler.session as T?
        }
        if (dataKey == MySshHandler) {
            return handler as T?
        }
        return super.getData(dataKey)
    }

    internal fun addConnectionInfoListener(listener: () -> Unit): Disposable {
        connectionInfoListeners.add(listener)
        return object : Disposable {
            override fun dispose() {
                connectionInfoListeners.remove(listener)
            }
        }
    }

    internal fun getConnectionInfoSnapshot(): SshConnectionInfoSnapshot {
        val session = handler.session
        if (session != null) {
            return buildLiveConnectionSnapshot(host, session).also { lastConnectionSnapshot = it }
        }
        if (connectionState == SshConnectionState.Disconnected) {
            return lastConnectionSnapshot?.markDisconnected()
                ?: buildPendingConnectionSnapshot(host, SshConnectionState.Disconnected)
        }
        return buildPendingConnectionSnapshot(host, connectionState)
    }

    private fun notifyConnectionInfoChanged() {
        for (listener in connectionInfoListeners) {
            runCatching { listener() }
        }
    }

    private fun attachConnectionSessionListener(session: ClientSession) {
        detachConnectionSessionListener()
        val listener = object : SessionListener {
            override fun sessionEvent(s: Session, event: SessionListener.Event) {
                if (event == SessionListener.Event.KeyEstablished) {
                    notifyConnectionInfoChanged()
                }
            }

            override fun sessionClosed(s: Session) {
                if (connectionState != SshConnectionState.Disconnected) {
                    lastConnectionSnapshot = buildLiveConnectionSnapshot(host, session).markDisconnected()
                    connectionState = SshConnectionState.Disconnected
                    notifyConnectionInfoChanged()
                }
            }
        }
        session.addSessionListener(listener)
        connectionSessionListener = session to listener
    }

    private fun detachConnectionSessionListener() {
        val current = connectionSessionListener ?: return
        connectionSessionListener = null
        runCatching { current.first.removeSessionListener(current.second) }
    }

    override fun stop() {
        systemMonitor.stop()
        if (mutex.tryLock()) {
            try {
                handler.session?.let { lastConnectionSnapshot = buildLiveConnectionSnapshot(host, it) }
                detachConnectionSessionListener()
                super.stop()
                handler.close()
                connectionState = SshConnectionState.Disconnected
                notifyConnectionInfoChanged()
            } finally {
                mutex.unlock()
            }
        }
    }

    override fun getIcon(): Icon {
        return Icons.terminal
    }

    override fun beforeClose() {
        // 保存窗口状态
        terminalPanel.storeVisualWindows(host.id)
    }

}
