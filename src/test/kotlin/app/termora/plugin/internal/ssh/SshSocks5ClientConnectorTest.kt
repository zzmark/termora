package app.termora.plugin.internal.ssh

import org.apache.sshd.client.ClientBuilder
import org.apache.sshd.client.config.hosts.HostConfigEntryResolver
import org.apache.sshd.client.keyverifier.AcceptAllServerKeyVerifier
import org.apache.sshd.client.session.ClientSession
import org.apache.sshd.common.AttributeRepository
import org.apache.sshd.common.io.IoConnectFuture
import org.apache.sshd.common.io.IoConnector
import org.apache.sshd.common.keyprovider.KeyIdentityProvider
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.core.CoreModuleProperties
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.eclipse.jgit.internal.transport.sshd.JGitSshClient
import org.eclipse.jgit.transport.CredentialsProvider
import org.eclipse.jgit.transport.sshd.IdentityPasswordProvider
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.security.KeyPairGenerator
import java.time.Duration
import java.util.EnumSet
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Timeout(20, unit = TimeUnit.SECONDS)
class SshSocks5ClientConnectorTest {

    private data class RecordedConnectRequest(
        val atyp: Int,
        val targetHost: String,
        val targetPort: Int,
    )

    private class FakeSocks5Proxy(
        private val targetPort: Int,
        private val requireAuth: Boolean = false,
        private val expectedUser: String = "proxyUser",
        private val expectedPass: String = "proxyPass",
        private val failAuthReply: Boolean = false,
        private val connectReplyBuilder: () -> ByteArray = { defaultIpv4SuccessReply() },
        private val fragmentFirstBytes: Int? = null,
        private val coalesceServerBanner: Boolean = false,
    ) : AutoCloseable {
        private val serverSocket = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
        private val activeSockets = CopyOnWriteArrayList<Socket>()

        @Volatile
        private var closed = false

        val address: InetSocketAddress
            get() = InetSocketAddress(InetAddress.getLoopbackAddress(), serverSocket.localPort)

        var offeredMethods: ByteArray = ByteArray(0)
            private set
        var recordedConnect: RecordedConnectRequest? = null
            private set
        val connectReceivedLatch = CountDownLatch(1)

        private val acceptThread = thread(isDaemon = true, name = "fake-socks5-accept") {
            while (!closed) {
                val client = try {
                    serverSocket.accept()
                } catch (_: Exception) {
                    break
                }
                activeSockets.add(client)
                thread(isDaemon = true, name = "fake-socks5-conn") {
                    handleClient(client)
                }
            }
        }

        private fun handleClient(client: Socket) {
            var upstream: Socket? = null
            try {
                client.tcpNoDelay = true
                val input = DataInputStream(client.getInputStream())
                val output = client.getOutputStream()

                val ver = input.readUnsignedByte()
                require(ver == 5) { "Expected SOCKS5 greeting version, got $ver" }
                val nMethods = input.readUnsignedByte()
                val methods = ByteArray(nMethods)
                input.readFully(methods)
                offeredMethods = methods

                if (requireAuth) {
                    require(methods.contains(2.toByte())) { "Expected PASSWORD auth method in greeting" }
                    output.write(byteArrayOf(5, 2))
                    output.flush()

                    val authVer = input.readUnsignedByte()
                    require(authVer == 1) { "Expected RFC 1929 auth version 1, got $authVer" }
                    val userLen = input.readUnsignedByte()
                    val userBytes = ByteArray(userLen)
                    input.readFully(userBytes)
                    val passLen = input.readUnsignedByte()
                    val passBytes = ByteArray(passLen)
                    input.readFully(passBytes)

                    val ok = !failAuthReply &&
                        userBytes.toString(Charsets.UTF_8) == expectedUser &&
                        passBytes.toString(Charsets.UTF_8) == expectedPass
                    output.write(byteArrayOf(1, if (ok) 0 else 1))
                    output.flush()
                    if (!ok) {
                        client.close()
                        return
                    }
                } else {
                    output.write(byteArrayOf(5, 0))
                    output.flush()
                }

                val reqVer = input.readUnsignedByte()
                val cmd = input.readUnsignedByte()
                input.readUnsignedByte() // RSV
                val atyp = input.readUnsignedByte()
                require(reqVer == 5 && cmd == 1) { "Expected SOCKS5 CONNECT, got ver=$reqVer cmd=$cmd" }
                val host = when (atyp) {
                    1 -> {
                        val addr = ByteArray(4)
                        input.readFully(addr)
                        InetAddress.getByAddress(addr).hostAddress
                    }

                    3 -> {
                        val len = input.readUnsignedByte()
                        val domain = ByteArray(len)
                        input.readFully(domain)
                        domain.toString(Charsets.US_ASCII)
                    }

                    4 -> {
                        val addr = ByteArray(16)
                        input.readFully(addr)
                        InetAddress.getByAddress(addr).hostAddress
                    }

                    else -> error("Unsupported ATYP: $atyp")
                }
                val port = (input.readUnsignedByte() shl 8) or input.readUnsignedByte()
                recordedConnect = RecordedConnectRequest(atyp, host, port)
                connectReceivedLatch.countDown()

                val reply = connectReplyBuilder()
                val succeeded = reply.size >= 2 && reply[1] == 0.toByte()
                if (!succeeded) {
                    output.write(reply)
                    output.flush()
                    client.close()
                    return
                }

                val targetSocket = Socket(InetAddress.getLoopbackAddress(), targetPort).apply {
                    tcpNoDelay = true
                }
                upstream = targetSocket
                activeSockets.add(targetSocket)
                val upstreamIn = targetSocket.getInputStream()
                val upstreamOut = targetSocket.getOutputStream()

                if (coalesceServerBanner) {
                    val banner = readLineBytes(upstreamIn)
                    val combined = ByteArray(reply.size + banner.size)
                    System.arraycopy(reply, 0, combined, 0, reply.size)
                    System.arraycopy(banner, 0, combined, reply.size, banner.size)
                    output.write(combined)
                    output.flush()
                } else if (fragmentFirstBytes != null && fragmentFirstBytes in 1 until reply.size) {
                    output.write(reply, 0, fragmentFirstBytes)
                    output.flush()
                    Thread.sleep(30)
                    output.write(reply, fragmentFirstBytes, reply.size - fragmentFirstBytes)
                    output.flush()
                } else {
                    output.write(reply)
                    output.flush()
                }

                val t1 = thread(isDaemon = true) { pump(input, upstreamOut, client, targetSocket) }
                val t2 = thread(isDaemon = true) { pump(upstreamIn, output, client, targetSocket) }
                t1.join()
                t2.join()
            } catch (_: Exception) {
                runCatching { client.close() }
                runCatching { upstream?.close() }
            }
        }

        private fun readLineBytes(input: InputStream): ByteArray {
            val baos = ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b < 0) break
                baos.write(b)
                if (b == '\n'.code) break
            }
            return baos.toByteArray()
        }

        private fun pump(input: InputStream, output: OutputStream, s1: Socket, s2: Socket) {
            val buf = ByteArray(4096)
            try {
                while (!closed) {
                    val n = input.read(buf)
                    if (n < 0) break
                    output.write(buf, 0, n)
                    output.flush()
                }
            } catch (_: Exception) {
                // ignore close race
            } finally {
                runCatching { s1.close() }
                runCatching { s2.close() }
            }
        }

        override fun close() {
            closed = true
            runCatching { serverSocket.close() }
            activeSockets.forEach { runCatching { it.close() } }
            acceptThread.join(1000)
        }

        companion object {
            fun defaultIpv4SuccessReply(): ByteArray = byteArrayOf(
                5, 0, 0, 1,
                127, 0, 0, 1,
                0x22, 0x11,
            )
        }
    }

    private fun startTestSshServer(): SshServer {
        val server = SshServer.setUpDefaultServer()
        server.host = "127.0.0.1"
        server.port = 0
        server.keyPairProvider = KeyPairProvider.wrap(hostKeyPair)
        server.passwordAuthenticator = PasswordAuthenticator { username, password, _ ->
            username == "test" && password == "secret"
        }
        server.start()
        return server
    }

    private fun openProxiedClient(proxyAddress: InetSocketAddress): JGitSshClient {
        val client = ClientBuilder.builder()
            .hostConfigEntryResolver(HostConfigEntryResolver.EMPTY)
            .factory {
                object : JGitSshClient() {
                    override fun createConnector(): IoConnector {
                        val delegate = super.createConnector()
                        return object : IoConnector by delegate {
                            override fun connect(
                                targetAddress: SocketAddress,
                                context: AttributeRepository?,
                                localAddress: SocketAddress?,
                            ): IoConnectFuture {
                                return delegate.connect(proxyAddress, context, localAddress)
                            }
                        }
                    }
                }
            }
            .build() as JGitSshClient
        client.serverKeyVerifier = AcceptAllServerKeyVerifier.INSTANCE
        client.keyIdentityProvider = KeyIdentityProvider { mutableListOf() }
        client.setKeyPasswordProviderFactory { IdentityPasswordProvider(CredentialsProvider.getDefault()) }
        CoreModuleProperties.IO_CONNECT_TIMEOUT.set(client, Duration.ofSeconds(10))
        client.start()
        return client
    }

    /**
     * 通过匿名本地 SOCKS5 代理连接嵌入式 SSH 服务端并接收标准 10 字节 IPv4 响应，验证能顺利进入认证并完成密码登录。
     */
    @Test
    @DisplayName("SOCKS5 代理-匿名返回标准 10 字节 IPv4 响应完成 SSH 握手与认证")
    fun testAnonymousSocks5WithStandardIpv4ReplyCompletesAuth() {
        startTestSshServer().use { sshd ->
            FakeSocks5Proxy(targetPort = sshd.port).use { proxy ->
                openProxiedClient(proxy.address).use { client ->
                    client.setClientProxyConnector(
                        SshSocks5ClientConnector(
                            proxyAddress = proxy.address,
                            remoteAddress = InetSocketAddress.createUnresolved("127.0.0.1", sshd.port),
                        )
                    )
                    val session = client.connect("test", "127.0.0.1", sshd.port)
                        .verify(Duration.ofSeconds(5)).session
                    session.use { s ->
                        val events = s.waitFor(
                            EnumSet.of(ClientSession.ClientSessionEvent.WAIT_AUTH, ClientSession.ClientSessionEvent.CLOSED),
                            Duration.ofSeconds(5),
                        )
                        assertTrue(ClientSession.ClientSessionEvent.WAIT_AUTH in events)
                        s.addPasswordIdentity("secret")
                        assertTrue(s.auth().verify(Duration.ofSeconds(5)).isSuccess)
                    }
                    assertTrue(proxy.connectReceivedLatch.await(2, TimeUnit.SECONDS))
                    assertEquals(1, proxy.recordedConnect?.atyp)
                }
            }
        }
    }

    /**
     * 针对未本地解析的域名目标发起带密码认证的 SOCKS5 请求，验证发送用户名/密码选项、`ATYP=3` 域名报文并在 FQDN 格式 CONNECT 响应下完成认证。
     */
    @Test
    @DisplayName("SOCKS5 代理-带密码认证支持远程域名解析与 FQDN 类型响应")
    fun testPasswordAuthenticatedSocks5WithRemoteDomainAndFqdnReply() {
        startTestSshServer().use { sshd ->
            FakeSocks5Proxy(
                targetPort = sshd.port,
                requireAuth = true,
                expectedUser = "alice",
                expectedPass = "p@ss:123",
                connectReplyBuilder = {
                    val boundHost = "proxy.edge.local".toByteArray(Charsets.US_ASCII)
                    byteArrayOf(5, 0, 0, 3, boundHost.size.toByte()) + boundHost + byteArrayOf(0x04, 0x38)
                },
            ).use { proxy ->
                openProxiedClient(proxy.address).use { client ->
                    client.setClientProxyConnector(
                        SshSocks5ClientConnector(
                            proxyAddress = proxy.address,
                            remoteAddress = InetSocketAddress.createUnresolved("remote-only.example.internal", 2222),
                            proxyUser = "alice",
                            proxyPassword = "p@ss:123".toCharArray(),
                        )
                    )
                    val session = client.connect("test", "127.0.0.1", sshd.port)
                        .verify(Duration.ofSeconds(5)).session
                    session.use { s ->
                        val events = s.waitFor(
                            EnumSet.of(ClientSession.ClientSessionEvent.WAIT_AUTH, ClientSession.ClientSessionEvent.CLOSED),
                            Duration.ofSeconds(5),
                        )
                        assertTrue(ClientSession.ClientSessionEvent.WAIT_AUTH in events)
                        s.addPasswordIdentity("secret")
                        assertTrue(s.auth().verify(Duration.ofSeconds(5)).isSuccess)
                    }
                    assertTrue(proxy.connectReceivedLatch.await(2, TimeUnit.SECONDS))
                    assertEquals(byteArrayOf(2, 0).toList(), proxy.offeredMethods.toList())
                    val connect = assertNotNull(proxy.recordedConnect)
                    assertEquals(3, connect.atyp)
                    assertEquals("remote-only.example.internal", connect.targetHost)
                    assertEquals(2222, connect.targetPort)
                }
            }
        }
    }

    /**
     * 模拟 22 字节 IPv6 CONNECT 响应被 TCP 拆分为两次到达，验证连接器状态机在收到完整包头后再放行上层 SSH 握手。
     */
    @Test
    @DisplayName("SOCKS5 代理-IPv6 22 字节 CONNECT 响应拆包到达时正常握手")
    fun testFragmentedIpv6ConnectReplyCompletesSshHandshake() {
        startTestSshServer().use { sshd ->
            FakeSocks5Proxy(
                targetPort = sshd.port,
                connectReplyBuilder = {
                    byteArrayOf(5, 0, 0, 4) + ByteArray(15) + byteArrayOf(1) + byteArrayOf(0x00, 0x16)
                },
                fragmentFirstBytes = 4,
            ).use { proxy ->
                openProxiedClient(proxy.address).use { client ->
                    client.setClientProxyConnector(
                        SshSocks5ClientConnector(
                            proxyAddress = proxy.address,
                            remoteAddress = InetSocketAddress.createUnresolved("127.0.0.1", sshd.port),
                        )
                    )
                    val session = client.connect("test", "127.0.0.1", sshd.port)
                        .verify(Duration.ofSeconds(5)).session
                    session.use { s ->
                        val events = s.waitFor(
                            EnumSet.of(ClientSession.ClientSessionEvent.WAIT_AUTH, ClientSession.ClientSessionEvent.CLOSED),
                            Duration.ofSeconds(5),
                        )
                        assertTrue(ClientSession.ClientSessionEvent.WAIT_AUTH in events)
                        s.addPasswordIdentity("secret")
                        assertTrue(s.auth().verify(Duration.ofSeconds(5)).isSuccess)
                    }
                }
            }
        }
    }

    /**
     * 将 SOCKS5 CONNECT 成功响应与服务端首行 `SSH-2.0-...` Banner 粘在同一包内下发，验证多余字节被正确回传而不丢失。
     */
    @Test
    @DisplayName("SOCKS5 代理-CONNECT 响应与 SSH Banner 粘包到达时不损坏传输")
    fun testCoalescedConnectReplyAndSshBannerCompletesHandshake() {
        startTestSshServer().use { sshd ->
            FakeSocks5Proxy(
                targetPort = sshd.port,
                coalesceServerBanner = true,
            ).use { proxy ->
                openProxiedClient(proxy.address).use { client ->
                    client.setClientProxyConnector(
                        SshSocks5ClientConnector(
                            proxyAddress = proxy.address,
                            remoteAddress = InetSocketAddress.createUnresolved("127.0.0.1", sshd.port),
                        )
                    )
                    val session = client.connect("test", "127.0.0.1", sshd.port)
                        .verify(Duration.ofSeconds(5)).session
                    session.use { s ->
                        val events = s.waitFor(
                            EnumSet.of(ClientSession.ClientSessionEvent.WAIT_AUTH, ClientSession.ClientSessionEvent.CLOSED),
                            Duration.ofSeconds(5),
                        )
                        assertTrue(ClientSession.ClientSessionEvent.WAIT_AUTH in events)
                        s.addPasswordIdentity("secret")
                        assertTrue(s.auth().verify(Duration.ofSeconds(5)).isSuccess)
                    }
                }
            }
        }
    }

    /**
     * 分别模拟代理返回 `REP=5` 拒绝连接以及子协商密码校验失败，验证会话立即关闭并报错而不挂起等待。
     */
    @Test
    @DisplayName("SOCKS5 代理-拒绝连接或密码认证失败时立即报错关闭")
    fun testSocks5ConnectRejectionAndAuthFailureFailPromptly() {
        startTestSshServer().use { sshd ->
            FakeSocks5Proxy(
                targetPort = sshd.port,
                connectReplyBuilder = { byteArrayOf(5, 5, 0, 1, 0, 0, 0, 0, 0, 0) },
            ).use { refusedProxy ->
                openProxiedClient(refusedProxy.address).use { client ->
                    client.setClientProxyConnector(
                        SshSocks5ClientConnector(
                            proxyAddress = refusedProxy.address,
                            remoteAddress = InetSocketAddress.createUnresolved("127.0.0.1", sshd.port),
                        )
                    )
                    val session = client.connect("test", "127.0.0.1", sshd.port)
                        .verify(Duration.ofSeconds(5)).session
                    session.use { s ->
                        val events = s.waitFor(
                            EnumSet.of(ClientSession.ClientSessionEvent.WAIT_AUTH, ClientSession.ClientSessionEvent.CLOSED),
                            Duration.ofSeconds(3),
                        )
                        assertFalse(ClientSession.ClientSessionEvent.WAIT_AUTH in events)
                        assertTrue(ClientSession.ClientSessionEvent.CLOSED in events)
                        s.addPasswordIdentity("secret")
                        assertFails { s.auth().verify(Duration.ofSeconds(2)) }
                    }
                }
            }

            FakeSocks5Proxy(
                targetPort = sshd.port,
                requireAuth = true,
                failAuthReply = true,
            ).use { badAuthProxy ->
                openProxiedClient(badAuthProxy.address).use { client ->
                    client.setClientProxyConnector(
                        SshSocks5ClientConnector(
                            proxyAddress = badAuthProxy.address,
                            remoteAddress = InetSocketAddress.createUnresolved("127.0.0.1", sshd.port),
                            proxyUser = "alice",
                            proxyPassword = "wrong".toCharArray(),
                        )
                    )
                    val session = client.connect("test", "127.0.0.1", sshd.port)
                        .verify(Duration.ofSeconds(5)).session
                    session.use { s ->
                        val events = s.waitFor(
                            EnumSet.of(ClientSession.ClientSessionEvent.WAIT_AUTH, ClientSession.ClientSessionEvent.CLOSED),
                            Duration.ofSeconds(3),
                        )
                        assertFalse(ClientSession.ClientSessionEvent.WAIT_AUTH in events)
                        assertTrue(ClientSession.ClientSessionEvent.CLOSED in events)
                    }
                }
            }
        }
    }

    /**
     * 验证 `parseIpLiteral` 能准确编码 IPv4 与带方括号的 IPv6 地址字节，并对域名返回 null 以交由代理端做远端 DNS 解析。
     */
    @Test
    @DisplayName("SOCKS5 代理-IP 字面量识别与域名留给远端解析")
    fun testParsesIpLiteralsAndLeavesDomainsForRemoteResolution() {
        assertContentEquals(byteArrayOf(127, 0, 0, 1), SshSocks5ClientConnector.parseIpLiteral("127.0.0.1"))
        val ipv6 = SshSocks5ClientConnector.parseIpLiteral("[2001:db8::1]")
        assertNotNull(ipv6)
        assertEquals(16, ipv6.size)
        assertNull(SshSocks5ClientConnector.parseIpLiteral("zzmark.top"))
    }

    companion object {
        private val hostKeyPair by lazy {
            KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        }
    }
}
