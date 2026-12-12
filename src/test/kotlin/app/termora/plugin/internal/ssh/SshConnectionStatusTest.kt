package app.termora.plugin.internal.ssh

import app.termora.AuthenticationType
import app.termora.Host
import app.termora.I18n
import app.termora.ProxyType
import org.junit.jupiter.api.DisplayName
import java.io.IOException
import java.time.LocalTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SshConnectionStatusTest {

    /**
     * 验证未收到或收到空白服务端版本标识时，`sshServerIdentificationMessage` 返回不含 `null` 字样的兜底提示，有版本时带出版本号。
     */
    @Test
    @DisplayName("连接状态-缺失服务端版本标识时使用安全兜底提示")
    fun testMissingServerVersionUsesFallback() {
        val message = sshServerIdentificationMessage(null)

        assertTrue(message.isNotBlank())
        assertFalse(message.contains("null", ignoreCase = true))
        assertEquals(
            I18n.getString("termora.ssh.connection.server-version", "SSH-2.0-OpenSSH_9.6"),
            sshServerIdentificationMessage("SSH-2.0-OpenSSH_9.6"),
        )
    }

    /**
     * 验证各类 SSH 认证枚举值能映射为清晰的协议认证方式名称与凭据来源描述。
     */
    @Test
    @DisplayName("连接状态-认证方式映射为协议名与凭据来源")
    fun testAuthenticationMethodIdentifiesProtocolAndSource() {
        assertEquals("password", sshAuthenticationMethodName(AuthenticationType.Password))
        assertEquals("publickey", sshAuthenticationMethodName(AuthenticationType.PublicKey))
        assertEquals("publickey (ssh-agent)", sshAuthenticationMethodName(AuthenticationType.SSHAgent))
        assertEquals("keyboard-interactive", sshAuthenticationMethodName(AuthenticationType.KeyboardInteractive))
        assertEquals("none", sshAuthenticationMethodName(AuthenticationType.No))
    }

    /**
     * 验证双向加密或 MAC 等算法相同时，`sshDirectionalAlgorithmDetails` 合并成单行展示。
     */
    @Test
    @DisplayName("连接状态-双向算法一致时合并展示单行")
    fun testDirectionalAlgorithmsMergedWhenEqual() {
        assertEquals(
            listOf("Cipher: aes256-gcm"),
            sshDirectionalAlgorithmDetails("Cipher", "aes256-gcm", "aes256-gcm"),
        )
    }

    /**
     * 验证双向协商算法不同时，`sshDirectionalAlgorithmDetails` 分别输出 `C2S` 与 `S2C` 两行明细。
     */
    @Test
    @DisplayName("连接状态-双向算法不同时分别展示上下行明细")
    fun testDirectionalAlgorithmsSplitWhenDistinct() {
        assertEquals(
            listOf("Cipher (C2S): aes256-gcm", "Cipher (S2C): aes128-gcm"),
            sshDirectionalAlgorithmDetails("Cipher", "aes256-gcm", "aes128-gcm"),
        )
    }

    /**
     * 验证连接失败原因格式化沿异常链提取最底层的根因类型与错误消息，避免被外层包装异常掩盖。
     */
    @Test
    @DisplayName("连接状态-失败原因提取异常链最底层根因")
    fun testFailureReasonUsesRootCause() {
        val failure = IllegalStateException("outer", IOException("connection refused"))

        assertEquals("IOException: connection refused", sshFailureReason(failure))
    }

    /**
     * 验证连接状态日志前缀与行格式正确拼接毫秒级时间戳、单跳与多跳编号前缀，并在跳板后的最终目标上恢复 `[SSH]` 前缀。
     */
    @Test
    @DisplayName("连接状态-日志行包含毫秒时间戳及单跳多跳前缀")
    fun testStatusLineIncludesTimestampAndJumpHostPrefixes() {
        val ts = LocalTime.of(2, 18, 9, 42_000_000)

        assertEquals(
            "[02:18:09.042] [SSH] ready",
            formatSshConnectionStatusLine("ready", SshClients.ConnectionHop.Direct, ts),
        )

        val singleJump = SshClients.ConnectionHop(isJumpHost = true, jumpIndex = 1, jumpTotal = 1)
        val expectedSingleJump = "[SSH][${I18n.getString("termora.ssh.connection.jump-prefix")}]"
        assertEquals(expectedSingleJump, sshConnectionPrefix(singleJump))
        assertEquals(
            "[02:18:09.042] $expectedSingleJump step",
            formatSshConnectionStatusLine("step", singleJump, ts),
        )

        val hop1 = SshClients.ConnectionHop(isJumpHost = true, jumpIndex = 1, jumpTotal = 2)
        val hop2 = SshClients.ConnectionHop(isJumpHost = true, jumpIndex = 2, jumpTotal = 2)
        val expectedHop1 = "[SSH][${I18n.getString("termora.ssh.connection.jump-prefix-indexed", "1", "2")}]"
        val expectedHop2 = "[SSH][${I18n.getString("termora.ssh.connection.jump-prefix-indexed", "2", "2")}]"
        assertEquals(expectedHop1, sshConnectionPrefix(hop1))
        assertEquals(expectedHop2, sshConnectionPrefix(hop2))

        val finalAfterJump = SshClients.ConnectionHop(
            isJumpHost = false,
            jumpIndex = 0,
            jumpTotal = 2,
            viaJumpHost = "bastion-2",
        )
        assertEquals("[SSH]", sshConnectionPrefix(finalAfterJump))
    }

    /**
     * 验证状态栏的代理日志文案能清晰区分支连、匿名/带用户名代理（含 IPv6 括号）以及因跳板转发或回环地址被跳过的场景。
     */
    @Test
    @DisplayName("连接状态-代理状态日志覆盖直连、启用代理与跳过场景")
    fun testProxyStatusMessageCoversDirectActiveAndBypassedCases() {
        val directProxy = SshClients.ConnectionProxyInfo(active = false, configuredType = ProxyType.No)
        assertEquals(
            I18n.getString("termora.ssh.connection.proxy-none-direct"),
            sshProxyStatusMessage(directProxy, SshClients.ConnectionHop.Direct),
        )

        val anonSocks5 = SshClients.ConnectionProxyInfo(
            active = true,
            configuredType = ProxyType.SOCKS5,
            host = "127.0.0.1",
            port = 1080,
        )
        assertEquals(
            I18n.getString("termora.ssh.connection.proxy-active", "SOCKS5", "127.0.0.1:1080"),
            sshProxyStatusMessage(anonSocks5, SshClients.ConnectionHop.Direct),
        )

        val authSocks5 = SshClients.ConnectionProxyInfo(
            active = true,
            configuredType = ProxyType.SOCKS5,
            host = "proxy.internal",
            port = 1080,
            username = "alice",
        )
        assertEquals(
            I18n.getString("termora.ssh.connection.proxy-active", "SOCKS5", "alice@proxy.internal:1080"),
            sshProxyStatusMessage(authSocks5, SshClients.ConnectionHop.Direct),
        )

        val httpIpv6 = SshClients.ConnectionProxyInfo(
            active = true,
            configuredType = ProxyType.HTTP,
            host = "::1",
            port = 8080,
        )
        assertEquals(
            I18n.getString("termora.ssh.connection.proxy-active", "HTTP", "[::1]:8080"),
            sshProxyStatusMessage(httpIpv6, SshClients.ConnectionHop.Direct),
        )

        val jumpHop = SshClients.ConnectionHop(viaJumpHost = "bastion-1")
        assertEquals(
            I18n.getString("termora.ssh.connection.proxy-none-via-jump", "bastion-1"),
            sshProxyStatusMessage(directProxy, jumpHop),
        )

        val bypassedJump = authSocks5.copy(
            active = false,
            bypassReason = SshClients.ProxyBypassReason.JumpHostForwarding,
        )
        assertEquals(
            I18n.getString(
                "termora.ssh.connection.proxy-bypassed-by-jump",
                "bastion-1",
                "SOCKS5",
                "alice@proxy.internal:1080",
            ),
            sshProxyStatusMessage(bypassedJump, jumpHop),
        )

        val bypassedLoopback = authSocks5.copy(
            active = false,
            bypassReason = SshClients.ProxyBypassReason.LoopbackTarget,
        )
        assertEquals(
            I18n.getString(
                "termora.ssh.connection.proxy-bypassed-loopback",
                "SOCKS5",
                "alice@proxy.internal:1080",
            ),
            sshProxyStatusMessage(bypassedLoopback, SshClients.ConnectionHop.Direct),
        )
    }

    /**
     * 验证经跳板本地映射端口拨号时，连接状态文案仍展示原始目标域名与未经千分位分组的真实端口。
     */
    @Test
    @DisplayName("连接状态-连接提示展示真实目标主机与非分组端口")
    fun testConnectingAddressPreservesTargetHostAndUngroupedPort() {
        val dialedHost = Host(name = "prod", protocol = "SSH", host = "127.0.0.1", port = 54321)
        val hop = SshClients.ConnectionHop(
            isJumpHost = false,
            jumpIndex = 0,
            jumpTotal = 1,
            targetHost = "prod.internal",
            targetPort = 2222,
            viaJumpHost = "bastion",
        )

        val message = sshConnectingAddressMessage(dialedHost, hop)
        assertEquals(
            I18n.getString("termora.ssh.connection.connecting-address", "prod", "prod.internal", "2222"),
            message,
        )
        assertFalse(message.contains("2,222"))
        assertFalse(message.contains("54321"))
    }

    /**
     * 验证等待 SSH Agent 签名状态日志文案正确读取国际化词条，并与直连及跳板前缀、时间戳拼接一致。
     */
    @Test
    @DisplayName("连接状态-等待 SSH Agent 签名日志包含本地化文案与链路前缀")
    fun testAgentSigningStatusLineIncludesLocalizedMessageAndHopPrefix() {
        val ts = LocalTime.of(14, 5, 33, 789_000_000)
        val expectedMessage = I18n.getString("termora.ssh.connection.agent-signing")
        assertTrue(expectedMessage.isNotBlank())
        assertEquals(expectedMessage, sshAgentSigningMessage())

        val directLine = formatSshConnectionStatusLine(
            sshAgentSigningMessage(),
            SshClients.ConnectionHop.Direct,
            ts,
        )
        assertEquals("[14:05:33.789] [SSH] $expectedMessage", directLine)

        val jumpHop = SshClients.ConnectionHop(isJumpHost = true, jumpIndex = 1, jumpTotal = 2)
        val jumpLine = formatSshConnectionStatusLine(sshAgentSigningMessage(), jumpHop, ts)
        assertEquals(
            "[14:05:33.789] ${sshConnectionPrefix(jumpHop)} $expectedMessage",
            jumpLine,
        )

        val host = Host(name = "prod", protocol = "SSH", host = "prod.internal", port = 22)
        val progress = SshClients.ConnectionProgress(
            stage = SshClients.ConnectionStage.AgentSigning,
            host = host,
            hop = jumpHop,
        )
        assertEquals(SshClients.ConnectionStage.AgentSigning, progress.stage)
    }

    /**
     * 验证等待硬件安全密钥验证状态日志文案正确读取国际化词条，并与直连及跳板前缀、时间戳拼接一致。
     */
    @Test
    @DisplayName("连接状态-等待安全密钥验证日志包含本地化文案与链路前缀")
    fun testSecurityKeySigningStatusLineIncludesLocalizedMessageAndHopPrefix() {
        val ts = LocalTime.of(16, 20, 11, 123_000_000)
        val expectedMessage = I18n.getString("termora.ssh.connection.sk-signing")
        assertTrue(expectedMessage.isNotBlank())
        assertEquals(expectedMessage, sshSecurityKeySigningMessage())

        val directLine = formatSshConnectionStatusLine(
            sshSecurityKeySigningMessage(),
            SshClients.ConnectionHop.Direct,
            ts,
        )
        assertEquals("[16:20:11.123] [SSH] $expectedMessage", directLine)

        val jumpHop = SshClients.ConnectionHop(isJumpHost = true, jumpIndex = 2, jumpTotal = 2)
        val jumpLine = formatSshConnectionStatusLine(sshSecurityKeySigningMessage(), jumpHop, ts)
        assertEquals(
            "[16:20:11.123] ${sshConnectionPrefix(jumpHop)} $expectedMessage",
            jumpLine,
        )

        val host = Host(name = "prod", protocol = "SSH", host = "prod.internal", port = 22)
        val progress = SshClients.ConnectionProgress(
            stage = SshClients.ConnectionStage.SecurityKeySigning,
            host = host,
            hop = jumpHop,
        )
        assertEquals(SshClients.ConnectionStage.SecurityKeySigning, progress.stage)
    }
}
