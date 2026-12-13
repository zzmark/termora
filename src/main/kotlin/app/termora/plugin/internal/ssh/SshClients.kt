package app.termora.plugin.internal.ssh

import app.termora.*
import app.termora.database.DatabaseManager
import app.termora.keyboardinteractive.TerminalUserInteraction
import app.termora.keymgr.OhKeyPairKeyPairProvider
import app.termora.ssh.sk.SshSkSignatures
import app.termora.terminal.model.TerminalSize
import app.termora.x11.X11ChannelFactory
import com.formdev.flatlaf.FlatLaf
import com.formdev.flatlaf.util.FontUtils
import com.formdev.flatlaf.util.SystemInfo
import com.jgoodies.forms.builder.FormBuilder
import com.jgoodies.forms.layout.FormLayout
import org.apache.commons.io.FileUtils
import org.apache.commons.io.IOUtils
import org.apache.commons.lang3.StringUtils
import org.apache.sshd.client.ClientBuilder
import org.apache.sshd.client.SshClient
import org.apache.sshd.client.auth.password.UserAuthPasswordFactory
import org.apache.sshd.client.auth.pubkey.UserAuthPublicKeyFactory
import org.apache.sshd.client.channel.ChannelShell
import org.apache.sshd.client.channel.ClientChannelEvent
import org.apache.sshd.client.config.hosts.HostConfigEntry
import org.apache.sshd.client.config.hosts.HostConfigEntryResolver
import org.apache.sshd.client.config.hosts.KnownHostEntry
import org.apache.sshd.client.future.AuthFuture
import org.apache.sshd.client.keyverifier.KnownHostsServerKeyVerifier
import org.apache.sshd.client.keyverifier.ModifiedServerKeyAcceptor
import org.apache.sshd.client.keyverifier.ServerKeyVerifier
import org.apache.sshd.client.session.ClientProxyConnector
import org.apache.sshd.client.session.ClientSession
import org.apache.sshd.client.session.ClientSessionImpl
import org.apache.sshd.client.session.ClientUserAuthService
import org.apache.sshd.client.session.ClientUserAuthServiceFactory
import org.apache.sshd.client.session.SessionFactory
import org.apache.sshd.common.AttributeRepository
import org.apache.sshd.common.NamedFactory
import org.apache.sshd.common.Service
import org.apache.sshd.common.SshException
import org.apache.sshd.common.channel.ChannelFactory
import org.apache.sshd.common.channel.PtyChannelConfiguration
import org.apache.sshd.common.channel.PtyChannelConfigurationHolder
import org.apache.sshd.common.cipher.CipherNone
import org.apache.sshd.common.config.keys.KeyRandomArt
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.future.CloseFuture
import org.apache.sshd.common.future.SshFutureListener
import org.apache.sshd.common.global.KeepAliveHandler
import org.apache.sshd.common.io.IoConnectFuture
import org.apache.sshd.common.io.IoConnector
import org.apache.sshd.common.io.IoServiceEventListener
import org.apache.sshd.common.io.IoSession
import org.apache.sshd.common.kex.KexProposalOption
import org.apache.sshd.common.keyprovider.KeyIdentityProvider
import org.apache.sshd.common.session.Session
import org.apache.sshd.common.session.SessionListener
import org.apache.sshd.common.signature.Signature
import org.apache.sshd.common.util.net.SshdSocketAddress
import org.apache.sshd.core.CoreModuleProperties
import org.apache.sshd.server.forward.AcceptAllForwardingFilter
import org.apache.sshd.server.forward.RejectAllForwardingFilter
import org.eclipse.jgit.internal.transport.sshd.JGitClientSession
import org.eclipse.jgit.internal.transport.sshd.JGitSshClient
import org.eclipse.jgit.internal.transport.sshd.proxy.AbstractClientProxyConnector
import org.eclipse.jgit.internal.transport.sshd.proxy.HttpClientConnector
import org.eclipse.jgit.transport.CredentialsProvider
import org.eclipse.jgit.transport.SshConstants
import org.eclipse.jgit.transport.sshd.IdentityPasswordProvider
import org.eclipse.jgit.transport.sshd.agent.ConnectorFactory
import org.slf4j.LoggerFactory
import java.awt.Font
import java.awt.Window
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.nio.file.Path
import java.nio.file.Paths
import java.security.PublicKey
import java.time.Duration
import java.util.*
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.swing.*
import kotlin.math.max

@Suppress("CascadeIf")
object SshClients {

    enum class ConnectionStage {
        Connecting,
        TransportConnected,
        ServerIdentified,
        ClientAlgorithmsOffered,
        ServerAlgorithmsOffered,
        AlgorithmsNegotiated,
        KeyExchangeFailed,
        AlgorithmWarning,
        Authenticating,
        AgentSigning,
        SecurityKeySigning,
        Authenticated,
        JumpForwarding,
    }

    enum class ProxyBypassReason {
        JumpHostForwarding,
        LoopbackTarget,
    }

    data class ConnectionProxyInfo(
        val active: Boolean,
        val configuredType: ProxyType,
        val host: String = StringUtils.EMPTY,
        val port: Int = 0,
        val username: String? = null,
        val bypassReason: ProxyBypassReason? = null,
    )

    data class ConnectionHop(
        val isJumpHost: Boolean = false,
        val jumpIndex: Int = 0,
        val jumpTotal: Int = 0,
        val targetHost: String = StringUtils.EMPTY,
        val targetPort: Int = 0,
        val viaJumpHost: String? = null,
    ) {
        companion object {
            val Direct = ConnectionHop()
        }
    }

    data class ConnectionProgress(
        val stage: ConnectionStage,
        val host: Host,
        val session: ClientSession? = null,
        val algorithms: Map<KexProposalOption, String>? = null,
        val error: Throwable? = null,
        val hop: ConnectionHop = ConnectionHop.Direct,
        val proxy: ConnectionProxyInfo? = null,
        val forwardTarget: String? = null,
    )

    fun interface ConnectionProgressListener {
        fun onProgress(progress: ConnectionProgress)
    }

    internal fun connectionHopForIndex(
        index: Int,
        jumpTotal: Int,
        originalHost: Host,
        viaJumpHost: String?,
    ): ConnectionHop {
        val isJumpHost = index < jumpTotal
        return ConnectionHop(
            isJumpHost = isJumpHost,
            jumpIndex = if (isJumpHost) index + 1 else 0,
            jumpTotal = jumpTotal,
            targetHost = originalHost.host,
            targetPort = originalHost.port,
            viaJumpHost = viaJumpHost,
        )
    }

    internal fun resolveConnectionProxy(
        host: Host,
        dialHost: String,
        viaJumpHost: Boolean,
    ): ConnectionProxyInfo {
        if (host.proxy.type == ProxyType.No) {
            return ConnectionProxyInfo(active = false, configuredType = ProxyType.No)
        }
        val username = when (host.proxy.type) {
            ProxyType.SOCKS5 -> if (host.proxy.authenticationType == AuthenticationType.Password) {
                host.proxy.username.ifBlank { null }
            } else {
                null
            }

            ProxyType.HTTP -> host.proxy.username.ifBlank { null }
            ProxyType.No -> null
        }
        if (viaJumpHost) {
            return ConnectionProxyInfo(
                active = false,
                configuredType = host.proxy.type,
                host = host.proxy.host,
                port = host.proxy.port,
                username = username,
                bypassReason = ProxyBypassReason.JumpHostForwarding,
            )
        }
        if (dialHost == SshdSocketAddress.LOCALHOST_IPV4) {
            return ConnectionProxyInfo(
                active = false,
                configuredType = host.proxy.type,
                host = host.proxy.host,
                port = host.proxy.port,
                username = username,
                bypassReason = ProxyBypassReason.LoopbackTarget,
            )
        }
        return ConnectionProxyInfo(
            active = true,
            configuredType = host.proxy.type,
            host = host.proxy.host,
            port = host.proxy.port,
            username = username,
        )
    }

    data class ConnectionHopRecord(
        val hostName: String,
        val targetHost: String,
        val targetPort: Int,
        val username: String,
        val hop: ConnectionHop,
        val proxy: ConnectionProxyInfo,
        val session: ClientSession,
        val localForwardAddress: String? = null,
    )

    data class ConnectionChainInfo(
        val target: ConnectionHopRecord,
        val jumpHops: List<ConnectionHopRecord> = emptyList(),
    )

    val CONNECTION_CHAIN_KEY = AttributeRepository.AttributeKey<ConnectionChainInfo>()
    val HOST_KEY = AttributeRepository.AttributeKey<Host>()
    internal val SERVER_AUTH_METHODS_KEY = AttributeRepository.AttributeKey<List<String>>()
    internal val AGENT_SIGNING_REPORTER = AttributeRepository.AttributeKey<() -> Unit>()
    private val KEX_FAILURE = AttributeRepository.AttributeKey<Throwable>()
    private val KEX_CLIENT_PROPOSAL_REPORTER =
        AttributeRepository.AttributeKey<(Map<KexProposalOption, String>) -> Unit>()
    private const val ALGORITHM_EXTRAS = "SshAlgorithmExtras"
    private const val GLOBAL_ALGORITHM_EXTRAS = "SshGlobalAlgorithmExtras"

    private val hostManager get() = HostManager.Companion.getInstance()
    private val log by lazy { LoggerFactory.getLogger(SshClients::class.java) }

    private fun findSavedHost(id: String): Host? {
        if (id.isBlank() || DatabaseManager.getInstanceOrNull() == null) return null
        return hostManager.getHost(id)
    }

    internal fun buildShellEnvironment(ptyType: String, host: Host): MutableMap<String, String> {
        val env = mutableMapOf<String, String>()
        env["TERM"] = ptyType
        env["COLORTERM"] = "truecolor"
        env.putAll(host.options.envs())
        return env
    }

    /**
     * 打开一个 Shell
     */
    fun openShell(
        host: Host,
        size: TerminalSize,
        session: ClientSession,
    ): ChannelShell {

        val timeout = Duration.ofSeconds(host.options.extras["timeout"]?.toLongOrNull() ?: 60)

        val configuration = PtyChannelConfiguration()
        configuration.ptyColumns = size.cols
        configuration.ptyLines = size.rows
        configuration.ptyType = "xterm-256color"

        val env = buildShellEnvironment(configuration.ptyType, host)

        val channel = session.createShellChannel(configuration, env)
        channel.isAgentForwarding = host.options.extras["forwardAgent"]?.toBoolean() == true

        if (host.options.enableX11Forwarding) {
            if (channel is app.termora.x11.ChannelShell) {
                channel.xForwarding = true
            }
        }

        if (!channel.open().verify(timeout).await()) {
            throw SshException("Failed to open Shell")
        }

        return channel

    }

    /**
     * 执行一个命令
     *
     * @return first: exitCode , second: response
     */
    fun execChannel(
        session: ClientSession,
        command: String
    ): Pair<Int, String> {

        val timeout = Duration.ofSeconds(60)
        val baos = ByteArrayOutputStream()
        val channel = session.createExecChannel(command)
        channel.out = baos

        if (channel.open().verify(timeout).await(timeout)) {
            channel.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), timeout)
        }

        IOUtils.closeQuietly(channel)

        if (channel.exitStatus == null) {
            return Pair(-1, baos.toString())
        }

        return Pair(channel.exitStatus, baos.toString())

    }

    /**
     * 打开一个会话
     */
    fun openSession(
        host: Host,
        client: SshClient,
        progressListener: ConnectionProgressListener = ConnectionProgressListener {},
    ): ClientSession = openSessionWithJumpHostResolver(host, client, progressListener, ::findSavedHost)

    internal fun openSessionWithJumpHostResolver(
        host: Host,
        client: SshClient,
        progressListener: ConnectionProgressListener = ConnectionProgressListener {},
        jumpHostResolver: (String) -> Host? = ::findSavedHost,
        promptOnAuthFailure: Boolean = true,
    ): ClientSession {
        val h = findSavedHost(host.id) ?: host

        // 如果没有跳板机直接连接
        if (h.options.jumpHosts.isEmpty()) {
            val hop = connectionHopForIndex(0, 0, h, null)
            val session = doOpenSession(
                h,
                client,
                hop = hop,
                progressListener = progressListener,
                promptOnAuthFailure = promptOnAuthFailure,
            )
            session.setAttribute(
                CONNECTION_CHAIN_KEY,
                ConnectionChainInfo(
                    target = ConnectionHopRecord(
                        hostName = h.name,
                        targetHost = h.host,
                        targetPort = h.port,
                        username = session.username.orEmpty().ifBlank { h.username },
                        hop = hop,
                        proxy = resolveConnectionProxy(h, h.host, viaJumpHost = false),
                        session = session,
                    )
                ),
            )
            return session
        }

        val jumpHosts = mutableListOf<Host>()
        for (jumpHostId in h.options.jumpHosts) {
            val e = jumpHostResolver(jumpHostId)
            if (e == null) {
                if (log.isWarnEnabled) {
                    log.warn("Failed to find jump host: $jumpHostId")
                }
                continue
            }
            jumpHosts.add(e)
        }

        val jumpTotal = jumpHosts.size

        // 最后一跳是目标机器
        jumpHosts.add(h)

        val sessions = mutableListOf<ClientSession>()
        val records = mutableListOf<ConnectionHopRecord>()
        var dialOverride: SshdSocketAddress? = null
        var previousJumpHostName: String? = null
        for (i in 0 until jumpHosts.size) {
            val originalHost = jumpHosts[i]
            val currentHost = dialOverride?.let { originalHost.copy(host = it.hostName, port = it.port) } ?: originalHost
            val hop = connectionHopForIndex(i, jumpTotal, originalHost, previousJumpHostName)
            val proxy = resolveConnectionProxy(currentHost, currentHost.host, hop.viaJumpHost != null)
            val session = doOpenSession(currentHost, client, i != 0, hop, progressListener, promptOnAuthFailure)
            sessions.add(session)

            var localForwardAddress: String? = null
            // 如果有下一跳
            if (i < jumpHosts.size - 1) {
                val nextHost = jumpHosts[i + 1]
                progressListener.onProgress(
                    ConnectionProgress(
                        stage = ConnectionStage.JumpForwarding,
                        host = currentHost,
                        session = session,
                        hop = hop,
                        forwardTarget = sshEndpointDisplay(nextHost.host, nextHost.port),
                    )
                )
                // 通过 currentHost 的 Session 将远程端口映射到本地
                val address = session.startLocalPortForwarding(
                    SshdSocketAddress.LOCALHOST_ADDRESS,
                    SshdSocketAddress(nextHost.host, nextHost.port),
                )
                localForwardAddress = sshEndpointDisplay(address.hostName, address.port)
                if (log.isInfoEnabled) {
                    log.info("jump host: ${originalHost.host}:${originalHost.port} , next host: ${nextHost.host}:${nextHost.port} , local address: ${address.hostName}:${address.port}")
                }
                dialOverride = address
                previousJumpHostName = originalHost.name.ifBlank {
                    sshEndpointDisplay(originalHost.host, originalHost.port)
                }
            }

            records.add(
                ConnectionHopRecord(
                    hostName = originalHost.name,
                    targetHost = originalHost.host,
                    targetPort = originalHost.port,
                    username = session.username.orEmpty().ifBlank { originalHost.username },
                    hop = hop,
                    proxy = proxy,
                    session = session,
                    localForwardAddress = localForwardAddress,
                )
            )
        }

        val targetSession = sessions.last()
        targetSession.setAttribute(
            CONNECTION_CHAIN_KEY,
            ConnectionChainInfo(
                target = records.last(),
                jumpHops = records.dropLast(1),
            ),
        )
        return targetSession
    }

    internal fun openJumpHostForwarding(
        jumpHosts: List<Host>,
        target: SshdSocketAddress,
        owner: Window,
        isCancelled: () -> Boolean,
    ): Pair<SshdSocketAddress, AutoCloseable> {
        require(jumpHosts.isNotEmpty())
        val clients = mutableListOf<SshClient>()
        val cleanup = AutoCloseable {
            clients.asReversed().forEach { client -> runCatching { client.close(true) } }
        }
        try {
            var endpoint: SshdSocketAddress? = null
            var previousJumpHostName: String? = null
            jumpHosts.forEachIndexed { index, host ->
                if (isCancelled()) throw CancellationException()
                val client = openClient(host, owner, enableForwarding = true)
                clients.add(client)
                client.serverKeyVerifier = DialogServerKeyVerifier(owner, SshdSocketAddress(host.host, host.port))
                val dialHost = endpoint?.let { host.copy(host = it.hostName, port = it.port) } ?: host
                val hop = connectionHopForIndex(index, jumpHosts.size, host, previousJumpHostName)
                val session = doOpenSession(dialHost, client, middleware = index != 0, hop = hop)
                if (isCancelled()) throw CancellationException()
                val next = jumpHosts.getOrNull(index + 1)
                val destination = next?.let { SshdSocketAddress(it.host, it.port) } ?: target
                endpoint = session.startLocalPortForwarding(
                    SshdSocketAddress("127.0.0.1", 0),
                    destination,
                )
                previousJumpHostName = host.name.ifBlank { sshEndpointDisplay(host.host, host.port) }
            }
            return checkNotNull(endpoint) to cleanup
        } catch (e: Exception) {
            cleanup.close()
            throw e
        }
    }

    fun isMiddleware(session: ClientSession): Boolean {
        if (session is JGitClientSession) {
            if (session.hostConfigEntry.properties["Middleware"]?.toBoolean() == true) {
                return true
            }
        }
        return false
    }


    /**
     * @param middleware 如果为 true 表示是跳板
     */
    private fun doOpenSession(
        host: Host,
        client: SshClient,
        middleware: Boolean = false,
        hop: ConnectionHop = ConnectionHop(targetHost = host.host, targetPort = host.port),
        progressListener: ConnectionProgressListener = ConnectionProgressListener {},
        promptOnAuthFailure: Boolean = true,
    ): ClientSession {
        val entry = HostConfigEntry()
        entry.port = host.port
        entry.username = host.username
        entry.hostName = host.host
        entry.setProperty("Middleware", middleware.toString())
        entry.setProperty("Host", host.id)

        // 设置代理
//        configureProxy(entry, host, client)

        // ssh-agent
        if (host.authentication.type == AuthenticationType.SSHAgent) {
            val specialMacSocket = if (SystemInfo.isMacOS) {
                FileUtils.getFile(Application.getBaseDataDir(), "config", "ssh-agent.sock")
                    .takeIf { it.exists() }
                    ?.absolutePath
            } else {
                null
            }
            SshAgentConfiguration.resolve(
                persistedValue = host.authentication.password,
                isWindows = SystemInfo.isWindows,
                isMacOS = SystemInfo.isMacOS,
                specialMacSocket = specialMacSocket,
                defaultSettingValue = DatabaseManager.getInstanceOrNull()?.ssh?.defaultSshAgent,
            )?.let { entry.setProperty(SshConstants.IDENTITY_AGENT, it) }
        }

        val timeout = Duration.ofSeconds(host.options.extras["timeout"]?.toLongOrNull() ?: 60)
        val proxyInfo = resolveConnectionProxy(host, host.host, hop.viaJumpHost != null)
        progressListener.onProgress(
            ConnectionProgress(
                stage = ConnectionStage.Connecting,
                host = host,
                hop = hop,
                proxy = proxyInfo,
            )
        )
        val connectionListener = ConnectionSessionListener(host, hop, progressListener)
        (client as? MyJGitSshClient)?.registerHost(host)
        client.addSessionListener(connectionListener)
        val session = try {
            client.connect(entry).verify(timeout).session
        } catch (e: Exception) {
            client.removeSessionListener(connectionListener)
            throw e
        }

        if (host.options.enableX11Forwarding) {
            val segments = host.options.x11Forwarding.split(":")
            if (segments.size == 2) {
                val x11Host = segments[0]
                val x11Port = segments[1].toIntOrNull()
                if (x11Port != null) {
                    CoreModuleProperties.X11_BIND_HOST.set(session, x11Host)
                    CoreModuleProperties.X11_BASE_PORT.set(session, 6000 + x11Port)
                }
            }
        }

        val kexState = try {
            session.waitFor(
                EnumSet.of(ClientSession.ClientSessionEvent.WAIT_AUTH, ClientSession.ClientSessionEvent.CLOSED),
                timeout,
            )
        } finally {
            client.removeSessionListener(connectionListener)
            session.removeAttribute(KEX_CLIENT_PROPOSAL_REPORTER)
        }
        if (!kexState.contains(ClientSession.ClientSessionEvent.WAIT_AUTH)) {
            if (!connectionListener.hasReportedClientProposal()) {
                progressListener.onProgress(
                    ConnectionProgress(
                        ConnectionStage.ClientAlgorithmsOffered,
                        host,
                        session,
                        session.clientKexProposals.toMap(),
                        hop = hop,
                    )
                )
            }
            if (!connectionListener.hasReportedServerProposal()) {
                progressListener.onProgress(
                    ConnectionProgress(
                        ConnectionStage.ServerAlgorithmsOffered,
                        host,
                        session,
                        session.serverKexProposals.toMap(),
                        hop = hop,
                    )
                )
            }
            if (!connectionListener.hasReportedFailure()) {
                progressListener.onProgress(
                    ConnectionProgress(
                        ConnectionStage.KeyExchangeFailed,
                        host,
                        session,
                        error = connectionListener.failureReason() ?: session.getAttribute(KEX_FAILURE),
                        hop = hop,
                    )
                )
            }
            throw SshException(I18n.getString("termora.ssh.connection.kex-failed"))
        }

        val endpointDisplay = sshEndpointDisplay(
            hop.targetHost.ifBlank { host.host },
            hop.targetPort.takeIf { it > 0 } ?: host.port,
        )
        @Suppress("UNCHECKED_CAST")
        val algorithmExtras = client.properties[ALGORITHM_EXTRAS] as? Map<String, String> ?: host.options.extras
        @Suppress("UNCHECKED_CAST")
        val globalAlgorithmExtras = client.properties[GLOBAL_ALGORITHM_EXTRAS] as? Map<String, String> ?: emptyMap()
        val warnings = SshAlgorithms.negotiatedWarnings(
            algorithmExtras,
            session.kexNegotiationResult,
            globalAlgorithmExtras,
        )
        if (warnings.isNotEmpty()) {
            progressListener.onProgress(ConnectionProgress(ConnectionStage.AlgorithmWarning, host, session, hop = hop))
            val owner = client.properties["owner"] as Window?
            val confirmed = SshAlgorithmWarningDialog.confirm(
                owner,
                host.name,
                endpointDisplay,
                warnings,
            )
            if (!confirmed) {
                session.close(true)
                throw SshException(I18n.getString("termora.ssh.warning.cancelled"))
            }
        }

        if (host.authentication.type == AuthenticationType.Password) {
            if (StringUtils.isNotBlank(host.authentication.password))
                session.addPasswordIdentity(host.authentication.password)
        } else if (host.authentication.type == AuthenticationType.PublicKey) {
            session.keyIdentityProvider = OhKeyPairKeyPairProvider(host.authentication.password)
        }

        session.setAttribute(HOST_KEY, host)
        session.setAttribute(PUBKEY_AUTH_ENDPOINT_KEY, endpointDisplay)
        session.setAttribute(AGENT_SIGNING_REPORTER) {
            progressListener.onProgress(
                ConnectionProgress(ConnectionStage.AgentSigning, host, session, hop = hop)
            )
        }
        session.setAttribute(SshSkSignatures.SK_SIGNING_REPORTER) {
            progressListener.onProgress(
                ConnectionProgress(ConnectionStage.SecurityKeySigning, host, session, hop = hop)
            )
        }

        try {
            progressListener.onProgress(ConnectionProgress(ConnectionStage.Authenticating, host, session, hop = hop))
            if (!session.auth().verify(timeout).await(timeout)) {
                throw SshException("Authentication failed")
            }
        } catch (e: Exception) {
            if (e !is SshException || e.disconnectCode != org.apache.sshd.common.SshConstants.SSH2_DISCONNECT_NO_MORE_AUTH_METHODS_AVAILABLE) throw e
            if (!promptOnAuthFailure) throw e
            val owner = client.properties["owner"] as Window? ?: throw e
            val askUserInfo = ask(host, entry, owner) ?: throw e
            if (askUserInfo.authentication.type == AuthenticationType.No) throw e
            return doOpenSession(
                host.copy(
                    authentication = askUserInfo.authentication,
                    username = askUserInfo.username
                ), client, middleware, hop, progressListener, promptOnAuthFailure
            )
        } finally {
            session.removeAttribute(AGENT_SIGNING_REPORTER)
            session.removeAttribute(SshSkSignatures.SK_SIGNING_REPORTER)
        }

        progressListener.onProgress(ConnectionProgress(ConnectionStage.Authenticated, host, session, hop = hop))

        return session
    }

    private class ConnectionSessionListener(
        private val host: Host,
        private val hop: ConnectionHop,
        private val progressListener: ConnectionProgressListener,
    ) : SessionListener {
        private val sessionRef = AtomicReference<ClientSession>()
        private val transportReported = AtomicBoolean()
        private val serverIdentificationReported = AtomicBoolean()
        private val clientProposalReported = AtomicBoolean()
        private val serverProposalReported = AtomicBoolean()
        private val failureReported = AtomicBoolean()
        private val failureReason = AtomicReference<Throwable>()
        private val keyEstablished = AtomicBoolean()

        fun hasReportedClientProposal(): Boolean = clientProposalReported.get()

        fun hasReportedServerProposal(): Boolean = serverProposalReported.get()

        fun hasReportedFailure(): Boolean = failureReported.get()

        fun failureReason(): Throwable? = failureReason.get()

        override fun sessionEstablished(session: Session) {
            bindAndReportTransport(session)
        }

        override fun sessionCreated(session: Session) {
            bindAndReportTransport(session)
        }

        override fun sessionPeerIdentificationReceived(
            session: Session,
            version: String,
            extraLines: List<String>,
        ) {
            val clientSession = current(session) ?: return
            if (serverIdentificationReported.compareAndSet(false, true)) {
                progressListener.onProgress(
                    ConnectionProgress(ConnectionStage.ServerIdentified, host, clientSession, hop = hop)
                )
            }
        }

        override fun sessionNegotiationStart(
            session: Session,
            clientProposal: Map<KexProposalOption, String>,
            serverProposal: Map<KexProposalOption, String>,
        ) {
            val clientSession = current(session) ?: return
            if (keyEstablished.get()) return

            if (!serverProposalReported.compareAndSet(false, true)) return
            progressListener.onProgress(
                ConnectionProgress(
                    ConnectionStage.ServerAlgorithmsOffered,
                    host,
                    clientSession,
                    serverProposal.toMap(),
                    hop = hop,
                )
            )
        }

        override fun sessionNegotiationEnd(
            session: Session,
            clientProposal: Map<KexProposalOption, String>,
            serverProposal: Map<KexProposalOption, String>,
            negotiatedOptions: Map<KexProposalOption, String>,
            reason: Throwable?,
        ) {
            val clientSession = current(session) ?: return
            if (keyEstablished.get()) return

            if (reason == null) {
                progressListener.onProgress(
                    ConnectionProgress(
                        ConnectionStage.AlgorithmsNegotiated,
                        host,
                        clientSession,
                        negotiatedOptions.toMap(),
                        hop = hop,
                    )
                )
            } else {
                reportFailure(clientSession, reason)
            }
        }

        override fun sessionEvent(session: Session, event: SessionListener.Event) {
            if (current(session) != null && event == SessionListener.Event.KeyEstablished) {
                keyEstablished.set(true)
            }
        }

        override fun sessionException(session: Session, t: Throwable) {
            val clientSession = current(session) ?: return
            if (!keyEstablished.get()) {
                reportFailure(clientSession, t)
            }
        }

        private fun bindAndReportTransport(session: Session) {
            val clientSession = session as? ClientSession ?: return
            if (!sessionRef.compareAndSet(null, clientSession) && sessionRef.get() !== clientSession) return
            clientSession.setAttribute(KEX_CLIENT_PROPOSAL_REPORTER) { proposal ->
                if (clientProposalReported.compareAndSet(false, true)) {
                    progressListener.onProgress(
                        ConnectionProgress(
                            ConnectionStage.ClientAlgorithmsOffered,
                            host,
                            clientSession,
                            proposal,
                            hop = hop,
                        )
                    )
                }
            }
            if (transportReported.compareAndSet(false, true)) {
                progressListener.onProgress(
                    ConnectionProgress(ConnectionStage.TransportConnected, host, clientSession, hop = hop)
                )
            }
        }

        private fun current(session: Session): ClientSession? {
            return sessionRef.get()?.takeIf { it === session }
        }

        private fun reportFailure(session: ClientSession, reason: Throwable) {
            if (!failureReported.compareAndSet(false, true)) return
            failureReason.set(reason)
            session.setAttribute(KEX_FAILURE, reason)
            progressListener.onProgress(
                ConnectionProgress(
                    ConnectionStage.KeyExchangeFailed,
                    host,
                    session,
                    error = reason,
                    hop = hop,
                )
            )
        }
    }

    fun openTunneling(session: ClientSession, host: Host, tunneling: Tunneling): SshdSocketAddress {

        val sshdSocketAddress = if (tunneling.type == TunnelingType.Local) {
            session.startLocalPortForwarding(
                SshdSocketAddress(tunneling.sourceHost, tunneling.sourcePort),
                SshdSocketAddress(tunneling.destinationHost, tunneling.destinationPort)
            )
        } else if (tunneling.type == TunnelingType.Remote) {
            session.startRemotePortForwarding(
                SshdSocketAddress(tunneling.sourceHost, tunneling.sourcePort),
                SshdSocketAddress(tunneling.destinationHost, tunneling.destinationPort),
            )
        } else if (tunneling.type == TunnelingType.Dynamic) {
            session.startDynamicPortForwarding(
                SshdSocketAddress(
                    tunneling.sourceHost,
                    tunneling.sourcePort
                )
            )
        } else {
            SshdSocketAddress.LOCALHOST_ADDRESS
        }

        if (log.isInfoEnabled) {
            log.info(
                "SSH [{}] started {} port forwarding. host: {} , port: {}",
                host.name,
                tunneling.name,
                sshdSocketAddress.hostName,
                sshdSocketAddress.port
            )
        }

        return sshdSocketAddress
    }

    fun openClient(host: Host, owner: Window, enableForwarding: Boolean = false): SshClient {
        val h = findSavedHost(host.id) ?: host
        val client = openClient(
            h,
            enableForwarding,
            DatabaseManager.getInstanceOrNull()?.ssh?.algorithmExtras().orEmpty(),
        )
        client.userInteraction = TerminalUserInteraction(owner)
        client.serverKeyVerifier = DialogServerKeyVerifier(owner)
        client.properties["owner"] = owner
        return client
    }

    /**
     * 打开一个客户端
     */
    fun openClient(
        host: Host,
        enableForwarding: Boolean = false,
        globalExtras: Map<String, String> = DatabaseManager.getInstanceOrNull()?.ssh?.algorithmExtras().orEmpty(),
    ): SshClient {
        val builder = ClientBuilder.builder()
        builder.globalRequestHandlers(listOf(KeepAliveHandler.INSTANCE))
            .factory { MyJGitSshClient() }

        if (SshAlgorithms.isEffectivelyCustomized(host.options.extras, globalExtras)) {
            for (category in SshAlgorithmCategory.entries) {
                val policy = SshAlgorithms.policy(category, host.options.extras, globalExtras)
                if (!SshAlgorithms.hasAvailableEnabledAlgorithms(category, policy)) {
                    throw SshException(
                        I18n.getString("termora.new-host.ssh.no-enabled-algorithms", category.name)
                    )
                }
            }
            builder.keyExchangeFactories(SshAlgorithms.keyExchangeFactories(host.options.extras, globalExtras))
            builder.signatureFactories(SshAlgorithms.hostKeyFactories(host.options.extras, globalExtras))
            builder.cipherFactories(SshAlgorithms.cipherFactories(host.options.extras, globalExtras))
            builder.macFactories(SshAlgorithms.macFactories(host.options.extras, globalExtras))
            builder.compressionFactories(SshAlgorithms.compressionFactories(host.options.extras, globalExtras))
        } else {
            builder.signatureFactories(SshAlgorithms.defaultHostKeyFactories())
        }

        if (!enableForwarding && host.tunnelings.isEmpty() && host.options.jumpHosts.isEmpty()) {
            builder.forwardingFilter(RejectAllForwardingFilter.INSTANCE)
        } else {
            builder.forwardingFilter(AcceptAllForwardingFilter.INSTANCE)
        }

        builder.hostConfigEntryResolver(HostConfigEntryResolver.EMPTY)

        val channelFactories = mutableListOf<ChannelFactory>()
        channelFactories.addAll(ClientBuilder.DEFAULT_CHANNEL_FACTORIES)
        channelFactories.add(X11ChannelFactory.INSTANCE)
        builder.channelFactories(channelFactories)

        val sshClient = builder.build() as JGitSshClient
        sshClient.serviceFactories = (sshClient.serviceFactories ?: SshClient.DEFAULT_SERVICE_FACTORIES).map { factory ->
            if (factory is ClientUserAuthServiceFactory) TrackingClientUserAuthServiceFactory else factory
        }
        sshClient.userAuthFactories = (sshClient.userAuthFactories ?: SshClient.DEFAULT_USER_AUTH_FACTORIES).map { factory ->
            if (factory.name == UserAuthPublicKeyFactory.NAME) {
                PolicyUserAuthPublicKeyFactory(SshAlgorithms.pubKeyAuthFactories())
            } else {
                factory
            }
        }
        sshClient.properties[ALGORITHM_EXTRAS] = host.options.extras
        sshClient.properties[GLOBAL_ALGORITHM_EXTRAS] = globalExtras
        // https://github.com/TermoraDev/termora/issues/180
        // JGit 会尝试读取本地的私钥或缓存的私钥
        sshClient.keyIdentityProvider = KeyIdentityProvider { mutableListOf() }

        // https://github.com/TermoraDev/termora/issues/1001
        if (host.authentication.type == AuthenticationType.SSHAgent || host.options.extras["forwardAgent"]?.toBoolean() == true) {
            // ssh-agent
            sshClient.agentFactory = SshAgentFactory(ConnectorFactory.getDefault(), null)
        }

        // 设置优先级
        if (host.authentication.type == AuthenticationType.PublicKey || host.authentication.type == AuthenticationType.SSHAgent) {
            CoreModuleProperties.PREFERRED_AUTHS.set(
                sshClient,
                listOf(
                    UserAuthPasswordFactory.PUBLIC_KEY,
                    UserAuthPasswordFactory.PASSWORD,
                    UserAuthPasswordFactory.KB_INTERACTIVE
                ).joinToString(",")
            )
        } else {
            CoreModuleProperties.PREFERRED_AUTHS.set(
                sshClient,
                listOf(
                    UserAuthPasswordFactory.PASSWORD,
                    UserAuthPasswordFactory.PUBLIC_KEY,
                    UserAuthPasswordFactory.KB_INTERACTIVE
                ).joinToString(",")
            )
        }


        val heartbeatInterval = max(host.options.heartbeatInterval, 3)
        val timeout = Duration.ofSeconds(host.options.extras["timeout"]?.toLongOrNull() ?: 60)

        CoreModuleProperties.HEARTBEAT_INTERVAL.set(sshClient, Duration.ofSeconds(heartbeatInterval.toLong()))
        if (SshAlgorithms.allowsDhGroup1(host.options.extras, globalExtras)) {
            CoreModuleProperties.ALLOW_DHG1_KEX_FALLBACK.set(sshClient, true)
        }
        CoreModuleProperties.IO_CONNECT_TIMEOUT.set(sshClient, timeout)

        sshClient.setKeyPasswordProviderFactory { IdentityPasswordProvider(CredentialsProvider.getDefault()) }

        sshClient.start()
        return sshClient
    }


    internal fun createClientProxyConnector(
        host: Host,
        remoteAddress: InetSocketAddress,
    ): AbstractClientProxyConnector? {
        if (host.proxy.type == ProxyType.HTTP) {
            return HttpClientConnector(
                InetSocketAddress(host.proxy.host, host.proxy.port),
                remoteAddress,
                host.proxy.username.ifBlank { null },
                if (host.proxy.password.isBlank()) null else host.proxy.password.toCharArray()
            )
        } else if (host.proxy.type == ProxyType.SOCKS5) {
            val usePassword = host.proxy.authenticationType == AuthenticationType.Password
            return SshSocks5ClientConnector(
                proxyAddress = InetSocketAddress(host.proxy.host, host.proxy.port),
                remoteAddress = InetSocketAddress.createUnresolved(remoteAddress.hostString, remoteAddress.port),
                proxyUser = if (usePassword) host.proxy.username.ifBlank { null } else null,
                proxyPassword = if (usePassword && host.proxy.password.isNotBlank()) host.proxy.password.toCharArray() else null,
            )
        }
        return null
    }

    private data class AskUserInfo(val username: String, val authentication: Authentication)

    private fun ask(host: Host, entry: HostConfigEntry, owner: Window): AskUserInfo? {
        val ref = AtomicReference<AskUserInfo>(null)

        SwingUtilities.invokeAndWait {
            val dialog = RequestAuthenticationDialog(owner, host)
            dialog.setLocationRelativeTo(owner)
            val authentication = dialog.getAuthentication()
            ref.set(AskUserInfo(dialog.getUsername(), authentication))

            // save
            if (dialog.isRemembered()) {
                // fix https://github.com/TermoraDev/termora/issues/609
                val hostId = entry.getProperty("Host", host.id)
                val h = hostManager.getHost(hostId)
                if (h != null) {
                    hostManager.addHost(
                        h.copy(
                            authentication = authentication,
                            username = dialog.getUsername(),
                        )
                    )
                }
            }
        }
        return ref.get()
    }

    private class MyDialogServerKeyVerifier(private val owner: Window) : ServerKeyVerifier, ModifiedServerKeyAcceptor {
        override fun verifyServerKey(
            clientSession: ClientSession,
            remoteAddress: SocketAddress,
            serverKey: PublicKey
        ): Boolean {
            return true
        }

        override fun acceptModifiedServerKey(
            clientSession: ClientSession?,
            remoteAddress: SocketAddress?,
            entry: KnownHostEntry?,
            expected: PublicKey?,
            actual: PublicKey?
        ): Boolean {
            val result = AtomicBoolean(false)
            SwingUtilities.invokeAndWait { result.set(ask(remoteAddress, expected, actual) == JOptionPane.OK_OPTION) }
            return result.get()
        }

        private fun ask(
            remoteAddress: SocketAddress?,
            expected: PublicKey?,
            actual: PublicKey?
        ): Int {
            val formMargin = "7dlu"
            val layout = FormLayout(
                "default:grow",
                "pref, 12dlu, pref, 4dlu, pref, 2dlu, pref, $formMargin, pref, $formMargin, pref, pref, 12dlu, pref"
            )

            val errorColor = if (FlatLaf.isLafDark()) UIManager.getColor("Component.warning.focusedBorderColor") else
                UIManager.getColor("Component.error.focusedBorderColor")
            val font = FontUtils.getCompositeFont("JetBrains Mono", Font.PLAIN, 12)
            val artBox = Box.createHorizontalBox()
            artBox.add(Box.createHorizontalGlue())
            val expectedBox = Box.createVerticalBox()
            for (line in KeyRandomArt(expected).toString().lines()) {
                val label = JLabel(line)
                label.font = font
                expectedBox.add(label)
            }
            artBox.add(expectedBox)
            artBox.add(Box.createHorizontalGlue())
            val actualBox = Box.createVerticalBox()
            for (line in KeyRandomArt(actual).toString().lines()) {
                val label = JLabel(line)
                label.foreground = errorColor
                label.font = font
                actualBox.add(label)
            }
            artBox.add(actualBox)
            artBox.add(Box.createHorizontalGlue())

            var rows = 1
            val step = 2

            // @formatter:off
            val address = remoteAddress.toString().replace("/", StringUtils.EMPTY)
            val panel = FormBuilder.create().layout(layout)
                .add("<html><b>${I18n.getString("termora.host.modified-server-key.title", address)}</b></html>").xy(1, rows).apply { rows += step }
                .add("${I18n.getString("termora.host.modified-server-key.thumbprint")}:").xy(1, rows).apply { rows += step }
                .add("  ${I18n.getString("termora.host.modified-server-key.expected")}: ${KeyUtils.getFingerPrint(expected)}").xy(1, rows).apply { rows += step }
                .add("<html>&nbsp;&nbsp;${I18n.getString("termora.host.modified-server-key.actual")}: <font color=rgb(${errorColor.red},${errorColor.green},${errorColor.blue})>${KeyUtils.getFingerPrint(actual)}</font></html>").xy(1, rows).apply { rows += step }
                .addSeparator(StringUtils.EMPTY).xy(1, rows).apply { rows += step }
                .add(artBox).xy(1, rows).apply { rows += step }
                .addSeparator(StringUtils.EMPTY).xy(1, rows).apply { rows += 1 }
                .add(I18n.getString("termora.host.modified-server-key.are-you-sure")).xy(1, rows).apply { rows += step }
                .build()
            // @formatter:on

            return OptionPane.showConfirmDialog(
                owner,
                panel,
                "SSH Security Warning",
                messageType = JOptionPane.WARNING_MESSAGE,
                optionType = JOptionPane.OK_CANCEL_OPTION
            )

        }
    }

    private class DialogServerKeyVerifier(
        owner: Window,
        private val originalAddress: SshdSocketAddress? = null,
    ) : KnownHostsServerKeyVerifier(
        MyDialogServerKeyVerifier(owner),
        Paths.get(Application.getBaseDataDir().absolutePath, "known_hosts")
    ) {
        init {
            modifiedServerKeyAcceptor = delegateVerifier as ModifiedServerKeyAcceptor
        }

        override fun resolveHostNetworkIdentities(
            clientSession: ClientSession?,
            remoteAddress: SocketAddress?,
        ): Collection<SshdSocketAddress> =
            originalAddress?.let(::listOf) ?: super.resolveHostNetworkIdentities(clientSession, remoteAddress)

        override fun acceptModifiedServerKey(
            clientSession: ClientSession?,
            remoteAddress: SocketAddress?,
            entry: KnownHostEntry?,
            expected: PublicKey?,
            actual: PublicKey?,
        ): Boolean {
            val address = originalAddress?.let { InetSocketAddress.createUnresolved(it.hostName, it.port) }
            return super.acceptModifiedServerKey(clientSession, address ?: remoteAddress, entry, expected, actual)
        }

        override fun updateKnownHostsFile(
            clientSession: ClientSession?,
            remoteAddress: SocketAddress?,
            serverKey: PublicKey?,
            file: Path?,
            knownHosts: Collection<HostEntryPair?>?
        ): KnownHostEntry? {
            if (originalAddress == null && clientSession is JGitClientSession) {
                if (isMiddleware(clientSession)) {
                    return null
                }
            }
            return super.updateKnownHostsFile(clientSession, remoteAddress, serverKey, file, knownHosts)
        }
    }


    @Suppress("UNCHECKED_CAST")
    private class MyJGitSshClient : JGitSshClient() {
        companion object {
            private val HOST_CONFIG_ENTRY: AttributeRepository.AttributeKey<HostConfigEntry> by lazy {
                JGitSshClient::class.java.getDeclaredField("HOST_CONFIG_ENTRY").apply { isAccessible = true }
                    .get(null) as AttributeRepository.AttributeKey<HostConfigEntry>
            }
            private const val CLIENT_PROXY_CONNECTOR = "ClientProxyConnectorId"
        }

        private val sshClient = this
        private val clientProxyConnectors = ConcurrentHashMap<String, ClientProxyConnector>()
        private val hostsById = ConcurrentHashMap<String, Host>()

        fun registerHost(host: Host) {
            if (host.id.isNotBlank()) {
                hostsById[host.id] = host
            }
        }

        fun findHost(id: String): Host? {
            if (id.isBlank()) return null
            return hostsById[id]
        }


        override fun createConnector(): IoConnector {
            return MyIoConnector(this, super.createConnector())
        }

        override fun createSessionFactory(): SessionFactory {
            return object : SessionFactory(sshClient) {
                override fun doCreateSession(ioSession: IoSession): ClientSessionImpl {
                    return object : JGitClientSession(sshClient, ioSession) {
                        override fun preClose() {
                            getAttribute(AUTH_ABORT_EXCEPTION)?.let { signalAuthFailure(it) }
                            super.preClose()
                        }

                        override fun sendKexInit(proposal: MutableMap<KexProposalOption, String>): ByteArray {
                            try {
                                getAttribute(KEX_CLIENT_PROPOSAL_REPORTER)?.invoke(proposal.toMap())
                            } catch (e: Exception) {
                                log.warn("Failed to report client SSH KEX proposal", e)
                            }
                            return super.sendKexInit(proposal)
                        }

                        override fun getClientProxyConnector(): ClientProxyConnector? {
                            val entry = getAttribute(HOST_CONFIG_ENTRY) ?: return null
                            val clientProxyConnectorId = entry.getProperty(CLIENT_PROXY_CONNECTOR) ?: return null
                            val clientProxyConnector = sshClient.clientProxyConnectors[clientProxyConnectorId]

                            if (clientProxyConnector != null) {
                                addSessionListener(object : SessionListener {
                                    override fun sessionClosed(session: Session) {
                                        clientProxyConnectors.remove(clientProxyConnectorId)
                                    }
                                })
                            }

                            return clientProxyConnector
                        }

                        override fun createShellChannel(
                            ptyConfig: PtyChannelConfigurationHolder?,
                            env: MutableMap<String, *>?
                        ): ChannelShell {
                            if (inCipher is CipherNone || outCipher is CipherNone)
                                throw IllegalStateException("Interactive channels are not supported with none cipher")
                            val channel = app.termora.x11.ChannelShell(ptyConfig, env)
                            val id = connectionService.registerChannel(channel)
                            if (log.isDebugEnabled) {
                                log.debug("createShellChannel({}) created id={} - PTY={}", this, id, ptyConfig)
                            }
                            return channel
                        }

                    }
                }
            }
        }

        override fun setClientProxyConnector(proxyConnector: ClientProxyConnector?) {
            throw UnsupportedOperationException()
        }

        private class MyIoConnector(private val sshClient: MyJGitSshClient, private val ioConnector: IoConnector) :
            IoConnector {
            override fun close(immediately: Boolean): CloseFuture {
                return ioConnector.close(immediately)
            }

            override fun addCloseFutureListener(listener: SshFutureListener<CloseFuture>?) {
                return ioConnector.addCloseFutureListener(listener)
            }

            override fun removeCloseFutureListener(listener: SshFutureListener<CloseFuture>?) {
                return ioConnector.removeCloseFutureListener(listener)
            }

            override fun isClosed(): Boolean {
                return ioConnector.isClosed
            }

            override fun isClosing(): Boolean {
                return ioConnector.isClosing
            }

            override fun getIoServiceEventListener(): IoServiceEventListener {
                return ioConnector.ioServiceEventListener
            }

            override fun setIoServiceEventListener(listener: IoServiceEventListener?) {
                return ioConnector.setIoServiceEventListener(listener)
            }

            override fun getManagedSessions(): MutableMap<Long, IoSession> {
                return ioConnector.managedSessions
            }

            override fun connect(
                targetAddress: SocketAddress,
                context: AttributeRepository?,
                localAddress: SocketAddress?
            ): IoConnectFuture {
                var tAddress = targetAddress
                val entry = context?.getAttribute(HOST_CONFIG_ENTRY)
                if (entry != null) {
                    val hostId = entry.getProperty("Host") ?: StringUtils.EMPTY
                    val host = sshClient.findHost(hostId) ?: findSavedHost(hostId)
                    if (host != null && entry.getProperty("Middleware")?.toBoolean() != true) {
                        tAddress = configureProxy(entry, host, tAddress)
                    }
                }
                return ioConnector.connect(tAddress, context, localAddress)
            }

            private fun configureProxy(
                entry: HostConfigEntry,
                host: Host,
                targetAddress: SocketAddress
            ): SocketAddress {
                if (host.proxy.type == ProxyType.No) return targetAddress
                val address = targetAddress as? InetSocketAddress ?: return targetAddress
                if (address.hostString == (SshdSocketAddress.LOCALHOST_IPV4)) return targetAddress

                // 获取代理连接器
                val clientProxyConnector = createClientProxyConnector(host, address) ?: return targetAddress

                val id = randomUUID()
                entry.setProperty(CLIENT_PROXY_CONNECTOR, id)
                sshClient.clientProxyConnectors[id] = clientProxyConnector

                return InetSocketAddress(host.proxy.host, host.proxy.port)
            }

        }


    }

    private class TrackingClientUserAuthService(session: Session) : ClientUserAuthService(session) {
        override fun tryNext(cmd: Int, authFuture: AuthFuture) {
            val methods = serverMethods
                ?.mapNotNull { it.trim().takeIf(String::isNotEmpty) }
                ?.distinct()
            if (!methods.isNullOrEmpty()) {
                clientSession.setAttribute(SERVER_AUTH_METHODS_KEY, methods)
            }
            super.tryNext(cmd, authFuture)
        }
    }

    private object TrackingClientUserAuthServiceFactory : ClientUserAuthServiceFactory() {
        override fun create(session: Session): Service {
            return TrackingClientUserAuthService(session)
        }
    }

}
