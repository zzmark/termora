package app.termora.plugin.internal.ssh

import app.termora.Host
import app.termora.I18n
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
import org.junit.jupiter.api.Timeout
import java.io.InputStream
import java.io.OutputStream
import java.security.KeyPairGenerator
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SshConnectionInfoTest {

    companion object {
        private val hostKeyPair by lazy {
            KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        }
    }

    /**
     * 验证双向协商算法字符串在上下行一致时合并展示，任一方向不同或为空时分别标注 `C2S`/`S2C` 并用 `-` 占位。
     */
    @Test
    @DisplayName("连接信息-双向算法格式化在一致时合并且不同时分别展示")
    fun testFormatAlgorithmPairMergesEqualAndSeparatesDistinct() {
        assertEquals("aes256-gcm@openssh.com", formatSshAlgorithmPair("aes256-gcm@openssh.com", "aes256-gcm@openssh.com"))
        assertEquals("C2S: aes256-gcm / S2C: aes128-gcm", formatSshAlgorithmPair("aes256-gcm", "aes128-gcm"))
        assertEquals("C2S: aes256-gcm / S2C: -", formatSshAlgorithmPair("aes256-gcm", ""))
        assertEquals("-", formatSshAlgorithmPair(null, "   "))
    }

    /**
     * 验证连接信息浮窗的代理展示文本能正确区分支连、SOCKS5/HTTP（含 IPv6 方括号）、经由跳板与回环地址跳过等场景，且始终不输出密码字段。
     */
    @Test
    @DisplayName("连接信息-代理展示覆盖直连、活跃代理与跳过原因且不展示密码")
    fun testProxyDisplayCoversDirectActiveAndBypassedWithoutPassword() {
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

        val bypassedByJump = SshClients.ConnectionProxyInfo(
            active = false,
            configuredType = ProxyType.SOCKS5,
            host = "proxy.internal",
            port = 1080,
            username = "alice",
            bypassReason = SshClients.ProxyBypassReason.JumpHostForwarding,
        )
        assertEquals(
            I18n.getString(
                "termora.visual-window.connection-information.proxy-bypassed-by-jump",
                "bastion-1",
                "SOCKS5",
                "alice@proxy.internal:1080",
            ),
            sshProxyValueDisplay(bypassedByJump, jumpHop),
        )

        val bypassedLoopback = SshClients.ConnectionProxyInfo(
            active = false,
            configuredType = ProxyType.SOCKS5,
            host = "proxy.internal",
            port = 1080,
            username = "alice",
            bypassReason = SshClients.ProxyBypassReason.LoopbackTarget,
        )
        assertEquals(
            I18n.getString(
                "termora.visual-window.connection-information.proxy-bypassed-loopback",
                "SOCKS5",
                "alice@proxy.internal:1080",
            ),
            sshProxyValueDisplay(bypassedLoopback, SshClients.ConnectionHop.Direct),
        )
    }

    /**
     * 验证连接信息表格行与纯文本导出能正确呈现直连、单跳与多跳链路的分段标题、端口转发地址及汇总会话数。
     */
    @Test
    @DisplayName("连接信息-表格行与文本格式化支持直连、单跳与多跳链路")
    fun testConnectionInfoRowsAndTextForDirectSingleAndMultiJump() {
        val directSnapshot = sampleDirectSnapshot()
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

        val singleJumpSnapshot = sampleSingleJumpSnapshot(directSnapshot)
        val singleJumpRows = buildConnectionInfoRows(singleJumpSnapshot)
        val singleJumpHeader = singleJumpRows.single { it.isSectionHeader }
        assertEquals(I18n.getString("termora.ssh.connection.jump-prefix"), singleJumpHeader.label)
        assertTrue(singleJumpRows.any { it.value == "127.0.0.1:50123 → edge.example.com:2222" })

        val multiJumpSnapshot = sampleMultiJumpSnapshot(directSnapshot, singleJumpSnapshot)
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
    }

    /**
     * 验证断开连接快照时只把状态、共享会话数、活跃通道和打开标志清零，原有服务端版本和协商算法详情继续保留供查看。
     */
    @Test
    @DisplayName("连接信息-断开状态清空活跃计数并保留历史协商算法")
    fun testMarkDisconnectedClearsCountsWhilePreservingNegotiatedAlgorithms() {
        val directSnapshot = sampleDirectSnapshot()
        val multiJumpSnapshot = sampleMultiJumpSnapshot(directSnapshot, sampleSingleJumpSnapshot(directSnapshot))

        val disconnected = multiJumpSnapshot.markDisconnected()

        assertEquals(SshConnectionState.Disconnected, disconnected.state)
        assertEquals(0, disconnected.sharedSessions)
        assertEquals(0, disconnected.target.activeChannels)
        assertFalse(disconnected.target.open)
        assertTrue(disconnected.jumpHops.all { !it.open && it.activeChannels == 0 })
        assertEquals("curve25519-sha256", disconnected.target.keyExchange)
        assertEquals("SSH-2.0-OpenSSH_9.3", disconnected.jumpHops.first().serverVersion)
    }

    /**
     * 连接本地嵌入式 `SshServer`，同时打开业务通道与标有 `INTERNAL_PROBE_CHANNEL` 的系统监控探针通道，验证通道统计排除探针且快照完整采集真实协商算法。
     */
    @Test
    @Timeout(20, unit = TimeUnit.SECONDS)
    @DisplayName("连接信息-真实 SSH 会话采集协商算法并排除系统监控探针通道")
    fun testLiveSessionCapturesNegotiatedAlgorithmsAndExcludesProbeChannels() {
        val server = SshServer.setUpDefaultServer().apply {
            host = "127.0.0.1"
            port = 0
            keyPairProvider = KeyPairProvider.wrap(hostKeyPair)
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

        try {
            val host = Host(name = "local-rsa", protocol = "SSH", host = "127.0.0.1", port = server.port, username = "test")
            val session = client.connect("test", "127.0.0.1", server.port).verify(Duration.ofSeconds(5)).session
            try {
                session.addPasswordIdentity("secret")
                assertTrue(session.auth().verify(Duration.ofSeconds(5)).isSuccess)

                val realChannel = session.createExecChannel("sleep-standin").apply {
                    open().verify(Duration.ofSeconds(5))
                }
                val probeChannel = session.createExecChannel("probe-standin").apply {
                    setAttribute(SshSystemMonitor.INTERNAL_PROBE_CHANNEL, true)
                    open().verify(Duration.ofSeconds(5))
                }
                try {
                    assertEquals(1, activeSshChannelCount(session))
                    val snapshot = buildLiveConnectionSnapshot(host, session)
                    assertEquals(SshConnectionState.Connected, snapshot.state)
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
            } finally {
                session.close(true).await()
            }
        } finally {
            runCatching { client.close(true) }
            runCatching { server.stop(true) }
        }
    }

    private fun sampleDirectSnapshot() = SshConnectionInfoSnapshot(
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

    private fun sampleSingleJumpSnapshot(directSnapshot: SshConnectionInfoSnapshot) = SshConnectionInfoSnapshot(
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

    private fun sampleMultiJumpSnapshot(
        directSnapshot: SshConnectionInfoSnapshot,
        singleJumpSnapshot: SshConnectionInfoSnapshot,
    ) = SshConnectionInfoSnapshot(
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
}
