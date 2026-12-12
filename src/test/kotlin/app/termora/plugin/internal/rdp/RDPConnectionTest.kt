package app.termora.plugin.internal.rdp

import app.termora.Host
import app.termora.I18n
import app.termora.Options
import app.termora.Proxy
import app.termora.ProxyType
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Timeout
import java.awt.GraphicsEnvironment
import java.awt.Window
import java.io.IOException
import java.net.Socket
import java.util.concurrent.TimeUnit
import javax.swing.JDialog
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Timeout(20, unit = TimeUnit.SECONDS)
class RDPConnectionTest {

    /**
     * 验证未配置代理也未指定跳板机时，直接返回原始目标地址与端口，且不开启任何转发句柄。
     */
    @Test
    @DisplayName("RDP 连接路由-直连模式返回原始地址与端口且不启用转发")
    fun testDirectConnectionReturnsOriginalEndpointWithoutForwarding() {
        withTempOwner { owner ->
            val host = Host(
                name = "direct-rdp",
                protocol = "RDP",
                host = "rdp.example.test",
                port = 3390,
            )

            RDPConnection.open(host, owner) {}.use { connection ->
                assertEquals("rdp.example.test", connection.address)
                assertEquals(3390, connection.port)
                assertFalse(connection.isForwarded)
            }
        }
    }

    /**
     * 验证在同一 RDP 主机上同时启用代理与跳板机时立即抛出冲突异常，防止产生二义性路由。
     */
    @Test
    @DisplayName("RDP 连接路由-代理与跳板机同时配置时拒绝建连")
    fun testProxyAndJumpHostConflictThrowsIllegalArgumentException() {
        withTempOwner { owner ->
            val host = Host(
                name = "conflict-rdp",
                protocol = "RDP",
                host = "rdp.example.test",
                port = 3389,
                proxy = Proxy.No.copy(type = ProxyType.HTTP, host = "127.0.0.1", port = 8080),
                options = Options.Default.copy(jumpHosts = listOf("ssh-jump-1")),
            )

            val error = assertFailsWith<IllegalArgumentException> {
                RDPConnection.open(host, owner) {}
            }
            assertEquals(I18n.getString("termora.rdp.error.proxy-conflict"), error.message)
        }
    }

    /**
     * 验证仅配置代理时开启本地回环 `RDPProxyRelay` 并标记 `isForwarded = true`，关闭连接对象后释放本地监听端口。
     */
    @Test
    @DisplayName("RDP 连接路由-代理模式开启回环中继并在关闭时释放端口")
    fun testProxyConnectionOpensLoopbackRelayAndClosesOnRelease() {
        withTempOwner { owner ->
            val host = Host(
                name = "proxied-rdp",
                protocol = "RDP",
                host = "rdp.example.test",
                port = 3389,
                proxy = Proxy.No.copy(type = ProxyType.SOCKS5, host = "127.0.0.1", port = 1080),
            )

            val relayPort = RDPConnection.open(host, owner) {}.use { connection ->
                assertEquals(RDPConnection.LOOPBACK, connection.address)
                assertTrue(connection.port > 0)
                assertTrue(connection.isForwarded)
                connection.port
            }

            assertFailsWith<IOException> {
                Socket(RDPConnection.LOOPBACK, relayPort).close()
            }
        }
    }

    private fun withTempOwner(block: (Window) -> Unit) {
        Assumptions.assumeFalse(GraphicsEnvironment.isHeadless())
        lateinit var dialog: JDialog
        if (SwingUtilities.isEventDispatchThread()) {
            dialog = JDialog()
        } else {
            SwingUtilities.invokeAndWait { dialog = JDialog() }
        }
        try {
            block(dialog)
        } finally {
            if (SwingUtilities.isEventDispatchThread()) {
                dialog.dispose()
            } else {
                SwingUtilities.invokeAndWait { dialog.dispose() }
            }
        }
    }
}
