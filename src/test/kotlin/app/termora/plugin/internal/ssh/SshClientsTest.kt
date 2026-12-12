package app.termora.plugin.internal.ssh

import app.termora.*
import app.termora.Proxy
import app.termora.ssh.SshExtensions
import app.termora.ssh.mldsa.MlDsa44Ed25519
import org.apache.sshd.client.ClientBuilder
import org.apache.sshd.client.auth.pubkey.UserAuthPublicKeyFactory
import org.apache.sshd.client.config.hosts.HostConfigEntryResolver
import org.apache.sshd.client.keyverifier.AcceptAllServerKeyVerifier
import org.apache.sshd.client.session.ClientSession
import org.apache.sshd.common.AttributeRepository
import org.apache.sshd.common.SshConstants
import org.apache.sshd.common.SshException
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.io.IoConnectFuture
import org.apache.sshd.common.io.IoConnector
import org.apache.sshd.common.kex.KexProposalOption
import org.apache.sshd.common.keyprovider.KeyIdentityProvider
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.common.signature.BuiltinSignatures
import org.apache.sshd.core.CoreModuleProperties
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.auth.pubkey.PublickeyAuthenticator
import org.apache.sshd.server.forward.AcceptAllForwardingFilter
import org.apache.sshd.server.forward.RejectAllForwardingFilter
import org.eclipse.jgit.internal.transport.sshd.JGitSshClient
import org.eclipse.jgit.internal.transport.sshd.proxy.AbstractClientProxyConnector
import org.eclipse.jgit.internal.transport.sshd.proxy.HttpClientConnector
import org.eclipse.jgit.transport.CredentialsProvider
import org.eclipse.jgit.transport.sshd.IdentityPasswordProvider
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.OutputStream
import java.net.*
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.time.Duration
import java.util.*
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.*

@Timeout(30, unit = TimeUnit.SECONDS)
class SshClientsTest {

    companion object {
        private val hostKeyPair by lazy {
            KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        }
    }

    @BeforeEach
    fun setUp() {
        SshExtensions.register()
    }

    /**
     * 验证 `connectionHopForIndex` 能按跳板索引与总数准确区分直连目标、单跳跳板与多跳链式跳板及最终目标节点。
     */
    @Test
    @DisplayName("SSH 客户端-连接跳元信息区分直连、单跳与多跳链路")
    fun testConnectionHopForIndexDistinguishesDirectSingleAndMultiJump() {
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

    /**
     * 验证 `resolveConnectionProxy` 在直连、匿名/认证代理及经由跳板或 `127.0.0.1` 回环地址跳过代理时的判断结果，同时确保残留凭据不会进入匿名代理结果。
     */
    @Test
    @DisplayName("SSH 客户端-代理解析覆盖直连、活跃代理与跳板及回环跳过原因")
    fun testResolveConnectionProxyCoversDirectActiveAndBypassReasons() {
        val baseHost = Host(name = "srv", protocol = "SSH", host = "example.com", port = 22)

        val noProxy = SshClients.resolveConnectionProxy(baseHost, baseHost.host, viaJumpHost = false)
        assertFalse(noProxy.active)
        assertNull(noProxy.bypassReason)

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
        assertNull(anonSocks5.bypassReason)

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
        assertNull(authSocks5.bypassReason)

        val httpHost = baseHost.copy(
            proxy = Proxy(
                type = ProxyType.HTTP,
                host = "::1",
                port = 8080,
                authenticationType = AuthenticationType.No,
                username = "  ",
                password = "",
            )
        )
        val resolvedHttp = SshClients.resolveConnectionProxy(httpHost, httpHost.host, viaJumpHost = false)
        assertTrue(resolvedHttp.active)
        assertNull(resolvedHttp.username)

        val bypassedByJump = SshClients.resolveConnectionProxy(authSocks5Host, "127.0.0.1", viaJumpHost = true)
        assertFalse(bypassedByJump.active)
        assertEquals(SshClients.ProxyBypassReason.JumpHostForwarding, bypassedByJump.bypassReason)
        assertEquals("alice", bypassedByJump.username)

        val bypassedLoopback = SshClients.resolveConnectionProxy(authSocks5Host.copy(host = "127.0.0.1"), "127.0.0.1", viaJumpHost = false)
        assertFalse(bypassedLoopback.active)
        assertEquals(SshClients.ProxyBypassReason.LoopbackTarget, bypassedLoopback.bypassReason)
    }

    /**
     * 验证 `createClientProxyConnector` 按配置返回 HTTP/SOCKS5 连接器或 null，并在 SOCKS5 未启用密码认证时剥离残留用户名与密码。
     */
    @Test
    @DisplayName("SSH 客户端-代理连接器工厂按协议选型并遵守认证开关")
    fun testCreateClientProxyConnectorSelectsTypeAndRespectsAuthMode() {
        val remote = InetSocketAddress("127.0.0.1", 22)
        val proxyAddressField = AbstractClientProxyConnector::class.java.getDeclaredField("proxyAddress").apply {
            isAccessible = true
        }
        val remoteAddressField = AbstractClientProxyConnector::class.java.getDeclaredField("remoteAddress").apply {
            isAccessible = true
        }
        val proxyUserField = AbstractClientProxyConnector::class.java.getDeclaredField("proxyUser").apply {
            isAccessible = true
        }
        val proxyPasswordField = AbstractClientProxyConnector::class.java.getDeclaredField("proxyPassword").apply {
            isAccessible = true
        }

        val noProxyHost = Host(name = "direct", protocol = "SSH", host = "127.0.0.1", port = 22)
        assertNull(SshClients.createClientProxyConnector(noProxyHost, remote))

        val httpHost = noProxyHost.copy(
            proxy = Proxy(ProxyType.HTTP, "127.0.0.1", 8080, AuthenticationType.Password, "alice", "secret")
        )
        val httpConnector = assertIs<HttpClientConnector>(SshClients.createClientProxyConnector(httpHost, remote))
        assertEquals(InetSocketAddress("127.0.0.1", 8080), proxyAddressField.get(httpConnector))
        assertEquals(remote, remoteAddressField.get(httpConnector))
        assertEquals("alice", proxyUserField.get(httpConnector))

        val anonSocksHost = noProxyHost.copy(
            proxy = Proxy(ProxyType.SOCKS5, "127.0.0.1", 1080, AuthenticationType.No, "stale-user", "stale-pass")
        )
        val anonSocks = assertIs<SshSocks5ClientConnector>(SshClients.createClientProxyConnector(anonSocksHost, remote))
        assertNull(proxyUserField.get(anonSocks))
        assertEquals(0, (proxyPasswordField.get(anonSocks) as CharArray).size)
        assertTrue((remoteAddressField.get(anonSocks) as InetSocketAddress).isUnresolved)

        val authSocksHost = noProxyHost.copy(
            proxy = Proxy(ProxyType.SOCKS5, "127.0.0.1", 1080, AuthenticationType.Password, "bob", "p@ss")
        )
        val authSocks = assertIs<SshSocks5ClientConnector>(SshClients.createClientProxyConnector(authSocksHost, remote))
        assertEquals("bob", proxyUserField.get(authSocks))
        assertContentEquals("p@ss".toCharArray(), proxyPasswordField.get(authSocks) as CharArray)
    }

    /**
     * 验证 `SshClients.openClient` 拦截无可用启用算法的自定义策略，并根据转发标志及认证类型装配端口转发过滤器与认证顺序。
     */
    @Test
    @DisplayName("SSH 客户端-初始化校验空策略拒绝与转发和认证优先级")
    fun testOpenClientValidatesPoliciesForwardingAndAuthPriority() {
        val cipherCatalog = SshAlgorithms.catalog(SshAlgorithmCategory.Cipher)
        val emptyCipherHost = Host(
            name = "empty-cipher",
            protocol = "SSH",
            host = "localhost",
            port = 22,
            options = Options.Default.copy(
                extras = mapOf(
                    SshAlgorithms.CUSTOMIZED_KEY to "true",
                    SshAlgorithmCategory.Cipher.policyKey to SshAlgorithms.encodePolicy(
                        SshAlgorithmPolicy(disabled = cipherCatalog.available)
                    ),
                )
            ),
        )
        assertFailsWith<SshException> { SshClients.openClient(emptyCipherHost) }

        val passwordHost = Host(
            name = "pwd",
            protocol = "SSH",
            host = "localhost",
            port = 22,
            authentication = Authentication.No.copy(type = AuthenticationType.Password),
        )
        val directClient = SshClients.openClient(passwordHost, enableForwarding = false)
        try {
            assertEquals(RejectAllForwardingFilter.INSTANCE, directClient.forwardingFilter)
            assertTrue(CoreModuleProperties.PREFERRED_AUTHS.getRequired(directClient).startsWith("password,"))
        } finally {
            directClient.close()
        }

        val pubKeyHost = passwordHost.copy(
            authentication = Authentication.No.copy(type = AuthenticationType.PublicKey),
            options = Options.Default.copy(jumpHosts = listOf("jump-1")),
        )
        val forwardClient = SshClients.openClient(pubKeyHost, enableForwarding = false)
        try {
            assertEquals(AcceptAllForwardingFilter.INSTANCE, forwardClient.forwardingFilter)
            assertTrue(CoreModuleProperties.PREFERRED_AUTHS.getRequired(forwardClient).startsWith("publickey,"))
        } finally {
            forwardClient.close()
        }
    }

    /**
     * 通过 `createClientProxyConnector` 创建真实 `HttpClientConnector` 对接本地 `FakeHttpProxy` 与嵌入式 `SshServer`，验证匿名 HTTP CONNECT、Basic 认证头与 407 拒绝处理。
     */
    @Test
    @DisplayName("SSH 客户端-HTTP CONNECT 代理匿名与 Basic 认证及 407 拒绝处理")
    fun testHttpProxyConnectAndAuthCompleteSshHandshake() {
        startTestSshServer(enableForwarding = false).use { sshd ->
            FakeHttpProxy(targetPort = sshd.port, requireAuth = false).use { anonProxy ->
                val host = Host(
                    name = "http-anon",
                    protocol = "SSH",
                    host = "127.0.0.1",
                    port = sshd.port,
                    proxy = Proxy(ProxyType.HTTP, "127.0.0.1", anonProxy.address.port, AuthenticationType.No, "", ""),
                )
                val connector = assertNotNull(
                    SshClients.createClientProxyConnector(host, InetSocketAddress("127.0.0.1", sshd.port))
                )
                openProxiedClient(anonProxy.address).use { client ->
                    client.setClientProxyConnector(connector)
                    val session = client.connect("test", "127.0.0.1", sshd.port).verify(Duration.ofSeconds(5)).session
                    session.use { s ->
                        val events = s.waitFor(
                            EnumSet.of(ClientSession.ClientSessionEvent.WAIT_AUTH, ClientSession.ClientSessionEvent.CLOSED),
                            Duration.ofSeconds(5),
                        )
                        assertTrue(ClientSession.ClientSessionEvent.WAIT_AUTH in events)
                        s.addPasswordIdentity("secret")
                        assertTrue(s.auth().verify(Duration.ofSeconds(5)).isSuccess)
                    }
                    assertTrue(anonProxy.connectLatch.await(2, TimeUnit.SECONDS))
                    assertEquals("CONNECT 127.0.0.1:${sshd.port} HTTP/1.1", anonProxy.headers.first())
                }
            }

            FakeHttpProxy(
                targetPort = sshd.port,
                requireAuth = true,
                expectedBasicAuth = "Basic " + Base64.getEncoder().encodeToString("alice:p@ss:123".toByteArray(StandardCharsets.UTF_8)),
            ).use { authProxy ->
                val host = Host(
                    name = "http-basic",
                    protocol = "SSH",
                    host = "127.0.0.1",
                    port = sshd.port,
                    proxy = Proxy(ProxyType.HTTP, "127.0.0.1", authProxy.address.port, AuthenticationType.Password, "alice", "p@ss:123"),
                )
                val connector = assertNotNull(
                    SshClients.createClientProxyConnector(host, InetSocketAddress("remote-only.internal", 2222))
                )
                openProxiedClient(authProxy.address).use { client ->
                    client.setClientProxyConnector(connector)
                    val session = client.connect("test", "127.0.0.1", sshd.port).verify(Duration.ofSeconds(5)).session
                    session.use { s ->
                        val events = s.waitFor(
                            EnumSet.of(ClientSession.ClientSessionEvent.WAIT_AUTH, ClientSession.ClientSessionEvent.CLOSED),
                            Duration.ofSeconds(5),
                        )
                        assertTrue(ClientSession.ClientSessionEvent.WAIT_AUTH in events)
                        s.addPasswordIdentity("secret")
                        assertTrue(s.auth().verify(Duration.ofSeconds(5)).isSuccess)
                    }
                    assertTrue(authProxy.connectLatch.await(2, TimeUnit.SECONDS))
                    assertTrue(authProxy.headers.first().contains("remote-only.internal:2222"))
                }
            }

            FakeHttpProxy(targetPort = sshd.port, requireAuth = true, expectedBasicAuth = "Basic mismatch").use { rejectedProxy ->
                val host = Host(
                    name = "http-reject",
                    protocol = "SSH",
                    host = "127.0.0.1",
                    port = sshd.port,
                    proxy = Proxy(ProxyType.HTTP, "127.0.0.1", rejectedProxy.address.port, AuthenticationType.No, "", ""),
                )
                val connector = assertNotNull(
                    SshClients.createClientProxyConnector(host, InetSocketAddress("127.0.0.1", sshd.port))
                )
                openProxiedClient(rejectedProxy.address).use { client ->
                    client.setClientProxyConnector(connector)
                    val session = client.connect("test", "127.0.0.1", sshd.port).verify(Duration.ofSeconds(5)).session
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
     * 验证未入库临时 `Host`（随机 ID）经真实 `SshClients.openClient` + `SshClients.openSession` 连接时仍能正确读取并经由配置的代理发起 CONNECT 建连。
     */
    @Test
    @DisplayName("SSH 客户端-未入库临时主机连接仍生效 HTTP 代理")
    fun testOpenClientAndOpenSessionRespectProxyForUnsavedHost() {
        startTestSshServer(enableForwarding = false).use { sshd ->
            FakeHttpProxy(
                targetPort = sshd.port,
                requireAuth = true,
                expectedBasicAuth = "Basic " + Base64.getEncoder().encodeToString("alice:p@ss:123".toByteArray(StandardCharsets.UTF_8)),
            ).use { authProxy ->
                val unsavedHost = Host(
                    name = "unsaved-http-proxy",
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
                        port = authProxy.address.port,
                        authenticationType = AuthenticationType.Password,
                        username = "alice",
                        password = "p@ss:123",
                    ),
                )

                SshClients.openClient(unsavedHost).use { client ->
                    client.serverKeyVerifier = AcceptAllServerKeyVerifier.INSTANCE
                    SshClients.openSession(unsavedHost, client).use { session ->
                        assertTrue(session.isOpen)
                        assertTrue(session.isAuthenticated)
                    }
                }

                assertTrue(authProxy.connectLatch.await(2, TimeUnit.SECONDS))
                assertEquals("CONNECT remote-only.internal:2222 HTTP/1.1", authProxy.headers.first())
            }
        }
    }

    /**
     * 验证主机密钥策略禁用 `ssh-mldsa44-ed25519` 后，客户端仍可通过内置公钥认证策略使用 `ssh-mldsa44-ed25519` 用户密钥登录服务端。
     */
    @Test
    @DisplayName("SSH 客户端-禁用主机密钥 ssh-mldsa44-ed25519 后仍支持客户端公钥认证")
    fun testClientPublicKeyAuthSucceedsWithMlDsaWhenHostKeyPolicyDisablesIt() {
        val ed25519HostKeyPair = KeyUtils.generateKeyPair(KeyPairProvider.SSH_ED25519, 256)
        val mldsaClientKeyPair = MlDsa44Ed25519.generateKeyPair()
        val server = SshServer.setUpDefaultServer().apply {
            host = "127.0.0.1"
            port = 0
            keyPairProvider = KeyPairProvider.wrap(ed25519HostKeyPair)
            signatureFactories = SshAlgorithms.pubKeyAuthFactories()
            publickeyAuthenticator = PublickeyAuthenticator { username, key, _ ->
                username == "test" && KeyUtils.compareKeys(key, mldsaClientKeyPair.public)
            }
            forwardingFilter = RejectAllForwardingFilter.INSTANCE
            start()
        }
        server.use { sshd ->
            val hostKeyCatalog = SshAlgorithms.catalog(SshAlgorithmCategory.HostKey)
            val defaultHostPolicy = hostKeyCatalog.defaultPolicy()
            val disabledMlDsaHostKeyPolicy = defaultHostPolicy.copy(
                normal = defaultHostPolicy.normal.filterNot { it == MlDsa44Ed25519.KEY_TYPE },
                disabled = listOf(MlDsa44Ed25519.KEY_TYPE) + defaultHostPolicy.disabled,
            )
            val otherDefaults = SshAlgorithmCategory.entries
                .filter { it != SshAlgorithmCategory.HostKey }
                .associate { category ->
                    category.policyKey to SshAlgorithms.encodePolicy(SshAlgorithms.catalog(category).defaultPolicy())
                }
            val host = Host(
                name = "mldsa-auth-decoupled",
                protocol = "SSH",
                host = "127.0.0.1",
                port = sshd.port,
                username = "test",
                authentication = Authentication.No.copy(type = AuthenticationType.PublicKey),
                options = Options.Default.copy(
                    extras = mapOf(
                        SshAlgorithms.CUSTOMIZED_KEY to "true",
                        SshAlgorithmCategory.HostKey.policyKey to SshAlgorithms.encodePolicy(disabledMlDsaHostKeyPolicy),
                    ) + otherDefaults
                ),
            )
            SshClients.openClient(host).use { client ->
                assertFalse(MlDsa44Ed25519.KEY_TYPE in client.signatureFactories.map { it.name })
                client.serverKeyVerifier = AcceptAllServerKeyVerifier.INSTANCE
                client.keyIdentityProvider = KeyIdentityProvider.wrapKeyPairs(mldsaClientKeyPair)
                CoreModuleProperties.PREFERRED_AUTHS.set(client, "publickey")

                val session = client.connect(host.username, host.host, host.port)
                    .verify(Duration.ofSeconds(5))
                    .session
                session.use { s ->
                    val events = s.waitFor(
                        EnumSet.of(ClientSession.ClientSessionEvent.WAIT_AUTH, ClientSession.ClientSessionEvent.CLOSED),
                        Duration.ofSeconds(5),
                    )
                    assertTrue(ClientSession.ClientSessionEvent.WAIT_AUTH in events)
                    assertTrue(s.auth().verify(Duration.ofSeconds(5)).isSuccess)
                    assertEquals(
                        KeyPairProvider.SSH_ED25519,
                        s.getNegotiatedKexParameter(KexProposalOption.SERVERKEYS),
                    )
                }
            }
        }
    }

    /**
     * 验证客户端公钥认证工厂排除 `ssh-dss`，且服务端仅接受 `ssh-rsa` 时触发签名警告校验并在无窗口 owner 时直接取消会话而不回退密码认证。
     */
    @Test
    @DisplayName("SSH 客户端-排除 ssh-dss 公钥认证且无 owner 时 ssh-rsa 警告安全取消")
    fun testDssExcludedAndRsaWarningCancelsCleanlyWhenOwnerMissing() {
        assertFalse(SshAlgorithmWarningDialog.confirmPublicKeyAuth(null, "srv", "127.0.0.1:22", "ssh-rsa"))

        val ed25519HostKeyPair = KeyUtils.generateKeyPair(KeyPairProvider.SSH_ED25519, 256)
        val dsaClientKeyPair = KeyPairGenerator.getInstance("DSA").apply { initialize(1024) }.generateKeyPair()
        val dsaAuthenticatorCalled = AtomicBoolean(false)
        val dsaServer = SshServer.setUpDefaultServer().apply {
            host = "127.0.0.1"
            port = 0
            keyPairProvider = KeyPairProvider.wrap(ed25519HostKeyPair)
            @Suppress("DEPRECATION")
            signatureFactories = listOf(BuiltinSignatures.ed25519, BuiltinSignatures.dsa)
            publickeyAuthenticator = PublickeyAuthenticator { _, _, _ ->
                dsaAuthenticatorCalled.set(true)
                true
            }
            forwardingFilter = RejectAllForwardingFilter.INSTANCE
            start()
        }
        dsaServer.use { sshd ->
            val host = Host(
                name = "dss-excluded",
                protocol = "SSH",
                host = "127.0.0.1",
                port = sshd.port,
                username = "test",
                authentication = Authentication.No.copy(type = AuthenticationType.PublicKey),
            )
            SshClients.openClient(host).use { client ->
                val pubKeyFactory = client.userAuthFactories.filterIsInstance<UserAuthPublicKeyFactory>().single()
                val pubKeyAlgos = pubKeyFactory.signatureFactories.map { it.name }
                assertFalse("ssh-dss" in pubKeyAlgos)
                assertFalse("ssh-dss-cert-v01@openssh.com" in pubKeyAlgos)

                client.serverKeyVerifier = AcceptAllServerKeyVerifier.INSTANCE
                client.keyIdentityProvider = KeyIdentityProvider.wrapKeyPairs(dsaClientKeyPair)
                CoreModuleProperties.PREFERRED_AUTHS.set(client, "publickey")

                val session = client.connect(host.username, host.host, host.port)
                    .verify(Duration.ofSeconds(5))
                    .session
                session.use { s ->
                    val events = s.waitFor(
                        EnumSet.of(ClientSession.ClientSessionEvent.WAIT_AUTH, ClientSession.ClientSessionEvent.CLOSED),
                        Duration.ofSeconds(5),
                    )
                    assertTrue(ClientSession.ClientSessionEvent.WAIT_AUTH in events)
                    val ex = assertFailsWith<SshException> { s.auth().verify(Duration.ofSeconds(5)) }
                    assertEquals(SshConstants.SSH2_DISCONNECT_NO_MORE_AUTH_METHODS_AVAILABLE, ex.disconnectCode)
                    assertFalse(dsaAuthenticatorCalled.get())
                }
            }
        }

        val passwordFallbackCalled = AtomicBoolean(false)
        val rsaServer = SshServer.setUpDefaultServer().apply {
            host = "127.0.0.1"
            port = 0
            keyPairProvider = KeyPairProvider.wrap(ed25519HostKeyPair)
            signatureFactories = listOf(BuiltinSignatures.ed25519, BuiltinSignatures.rsa)
            publickeyAuthenticator = PublickeyAuthenticator { username, key, _ ->
                username == "test" && KeyUtils.compareKeys(key, hostKeyPair.public)
            }
            passwordAuthenticator = PasswordAuthenticator { _, _, _ ->
                passwordFallbackCalled.set(true)
                true
            }
            forwardingFilter = RejectAllForwardingFilter.INSTANCE
            start()
        }
        rsaServer.use { sshd ->
            val host = Host(
                name = "rsa-warn-cancel",
                protocol = "SSH",
                host = "127.0.0.1",
                port = sshd.port,
                username = "test",
                authentication = Authentication.No.copy(type = AuthenticationType.PublicKey),
            )
            SshClients.openClient(host).use { client ->
                client.serverKeyVerifier = AcceptAllServerKeyVerifier.INSTANCE
                client.keyIdentityProvider = KeyIdentityProvider.wrapKeyPairs(hostKeyPair)
                CoreModuleProperties.PREFERRED_AUTHS.set(client, "publickey,password")

                val session = client.connect(host.username, host.host, host.port)
                    .verify(Duration.ofSeconds(5))
                    .session
                session.use { s ->
                    val events = s.waitFor(
                        EnumSet.of(ClientSession.ClientSessionEvent.WAIT_AUTH, ClientSession.ClientSessionEvent.CLOSED),
                        Duration.ofSeconds(5),
                    )
                    assertTrue(ClientSession.ClientSessionEvent.WAIT_AUTH in events)
                    s.addPasswordIdentity("secret")
                    val ex = assertFailsWith<SshException> { s.auth().verify(Duration.ofSeconds(5)) }
                    assertEquals(I18n.getString("termora.ssh.warning.cancelled"), ex.message)
                    assertEquals(0, ex.disconnectCode)
                    assertTrue(s.isClosing || s.isClosed)
                    assertFalse(passwordFallbackCalled.get())
                }
            }
        }
    }

    private fun startTestSshServer(enableForwarding: Boolean): SshServer {
        return SshServer.setUpDefaultServer().apply {
            host = "127.0.0.1"
            port = 0
            keyPairProvider = KeyPairProvider.wrap(hostKeyPair)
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

    private class FakeHttpProxy(
        private val targetPort: Int,
        private val requireAuth: Boolean = false,
        private val expectedBasicAuth: String = "",
    ) : AutoCloseable {
        private val serverSocket = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
        private val activeSockets = CopyOnWriteArrayList<Socket>()

        @Volatile
        private var closed = false
        val address: InetSocketAddress
            get() = InetSocketAddress(InetAddress.getLoopbackAddress(), serverSocket.localPort)
        val headers = CopyOnWriteArrayList<String>()
        val connectLatch = CountDownLatch(1)

        private val acceptThread = thread(isDaemon = true, name = "fake-http-proxy-accept") {
            while (!closed) {
                val client = try {
                    serverSocket.accept()
                } catch (_: Exception) {
                    break
                }
                activeSockets.add(client)
                thread(isDaemon = true, name = "fake-http-proxy-conn") {
                    handleClient(client)
                }
            }
        }

        private fun handleClient(client: Socket) {
            var upstream: Socket? = null
            try {
                client.tcpNoDelay = true
                val input = client.getInputStream()
                val collected = readHttpHeaders(input)
                headers.addAll(collected)
                connectLatch.countDown()

                val output = client.getOutputStream()
                if (requireAuth) {
                    val authHeader = collected.firstOrNull { it.startsWith("Proxy-Authorization:", ignoreCase = true) }
                        ?.substringAfter(':')
                        ?.trim()
                    if (authHeader != expectedBasicAuth) {
                        output.write("HTTP/1.1 407 Proxy Authentication Required\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                        output.flush()
                        client.close()
                        return
                    }
                }

                val targetSocket = Socket(InetAddress.getLoopbackAddress(), targetPort).apply { tcpNoDelay = true }
                upstream = targetSocket
                activeSockets.add(targetSocket)
                output.write("HTTP/1.1 200 Connection established\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                output.flush()

                val t1 = thread(isDaemon = true) { pump(input, targetSocket.getOutputStream(), client, targetSocket) }
                val t2 = thread(isDaemon = true) { pump(targetSocket.getInputStream(), output, client, targetSocket) }
                t1.join()
                t2.join()
            } catch (_: Exception) {
                runCatching { client.close() }
                runCatching { upstream?.close() }
            }
        }

        private fun readHttpHeaders(input: java.io.InputStream): List<String> {
            val lines = mutableListOf<String>()
            val lineBuffer = java.io.ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b < 0) break
                if (b == '\n'.code) {
                    val raw = lineBuffer.toByteArray()
                    lineBuffer.reset()
                    val len = if (raw.isNotEmpty() && raw.last() == '\r'.code.toByte()) raw.size - 1 else raw.size
                    val line = String(raw, 0, len, StandardCharsets.US_ASCII)
                    if (line.isEmpty()) break
                    lines += line
                } else {
                    lineBuffer.write(b)
                }
            }
            return lines
        }

        private fun pump(input: java.io.InputStream, output: OutputStream, s1: Socket, s2: Socket) {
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
