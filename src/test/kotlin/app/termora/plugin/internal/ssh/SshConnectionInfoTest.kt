package app.termora.plugin.internal.ssh

import app.termora.AuthenticationType
import app.termora.Host
import app.termora.I18n
import app.termora.Proxy
import app.termora.ProxyType
import org.apache.sshd.client.SshClient
import org.apache.sshd.client.keyverifier.AcceptAllServerKeyVerifier
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.core.CoreModuleProperties
import org.apache.sshd.server.Environment
import org.apache.sshd.server.ExitCallback
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.channel.ChannelSession
import org.apache.sshd.server.command.Command
import org.apache.sshd.server.command.CommandFactory
import org.junit.jupiter.api.DisplayName
import java.io.InputStream
import java.io.OutputStream
import java.security.KeyPairGenerator
import java.time.Duration
import java.util.Locale
import java.util.ResourceBundle
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SshConnectionInfoTest {

    @Test
    @DisplayName("双向算法格式化在一致时合并且不同时分别展示")
    fun formatSshAlgorithmPairHandlesEqualDistinctAndBlankValues() {
        assertEquals("aes256-gcm@openssh.com", formatSshAlgorithmPair("aes256-gcm@openssh.com", "aes256-gcm@openssh.com"))
        assertEquals("C2S: aes256-gcm / S2C: aes128-gcm", formatSshAlgorithmPair("aes256-gcm", "aes128-gcm"))
        assertEquals("C2S: aes256-gcm / S2C: -", formatSshAlgorithmPair("aes256-gcm", ""))
        assertEquals("-", formatSshAlgorithmPair(null, "   "))
    }

    @Test
    @DisplayName("代理展示覆盖直连、启用代理与跳过原因且不泄露密码")
    fun proxyDisplayCoversActiveDirectAndBypassCasesWithoutPassword() {
        val directProxy = SshClients.ConnectionProxyInfo(active = false, configuredType = ProxyType.No)
        assertEquals(
            I18n.getString("termora.visual-window.connection-information.proxy-none-direct"),
            sshProxyValueDisplay(directProxy, SshClients.ConnectionHop.Direct),
        )

        val socksProxy = SshClients.ConnectionProxyInfo(
            active = true,
            configuredType = ProxyType.SOCKS5,
            host = "proxy.internal",
            port = 1080,
            username = "alice",
        )
        assertEquals(
            I18n.getString("termora.visual-window.connection-information.proxy-active", "SOCKS5", "alice@proxy.internal:1080"),
            sshProxyValueDisplay(socksProxy, SshClients.ConnectionHop.Direct),
        )

        val httpIpv6Proxy = SshClients.ConnectionProxyInfo(
            active = true,
            configuredType = ProxyType.HTTP,
            host = "::1",
            port = 8080,
            username = null,
        )
        assertEquals(
            I18n.getString("termora.visual-window.connection-information.proxy-active", "HTTP", "[::1]:8080"),
            sshProxyValueDisplay(httpIpv6Proxy, SshClients.ConnectionHop.Direct),
        )

        val jumpHop = SshClients.ConnectionHop(viaJumpHost = "bastion-1")
        assertEquals(
            I18n.getString("termora.visual-window.connection-information.proxy-none-via-jump", "bastion-1"),
            sshProxyValueDisplay(directProxy, jumpHop),
        )

        val hostWithSecret = Host(
            name = "prod",
            protocol = "SSH",
            host = "10.0.0.10",
            port = 22,
            proxy = Proxy(
                type = ProxyType.SOCKS5,
                host = "proxy.internal",
                port = 1080,
                authenticationType = AuthenticationType.Password,
                username = "alice",
                password = "never-print-password",
            ),
        )
        val bypassedByJump = SshClients.resolveConnectionProxy(hostWithSecret, "127.0.0.1", viaJumpHost = true)
        val bypassedJumpText = sshProxyValueDisplay(bypassedByJump, jumpHop)
        assertEquals(
            I18n.getString(
                "termora.visual-window.connection-information.proxy-bypassed-by-jump",
                "bastion-1",
                "SOCKS5",
                "alice@proxy.internal:1080",
            ),
            bypassedJumpText,
        )
        assertFalse(bypassedJumpText.contains("never-print-password"))

        val bypassedLoopback = SshClients.resolveConnectionProxy(hostWithSecret.copy(host = "127.0.0.1"), "127.0.0.1", viaJumpHost = false)
        assertEquals(
            I18n.getString(
                "termora.visual-window.connection-information.proxy-bypassed-loopback",
                "SOCKS5",
                "alice@proxy.internal:1080",
            ),
            sshProxyValueDisplay(bypassedLoopback, SshClients.ConnectionHop.Direct),
        )
    }

    @Test
    @DisplayName("连接信息行与文本格式化支持直连、单跳、多跳及断开保留")
    fun rowsAndFormattedTextHandleDirectSingleMultiJumpAndDisconnectedSnapshots() {
        val directSnapshot = SshConnectionInfoSnapshot(
            state = SshConnectionState.Connected,
            target = SshHopConnectionSnapshot(
                hostName = "edge",
                targetHost = "edge.example.com",
                targetPort = 2222,
                username = "deploy",
                serverVersion = "SSH-2.0-OpenSSH_9.6",
                keyExchange = "curve25519-sha256",
                hostKeyType = "ssh-ed25519",
                cipher = "aes256-gcm@openssh.com",
                mac = "hmac-sha2-256-etm@openssh.com",
                compression = "none",
                hop = SshClients.ConnectionHop.Direct,
                proxy = SshClients.ConnectionProxyInfo(active = true, configuredType = ProxyType.SOCKS5, host = "127.0.0.1", port = 1080),
                activeChannels = 2,
                open = true,
            ),
            sharedSessions = 3,
        )
        val directRows = buildConnectionInfoRows(directSnapshot)
        assertEquals(10, directRows.size)
        assertFalse(directRows.any { it.isSectionHeader })
        assertTrue(directRows.any { it.value.contains("deploy@edge.example.com:2222") })
        assertTrue(directRows.any { it.value == I18n.getString("termora.visual-window.connection-information.jump-hosts-none") })
        assertTrue(
            directRows.any {
                it.value == I18n.getString("termora.visual-window.connection-information.sessions-value", "3", "2")
            }
        )

        val singleJumpSnapshot = SshConnectionInfoSnapshot(
            state = SshConnectionState.Connected,
            target = directSnapshot.target.copy(
                hop = SshClients.ConnectionHop(isJumpHost = false, jumpTotal = 1, viaJumpHost = "bastion"),
                proxy = SshClients.ConnectionProxyInfo(active = false, configuredType = ProxyType.No),
            ),
            jumpHops = listOf(
                SshHopConnectionSnapshot(
                    hostName = "bastion",
                    targetHost = "bastion.example.com",
                    targetPort = 22,
                    username = "ops",
                    serverVersion = "SSH-2.0-OpenSSH_9.3",
                    keyExchange = "curve25519-sha256",
                    hostKeyType = "ssh-ed25519",
                    cipher = "chacha20-poly1305@openssh.com",
                    mac = "hmac-sha2-512-etm@openssh.com",
                    compression = "none",
                    hop = SshClients.ConnectionHop(isJumpHost = true, jumpIndex = 1, jumpTotal = 1),
                    proxy = SshClients.ConnectionProxyInfo(active = true, configuredType = ProxyType.HTTP, host = "proxy.corp", port = 3128),
                    localForwardAddress = "127.0.0.1:50123",
                    forwardTarget = "edge.example.com:2222",
                    activeChannels = 1,
                    open = true,
                )
            ),
            sharedSessions = 1,
        )
        val singleJumpRows = buildConnectionInfoRows(singleJumpSnapshot)
        val singleJumpHeader = singleJumpRows.single { it.isSectionHeader }
        assertEquals(I18n.getString("termora.ssh.connection.jump-prefix"), singleJumpHeader.label)
        assertTrue(singleJumpRows.any { it.value == "127.0.0.1:50123 → edge.example.com:2222" })

        val multiJumpSnapshot = SshConnectionInfoSnapshot(
            state = SshConnectionState.Connected,
            target = directSnapshot.target.copy(
                hop = SshClients.ConnectionHop(isJumpHost = false, jumpTotal = 2, viaJumpHost = "jump-2"),
                proxy = SshClients.ConnectionProxyInfo(active = false, configuredType = ProxyType.No),
                activeChannels = 1,
            ),
            jumpHops = listOf(
                singleJumpSnapshot.jumpHops.single().copy(
                    hostName = "jump-1",
                    hop = SshClients.ConnectionHop(isJumpHost = true, jumpIndex = 1, jumpTotal = 2),
                    forwardTarget = "jump-2.internal:22",
                ),
                singleJumpSnapshot.jumpHops.single().copy(
                    hostName = "jump-2",
                    targetHost = "jump-2.internal",
                    hop = SshClients.ConnectionHop(isJumpHost = true, jumpIndex = 2, jumpTotal = 2, viaJumpHost = "jump-1"),
                    proxy = SshClients.ConnectionProxyInfo(active = false, configuredType = ProxyType.No),
                    localForwardAddress = "127.0.0.1:50456",
                    forwardTarget = "edge.example.com:2222",
                ),
            ),
            sharedSessions = 2,
        )
        val multiJumpRows = buildConnectionInfoRows(multiJumpSnapshot)
        val multiHeaders = multiJumpRows.filter { it.isSectionHeader }
        assertEquals(
            listOf(
                I18n.getString("termora.ssh.connection.jump-prefix-indexed", "1", "2"),
                I18n.getString("termora.ssh.connection.jump-prefix-indexed", "2", "2"),
            ),
            multiHeaders.map { it.label },
        )
        assertTrue(
            multiJumpRows.any {
                it.value == I18n.getString("termora.visual-window.connection-information.sessions-value-with-jumps", "2", "1", "3")
            }
        )

        val formatted = formatConnectionInfoText(multiJumpSnapshot)
        assertTrue(formatted.contains("[${I18n.getString("termora.ssh.connection.jump-prefix-indexed", "1", "2")}]"))
        assertTrue(formatted.contains("127.0.0.1:50456 → edge.example.com:2222"))

        val disconnected = multiJumpSnapshot.markDisconnected()
        assertEquals(SshConnectionState.Disconnected, disconnected.state)
        assertEquals(0, disconnected.sharedSessions)
        assertEquals(0, disconnected.target.activeChannels)
        assertFalse(disconnected.target.open)
        assertTrue(disconnected.jumpHops.all { !it.open && it.activeChannels == 0 })
        assertEquals("curve25519-sha256", disconnected.target.keyExchange)
        assertEquals("SSH-2.0-OpenSSH_9.3", disconnected.jumpHops.first().serverVersion)
    }

    @Test
    @DisplayName("真实SSH会话可采集协商算法、排除系统监控探针通道并准确跟踪会话池引用计数")
    fun liveSessionCapturesNegotiatedAlgorithmsChannelsAndPoolReferenceCount() {
        val keyGen = KeyPairGenerator.getInstance("RSA")
        keyGen.initialize(2048)
        val server = SshServer.setUpDefaultServer().apply {
            host = "127.0.0.1"
            port = 0
            keyPairProvider = KeyPairProvider.wrap(keyGen.generateKeyPair())
            passwordAuthenticator = PasswordAuthenticator { username, password, _ ->
                username == "test" && password == "secret"
            }
            commandFactory = CommandFactory { _, _ ->
                object : Command {
                    private var callback: ExitCallback? = null
                    override fun setInputStream(inStream: InputStream?) = Unit
                    override fun setOutputStream(out: OutputStream?) = Unit
                    override fun setErrorStream(err: OutputStream?) = Unit
                    override fun setExitCallback(callback: ExitCallback?) {
                        this.callback = callback
                    }

                    override fun start(channel: ChannelSession?, env: Environment?) = Unit
                    override fun destroy(channel: ChannelSession?) {
                        callback?.onExit(0)
                    }
                }
            }
        }
        server.start()

        val client = SshClient.setUpDefaultClient().apply {
            serverKeyVerifier = AcceptAllServerKeyVerifier.INSTANCE
            CoreModuleProperties.IO_CONNECT_TIMEOUT.set(this, Duration.ofSeconds(10))
            start()
        }

        val poolEvents = AtomicInteger(0)
        val listenerDisposable = SshSessionPool.addChangeListener { poolEvents.incrementAndGet() }

        try {
            val host = Host(name = "local-rsa", protocol = "SSH", host = "127.0.0.1", port = server.port, username = "test")
            val rawSession = client.connect("test", "127.0.0.1", server.port).verify(Duration.ofSeconds(5)).session
            rawSession.addPasswordIdentity("secret")
            assertTrue(rawSession.auth().verify(Duration.ofSeconds(5)).isSuccess)

            rawSession.setAttribute(
                SshClients.CONNECTION_CHAIN_KEY,
                SshClients.ConnectionChainInfo(
                    target = SshClients.ConnectionHopRecord(
                        hostName = host.name,
                        targetHost = host.host,
                        targetPort = host.port,
                        username = "test",
                        hop = SshClients.connectionHopForIndex(0, 0, host, null),
                        proxy = SshClients.resolveConnectionProxy(host, host.host, viaJumpHost = false),
                        session = rawSession,
                    )
                ),
            )

            val pooled1 = SshSessionPool.register(rawSession, client)
            assertEquals(1, SshSessionPool.referenceCount(pooled1))
            assertEquals(1, poolEvents.get())

            val pooled2 = SshSessionPool.register(pooled1, client)
            assertEquals(2, SshSessionPool.referenceCount(pooled1))
            assertEquals(2, poolEvents.get())

            val realChannel = pooled1.createExecChannel("sleep-standin").apply {
                open().verify(Duration.ofSeconds(5))
            }
            val probeChannel = pooled1.createExecChannel("probe-standin").apply {
                setAttribute(SshSystemMonitor.INTERNAL_PROBE_CHANNEL, true)
                open().verify(Duration.ofSeconds(5))
            }

            try {
                assertEquals(1, activeSshChannelCount(pooled1))
                val snapshot = buildLiveConnectionSnapshot(host, pooled1)
                assertEquals(SshConnectionState.Connected, snapshot.state)
                assertEquals(2, snapshot.sharedSessions)
                assertEquals(1, snapshot.target.activeChannels)
                assertTrue(snapshot.target.serverVersion.startsWith("SSH-2.0-"))
                assertTrue(snapshot.target.keyExchange.isNotBlank() && snapshot.target.keyExchange != "-")
                assertTrue(snapshot.target.hostKeyType.isNotBlank() && snapshot.target.hostKeyType != "-")
                assertTrue(snapshot.target.cipher.isNotBlank() && snapshot.target.cipher != "-")
                assertTrue(snapshot.target.mac.isNotBlank() && snapshot.target.mac != "-")
                assertTrue(snapshot.target.compression.isNotBlank() && snapshot.target.compression != "-")
            } finally {
                probeChannel.close(true).await()
                realChannel.close(true).await()
            }

            pooled2.close(true).await()
            assertTrue(pooled1.isOpen)
            assertEquals(1, SshSessionPool.referenceCount(pooled1))
            assertEquals(3, poolEvents.get())

            pooled1.close(true).await()
            assertFalse(pooled1.isOpen)
            assertEquals(0, SshSessionPool.referenceCount(pooled1))
            assertEquals(4, poolEvents.get())
        } finally {
            listenerDisposable.dispose()
            runCatching { client.stop() }
            runCatching { server.stop(true) }
        }
    }

    @Test
    @DisplayName("连接信息浮窗多语言词条在默认和繁简体词库中均完整存在")
    fun connectionInfoI18nKeysExistAcrossDefaultAndChineseBundles() {
        val keys = listOf(
            "termora.visual-window.connection-information",
            "termora.visual-window.connection-information.item",
            "termora.visual-window.connection-information.value",
            "termora.visual-window.connection-information.target",
            "termora.visual-window.connection-information.server-version",
            "termora.visual-window.connection-information.sessions",
            "termora.visual-window.connection-information.sessions-value",
            "termora.visual-window.connection-information.sessions-value-with-jumps",
            "termora.visual-window.connection-information.active-channels",
            "termora.visual-window.connection-information.proxy",
            "termora.visual-window.connection-information.proxy-active",
            "termora.visual-window.connection-information.proxy-none-direct",
            "termora.visual-window.connection-information.proxy-none-via-jump",
            "termora.visual-window.connection-information.proxy-bypassed-by-jump",
            "termora.visual-window.connection-information.proxy-bypassed-loopback",
            "termora.visual-window.connection-information.jump-hosts",
            "termora.visual-window.connection-information.jump-hosts-none",
            "termora.visual-window.connection-information.jump-hosts-summary",
            "termora.visual-window.connection-information.port-forwarding",
            "termora.visual-window.connection-information.status",
            "termora.visual-window.connection-information.state.connecting",
            "termora.visual-window.connection-information.state.connected",
            "termora.visual-window.connection-information.state.disconnected",
            "termora.visual-window.connection-information.copy-value",
            "termora.visual-window.connection-information.copy-all",
            "termora.visual-window.connection-information.refresh",
        )
        val locales = listOf(Locale.ROOT, Locale.SIMPLIFIED_CHINESE, Locale.TRADITIONAL_CHINESE)

        for (locale in locales) {
            val bundle = ResourceBundle.getBundle("i18n/messages", locale)
            for (key in keys) {
                assertTrue(bundle.containsKey(key), "Missing key $key for locale $locale")
                assertTrue(bundle.getString(key).isNotBlank(), "Blank key $key for locale $locale")
            }
        }
    }
}
