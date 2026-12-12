package app.termora.plugin.internal.rdp

import app.termora.AuthenticationType
import app.termora.Host
import app.termora.Proxy
import app.termora.ProxyType
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Timeout
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Timeout(20, unit = TimeUnit.SECONDS)
class RDPProxyRelayTest {

    /**
     * 通过带密码认证的 HTTP CONNECT 代理中继转发，验证请求行与 Basic 认证头格式正确，且与 200 响应粘包的隧道首字节能完整透传给下游客户端。
     */
    @Test
    @DisplayName("RDP 代理转发-HTTP CONNECT 携带目标和认证头并保留粘包隧道数据")
    fun testHttpConnectUsesTargetAndCredentialsAndPreservesBufferedTunnelData() {
        withRelay(ProxyType.HTTP, AuthenticationType.Password, upstream = { input, socket ->
            val lines = readHttpHeaders(input)
            assertEquals(
                listOf(
                    "CONNECT rdp.internal.test:3390 HTTP/1.1",
                    "Host: rdp.internal.test:3390",
                    "Proxy-Authorization: Basic dHJpYWw6cHJveHk=",
                ),
                lines,
            )
            socket.getOutputStream().write("HTTP/1.1 200 Connection established\r\n\r\nreply".toByteArray())
            assertEquals("request", String(input.readNBytes(7)))
            socket.shutdownOutput()
        }) { client, _ ->
            client.getOutputStream().write("request".toByteArray())
            client.shutdownOutput()
            assertEquals("reply", String(client.getInputStream().readAllBytes()))
        }
    }

    /**
     * 当 HTTP 代理配置为无认证模式且上游返回 407 拒绝时，验证中继器不发送残留 `Proxy-Authorization` 请求头并通过回调上报错 407。
     */
    @Test
    @DisplayName("RDP 代理转发-HTTP 拒绝时上报状态码且不泄露禁用认证凭据")
    fun testHttpRefusalReportsStatusWithoutSendingDisabledCredentials() {
        withRelay(ProxyType.HTTP, AuthenticationType.No, upstream = { input, socket ->
            assertFalse(readHttpHeaders(input).any { it.startsWith("Proxy-Authorization:") })
            socket.getOutputStream().write("HTTP/1.1 407 Proxy Authentication Required\r\n\r\n".toByteArray())
        }) { client, failure ->
            assertEquals(-1, client.getInputStream().read())
            assertTrue(failure.get(5, TimeUnit.SECONDS).message.orEmpty().contains("407"))
        }
    }

    /**
     * 针对域名 RDP 目标验证 SOCKS5 用户名/密码子协商、`ATYP=3` 远端解析请求及 FQDN 响应后跟随粘包数据的双向转发。
     */
    @Test
    @DisplayName("RDP 代理转发-SOCKS5 认证并发起域名远程解析 CONNECT 请求")
    fun testSocks5AuthenticatesAndRequestsRemoteDomainResolution() {
        withRelay(ProxyType.SOCKS5, AuthenticationType.Password, upstream = { input, socket ->
            val output = socket.getOutputStream()
            assertContentEquals(byteArrayOf(5, 1, 2), input.readNBytes(3))
            output.write(byteArrayOf(5, 2))
            assertEquals(1, input.readUnsignedByte())
            assertEquals("trial", String(input.readNBytes(input.readUnsignedByte())))
            assertEquals("proxy", String(input.readNBytes(input.readUnsignedByte())))
            output.write(byteArrayOf(1, 0))
            assertContentEquals(byteArrayOf(5, 1, 0, 3), input.readNBytes(4))
            assertEquals("rdp.internal.test", String(input.readNBytes(input.readUnsignedByte())))
            assertEquals(3390, input.readUnsignedShort())
            output.write(byteArrayOf(5, 0, 0, 3, 3, 97, 98, 99, 0, 1) + "reply".toByteArray())
            assertEquals("request", String(input.readNBytes(7)))
            socket.shutdownOutput()
        }) { client, _ ->
            client.getOutputStream().write("request".toByteArray())
            client.shutdownOutput()
            assertEquals("reply", String(client.getInputStream().readAllBytes()))
        }
    }

    /**
     * 模拟恶意或异常 SOCKS5 服务端返回客户端并未提议的认证方法，验证中继器立即中断握手并通过 `onFailure` 上报错误。
     */
    @Test
    @DisplayName("RDP 代理转发-SOCKS5 拒绝客户端未提议的认证方式")
    fun testSocks5RejectsUnofferedAuthMethod() {
        withRelay(ProxyType.SOCKS5, AuthenticationType.No, upstream = { input, socket ->
            assertContentEquals(byteArrayOf(5, 1, 0), input.readNBytes(3))
            socket.getOutputStream().write(byteArrayOf(5, 2))
            assertEquals(-1, input.read())
        }) { client, failure ->
            assertEquals(-1, client.getInputStream().read())
            assertTrue(failure.get(5, TimeUnit.SECONDS).message.orEmpty().contains("SOCKS5"))
        }
    }

    /**
     * 目标地址为 IPv6 时验证 HTTP CONNECT 自动套用方括号格式，并模拟响应头与粘包隧道数据拆分成多包到达后正常双向传输。
     */
    @Test
    @DisplayName("RDP 代理转发-HTTP CONNECT 为 IPv6 目标加括号并处理分片响应")
    fun testHttpConnectBracketsIpv6TargetAndHandlesFragmentedResponse() {
        val expectedIpv6 = InetAddress.ofLiteral("2001:db8::1").hostAddress
        withRelay(
            ProxyType.HTTP,
            AuthenticationType.No,
            targetHost = "2001:db8::1",
            upstream = { input, socket ->
                val lines = readHttpHeaders(input)
                assertEquals("CONNECT [$expectedIpv6]:3390 HTTP/1.1", lines.first())
                assertEquals("Host: [$expectedIpv6]:3390", lines[1])
                val out = socket.getOutputStream()
                out.write("HTTP/1.1 200 ".toByteArray())
                out.flush()
                Thread.sleep(20)
                out.write("Connection established\r\nProxy-Agent: test\r\n\r\nreply".toByteArray())
                out.flush()
                assertEquals("request", String(input.readNBytes(7)))
                socket.shutdownOutput()
            },
        ) { client, _ ->
            client.getOutputStream().write("request".toByteArray())
            client.shutdownOutput()
            assertEquals("reply", String(client.getInputStream().readAllBytes()))
        }
    }

    /**
     * 分别测试 IPv4 与 IPv6 字面量目标下的 SOCKS5 ATYP 编码，并验证 22 字节 IPv6 CONNECT 响应拆包下发后仍可正常读写隧道数据。
     */
    @Test
    @DisplayName("RDP 代理转发-SOCKS5 正确编码 IPv4/IPv6 字面量并处理拆包响应")
    fun testSocks5EncodesIpv4AndIpv6LiteralsAndHandlesFragmentedReply() {
        withRelay(
            ProxyType.SOCKS5,
            AuthenticationType.No,
            targetHost = "10.20.30.40",
            upstream = { input, socket ->
                val out = socket.getOutputStream()
                assertContentEquals(byteArrayOf(5, 1, 0), input.readNBytes(3))
                out.write(byteArrayOf(5, 0))
                assertContentEquals(byteArrayOf(5, 1, 0, 1, 10, 20, 30, 40), input.readNBytes(8))
                assertEquals(3390, input.readUnsignedShort())
                out.write(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, 0, 1))
                out.write("v4-ok".toByteArray())
                assertEquals("ping", String(input.readNBytes(4)))
                socket.shutdownOutput()
            },
        ) { client, _ ->
            client.getOutputStream().write("ping".toByteArray())
            client.shutdownOutput()
            assertEquals("v4-ok", String(client.getInputStream().readAllBytes()))
        }

        withRelay(
            ProxyType.SOCKS5,
            AuthenticationType.No,
            targetHost = "[2001:db8::1]",
            upstream = { input, socket ->
                val out = socket.getOutputStream()
                assertContentEquals(byteArrayOf(5, 1, 0), input.readNBytes(3))
                out.write(byteArrayOf(5, 0))
                val expectedIpv6 = InetAddress.ofLiteral("2001:db8::1").address
                assertContentEquals(byteArrayOf(5, 1, 0, 4) + expectedIpv6, input.readNBytes(20))
                assertEquals(3390, input.readUnsignedShort())
                val reply = byteArrayOf(5, 0, 0, 4) + ByteArray(15) + byteArrayOf(1) + byteArrayOf(0x00, 0x16)
                out.write(reply, 0, 5)
                out.flush()
                Thread.sleep(20)
                out.write(reply, 5, reply.size - 5)
                out.write("v6-ok".toByteArray())
                out.flush()
                assertEquals("ping", String(input.readNBytes(4)))
                socket.shutdownOutput()
            },
        ) { client, _ ->
            client.getOutputStream().write("ping".toByteArray())
            client.shutdownOutput()
            assertEquals("v6-ok", String(client.getInputStream().readAllBytes()))
        }
    }

    /**
     * 模拟 SOCKS5 上游在 CONNECT 阶段返回非零错误码 `REP=5`，验证中继器关闭下游 socket 并通过 `onFailure` 上报包含状态码的异常。
     */
    @Test
    @DisplayName("RDP 代理转发-SOCKS5 返回非零错误码时关闭下游并上报异常")
    fun testSocks5NonZeroReplyCodeReportsFailureAndClosesClient() {
        withRelay(ProxyType.SOCKS5, AuthenticationType.No, upstream = { input, socket ->
            assertContentEquals(byteArrayOf(5, 1, 0), input.readNBytes(3))
            val out = socket.getOutputStream()
            out.write(byteArrayOf(5, 0))
            input.readNBytes(4) // VER CMD RSV ATYP
            input.readNBytes(input.readUnsignedByte()) // FQDN
            input.readUnsignedShort()
            out.write(byteArrayOf(5, 5, 0, 1, 0, 0, 0, 0, 0, 0))
        }) { client, failure ->
            assertEquals(-1, client.getInputStream().read())
            val message = failure.get(5, TimeUnit.SECONDS).message.orEmpty()
            assertTrue(message.contains("5"), message)
        }
    }

    /**
     * 验证代理端口越界或上级代理地址不可达时，中继器迅速关闭连接并通过 `onFailure` 上报 `IOException`。
     */
    @Test
    @DisplayName("RDP 代理转发-无效代理端口或代理不可达时立即触发失败回调")
    fun testUnreachableOrInvalidProxyPortReportsFailure() {
        val loopback = InetAddress.ofLiteral(RDPConnection.LOOPBACK)

        val invalidPortHost = Host(
            name = "Invalid port",
            protocol = "RDP",
            host = "rdp.internal.test",
            port = 3390,
            proxy = Proxy(ProxyType.HTTP, RDPConnection.LOOPBACK, 0, AuthenticationType.No, "", ""),
        )
        val invalidFailure = CompletableFuture<IOException>()
        RDPProxyRelay(invalidPortHost, invalidFailure::complete).use { relay ->
            Socket(loopback, relay.port).use { client ->
                client.soTimeout = 5_000
                assertEquals(-1, client.getInputStream().read())
            }
            assertTrue(invalidFailure.get(5, TimeUnit.SECONDS).message.orEmpty().isNotBlank())
        }

        val unusedPort = ServerSocket(0, 0, loopback).use { it.localPort }
        val unreachableHost = Host(
            name = "Unreachable proxy",
            protocol = "RDP",
            host = "rdp.internal.test",
            port = 3390,
            proxy = Proxy(ProxyType.SOCKS5, RDPConnection.LOOPBACK, unusedPort, AuthenticationType.No, "", ""),
        )
        val unreachableFailure = CompletableFuture<IOException>()
        RDPProxyRelay(unreachableHost, unreachableFailure::complete).use { relay ->
            Socket(loopback, relay.port).use { client ->
                client.soTimeout = 5_000
                assertEquals(-1, client.getInputStream().read())
            }
            unreachableFailure.get(5, TimeUnit.SECONDS)
        }
    }

    private fun withRelay(
        type: ProxyType,
        authentication: AuthenticationType,
        targetHost: String = "rdp.internal.test",
        upstream: (DataInputStream, Socket) -> Unit,
        downstream: (Socket, CompletableFuture<IOException>) -> Unit,
    ) {
        val loopback = InetAddress.ofLiteral(RDPConnection.LOOPBACK)
        ServerSocket(0, 0, loopback).use { proxy ->
            proxy.soTimeout = 5_000
            Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                val mock = executor.submit {
                    proxy.accept().use { socket ->
                        socket.soTimeout = 5_000
                        upstream(DataInputStream(socket.getInputStream()), socket)
                    }
                }
                val failure = CompletableFuture<IOException>()
                val host = Host(
                    name = "RDP relay test",
                    protocol = "RDP",
                    host = targetHost,
                    port = 3390,
                    proxy = Proxy(type, RDPConnection.LOOPBACK, proxy.localPort, authentication, "trial", "proxy"),
                )
                val relayPort = RDPProxyRelay(host, failure::complete).use { relay ->
                    Socket(loopback, relay.port).use { client ->
                        client.soTimeout = 5_000
                        downstream(client, failure)
                    }
                    mock.get(5, TimeUnit.SECONDS)
                    relay.port
                }
                assertFailsWith<IOException> { Socket(loopback, relayPort).close() }
            }
        }
    }

    private fun readHttpHeaders(input: DataInputStream): List<String> = buildList {
        val reader = input.bufferedReader(Charsets.US_ASCII)
        while (true) {
            val line = reader.readLine() ?: error("Unexpected EOF while reading HTTP request")
            if (line.isEmpty()) break
            add(line)
        }
    }
}
