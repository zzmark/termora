package app.termora.ssh.sk

import app.termora.Authentication
import app.termora.AuthenticationType
import app.termora.Host
import app.termora.fido2.Fido2Algorithm
import app.termora.fido2.Fido2Assertion
import app.termora.fido2.Fido2CapabilityStatus
import app.termora.fido2.Fido2Credential
import app.termora.fido2.Fido2EnrollRequest
import app.termora.fido2.Fido2Exception
import app.termora.fido2.Fido2Flags
import app.termora.fido2.Fido2Interaction
import app.termora.fido2.Fido2Operation
import app.termora.fido2.Fido2PermissionGuide
import app.termora.fido2.Fido2ProviderCapabilities
import app.termora.fido2.Fido2Service
import app.termora.fido2.Fido2SignRequest
import app.termora.fido2.Fido2Source
import app.termora.fido2.Fido2UnavailableReason
import app.termora.fido2.provider.AbstractFido2Provider
import app.termora.keymgr.OhKeyPair
import app.termora.keymgr.OhKeyPairKeyPairProvider
import app.termora.plugin.internal.ssh.SshClients
import app.termora.ssh.SshExtensions
import org.apache.sshd.client.keyverifier.AcceptAllServerKeyVerifier
import org.apache.sshd.common.AttributeRepository
import org.apache.sshd.common.config.keys.AuthorizedKeyEntry
import org.apache.sshd.common.config.keys.FilePasswordProvider
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.config.keys.PublicKeyEntryResolver
import org.apache.sshd.common.config.keys.u2f.SkED25519PublicKey
import org.apache.sshd.common.config.keys.u2f.SkEcdsaPublicKey
import org.apache.sshd.common.config.keys.writer.openssh.OpenSSHKeyEncryptionContext
import org.apache.sshd.common.config.keys.writer.openssh.OpenSSHKeyPairResourceWriter
import org.apache.sshd.common.keyprovider.FileKeyPairProvider
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.common.session.Session
import org.apache.sshd.common.session.SessionListener
import org.apache.sshd.common.signature.SignatureSkECDSA
import org.apache.sshd.common.signature.SignatureSkED25519
import org.apache.sshd.common.util.buffer.ByteArrayBuffer
import org.apache.sshd.common.util.io.der.DERParser
import org.apache.sshd.common.util.security.SecurityUtils
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.pubkey.PublickeyAuthenticator
import org.apache.sshd.server.forward.RejectAllForwardingFilter
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.lang.reflect.Proxy
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.InvalidKeyException
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SshSkTest {

    companion object {
        @JvmStatic
        @BeforeAll
        fun registerExtensions() {
            SshExtensions.register()
        }

        private fun generateEd25519KeyPair(): KeyPair {
            return SecurityUtils.getKeyPairGenerator(SecurityUtils.EDDSA).generateKeyPair()
        }

        private fun generateNistP256KeyPair(): KeyPair {
            return KeyPairGenerator.getInstance("EC").apply {
                initialize(ECGenParameterSpec("secp256r1"))
            }.generateKeyPair()
        }

        private fun generateRsaHostKey(): KeyPair {
            return KeyPairGenerator.getInstance("RSA").apply {
                initialize(2048)
            }.generateKeyPair()
        }

        private fun buildSkSignedPayload(appName: String, flags: Byte, counter: Long, rawMessage: ByteArray): ByteArray {
            val sha256 = MessageDigest.getInstance("SHA-256")
            val appHash = sha256.digest(appName.toByteArray(StandardCharsets.UTF_8))
            sha256.reset()
            val msgHash = sha256.digest(rawMessage)
            return ByteArrayBuffer().apply {
                putRawBytes(appHash)
                putByte(flags)
                putUInt(counter)
                putRawBytes(msgHash)
            }.compactData
        }

        private fun bigIntToFixed32(value: BigInteger): ByteArray {
            val raw = value.toByteArray()
            val out = ByteArray(32)
            val srcPos = if (raw.size > 32) raw.size - 32 else 0
            val copyLen = minOf(raw.size, 32)
            System.arraycopy(raw, srcPos, out, 32 - copyLen, copyLen)
            return out
        }

        private fun derEcdsaToP1363(der: ByteArray): ByteArray {
            DERParser(ByteArrayInputStream(der)).use { parser ->
                val tag = parser.read()
                require(tag == 0x30) { "Expected DER SEQUENCE" }
                parser.readLength()
                val r = parser.readBigInteger()
                val s = parser.readBigInteger()
                return bigIntToFixed32(r) + bigIntToFixed32(s)
            }
        }

        private fun encryptionContext(passphrase: String): OpenSSHKeyEncryptionContext {
            return OpenSSHKeyEncryptionContext().apply {
                cipherName = OpenSSHKeyEncryptionContext.AES
                cipherType = "256"
                cipherMode = "CTR"
                password = passphrase
            }
        }

        private fun createSessionProxy(attributes: MutableMap<AttributeRepository.AttributeKey<*>, Any?>): Session {
            return Proxy.newProxyInstance(
                Session::class.java.classLoader,
                arrayOf(Session::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "getAttribute" -> attributes[args[0] as AttributeRepository.AttributeKey<*>]
                    "setAttribute" -> {
                        val key = args[0] as AttributeRepository.AttributeKey<*>
                        val prev = attributes[key]
                        attributes[key] = args[1]
                        prev
                    }

                    "removeAttribute" -> attributes.remove(args[0] as AttributeRepository.AttributeKey<*>)
                    "getFactoryManager" -> null
                    "toString" -> "TestSkSessionProxy"
                    "hashCode" -> System.identityHashCode(attributes)
                    "equals" -> false
                    else -> throw UnsupportedOperationException("Unexpected method: ${method.name}")
                }
            } as Session
        }
    }

    /**
     * 使用真实 Ed25519 / ECDSA P-256 密钥按 OpenSSH `PROTOCOL.u2f` 计算真实 FIDO2 断言签名的测试 Provider。
     */
    private class CryptoFakeFido2Provider(
        source: Fido2Source = Fido2Source.EXTERNAL_USB,
        private val signingKeysByHandle: Map<String, KeyPair>,
        private val counterStart: Long = 100L,
        private val assertionFlags: Byte = (Fido2Flags.USER_PRESENCE.toInt() or Fido2Flags.USER_VERIFICATION.toInt()).toByte(),
    ) : AbstractFido2Provider(source = source, usesSystemDialog = true) {

        private val counter = AtomicLong(counterStart)
        val receivedMessages: MutableList<ByteArray> = Collections.synchronizedList(mutableListOf())

        override fun checkOsVersionGate(): Fido2CapabilityStatus = Fido2CapabilityStatus.available("test-os")

        override fun probeRuntimeCapabilities(): Fido2ProviderCapabilities {
            val ok = Fido2CapabilityStatus.available("fake-crypto-fido2")
            return Fido2ProviderCapabilities(
                source = source,
                usesSystemDialog = true,
                available = true,
                status = ok,
                supportedAlgorithms = setOf(Fido2Algorithm.ED25519, Fido2Algorithm.ECDSA_P256),
                operations = Fido2Operation.entries.associateWith { ok },
                supportsResidentOption = true,
                supportsVerifyRequiredOption = true,
                supportsNoTouchOption = false,
                apiDetail = "fake-crypto-fido2",
            )
        }

        override fun doEnroll(
            request: Fido2EnrollRequest,
            interaction: Fido2Interaction,
            cancelContext: CancelContext,
        ): Fido2Credential {
            throw UnsupportedOperationException("Not used in signing tests")
        }

        override fun doSign(
            request: Fido2SignRequest,
            interaction: Fido2Interaction,
            cancelContext: CancelContext,
        ): Fido2Assertion {
            receivedMessages.add(request.message.copyOf())
            val handleKey = request.credential.keyHandle.joinToString(",")
            val delegateKeyPair = signingKeysByHandle[handleKey]
                ?: error("Unknown key handle in fake provider")
            val sigCounter = counter.getAndIncrement()
            val payload = buildSkSignedPayload(
                appName = request.credential.application,
                flags = assertionFlags,
                counter = sigCounter,
                rawMessage = request.message,
            )

            val rawSig = when (request.credential.algorithm) {
                Fido2Algorithm.ED25519 -> {
                    val signer = SecurityUtils.getEDDSASigner()
                    signer.initSigner(null, delegateKeyPair.private)
                    signer.update(null, payload)
                    signer.sign(null)
                }

                Fido2Algorithm.ECDSA_P256 -> {
                    val signer = Signature.getInstance("SHA256withECDSA")
                    signer.initSign(delegateKeyPair.private)
                    signer.update(payload)
                    derEcdsaToP1363(signer.sign())
                }
            }

            return Fido2Assertion(
                signatureRaw = rawSig,
                flags = assertionFlags,
                counter = sigCounter,
            )
        }

        override fun doListResident(
            application: String,
            interaction: Fido2Interaction,
            cancelContext: CancelContext,
        ): List<Fido2Credential> = emptyList()
    }

    /**
     * 验证 `KeyUtils.getKeyType` 与 `KeyUtils.getKeySize` 精确识别两种 SK 私钥/公钥与 `KeyPair`，
     * 且不把未知私钥误匹配到 SK 解码器。
     */
    @Test
    @DisplayName("SSH-SK-KeyUtils 精确识别 SK 密钥类型与位数且不误匹配未知私钥")
    fun testKeyUtilsTypeSizeAndCredentialConversion() {
        val edDelegate = generateEd25519KeyPair()
        val edCred = Fido2Credential(
            algorithm = Fido2Algorithm.ED25519,
            application = "ssh:",
            flags = Fido2Flags.USER_PRESENCE,
            keyHandle = byteArrayOf(1, 2, 3, 4, 5),
            publicKeyRaw = SshSkKeys.encodeRawEd25519PublicKey(edDelegate.public),
            source = Fido2Source.EXTERNAL_USB,
        )
        val edKp = SshSkKeys.credentialToKeyPair(edCred)
        val edPrv = assertIs<SshSkEd25519PrivateKey>(edKp.private)
        val edPub = assertIs<SkED25519PublicKey>(edKp.public)

        assertEquals(SshSkKeys.KEY_TYPE_ED25519_SK, KeyUtils.getKeyType(edPrv))
        assertEquals(SshSkKeys.KEY_TYPE_ED25519_SK, KeyUtils.getKeyType(edPub))
        assertEquals(SshSkKeys.KEY_TYPE_ED25519_SK, KeyUtils.getKeyType(edKp))
        assertEquals(SshSkKeys.KEY_SIZE_BITS, KeyUtils.getKeySize(edPrv))
        assertEquals(SshSkKeys.KEY_SIZE_BITS, KeyUtils.getKeySize(edPub))
        assertNotNull(KeyUtils.getPublicKeyEntryDecoder(edKp))
        assertEquals(edCred, edPrv.toFido2Credential())

        val ecDelegate = generateNistP256KeyPair()
        val ecCred = Fido2Credential(
            algorithm = Fido2Algorithm.ECDSA_P256,
            application = "ssh:work",
            flags = (Fido2Flags.USER_PRESENCE.toInt() or Fido2Flags.USER_VERIFICATION.toInt()).toByte(),
            keyHandle = byteArrayOf(10, 20, 30, 40),
            publicKeyRaw = SshSkKeys.encodeRawNistP256PublicKey(ecDelegate.public as ECPublicKey),
            source = Fido2Source.WINDOWS_HELLO,
        )
        val ecKp = SshSkKeys.credentialToKeyPair(ecCred)
        val ecPrv = assertIs<SshSkEcdsaPrivateKey>(ecKp.private)
        val ecPub = assertIs<SkEcdsaPublicKey>(ecKp.public)

        assertEquals(SshSkKeys.KEY_TYPE_ECDSA_SK, KeyUtils.getKeyType(ecPrv))
        assertEquals(SshSkKeys.KEY_TYPE_ECDSA_SK, KeyUtils.getKeyType(ecPub))
        assertEquals(SshSkKeys.KEY_TYPE_ECDSA_SK, KeyUtils.getKeyType(ecKp))
        assertEquals(SshSkKeys.KEY_SIZE_BITS, KeyUtils.getKeySize(ecPrv))
        assertEquals(SshSkKeys.KEY_SIZE_BITS, KeyUtils.getKeySize(ecPub))
        assertNotNull(KeyUtils.getPublicKeyEntryDecoder(ecKp))
        assertEquals(ecCred, ecPrv.toFido2Credential())

        // 混搭公私钥必须被识别为不匹配
        assertNull(KeyUtils.getPublicKeyEntryDecoder(KeyPair(edPub, ecPrv)))

        // 未知私钥仍应返回 null
        val unknownPrivate = object : PrivateKey {
            override fun getAlgorithm(): String = "UNKNOWN"
            override fun getFormat(): String? = null
            override fun getEncoded(): ByteArray? = null
        }
        assertNull(KeyUtils.getKeyType(unknownPrivate))
        assertEquals(-1, KeyUtils.getKeySize(unknownPrivate))
    }

    /**
     * 验证 `sk-ssh-ed25519@openssh.com` 与 `sk-ecdsa-sha2-nistp256@openssh.com` 的
     * OpenSSH `openssh-key-v1` 明文与 bcrypt 加密读写往返及 `.pub` 公钥解析均完全无损。
     */
    @Test
    @DisplayName("SSH-SK-OpenSSH 明文与加密私钥及公钥文件往返编解码无损")
    fun testOpenSshPlainAndEncryptedRoundTrip(@TempDir tempDir: Path) {
        val edDelegate = generateEd25519KeyPair()
        val edPub = SkED25519PublicKey("ssh:ed-app", false, false, edDelegate.public)
        val edHandle = ByteArray(64) { (it * 7 + 3).toByte() }
        val edReserved = byteArrayOf(0x11, 0x22)
        val edFlags = (Fido2Flags.USER_PRESENCE.toInt() or Fido2Flags.RESIDENT_KEY.toInt()).toByte()
        val edKp = KeyPair(
            edPub,
            SshSkEd25519PrivateKey("ssh:ed-app", edFlags, edHandle, Fido2Source.EXTERNAL_USB, edPub, edReserved),
        )

        val ecDelegate = generateNistP256KeyPair()
        val ecPub = SkEcdsaPublicKey("ssh:ec-app", false, false, ecDelegate.public as ECPublicKey)
        val ecHandle = ByteArray(48) { (it * 5 + 9).toByte() }
        val ecFlags = (Fido2Flags.USER_PRESENCE.toInt() or Fido2Flags.USER_VERIFICATION.toInt()).toByte()
        val ecKp = KeyPair(
            ecPub,
            SshSkEcdsaPrivateKey("ssh:ec-app", ecFlags, ecHandle, Fido2Source.EXTERNAL_USB, ecPub),
        )

        val enc = encryptionContext("sk-passphrase-123")
        val cases = listOf(
            Triple("id_ed25519_sk_plain", edKp, null),
            Triple("id_ed25519_sk_enc", edKp, enc),
            Triple("id_ecdsa_sk_plain", ecKp, null),
            Triple("id_ecdsa_sk_enc", ecKp, enc),
        )

        for ((name, originalKp, encryption) in cases) {
            val file = tempDir.resolve(name)
            Files.newOutputStream(file).use { out ->
                OpenSSHKeyPairResourceWriter.INSTANCE.writePrivateKey(originalKp, "comment-$name", encryption, out)
            }
            val provider = FileKeyPairProvider(file)
            if (encryption != null) {
                provider.passwordFinder = FilePasswordProvider.of(encryption.password)
            }
            val loaded = provider.loadKeys(null).toList().single()
            assertTrue(KeyUtils.compareKeys(originalKp.public, loaded.public))
            assertEquals(originalKp.private, loaded.private)

            // 验证 .pub 输出可被 OpenSSH AuthorizedKeyEntry 重新解析
            val pubLine = ByteArrayOutputStream().use { out ->
                OpenSSHKeyPairResourceWriter.INSTANCE.writePublicKey(loaded.public, name, out)
                out.toString(StandardCharsets.UTF_8)
            }
            assertTrue(pubLine.startsWith(KeyUtils.getKeyType(loaded.public)!! + " "))
            val entry = AuthorizedKeyEntry.parseAuthorizedKeyEntry(pubLine)
            val parsedPub = entry.resolvePublicKey(null, PublicKeyEntryResolver.IGNORING)
            assertTrue(KeyUtils.compareKeys(loaded.public, parsedPub))
        }
    }

    /**
     * 验证 `OhKeyPair` 与 `OhKeyPairKeyPairProvider` 对 `ED25519-SK` 和 `ECDSA-SK` 的序列化与还原，
     * 完整保留 `Fido2Source`（含 `WINDOWS_HELLO` / `MAC_SECURE_ENCLAVE`）、`application`、`flags` 与 `keyHandle`。
     */
    @Test
    @DisplayName("SSH-SK-OhKeyPair 持久化编解码完整保留来源、应用标识与标志位")
    fun testOhKeyPairRoundTripAndMetadataInspection() {
        val edDelegate = generateEd25519KeyPair()
        val edCred = Fido2Credential(
            algorithm = Fido2Algorithm.ED25519,
            application = "ssh:prod",
            flags = (Fido2Flags.USER_PRESENCE.toInt() or Fido2Flags.USER_VERIFICATION.toInt()).toByte(),
            keyHandle = byteArrayOf(9, 8, 7, 6),
            publicKeyRaw = SshSkKeys.encodeRawEd25519PublicKey(edDelegate.public),
            source = Fido2Source.EXTERNAL_USB,
        )
        val edOh = SshSkKeys.encodeOhKeyPair(edCred, name = "yubikey-ed", remark = "usb")
        assertEquals(OhKeyPair.TYPE_ED25519_SK, edOh.type)
        assertEquals(256, edOh.length)
        assertTrue(edOh.publicKey.isNotBlank())
        assertTrue(edOh.privateKey.isNotBlank())

        val edRestored = OhKeyPairKeyPairProvider.generateKeyPair(edOh)
        assertEquals(SshSkKeys.credentialToKeyPair(edCred).private, edRestored.private)
        assertTrue(KeyUtils.compareKeys(SshSkKeys.credentialToKeyPair(edCred).public, edRestored.public))

        val edMeta = assertNotNull(SshSkKeys.inspectMetadata(edOh))
        assertEquals(Fido2Source.EXTERNAL_USB, edMeta.source)
        assertEquals("ssh:prod", edMeta.application)
        assertTrue(edMeta.userPresenceRequired)
        assertTrue(edMeta.userVerificationRequired)
        assertFalse(edMeta.residentKey)

        val ecDelegate = generateNistP256KeyPair()
        val ecCred = Fido2Credential(
            algorithm = Fido2Algorithm.ECDSA_P256,
            application = "ssh:win-hello",
            flags = (Fido2Flags.USER_PRESENCE.toInt() or Fido2Flags.RESIDENT_KEY.toInt()).toByte(),
            keyHandle = byteArrayOf(1, 3, 5, 7, 9),
            publicKeyRaw = SshSkKeys.encodeRawNistP256PublicKey(ecDelegate.public as ECPublicKey),
            source = Fido2Source.WINDOWS_HELLO,
        )
        val ecOh = SshSkKeys.encodeOhKeyPair(ecCred, name = "hello-ec", remark = "tpm")
        assertEquals(OhKeyPair.TYPE_ECDSA_SK, ecOh.type)
        val ecRestored = OhKeyPairKeyPairProvider.generateKeyPair(ecOh)
        val ecPrv = assertIs<SshSkEcdsaPrivateKey>(ecRestored.private)
        assertEquals(Fido2Source.WINDOWS_HELLO, ecPrv.source)

        val ecMeta = assertNotNull(SshSkKeys.inspectMetadata(ecOh))
        assertEquals(Fido2Source.WINDOWS_HELLO, ecMeta.source)
        assertEquals("ssh:win-hello", ecMeta.application)
        assertTrue(ecMeta.residentKey)

        // 损坏或类型不匹配的序列化句柄必须报错
        assertFailsWith<InvalidKeyException> {
            SshSkKeys.decodePrivateKey(ByteArrayBuffer().apply {
                putString("bad-magic")
                putString(SshSkKeys.KEY_TYPE_ED25519_SK)
                putString(Fido2Source.EXTERNAL_USB.name)
                putString("ssh:")
                putByte(1)
                putBytes(byteArrayOf(1))
                putBytes(byteArrayOf())
                putBytes(byteArrayOf(1))
            }.compactData)
        }
        assertFailsWith<InvalidKeyException> {
            SshSkKeys.decodeKeyPair(edOh.copy(type = OhKeyPair.TYPE_ECDSA_SK))
        }
    }

    /**
     * 验证 `SshSkDisplay` 的门禁不可用原因判定（含算法不支持与平台门禁失败）以及权限引导异常格式化。
     */
    @Test
    @DisplayName("SSH-SK-展示辅助准确反映门禁原因、算法限制与权限引导步骤")
    fun testSshSkDisplayGateReasonsAndPermissionGuideFormatting() {
        val ok = Fido2CapabilityStatus.available("webauthn.dll v4")
        val noResident = Fido2CapabilityStatus.unavailable(
            Fido2UnavailableReason.UNSUPPORTED_BY_PLATFORM,
            "Windows webauthn.dll does not expose resident key listing",
        )
        val winHelloCaps = Fido2ProviderCapabilities(
            source = Fido2Source.WINDOWS_HELLO,
            usesSystemDialog = true,
            available = true,
            status = ok,
            supportedAlgorithms = setOf(Fido2Algorithm.ECDSA_P256),
            operations = mapOf(
                Fido2Operation.ENROLL to ok,
                Fido2Operation.SIGN to ok,
                Fido2Operation.LIST_RESIDENT to noResident,
            ),
            supportsResidentOption = true,
            supportsVerifyRequiredOption = true,
            supportsNoTouchOption = false,
            apiDetail = "webauthn.dll v4",
        )

        assertNull(SshSkDisplay.enrollUnavailableReason(winHelloCaps, Fido2Algorithm.ECDSA_P256))
        val ed25519Reason = assertNotNull(SshSkDisplay.enrollUnavailableReason(winHelloCaps, Fido2Algorithm.ED25519))
        assertTrue(ed25519Reason.contains("ED25519-SK"))

        val osTooLowStatus = Fido2CapabilityStatus.unavailable(
            Fido2UnavailableReason.OS_VERSION_TOO_LOW,
            "Requires Windows 11 22H2+",
        )
        val unavailableCaps = winHelloCaps.copy(
            available = false,
            status = osTooLowStatus,
            supportedAlgorithms = emptySet(),
            operations = Fido2Operation.entries.associateWith { osTooLowStatus },
        )
        val gateReason = assertNotNull(SshSkDisplay.enrollUnavailableReason(unavailableCaps, Fido2Algorithm.ECDSA_P256))
        assertTrue(gateReason.contains("Windows 11 22H2+"))

        val permError = Fido2Exception.PermissionDenied(
            guide = Fido2PermissionGuide(
                source = Fido2Source.EXTERNAL_USB,
                title = "udev required",
                summary = "Missing hidraw permissions",
                steps = listOf("Add 70-u2f.rules", "Replug security key"),
            ),
            message = "EACCES",
        )
        val formatted = SshSkDisplay.formatException(permError)
        assertTrue(formatted.contains("Missing hidraw permissions"))
        assertTrue(formatted.contains("1. Add 70-u2f.rules"))
        assertTrue(formatted.contains("2. Replug security key"))
    }

    /**
     * 验证 `SshSkSignatures` 客户端签名工厂对 Ed25519-SK 与 ECDSA-SK 均传入原始未哈希消息、
     * 触发 `SK_SIGNING_REPORTER`，且输出的签名体按 `putString(algo) + putRawBytes(sig)` 拼装后
     * 可通过 MINA SSHD 的 `SignatureSkED25519` / `SignatureSkECDSA` 验签。
     */
    @Test
    @DisplayName("SSH-SK-客户端签名工厂传入原始未哈希载荷并通过 MINA SK 验签")
    fun testClientSignatureFactorySignAndVerifyRoundTrip() {
        val edDelegate = generateEd25519KeyPair()
        val edHandle = byteArrayOf(11, 22, 33, 44)
        val edCred = Fido2Credential(
            algorithm = Fido2Algorithm.ED25519,
            application = "ssh:",
            flags = Fido2Flags.USER_PRESENCE,
            keyHandle = edHandle,
            publicKeyRaw = SshSkKeys.encodeRawEd25519PublicKey(edDelegate.public),
            source = Fido2Source.EXTERNAL_USB,
        )
        val edKp = SshSkKeys.credentialToKeyPair(edCred)

        val ecDelegate = generateNistP256KeyPair()
        val ecHandle = byteArrayOf(55, 66, 77, 88)
        val ecCred = Fido2Credential(
            algorithm = Fido2Algorithm.ECDSA_P256,
            application = "ssh:corp",
            flags = (Fido2Flags.USER_PRESENCE.toInt() or Fido2Flags.USER_VERIFICATION.toInt()).toByte(),
            keyHandle = ecHandle,
            publicKeyRaw = SshSkKeys.encodeRawNistP256PublicKey(ecDelegate.public as ECPublicKey),
            source = Fido2Source.EXTERNAL_USB,
        )
        val ecKp = SshSkKeys.credentialToKeyPair(ecCred)

        val fakeProvider = CryptoFakeFido2Provider(
            signingKeysByHandle = mapOf(
                edHandle.joinToString(",") to edDelegate,
                ecHandle.joinToString(",") to ecDelegate,
            ),
            counterStart = 0x80001234L, // 覆盖大于 Int.MAX_VALUE 的无符号 32 位 counter
        )
        val fakeService = Fido2Service(listOf(fakeProvider))

        val statuses = mutableListOf<String>()
        val session = createSessionProxy(
            mutableMapOf(
                SshSkSignatures.FIDO2_SERVICE_OVERRIDE to fakeService,
                SshSkSignatures.SK_SIGNING_REPORTER to { msg: String -> statuses.add(msg) },
            )
        )

        // 1. Ed25519-SK
        val edChallenge = "ed25519-sk-raw-verification-data".toByteArray(StandardCharsets.UTF_8)
        val edSigner = assertNotNull(SshSkSignatures.clientSignatureFactory(SshSkKeys.KEY_TYPE_ED25519_SK)).create()
        edSigner.initSigner(session, edKp.private)
        edSigner.update(session, edChallenge, 0, 10)
        edSigner.update(session, edChallenge, 10, edChallenge.size - 10)
        val edSigBytes = edSigner.sign(session)

        assertContentEquals(edChallenge, fakeProvider.receivedMessages[0])
        val edWireSig = ByteArrayBuffer().apply {
            putString(SshSkKeys.KEY_TYPE_ED25519_SK)
            putRawBytes(edSigBytes)
        }.compactData

        val minaEdVerifier = SignatureSkED25519()
        minaEdVerifier.initVerifier(null, edKp.public)
        minaEdVerifier.update(null, edChallenge)
        assertTrue(minaEdVerifier.verify(null, edWireSig))

        // 验证 SshSkSignatures 的 verifier 委托同样有效
        val skEdVerifier = SshSkSignatures.ED25519_SK_FACTORY.create()
        skEdVerifier.initVerifier(null, edKp.public)
        skEdVerifier.update(null, edChallenge)
        assertTrue(skEdVerifier.verify(null, edWireSig))

        // 2. ECDSA-SK
        val ecChallenge = "ecdsa-sk-raw-verification-data".toByteArray(StandardCharsets.UTF_8)
        val ecSigner = assertNotNull(SshSkSignatures.clientSignatureFactory(SshSkKeys.KEY_TYPE_ECDSA_SK)).create()
        ecSigner.initSigner(session, ecKp.private)
        ecSigner.update(session, ecChallenge)
        val ecSigBytes = ecSigner.sign(session)

        assertContentEquals(ecChallenge, fakeProvider.receivedMessages[1])
        val ecWireSig = ByteArrayBuffer().apply {
            putString(SshSkKeys.KEY_TYPE_ECDSA_SK)
            putRawBytes(ecSigBytes)
        }.compactData

        val minaEcVerifier = SignatureSkECDSA()
        minaEcVerifier.initVerifier(null, ecKp.public)
        minaEcVerifier.update(null, ecChallenge)
        assertTrue(minaEcVerifier.verify(null, ecWireSig))

        assertEquals(2, statuses.size)
        assertTrue(statuses.all { it.isNotBlank() })
    }

    /**
     * 端到端验证通过 `SshClients.openClient` + `SshClients.openSession` 连接真实嵌入式 MINA SSHD 服务端时，
     * 使用 `SshSkEd25519PrivateKey` 与 `SshSkEcdsaPrivateKey` 完成公钥认证，
     * 在 `Authenticating` 与 `Authenticated` 之间触发 `ConnectionStage.SecurityKeySigning`，
     * 并在认证结束后清理会话回调属性。
     */
    @Test
    @DisplayName("SSH-SK 端到端-Ed25519-SK 与 ECDSA-SK 公钥认证通过并上报 SecurityKeySigning 阶段")
    fun testEndToEndEmbeddedServerPublicKeyAuthForBothSkTypes() {
        val edDelegate = generateEd25519KeyPair()
        val edHandle = byteArrayOf(1, 2, 3, 4)
        val edCred = Fido2Credential(
            algorithm = Fido2Algorithm.ED25519,
            application = "ssh:",
            flags = Fido2Flags.USER_PRESENCE,
            keyHandle = edHandle,
            publicKeyRaw = SshSkKeys.encodeRawEd25519PublicKey(edDelegate.public),
            source = Fido2Source.EXTERNAL_USB,
        )
        val edKp = SshSkKeys.credentialToKeyPair(edCred)

        val ecDelegate = generateNistP256KeyPair()
        val ecHandle = byteArrayOf(5, 6, 7, 8)
        val ecCred = Fido2Credential(
            algorithm = Fido2Algorithm.ECDSA_P256,
            application = "ssh:e2e",
            flags = (Fido2Flags.USER_PRESENCE.toInt() or Fido2Flags.USER_VERIFICATION.toInt()).toByte(),
            keyHandle = ecHandle,
            publicKeyRaw = SshSkKeys.encodeRawNistP256PublicKey(ecDelegate.public as ECPublicKey),
            source = Fido2Source.EXTERNAL_USB,
        )
        val ecKp = SshSkKeys.credentialToKeyPair(ecCred)

        val fakeProvider = CryptoFakeFido2Provider(
            signingKeysByHandle = mapOf(
                edHandle.joinToString(",") to edDelegate,
                ecHandle.joinToString(",") to ecDelegate,
            ),
        )
        val fakeService = Fido2Service(listOf(fakeProvider))

        val server = SshServer.setUpDefaultServer().apply {
            host = "127.0.0.1"
            port = 0
            keyPairProvider = KeyPairProvider.wrap(generateRsaHostKey())
            forwardingFilter = RejectAllForwardingFilter.INSTANCE
            publickeyAuthenticator = PublickeyAuthenticator { username, key, _ ->
                username == "fido-user" && (
                    KeyUtils.compareKeys(edKp.public, key) ||
                        KeyUtils.compareKeys(ecKp.public, key)
                    )
            }
            start()
        }

        try {
            for (kp in listOf(edKp, ecKp)) {
                val host = Host(
                    name = "sk-e2e-${KeyUtils.getKeyType(kp)}",
                    protocol = "SSH",
                    host = "127.0.0.1",
                    port = server.port,
                    username = "fido-user",
                    // 跳过 OhKeyPairKeyPairProvider 数据库查询，改为在 client 上直接注入测试 KeyPair
                    authentication = Authentication.No.copy(type = AuthenticationType.No),
                )
                val stages = Collections.synchronizedList(mutableListOf<SshClients.ConnectionStage>())
                val client = SshClients.openClient(host).apply {
                    serverKeyVerifier = AcceptAllServerKeyVerifier.INSTANCE
                    keyIdentityProvider = KeyPairProvider.wrap(kp)
                    addSessionListener(object : SessionListener {
                        override fun sessionCreated(session: Session) {
                            session.setAttribute(SshSkSignatures.FIDO2_SERVICE_OVERRIDE, fakeService)
                        }
                    })
                }
                try {
                    val session = SshClients.openSession(host, client) { stages.add(it.stage) }
                    try {
                        assertTrue(session.isAuthenticated)
                        val authIdx = stages.indexOf(SshClients.ConnectionStage.Authenticating)
                        val skIdx = stages.indexOf(SshClients.ConnectionStage.SecurityKeySigning)
                        val authedIdx = stages.indexOf(SshClients.ConnectionStage.Authenticated)
                        assertTrue(authIdx >= 0, "Expected Authenticating in $stages")
                        assertTrue(skIdx > authIdx, "Expected SecurityKeySigning after Authenticating in $stages")
                        assertTrue(authedIdx > skIdx, "Expected Authenticated after SecurityKeySigning in $stages")
                        assertNull(session.getAttribute(SshSkSignatures.SK_SIGNING_REPORTER))
                    } finally {
                        session.close(true)
                    }
                } finally {
                    client.close()
                }
            }
        } finally {
            server.stop(true)
        }
    }
}
