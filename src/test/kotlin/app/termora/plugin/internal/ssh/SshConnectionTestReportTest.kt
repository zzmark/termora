package app.termora.plugin.internal.ssh

import app.termora.*
import app.termora.ssh.SshExtensions
import org.apache.sshd.client.keyverifier.AcceptAllServerKeyVerifier
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.kex.KexProposalOption
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.auth.pubkey.PublickeyAuthenticator
import org.apache.sshd.server.auth.pubkey.UserAuthPublicKeyFactory
import org.apache.sshd.server.forward.AcceptAllForwardingFilter
import org.apache.sshd.server.forward.RejectAllForwardingFilter
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.util.*
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.test.*

@Timeout(30, unit = TimeUnit.SECONDS)
class SshConnectionTestReportTest {

    companion object {
        private val hostKeyPair by lazy {
            KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        }
    }

    @BeforeEach
    fun setUp() {
        SshExtensions.register()
    }

    @Test
    @DisplayName("测试报告-无代理直连成功不包含代理环节并附协商算法")
    fun testDirectSuccessReportOmitsProxyStep() {
        startTestSshServer(enableForwarding = false).use { sshd ->
            val host = Host(
                name = "direct-srv",
                protocol = "SSH",
                host = "127.0.0.1",
                port = sshd.port,
                username = "test",
                authentication = Authentication.No.copy(
                    type = AuthenticationType.Password,
                    password = "secret",
                ),
            )

            val report = runSshConnectionTest(
                host = host,
                clientFactory = { h, _ ->
                    SshClients.openClient(h).apply {
                        serverKeyVerifier = AcceptAllServerKeyVerifier.INSTANCE
                    }
                },
            )

            assertTrue(report.success)
            assertNull(report.summaryError)
            assertEquals(1, report.hops.size)
            val target = report.hops.single()
            assertFalse(target.isJumpHost)
            assertNull(target.proxyTag)
            assertEquals(SshTestStepStatus.Success, target.status)
            assertEquals(3, target.steps.size)
            assertEquals(
                listOf(
                    I18n.getString("termora.ssh.test-report.step.connect"),
                    I18n.getString("termora.ssh.test-report.step.handshake"),
                    I18n.getString("termora.ssh.test-report.step.auth"),
                ),
                target.steps.map { it.title },
            )
            assertTrue(target.steps.all { it.status == SshTestStepStatus.Success })
            val algorithms = assertNotNull(target.steps[1].algorithms)
            assertTrue(algorithms.keyExchange.isNotBlank() && algorithms.keyExchange != "-")
            assertTrue(algorithms.hostKey.isNotBlank() && algorithms.hostKey != "-")
            assertTrue(algorithms.cipher.isNotBlank() && algorithms.cipher != "-")
            assertTrue(algorithms.mac.isNotBlank() && algorithms.mac != "-")
            assertTrue(algorithms.compression.isNotBlank() && algorithms.compression != "-")
        }
    }

    @Test
    @DisplayName("测试报告-目标主机认证失败直接记录身份认证步骤与当前表单方式")
    fun testTargetAuthFailureRecordsConfiguredMethodWithoutPrompt() {
        startTestSshServer(enableForwarding = false).use { sshd ->
            val host = Host(
                name = "auth-fail-srv",
                protocol = "SSH",
                host = "127.0.0.1",
                port = sshd.port,
                username = "test",
                authentication = Authentication.No.copy(
                    type = AuthenticationType.Password,
                    password = "wrong-password",
                ),
            )

            val report = runSshConnectionTest(
                host = host,
                clientFactory = { h, _ ->
                    SshClients.openClient(h).apply {
                        serverKeyVerifier = AcceptAllServerKeyVerifier.INSTANCE
                    }
                },
            )

            assertFalse(report.success)
            assertEquals(1, report.hops.size)
            val target = report.hops.single()
            assertEquals(SshTestStepStatus.Failed, target.status)
            assertEquals(3, target.steps.size)
            assertEquals(SshTestStepStatus.Success, target.steps[0].status)
            assertEquals(SshTestStepStatus.Success, target.steps[1].status)
            val authStep = target.steps[2]
            assertEquals(I18n.getString("termora.ssh.test-report.step.auth"), authStep.title)
            assertEquals(SshTestStepStatus.Failed, authStep.status)
            assertEquals("password · test", authStep.detail)
            assertFalse(authStep.error.isNullOrBlank())
            assertTrue(authStep.hint?.contains("password") == true)
        }
    }

    @Test
    @DisplayName("测试报告-认证方式不被服务器支持时提示服务端支持的认证列表")
    fun testAuthFailureRecordsServerSupportedMethodsWhenMethodUnsupported() {
        val server = SshServer.setUpDefaultServer().apply {
            host = "127.0.0.1"
            port = 0
            keyPairProvider = org.apache.sshd.common.keyprovider.KeyPairProvider.wrap(hostKeyPair)
            userAuthFactories = listOf(UserAuthPublicKeyFactory.INSTANCE)
            publickeyAuthenticator = PublickeyAuthenticator { username, key, _ ->
                username == "test" && KeyUtils.compareKeys(key, hostKeyPair.public)
            }
            forwardingFilter = RejectAllForwardingFilter.INSTANCE
            start()
        }
        server.use { sshd ->
            val host = Host(
                name = "pubkey-only-srv",
                protocol = "SSH",
                host = "127.0.0.1",
                port = sshd.port,
                username = "test",
                authentication = Authentication.No.copy(
                    type = AuthenticationType.Password,
                    password = "secret",
                ),
            )

            val report = runSshConnectionTest(
                host = host,
                clientFactory = { h, _ ->
                    SshClients.openClient(h).apply {
                        serverKeyVerifier = AcceptAllServerKeyVerifier.INSTANCE
                    }
                },
            )

            assertFalse(report.success)
            val authStep = report.hops.single().steps[2]
            assertEquals(SshTestStepStatus.Failed, authStep.status)
            assertEquals(
                I18n.getString("termora.ssh.test-report.auth.server-methods", "publickey"),
                authStep.hint,
            )
        }
    }

    @Test
    @DisplayName("测试报告-带认证 HTTP 代理成功展示代理步骤且不泄漏密码")
    fun testHttpProxySuccessReportIncludesProxyStepAndHidesPassword() {
        val proxySecret = "super-secret-proxy-password"
        startTestSshServer(enableForwarding = false).use { sshd ->
            LocalHttpProxy(
                targetPort = sshd.port,
                requireAuth = true,
                expectedBasicAuth = "Basic " + Base64.getEncoder()
                    .encodeToString("proxyuser:$proxySecret".toByteArray(StandardCharsets.UTF_8)),
            ).use { proxy ->
                val host = Host(
                    name = "proxied-srv",
                    protocol = "SSH",
                    host = "remote-only.internal",
                    port = 2222,
                    username = "test",
                    authentication = Authentication.No.copy(
                        type = AuthenticationType.Password,
                        password = "secret",
                    ),
                    proxy = Proxy(
                        type = ProxyType.HTTP,
                        host = "127.0.0.1",
                        port = proxy.port,
                        authenticationType = AuthenticationType.Password,
                        username = "proxyuser",
                        password = proxySecret,
                    ),
                )

                val report = runSshConnectionTest(
                    host = host,
                    clientFactory = { h, _ ->
                        SshClients.openClient(h).apply {
                            serverKeyVerifier = AcceptAllServerKeyVerifier.INSTANCE
                        }
                    },
                )

                assertTrue(report.success)
                val target = report.hops.single()
                assertEquals("HTTP", target.proxyTag)
                assertEquals(4, target.steps.size)
                assertEquals(I18n.getString("termora.ssh.test-report.step.proxy"), target.steps[0].title)
                assertTrue(target.steps[0].detail.contains("proxyuser"))
                assertTrue(target.steps.all { it.status == SshTestStepStatus.Success })
                assertTrue(target.steps.none { it.detail.contains(proxySecret) || (it.error?.contains(proxySecret) == true) })
            }
        }
    }

    @Test
    @DisplayName("测试报告-代理端口不可达与 407 拒绝均精准落位代理失败")
    fun testProxyFailureMarksProxyFailedAndRemainingSkipped() {
        val unusedPort = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        val unreachableHost = Host(
            name = "unreachable-proxy",
            protocol = "SSH",
            host = "remote-only.internal",
            port = 22,
            username = "test",
            authentication = Authentication.No.copy(type = AuthenticationType.Password, password = "secret"),
            proxy = Proxy(ProxyType.HTTP, "127.0.0.1", unusedPort, AuthenticationType.No, "", ""),
        )
        val unreachableReport = runSshConnectionTest(
            host = unreachableHost,
            clientFactory = { h, _ ->
                SshClients.openClient(h).apply { serverKeyVerifier = AcceptAllServerKeyVerifier.INSTANCE }
            },
        )
        assertFalse(unreachableReport.success)
        assertNotNull(unreachableReport.summaryError)
        val unreachableTarget = unreachableReport.hops.single()
        assertEquals(SshTestStepStatus.Failed, unreachableTarget.status)
        assertEquals(SshTestStepStatus.Failed, unreachableTarget.steps[0].status)
        assertFalse(unreachableTarget.steps[0].error.isNullOrBlank())
        assertTrue(unreachableTarget.steps.drop(1).all { it.status == SshTestStepStatus.Skipped })

        startTestSshServer(enableForwarding = false).use { sshd ->
            LocalHttpProxy(targetPort = sshd.port, requireAuth = true, expectedBasicAuth = "Basic mismatch").use { proxy ->
                val rejectedHost = unreachableHost.copy(
                    name = "rejected-proxy",
                    proxy = Proxy(ProxyType.HTTP, "127.0.0.1", proxy.port, AuthenticationType.No, "", ""),
                )
                val rejectedReport = runSshConnectionTest(
                    host = rejectedHost,
                    clientFactory = { h, _ ->
                        SshClients.openClient(h).apply { serverKeyVerifier = AcceptAllServerKeyVerifier.INSTANCE }
                    },
                )
                assertFalse(rejectedReport.success)
                val rejectedTarget = rejectedReport.hops.single()
                assertEquals(SshTestStepStatus.Failed, rejectedTarget.status)
                assertEquals(SshTestStepStatus.Failed, rejectedTarget.steps[0].status)
                assertFalse(rejectedTarget.steps[0].error.isNullOrBlank())
                assertTrue(rejectedTarget.steps.drop(1).all { it.status == SshTestStepStatus.Skipped })
            }
        }
    }

    @Test
    @DisplayName("测试报告-跳板机链成功按序展示转发步骤且目标代理标为跳过")
    fun testJumpHostChainSuccessReportIncludesForwardingAndBypassedProxy() {
        startTestSshServer(enableForwarding = true).use { jumpSshd ->
            startTestSshServer(enableForwarding = false).use { targetSshd ->
                val jumpHost = Host(
                    id = "jump-1",
                    name = "bastion-one",
                    protocol = "SSH",
                    host = "127.0.0.1",
                    port = jumpSshd.port,
                    username = "test",
                    authentication = Authentication.No.copy(type = AuthenticationType.Password, password = "secret"),
                )
                val targetHost = Host(
                    name = "prod-target",
                    protocol = "SSH",
                    host = "127.0.0.1",
                    port = targetSshd.port,
                    username = "test",
                    authentication = Authentication.No.copy(type = AuthenticationType.Password, password = "secret"),
                    proxy = Proxy(ProxyType.SOCKS5, "127.0.0.1", 1080, AuthenticationType.No, "", ""),
                    options = Options.Default.copy(jumpHosts = listOf(jumpHost.id)),
                )

                val report = runSshConnectionTest(
                    host = targetHost,
                    clientFactory = { h, _ ->
                        SshClients.openClient(h).apply { serverKeyVerifier = AcceptAllServerKeyVerifier.INSTANCE }
                    },
                    jumpHostResolver = { id -> if (id == jumpHost.id) jumpHost else null },
                )

                assertTrue(report.success)
                assertEquals(2, report.hops.size)

                val jumpReport = report.hops[0]
                assertTrue(jumpReport.isJumpHost)
                assertEquals(1, jumpReport.jumpIndex)
                assertEquals(1, jumpReport.jumpTotal)
                assertEquals(SshTestStepStatus.Success, jumpReport.status)
                assertEquals(4, jumpReport.steps.size)
                assertEquals(I18n.getString("termora.ssh.test-report.step.forwarding"), jumpReport.steps[3].title)
                assertEquals(SshTestStepStatus.Success, jumpReport.steps[3].status)
                assertTrue(jumpReport.steps[3].detail.contains("→"))
                assertTrue(jumpReport.steps[3].detail.contains("127.0.0.1:${targetSshd.port}"))

                val targetReport = report.hops[1]
                assertFalse(targetReport.isJumpHost)
                assertNull(targetReport.proxyTag)
                assertEquals(SshTestStepStatus.Success, targetReport.status)
                assertEquals(4, targetReport.steps.size)
                assertEquals(I18n.getString("termora.ssh.test-report.step.proxy"), targetReport.steps[0].title)
                assertEquals(SshTestStepStatus.Skipped, targetReport.steps[0].status)
                assertEquals(SshTestStepStatus.Success, targetReport.steps[1].status)
                assertTrue(targetReport.steps[1].detail.contains("bastion-one"))
                assertEquals(SshTestStepStatus.Success, targetReport.steps[2].status)
                assertEquals(SshTestStepStatus.Success, targetReport.steps[3].status)
            }
        }
    }

    @Test
    @DisplayName("测试报告-跳板机认证失败标记跳板失败与后续目标未执行")
    fun testJumpHostAuthFailureLeavesTargetSkipped() {
        startTestSshServer(enableForwarding = true).use { jumpSshd ->
            val badJumpHost = Host(
                id = "jump-bad",
                name = "bad-bastion",
                protocol = "SSH",
                host = "127.0.0.1",
                port = jumpSshd.port,
                username = "test",
                authentication = Authentication.No.copy(type = AuthenticationType.Password, password = "wrong-password"),
            )
            val targetHost = Host(
                name = "unreachable-target",
                protocol = "SSH",
                host = "10.0.0.5",
                port = 22,
                username = "root",
                options = Options.Default.copy(jumpHosts = listOf(badJumpHost.id)),
            )

            val report = runSshConnectionTest(
                host = targetHost,
                clientFactory = { h, _ ->
                    SshClients.openClient(h).apply { serverKeyVerifier = AcceptAllServerKeyVerifier.INSTANCE }
                },
                jumpHostResolver = { id -> if (id == badJumpHost.id) badJumpHost else null },
            )

            assertFalse(report.success)
            assertNotNull(report.summaryError)
            assertEquals(2, report.hops.size)

            val jumpReport = report.hops[0]
            assertEquals(SshTestStepStatus.Failed, jumpReport.status)
            assertEquals(4, jumpReport.steps.size)
            assertEquals(SshTestStepStatus.Success, jumpReport.steps[0].status)
            assertEquals(SshTestStepStatus.Success, jumpReport.steps[1].status)
            assertEquals(SshTestStepStatus.Failed, jumpReport.steps[2].status)
            assertFalse(jumpReport.steps[2].error.isNullOrBlank())
            assertEquals(SshTestStepStatus.Skipped, jumpReport.steps[3].status)

            val targetReport = report.hops[1]
            assertEquals(SshTestStepStatus.Skipped, targetReport.status)
            assertTrue(targetReport.steps.isEmpty())
        }
    }

    @Test
    @DisplayName("测试报告-同节点重试认证不产生重复跳节点或重复步骤")
    fun testRetryOnSameHopDoesNotDuplicateHops() {
        val nanos = AtomicLong(1_000_000L)
        val nextTick = { nanos.addAndGet(5_000_000L) }
        val host = Host(
            name = "retry-host",
            protocol = "SSH",
            host = "example.com",
            port = 22,
            username = "ops",
            authentication = Authentication.No.copy(type = AuthenticationType.Password, password = "secret"),
        )
        val hop = SshClients.connectionHopForIndex(0, 0, host, null)
        val recorder = SshConnectionTestReportRecorder(host, emptyList(), nextTick)

        // 首次尝试在认证阶段前退回重连
        recorder.onProgress(SshClients.ConnectionProgress(SshClients.ConnectionStage.Connecting, host, hop = hop))
        recorder.onProgress(SshClients.ConnectionProgress(SshClients.ConnectionStage.TransportConnected, host, hop = hop))
        recorder.onProgress(SshClients.ConnectionProgress(SshClients.ConnectionStage.ServerIdentified, host, hop = hop))
        recorder.onProgress(
            SshClients.ConnectionProgress(
                SshClients.ConnectionStage.AlgorithmsNegotiated,
                host,
                algorithms = mapOf(
                    KexProposalOption.ALGORITHMS to "curve25519-sha256",
                    KexProposalOption.SERVERKEYS to "ssh-ed25519",
                    KexProposalOption.C2SENC to "aes256-gcm@openssh.com",
                    KexProposalOption.S2CENC to "aes256-gcm@openssh.com",
                    KexProposalOption.C2SMAC to "hmac-sha2-256",
                    KexProposalOption.S2CMAC to "hmac-sha2-256",
                    KexProposalOption.C2SCOMP to "none",
                    KexProposalOption.S2CCOMP to "none",
                ),
                hop = hop,
            )
        )
        recorder.onProgress(SshClients.ConnectionProgress(SshClients.ConnectionStage.Authenticating, host, hop = hop))

        // 交互认证重入同节点
        recorder.onProgress(SshClients.ConnectionProgress(SshClients.ConnectionStage.Connecting, host, hop = hop))
        recorder.onProgress(SshClients.ConnectionProgress(SshClients.ConnectionStage.TransportConnected, host, hop = hop))
        recorder.onProgress(SshClients.ConnectionProgress(SshClients.ConnectionStage.ServerIdentified, host, hop = hop))
        recorder.onProgress(
            SshClients.ConnectionProgress(
                SshClients.ConnectionStage.AlgorithmsNegotiated,
                host,
                algorithms = mapOf(
                    KexProposalOption.ALGORITHMS to "curve25519-sha256",
                    KexProposalOption.SERVERKEYS to "ssh-ed25519",
                    KexProposalOption.C2SENC to "aes256-gcm@openssh.com",
                    KexProposalOption.S2CENC to "aes256-gcm@openssh.com",
                    KexProposalOption.C2SMAC to "hmac-sha2-256",
                    KexProposalOption.S2CMAC to "hmac-sha2-256",
                    KexProposalOption.C2SCOMP to "none",
                    KexProposalOption.S2CCOMP to "none",
                ),
                hop = hop,
            )
        )
        recorder.onProgress(SshClients.ConnectionProgress(SshClients.ConnectionStage.Authenticating, host, hop = hop))
        recorder.onProgress(SshClients.ConnectionProgress(SshClients.ConnectionStage.Authenticated, host, hop = hop))

        val report = recorder.buildSucceeded(null)
        assertTrue(report.success)
        assertEquals(1, report.hops.size)
        assertEquals(3, report.hops.single().steps.size)
        assertTrue(report.hops.single().steps.all { it.status == SshTestStepStatus.Success })
    }

    private fun startTestSshServer(enableForwarding: Boolean): SshServer {
        return SshServer.setUpDefaultServer().apply {
            host = "127.0.0.1"
            port = 0
            keyPairProvider = org.apache.sshd.common.keyprovider.KeyPairProvider.wrap(hostKeyPair)
            passwordAuthenticator = PasswordAuthenticator { username, password, _ ->
                username == "test" && password == "secret"
            }
            forwardingFilter = if (enableForwarding) {
                AcceptAllForwardingFilter.INSTANCE
            } else {
                RejectAllForwardingFilter.INSTANCE
            }
            start()
        }
    }

    private class LocalHttpProxy(
        private val targetPort: Int,
        private val requireAuth: Boolean,
        private val expectedBasicAuth: String,
    ) : AutoCloseable {
        private val serverSocket = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
        private val activeSockets = CopyOnWriteArrayList<Socket>()

        @Volatile
        private var closed = false
        val port: Int get() = serverSocket.localPort

        private val acceptThread = thread(isDaemon = true, name = "test-report-http-proxy") {
            while (!closed) {
                val client = try {
                    serverSocket.accept()
                } catch (_: Exception) {
                    break
                }
                activeSockets.add(client)
                thread(isDaemon = true) { handleClient(client) }
            }
        }

        private fun handleClient(client: Socket) {
            var upstream: Socket? = null
            try {
                client.tcpNoDelay = true
                val input = client.getInputStream()
                val headers = readHeaders(input)
                val output = client.getOutputStream()
                if (requireAuth) {
                    val auth = headers.firstOrNull { it.startsWith("Proxy-Authorization:", ignoreCase = true) }
                        ?.substringAfter(':')
                        ?.trim()
                    if (auth != expectedBasicAuth) {
                        output.write("HTTP/1.1 407 Proxy Authentication Required\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                        output.flush()
                        client.close()
                        return
                    }
                }
                val target = Socket(InetAddress.getLoopbackAddress(), targetPort).apply { tcpNoDelay = true }
                upstream = target
                activeSockets.add(target)
                output.write("HTTP/1.1 200 Connection established\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                output.flush()
                val t1 = thread(isDaemon = true) { pump(input, target.getOutputStream(), client, target) }
                val t2 = thread(isDaemon = true) { pump(target.getInputStream(), output, client, target) }
                t1.join()
                t2.join()
            } catch (_: Exception) {
                runCatching { client.close() }
                runCatching { upstream?.close() }
            }
        }

        private fun readHeaders(input: InputStream): List<String> {
            val lines = mutableListOf<String>()
            val buf = ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b < 0) break
                if (b == '\n'.code) {
                    val raw = buf.toByteArray()
                    buf.reset()
                    val len = if (raw.isNotEmpty() && raw.last() == '\r'.code.toByte()) raw.size - 1 else raw.size
                    val line = String(raw, 0, len, StandardCharsets.US_ASCII)
                    if (line.isEmpty()) break
                    lines += line
                } else {
                    buf.write(b)
                }
            }
            return lines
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
    }
}
