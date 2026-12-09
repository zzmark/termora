package app.termora.plugin.internal.ssh

import app.termora.AuthenticationType
import app.termora.Host
import app.termora.I18n
import app.termora.Proxy
import app.termora.ProxyType
import java.io.IOException
import java.time.LocalTime
import java.util.Locale
import java.util.ResourceBundle
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SshConnectionStatusTest {
    @Test
    fun `missing server version uses a safe fallback`() {
        val message = sshServerIdentificationMessage(null)

        assertTrue(message.isNotBlank())
        assertFalse(message.contains("null", ignoreCase = true))
    }

    @Test
    fun `authentication method identifies protocol and credential source`() {
        assertEquals("password", sshAuthenticationMethodName(AuthenticationType.Password))
        assertEquals("publickey", sshAuthenticationMethodName(AuthenticationType.PublicKey))
        assertEquals("publickey (ssh-agent)", sshAuthenticationMethodName(AuthenticationType.SSHAgent))
        assertEquals("keyboard-interactive", sshAuthenticationMethodName(AuthenticationType.KeyboardInteractive))
        assertEquals("none", sshAuthenticationMethodName(AuthenticationType.No))
    }

    @Test
    fun `same directional algorithms are displayed once`() {
        assertEquals(
            listOf("Cipher: aes256-gcm"),
            sshDirectionalAlgorithmDetails("Cipher", "aes256-gcm", "aes256-gcm"),
        )
    }

    @Test
    fun `different directional algorithms remain visible`() {
        assertEquals(
            listOf("Cipher (C2S): aes256-gcm", "Cipher (S2C): aes128-gcm"),
            sshDirectionalAlgorithmDetails("Cipher", "aes256-gcm", "aes128-gcm"),
        )
    }

    @Test
    fun `failure reason uses the most specific cause`() {
        val failure = IllegalStateException("outer", IOException("connection refused"))

        assertEquals("IOException: connection refused", sshFailureReason(failure))
    }

    @Test
    fun `status line includes millisecond timestamp and jump host prefixes`() {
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

    @Test
    fun `connection hop metadata distinguishes jump hops from target without relying on middleware`() {
        val jump1 = Host(name = "bastion-1", protocol = "SSH", host = "10.0.0.1", port = 22)
        val jump2 = Host(name = "bastion-2", protocol = "SSH", host = "10.0.0.2", port = 2222)
        val target = Host(name = "prod", protocol = "SSH", host = "192.168.10.20", port = 22)

        val directHop = SshClients.connectionHopForIndex(0, 0, target, null)
        assertFalse(directHop.isJumpHost)
        assertEquals(0, directHop.jumpIndex)
        assertEquals(0, directHop.jumpTotal)
        assertEquals("192.168.10.20", directHop.targetHost)
        assertEquals(22, directHop.targetPort)
        assertNull(directHop.viaJumpHost)

        val singleJumpFirst = SshClients.connectionHopForIndex(0, 1, jump1, null)
        assertTrue(singleJumpFirst.isJumpHost)
        assertEquals(1, singleJumpFirst.jumpIndex)
        assertEquals(1, singleJumpFirst.jumpTotal)
        assertNull(singleJumpFirst.viaJumpHost)

        val singleJumpTarget = SshClients.connectionHopForIndex(1, 1, target, "bastion-1")
        assertFalse(singleJumpTarget.isJumpHost)
        assertEquals(0, singleJumpTarget.jumpIndex)
        assertEquals(1, singleJumpTarget.jumpTotal)
        assertEquals("bastion-1", singleJumpTarget.viaJumpHost)

        val chainHop1 = SshClients.connectionHopForIndex(0, 2, jump1, null)
        val chainHop2 = SshClients.connectionHopForIndex(1, 2, jump2, "bastion-1")
        val chainTarget = SshClients.connectionHopForIndex(2, 2, target, "bastion-2")
        assertTrue(chainHop1.isJumpHost)
        assertEquals(1, chainHop1.jumpIndex)
        assertTrue(chainHop2.isJumpHost)
        assertEquals(2, chainHop2.jumpIndex)
        assertEquals("bastion-1", chainHop2.viaJumpHost)
        assertFalse(chainTarget.isJumpHost)
        assertEquals("bastion-2", chainTarget.viaJumpHost)
    }

    @Test
    fun `resolveConnectionProxy and proxy status messages cover all active direct and bypassed cases`() {
        val baseHost = Host(name = "srv", protocol = "SSH", host = "example.com", port = 22)

        val noProxy = SshClients.resolveConnectionProxy(baseHost, baseHost.host, viaJumpHost = false)
        assertFalse(noProxy.active)
        assertNull(noProxy.bypassReason)
        assertEquals(
            I18n.getString("termora.ssh.connection.proxy-none-direct"),
            sshProxyStatusMessage(noProxy, SshClients.ConnectionHop.Direct),
        )

        val anonSocks5Host = baseHost.copy(
            proxy = Proxy(
                type = ProxyType.SOCKS5,
                host = "127.0.0.1",
                port = 1080,
                authenticationType = AuthenticationType.No,
                username = "stale-user",
                password = "stale-secret-password",
            )
        )
        val anonSocks5 = SshClients.resolveConnectionProxy(anonSocks5Host, anonSocks5Host.host, viaJumpHost = false)
        assertTrue(anonSocks5.active)
        assertNull(anonSocks5.username)
        val anonMsg = sshProxyStatusMessage(anonSocks5, SshClients.ConnectionHop.Direct)
        assertEquals(I18n.getString("termora.ssh.connection.proxy-active", "SOCKS5", "127.0.0.1:1080"), anonMsg)
        assertFalse(anonMsg.contains("stale-user"))
        assertFalse(anonMsg.contains("stale-secret-password"))

        val authSocks5Host = baseHost.copy(
            proxy = Proxy(
                type = ProxyType.SOCKS5,
                host = "proxy.internal",
                port = 1080,
                authenticationType = AuthenticationType.Password,
                username = "alice",
                password = "super-secret-password",
            )
        )
        val authSocks5 = SshClients.resolveConnectionProxy(authSocks5Host, authSocks5Host.host, viaJumpHost = false)
        assertTrue(authSocks5.active)
        assertEquals("alice", authSocks5.username)
        val authMsg = sshProxyStatusMessage(authSocks5, SshClients.ConnectionHop.Direct)
        assertEquals(
            I18n.getString("termora.ssh.connection.proxy-active", "SOCKS5", "alice@proxy.internal:1080"),
            authMsg,
        )
        assertFalse(authMsg.contains("super-secret-password"))

        val httpIpv6Host = baseHost.copy(
            proxy = Proxy(
                type = ProxyType.HTTP,
                host = "::1",
                port = 8080,
                authenticationType = AuthenticationType.No,
                username = "",
                password = "http-secret-password",
            )
        )
        val httpIpv6 = SshClients.resolveConnectionProxy(httpIpv6Host, httpIpv6Host.host, viaJumpHost = false)
        assertTrue(httpIpv6.active)
        val httpMsg = sshProxyStatusMessage(httpIpv6, SshClients.ConnectionHop.Direct)
        assertEquals(I18n.getString("termora.ssh.connection.proxy-active", "HTTP", "[::1]:8080"), httpMsg)
        assertFalse(httpMsg.contains("http-secret-password"))

        val jumpHop = SshClients.ConnectionHop(viaJumpHost = "bastion-1")
        val noProxyViaJump = SshClients.resolveConnectionProxy(baseHost, "127.0.0.1", viaJumpHost = true)
        assertFalse(noProxyViaJump.active)
        assertNull(noProxyViaJump.bypassReason)
        assertEquals(
            I18n.getString("termora.ssh.connection.proxy-none-via-jump", "bastion-1"),
            sshProxyStatusMessage(noProxyViaJump, jumpHop),
        )

        val bypassedJump = SshClients.resolveConnectionProxy(authSocks5Host, "127.0.0.1", viaJumpHost = true)
        assertFalse(bypassedJump.active)
        assertEquals(SshClients.ProxyBypassReason.JumpHostForwarding, bypassedJump.bypassReason)
        val bypassedJumpMsg = sshProxyStatusMessage(bypassedJump, jumpHop)
        assertEquals(
            I18n.getString(
                "termora.ssh.connection.proxy-bypassed-by-jump",
                "bastion-1",
                "SOCKS5",
                "alice@proxy.internal:1080",
            ),
            bypassedJumpMsg,
        )
        assertFalse(bypassedJumpMsg.contains("super-secret-password"))

        val loopbackTargetHost = authSocks5Host.copy(host = "127.0.0.1")
        val bypassedLoopback =
            SshClients.resolveConnectionProxy(loopbackTargetHost, loopbackTargetHost.host, viaJumpHost = false)
        assertFalse(bypassedLoopback.active)
        assertEquals(SshClients.ProxyBypassReason.LoopbackTarget, bypassedLoopback.bypassReason)
        val bypassedLoopbackMsg = sshProxyStatusMessage(bypassedLoopback, SshClients.ConnectionHop.Direct)
        assertEquals(
            I18n.getString(
                "termora.ssh.connection.proxy-bypassed-loopback",
                "SOCKS5",
                "alice@proxy.internal:1080",
            ),
            bypassedLoopbackMsg,
        )
        assertFalse(bypassedLoopbackMsg.contains("super-secret-password"))
    }

    @Test
    fun `connecting address preserves real target host and ungrouped port`() {
        val dialedHost = Host(name = "prod", protocol = "SSH", host = "127.0.0.1", port = 54321)
        val hop = SshClients.ConnectionHop(
            isJumpHost = false,
            jumpIndex = 0,
            jumpTotal = 1,
            targetHost = "prod.internal",
            targetPort = 2222,
            viaJumpHost = "bastion",
        )

        assertEquals(
            I18n.getString("termora.ssh.connection.connecting-address", "prod", "prod.internal", "2222"),
            sshConnectingAddressMessage(dialedHost, hop),
        )
        assertFalse(sshConnectingAddressMessage(dialedHost, hop).contains("2,222"))
        assertFalse(sshConnectingAddressMessage(dialedHost, hop).contains("54321"))
    }

    @Test
    fun `new ssh connection i18n keys exist across default and chinese bundles`() {
        val keys = listOf(
            "termora.ssh.connection.jump-prefix",
            "termora.ssh.connection.jump-prefix-indexed",
            "termora.ssh.connection.jump-forwarding",
            "termora.ssh.connection.proxy-active",
            "termora.ssh.connection.proxy-none-direct",
            "termora.ssh.connection.proxy-none-via-jump",
            "termora.ssh.connection.proxy-bypassed-by-jump",
            "termora.ssh.connection.proxy-bypassed-loopback",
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
