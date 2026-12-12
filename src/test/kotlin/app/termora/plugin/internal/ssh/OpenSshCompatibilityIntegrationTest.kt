package app.termora.plugin.internal.ssh

import app.termora.Authentication
import app.termora.Host
import app.termora.SSHDFactory
import app.termora.SshdTarget
import app.termora.ssh.SshExtensions
import app.termora.ssh.mldsa.MlDsa44Ed25519
import app.termora.ssh.mldsa.MlDsa44Ed25519PrivateKey
import app.termora.ssh.mldsa.MlDsa44Ed25519PublicKey
import org.apache.sshd.client.keyverifier.AcceptAllServerKeyVerifier
import org.apache.sshd.client.keyverifier.KnownHostsServerKeyVerifier
import org.apache.sshd.client.keyverifier.RejectAllServerKeyVerifier
import org.apache.sshd.common.SshException
import org.apache.sshd.common.config.keys.FilePasswordProvider
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.config.keys.writer.openssh.OpenSSHKeyEncryptionContext
import org.apache.sshd.common.config.keys.writer.openssh.OpenSSHKeyPairResourceWriter
import org.apache.sshd.common.kex.KexProposalOption
import org.apache.sshd.common.keyprovider.FileKeyPairProvider
import org.apache.sshd.common.keyprovider.KeyIdentityProvider
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.core.CoreModuleProperties
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.io.TempDir
import org.testcontainers.containers.GenericContainer
import org.testcontainers.images.builder.Transferable
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPair
import java.security.PublicKey
import java.time.Duration
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class OpenSshCompatibilityIntegrationTest {

    companion object {
        private val targetSupportedKeys = ConcurrentHashMap<SshdTarget, Set<String>>()
    }

    @BeforeEach
    fun setUp() {
        SshExtensions.register()
    }

    /**
     * 面向 `src/test/resources/sshd/{name}/Dockerfile` 全部容器验证默认策略下的最优协商、自定义禁用回退以及 `known_hosts` 校验。
     * 连接前先通过 `ssh -Q key` 与 `sshd -T` 探测各容器能力，并验证入库、严格验签与篡改拒绝完整闭环；支持 `ssh-mldsa44-ed25519` 的版本额外验证禁用后自动回退。
     */
    @TestFactory
    @DisplayName("OpenSSH 兼容-默认算法协商、主机密钥回退与 known_hosts 校验")
    fun testDefaultNegotiationFallbackAndKnownHosts(@TempDir tempDir: Path): List<DynamicTest> = SSHDFactory.dynamicTests { target ->
        val targetDir = Files.createDirectories(tempDir.resolve(target.name))

        SSHDFactory.withContainer(target) { container, defaultHost ->
            val keys = supportedKeys(target, container)
            val supportsMlDsa = MlDsa44Ed25519.KEY_TYPE in keys
            val serverKex = serverKexAlgorithms(container)
            val expectedKex = SshAlgorithms.catalog(SshAlgorithmCategory.KeyExchange).minaDefaults.first {
                it in serverKex
            }
            val expectedHostKey = if (supportsMlDsa) {
                MlDsa44Ed25519.KEY_TYPE
            } else {
                KeyPairProvider.ECDSA_SHA2_NISTP256
            }
            val otherKeyPair = if (supportsMlDsa) {
                MlDsa44Ed25519.generateKeyPair()
            } else {
                KeyUtils.generateKeyPair(KeyPairProvider.ECDSA_SHA2_NISTP256, 256)
            }

            verifyKnownHostsLifecycle(
                host = defaultHost,
                knownHostsFile = targetDir.resolve("known_hosts"),
                tamperedKnownHostsFile = targetDir.resolve("known_hosts_tampered"),
                tamperedPublicKey = otherKeyPair.public,
                expectedHostKey = expectedHostKey,
                expectedKex = expectedKex,
                verifyMlDsaServerKey = supportsMlDsa,
            )

            if (supportsMlDsa) {
                verifyMlDsaHostKeyFallback(defaultHost)
            }
        }
    }

    /**
     * 针对支持 `ssh-mldsa44-ed25519` 的容器仅配置单一抗量子主机密钥启动，验证 512 位 SHA256 指纹与真实容器一致，并完成 `known_hosts` 入库与篡改拦截。
     */
    @TestFactory
    @DisplayName("OpenSSH 兼容-纯 ssh-mldsa44-ed25519 主机密钥指纹与 known_hosts 校验")
    fun testPureMlDsa44Ed25519HostKeyNegotiation(@TempDir tempDir: Path): List<DynamicTest> = SSHDFactory.dynamicTests { target ->
        val supportsMlDsa = MlDsa44Ed25519.KEY_TYPE in supportedKeys(target)
        Assumptions.assumeTrue(supportsMlDsa) { "${target.name} does not support ${MlDsa44Ed25519.KEY_TYPE}" }

        val targetDir = Files.createDirectories(tempDir.resolve("${target.name}-pure"))
        SSHDFactory.withContainer(
            target = target,
            hostKeyTypes = MlDsa44Ed25519.KEY_TYPE,
        ) { container, host ->
            val fpExec = container.execInContainer(
                "ssh-keygen",
                "-lf",
                "/etc/ssh/ssh_host_${MlDsa44Ed25519.KEY_TYPE}_key.pub",
            )
            assertEquals(0, fpExec.exitCode, "ssh-keygen -lf failed: ${fpExec.stderr}")
            val fpTokens = fpExec.stdout.trim().split(Regex("\\s+"))
            assertEquals("512", fpTokens.first())
            val containerFingerprint = fpTokens[1]
            assertTrue(containerFingerprint.startsWith("SHA256:"))

            verifyKnownHostsLifecycle(
                host = host,
                knownHostsFile = targetDir.resolve("pure_known_hosts"),
                tamperedKnownHostsFile = targetDir.resolve("pure_known_hosts_tampered"),
                tamperedPublicKey = MlDsa44Ed25519.generateKeyPair().public,
                expectedHostKey = MlDsa44Ed25519.KEY_TYPE,
                expectedFingerprint = containerFingerprint,
                verifyMlDsaServerKey = true,
            )
        }
    }

    /**
     * 验证仅开启公钥认证时对真实 OpenSSH 的登录能力，以及 Termora 与真实 `ssh-keygen` 生成的明文/口令密钥双向互通。
     * 先测 `ssh-ed25519` 基线登录；若容器支持 `ssh-mldsa44-ed25519`，互测两边生成的明文及加密私钥与 `ssh-keygen -yf/-lf` 校验；旧版容器则验证尝试登录时干净报错拒绝。
     */
    @TestFactory
    @DisplayName("OpenSSH 兼容-公钥认证与 ssh-keygen 双向密钥互通")
    fun testPublicKeyAuthAndBidirectionalKeyInterop(@TempDir tempDir: Path): List<DynamicTest> = SSHDFactory.dynamicTests { target ->
        val targetDir = Files.createDirectories(tempDir.resolve("${target.name}-auth"))

        SSHDFactory.withContainer(
            target = target,
            passwordAccess = false,
        ) { container, host ->
            val supportsMlDsa = MlDsa44Ed25519.KEY_TYPE in supportedKeys(target, container)
            val pubKeyOnlyHost = host.copy(authentication = Authentication.No)

            val edKp = KeyUtils.generateKeyPair(KeyPairProvider.SSH_ED25519, 256)
            val edPubLine = formatPublicKey(edKp.public, "ed25519-${target.name}")

            if (supportsMlDsa) {
                val termoraKp = MlDsa44Ed25519.generateKeyPair()
                val termoraPubLine = formatPublicKey(termoraKp.public, "termora-live")
                installAuthorizedKeys(container, listOf(edPubLine, termoraPubLine))

                verifyPublicKeyAuth(pubKeyOnlyHost, edKp)
                verifyPublicKeyAuth(pubKeyOnlyHost, termoraKp)

                val plainPrivBytes = ByteArrayOutputStream().use { out ->
                    OpenSSHKeyPairResourceWriter.INSTANCE.writePrivateKey(termoraKp, "termora-plain", null, out)
                    out.toByteArray()
                }
                val encPrivBytes = ByteArrayOutputStream().use { out ->
                    val encCtx = OpenSSHKeyEncryptionContext().apply {
                        cipherName = OpenSSHKeyEncryptionContext.AES
                        cipherType = "256"
                        cipherMode = "CTR"
                        password = "secret"
                    }
                    OpenSSHKeyPairResourceWriter.INSTANCE.writePrivateKey(termoraKp, "termora-enc", encCtx, out)
                    out.toByteArray()
                }
                container.copyFileToContainer(Transferable.of(plainPrivBytes, 0b110_000_000), "/tmp/termora_plain")
                container.copyFileToContainer(Transferable.of(encPrivBytes, 0b110_000_000), "/tmp/termora_enc")

                val checkPlainPub = container.execInContainer("ssh-keygen", "-yf", "/tmp/termora_plain")
                assertEquals(0, checkPlainPub.exitCode, checkPlainPub.stderr)
                assertEquals(formatPublicKey(termoraKp.public, "termora-plain"), checkPlainPub.stdout.trim())

                val checkEncPub = container.execInContainer("ssh-keygen", "-yf", "/tmp/termora_enc", "-P", "secret")
                assertEquals(0, checkEncPub.exitCode, checkEncPub.stderr)
                assertEquals(formatPublicKey(termoraKp.public, "termora-enc"), checkEncPub.stdout.trim())

                val checkPlainFp = container.execInContainer("ssh-keygen", "-lf", "/tmp/termora_plain")
                assertEquals(0, checkPlainFp.exitCode, checkPlainFp.stderr)
                assertTrue(checkPlainFp.stdout.trim().startsWith("512 "))
                assertTrue(KeyUtils.getFingerPrint(termoraKp.public) in checkPlainFp.stdout)

                val genPlain = container.execInContainer(
                    "ssh-keygen", "-q", "-t", MlDsa44Ed25519.KEY_TYPE, "-N", "", "-C", "ossh-plain", "-f", "/tmp/ossh_plain",
                )
                assertEquals(0, genPlain.exitCode, genPlain.stderr)

                val genEnc = container.execInContainer(
                    "ssh-keygen", "-q", "-t", MlDsa44Ed25519.KEY_TYPE, "-N", "live-pass", "-C", "ossh-enc", "-f", "/tmp/ossh_enc",
                )
                assertEquals(0, genEnc.exitCode, genEnc.stderr)

                val osshPlainPub = container.execInContainer("cat", "/tmp/ossh_plain.pub").also {
                    assertEquals(0, it.exitCode, it.stderr)
                }.stdout.trim()
                val osshEncPub = container.execInContainer("cat", "/tmp/ossh_enc.pub").also {
                    assertEquals(0, it.exitCode, it.stderr)
                }.stdout.trim()
                installAuthorizedKeys(container, listOf(edPubLine, termoraPubLine, osshPlainPub, osshEncPub))

                val osshPlainPem = container.execInContainer("cat", "/tmp/ossh_plain").also {
                    assertEquals(0, it.exitCode, it.stderr)
                }.stdout
                val osshEncPem = container.execInContainer("cat", "/tmp/ossh_enc").also {
                    assertEquals(0, it.exitCode, it.stderr)
                }.stdout

                val localOsshPlain = targetDir.resolve("ossh_plain")
                val localOsshEnc = targetDir.resolve("ossh_enc")
                Files.writeString(localOsshPlain, osshPlainPem, StandardCharsets.UTF_8)
                Files.writeString(localOsshEnc, osshEncPem, StandardCharsets.UTF_8)

                val loadedPlain = FileKeyPairProvider(localOsshPlain).loadKeys(null).single()
                assertTrue(loadedPlain.public is MlDsa44Ed25519PublicKey)
                assertTrue(loadedPlain.private is MlDsa44Ed25519PrivateKey)
                assertEquals(MlDsa44Ed25519.KEY_TYPE, KeyUtils.getKeyType(loadedPlain.public))
                assertEquals(MlDsa44Ed25519.KEY_SIZE_BITS, KeyUtils.getKeySize(loadedPlain.public))

                val loadedEnc = FileKeyPairProvider(localOsshEnc).apply {
                    passwordFinder = FilePasswordProvider.of("live-pass")
                }.loadKeys(null).single()
                assertTrue(loadedEnc.public is MlDsa44Ed25519PublicKey)
                assertTrue(loadedEnc.private is MlDsa44Ed25519PrivateKey)
                assertEquals(MlDsa44Ed25519.KEY_TYPE, KeyUtils.getKeyType(loadedEnc.private))
                assertEquals(MlDsa44Ed25519.KEY_SIZE_BITS, KeyUtils.getKeySize(loadedEnc.private))

                verifyPublicKeyAuth(pubKeyOnlyHost, loadedPlain)
                verifyPublicKeyAuth(pubKeyOnlyHost, loadedEnc)
            } else {
                installAuthorizedKeys(container, listOf(edPubLine))
                verifyPublicKeyAuth(pubKeyOnlyHost, edKp)

                val mldsaKp = MlDsa44Ed25519.generateKeyPair()
                val clientReject = SshClients.openClient(pubKeyOnlyHost)
                try {
                    clientReject.serverKeyVerifier = AcceptAllServerKeyVerifier.INSTANCE
                    clientReject.keyIdentityProvider = KeyIdentityProvider.wrapKeyPairs(mldsaKp)
                    CoreModuleProperties.PREFERRED_AUTHS.set(clientReject, "publickey")
                    val session = clientReject.connect(pubKeyOnlyHost.username, pubKeyOnlyHost.host, pubKeyOnlyHost.port)
                        .verify(Duration.ofSeconds(10))
                        .session
                    try {
                        assertFailsWith<SshException> {
                            session.auth().verify(Duration.ofSeconds(10))
                        }
                    } finally {
                        session.close(true)
                    }
                } finally {
                    clientReject.close()
                }
            }
        }
    }

    /**
     * 验证 `SshClients.openSession` 对真实 OpenSSH 建连过程的阶段事件上报，以及协商无交集时的失败捕获。
     * 正常连接依次校验 8 个 `ConnectionStage` 完整顺序；随后改用仅启用 `3des-cbc` 的策略重连，确认抛出 `SshException` 并上报带错误信息的 `KeyExchangeFailed`。
     */
    @TestFactory
    @DisplayName("OpenSSH 兼容-建连阶段事件顺序与不兼容加密算法协商失败")
    fun testConnectionStagesAndKeyExchangeFailure(): List<DynamicTest> = SSHDFactory.dynamicTests { target ->
        SSHDFactory.withContainer(target) { _, host ->
            val stages = Collections.synchronizedList(mutableListOf<SshClients.ConnectionStage>())
            val client = SshClients.openClient(host)
            try {
                val session = SshClients.openSession(host, client) { stages.add(it.stage) }
                try {
                    assertTrue(session.isOpen)
                    assertEquals(
                        listOf(
                            SshClients.ConnectionStage.Connecting,
                            SshClients.ConnectionStage.TransportConnected,
                            SshClients.ConnectionStage.ClientAlgorithmsOffered,
                            SshClients.ConnectionStage.ServerIdentified,
                            SshClients.ConnectionStage.ServerAlgorithmsOffered,
                            SshClients.ConnectionStage.AlgorithmsNegotiated,
                            SshClients.ConnectionStage.Authenticating,
                            SshClients.ConnectionStage.Authenticated,
                        ),
                        stages,
                    )
                } finally {
                    session.close(true)
                }
            } finally {
                client.close()
            }

            val cipherCatalog = SshAlgorithms.catalog(SshAlgorithmCategory.Cipher)
            val incompatibleHost = host.copy(
                options = host.options.copy(
                    extras = mapOf(
                        SshAlgorithms.CUSTOMIZED_KEY to "true",
                        SshAlgorithmCategory.Cipher.policyKey to SshAlgorithms.encodePolicy(
                            SshAlgorithmPolicy(
                                normal = listOf("3des-cbc"),
                                disabled = cipherCatalog.available.filter { it != "3des-cbc" },
                            )
                        ),
                    )
                )
            )
            val failureProgress = Collections.synchronizedList(mutableListOf<SshClients.ConnectionProgress>())
            val incompatibleClient = SshClients.openClient(incompatibleHost)
            try {
                assertFailsWith<SshException> {
                    SshClients.openSession(incompatibleHost, incompatibleClient) { failureProgress.add(it) }
                }
            } finally {
                incompatibleClient.close()
            }
            assertEquals(
                1,
                failureProgress.count { it.stage == SshClients.ConnectionStage.ClientAlgorithmsOffered },
            )
            assertEquals(
                1,
                failureProgress.count { it.stage == SshClients.ConnectionStage.ServerAlgorithmsOffered },
            )
            assertEquals(
                1,
                failureProgress.count { it.stage == SshClients.ConnectionStage.KeyExchangeFailed },
            )
            assertNotNull(
                failureProgress.single { it.stage == SshClients.ConnectionStage.KeyExchangeFailed }.error,
            )
        }
    }

    private fun verifyKnownHostsLifecycle(
        host: Host,
        knownHostsFile: Path,
        tamperedKnownHostsFile: Path,
        tamperedPublicKey: PublicKey,
        expectedHostKey: String,
        expectedKex: String? = null,
        expectedFingerprint: String? = null,
        verifyMlDsaServerKey: Boolean = false,
    ) {
        val client1 = SshClients.openClient(host)
        try {
            client1.serverKeyVerifier =
                KnownHostsServerKeyVerifier(AcceptAllServerKeyVerifier.INSTANCE, knownHostsFile)
            val session1 = client1.connect(host.username, host.host, host.port)
                .verify(Duration.ofSeconds(10))
                .session
            try {
                session1.addPasswordIdentity(host.authentication.password)
                assertTrue(session1.auth().verify(Duration.ofSeconds(10)).isSuccess)
                assertEquals(expectedHostKey, session1.getNegotiatedKexParameter(KexProposalOption.SERVERKEYS))
                if (expectedKex != null) {
                    assertEquals(expectedKex, session1.getNegotiatedKexParameter(KexProposalOption.ALGORITHMS))
                }
                if (verifyMlDsaServerKey) {
                    assertTrue(session1.serverKey is MlDsa44Ed25519PublicKey)
                }
                if (expectedFingerprint != null) {
                    assertEquals(expectedFingerprint, KeyUtils.getFingerPrint(session1.serverKey))
                }
                val (exitCode, output) = SshClients.execChannel(session1, "id -un")
                assertEquals(0, exitCode)
                assertEquals("foo", output.trim())
            } finally {
                session1.close(true)
            }
        } finally {
            client1.close()
        }

        assertTrue(Files.exists(knownHostsFile))
        assertTrue(expectedHostKey in Files.readString(knownHostsFile, StandardCharsets.UTF_8))

        val client2 = SshClients.openClient(host)
        try {
            client2.serverKeyVerifier =
                KnownHostsServerKeyVerifier(RejectAllServerKeyVerifier.INSTANCE, knownHostsFile)
            val session2 = client2.connect(host.username, host.host, host.port)
                .verify(Duration.ofSeconds(10))
                .session
            try {
                session2.addPasswordIdentity(host.authentication.password)
                assertTrue(session2.auth().verify(Duration.ofSeconds(10)).isSuccess)
                val (exitCode, output) = SshClients.execChannel(session2, "id -un")
                assertEquals(0, exitCode)
                assertEquals("foo", output.trim())
            } finally {
                session2.close(true)
            }
        } finally {
            client2.close()
        }

        Files.writeString(
            tamperedKnownHostsFile,
            "[${host.host}]:${host.port} ${formatPublicKey(tamperedPublicKey, null)}\n",
            StandardCharsets.UTF_8,
        )
        val clientTampered = SshClients.openClient(host)
        try {
            clientTampered.serverKeyVerifier =
                KnownHostsServerKeyVerifier(RejectAllServerKeyVerifier.INSTANCE, tamperedKnownHostsFile)
            val sessionTampered = clientTampered.connect(host.username, host.host, host.port)
                .verify(Duration.ofSeconds(10))
                .session
            try {
                assertFailsWith<SshException> {
                    sessionTampered.auth().verify(Duration.ofSeconds(10))
                }
            } finally {
                sessionTampered.close(true)
            }
        } finally {
            clientTampered.close()
        }
    }

    private fun verifyMlDsaHostKeyFallback(defaultHost: Host) {
        val hostKeyCatalog = SshAlgorithms.catalog(SshAlgorithmCategory.HostKey)
        val defaultHostPolicy = hostKeyCatalog.defaultPolicy()
        val fallbackPolicy = defaultHostPolicy.copy(
            normal = defaultHostPolicy.normal.filterNot { it == MlDsa44Ed25519.KEY_TYPE },
            disabled = listOf(MlDsa44Ed25519.KEY_TYPE) + defaultHostPolicy.disabled,
        )
        val otherDefaults = SshAlgorithmCategory.entries
            .filter { it != SshAlgorithmCategory.HostKey }
            .associate { category ->
                category.policyKey to SshAlgorithms.encodePolicy(SshAlgorithms.catalog(category).defaultPolicy())
            }
        val fallbackHost = defaultHost.copy(
            options = defaultHost.options.copy(
                extras = mapOf(
                    SshAlgorithms.CUSTOMIZED_KEY to "true",
                    SshAlgorithmCategory.HostKey.policyKey to SshAlgorithms.encodePolicy(fallbackPolicy),
                ) + otherDefaults,
            )
        )
        val fallbackClient = SshClients.openClient(fallbackHost)
        try {
            fallbackClient.serverKeyVerifier = AcceptAllServerKeyVerifier.INSTANCE
            val session = fallbackClient.connect(fallbackHost.username, fallbackHost.host, fallbackHost.port)
                .verify(Duration.ofSeconds(10))
                .session
            try {
                session.addPasswordIdentity(fallbackHost.authentication.password)
                assertTrue(session.auth().verify(Duration.ofSeconds(10)).isSuccess)
                assertEquals(
                    KeyPairProvider.ECDSA_SHA2_NISTP256,
                    session.getNegotiatedKexParameter(KexProposalOption.SERVERKEYS),
                )
                val (exitCode, output) = SshClients.execChannel(session, "id -un")
                assertEquals(0, exitCode)
                assertEquals("foo", output.trim())
            } finally {
                session.close(true)
            }
        } finally {
            fallbackClient.close()
        }
    }

    private fun supportedKeys(target: SshdTarget): Set<String> {
        return targetSupportedKeys[target] ?: SSHDFactory.withContainer(target) { container, _ ->
            supportedKeys(target, container)
        }
    }

    private fun supportedKeys(target: SshdTarget, container: GenericContainer<*>): Set<String> {
        return targetSupportedKeys.computeIfAbsent(target) {
            val result = container.execInContainer("ssh", "-Q", "key")
            assertEquals(0, result.exitCode, "ssh -Q key failed: ${result.stderr}")
            result.stdout.lineSequence()
                .map(String::trim)
                .filter(String::isNotEmpty)
                .toSet()
        }
    }

    private fun serverKexAlgorithms(container: GenericContainer<*>): Set<String> {
        val result = container.execInContainer("sshd", "-T")
        assertEquals(0, result.exitCode, "sshd -T failed: ${result.stderr}")
        val kexLine = result.stdout.lineSequence()
            .firstOrNull { it.startsWith("kexalgorithms ", ignoreCase = true) }
            ?: error("Missing kexalgorithms in sshd -T output")
        return kexLine.substringAfter(' ').split(',')
            .map(String::trim)
            .filter(String::isNotEmpty)
            .toSet()
    }

    private fun verifyPublicKeyAuth(host: Host, keyPair: KeyPair) {
        val client = SshClients.openClient(host)
        try {
            client.serverKeyVerifier = AcceptAllServerKeyVerifier.INSTANCE
            client.keyIdentityProvider = KeyIdentityProvider.wrapKeyPairs(keyPair)
            CoreModuleProperties.PREFERRED_AUTHS.set(client, "publickey")
            val session = client.connect(host.username, host.host, host.port)
                .verify(Duration.ofSeconds(10))
                .session
            try {
                assertTrue(session.auth().verify(Duration.ofSeconds(10)).isSuccess)
                val (exitCode, output) = SshClients.execChannel(session, "id -un")
                assertEquals(0, exitCode)
                assertEquals("foo", output.trim())
            } finally {
                session.close(true)
            }
        } finally {
            client.close()
        }
    }

    private fun installAuthorizedKeys(container: GenericContainer<*>, publicKeys: List<String>) {
        val content = publicKeys.joinToString("\n", postfix = "\n").toByteArray(StandardCharsets.UTF_8)
        container.copyFileToContainer(Transferable.of(content, 0b110_000_000), "/home/foo/.ssh/authorized_keys")
        val chown = container.execInContainer("chown", "foo:foo", "/home/foo/.ssh/authorized_keys")
        assertEquals(0, chown.exitCode, chown.stderr)
    }

    private fun formatPublicKey(publicKey: PublicKey, comment: String?): String {
        val baos = ByteArrayOutputStream()
        OpenSSHKeyPairResourceWriter.INSTANCE.writePublicKey(publicKey, comment, baos)
        return baos.toString(StandardCharsets.UTF_8).trim()
    }
}
