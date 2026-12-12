package app.termora.keymgr

import app.termora.fido2.Fido2Algorithm
import app.termora.fido2.Fido2Credential
import app.termora.fido2.Fido2Flags
import app.termora.fido2.Fido2Source
import app.termora.ssh.SshExtensions
import app.termora.ssh.mldsa.MlDsa44Ed25519
import app.termora.ssh.sk.SshSkKeys
import org.apache.sshd.common.config.keys.FilePasswordProvider
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.config.keys.writer.openssh.OpenSSHKeyEncryptionContext
import org.apache.sshd.common.config.keys.writer.openssh.OpenSSHKeyPairResourceWriter
import org.apache.sshd.common.keyprovider.FileKeyPairProvider
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.common.util.buffer.ByteArrayBuffer
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.InvalidKeyException
import java.security.KeyPair
import java.security.PrivateKey
import java.security.PublicKey
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 验证密钥管理器导入 OpenSSH 私钥时对公钥与私钥一致性的校验逻辑。
 */
class KeyImportValidationTest {

    @BeforeEach
    fun setUp() {
        SshExtensions.register()
    }

    /**
     * 验证合法的明文与加密 OpenSSH `openssh-key-v1` 私钥文件（`Ed25519`、`MLDSA44-ED25519`、`RSA` 及 `ECDSA`）
     * 经 `FileKeyPairProvider` 加载后均能通过 `validateImportedKeyPair` 校验。
     */
    @Test
    @DisplayName("密钥导入校验-合法 OpenSSH 私钥通过校验")
    fun testValidOpenSshKeysPassValidation(@TempDir tempDir: Path) {
        val ed25519Kp = KeyUtils.generateKeyPair(KeyPairProvider.SSH_ED25519, 256)
        val mldsaKp = MlDsa44Ed25519.generateKeyPair()
        val rsaKp = KeyUtils.generateKeyPair(KeyPairProvider.SSH_RSA, 2048)
        val ecdsaKp = KeyUtils.generateKeyPair(KeyPairProvider.ECDSA_SHA2_NISTP256, 256)
        val ed25519SkKp = generateEd25519SkKeyPair()
        val ecdsaSkKp = generateEcdsaSkKeyPair()

        val encryption = encryptionContext("passphrase-ok")
        val cases: List<Triple<String, KeyPair, OpenSSHKeyEncryptionContext?>> = listOf(
            Triple("id_ed25519_plain", ed25519Kp, null),
            Triple("id_ed25519_enc", ed25519Kp, encryption),
            Triple("id_mldsa_plain", mldsaKp, null),
            Triple("id_mldsa_enc", mldsaKp, encryption),
            Triple("id_rsa_plain", rsaKp, null),
            Triple("id_ecdsa_plain", ecdsaKp, null),
            Triple("id_ed25519_sk_plain", ed25519SkKp, null),
            Triple("id_ed25519_sk_enc", ed25519SkKp, encryption),
            Triple("id_ecdsa_sk_plain", ecdsaSkKp, null),
            Triple("id_ecdsa_sk_enc", ecdsaSkKp, encryption),
        )

        for ((fileName, kp, enc) in cases) {
            val file = tempDir.resolve(fileName)
            Files.newOutputStream(file).use { out ->
                OpenSSHKeyPairResourceWriter.INSTANCE.writePrivateKey(kp, fileName, enc, out)
            }
            val loaded = loadSingleKeyPair(file, enc?.password)
            validateImportedKeyPair(loaded)
        }
    }

    /**
     * 验证外层公钥属于密钥对 A、未加密内层私钥块属于密钥对 B 的 `Ed25519` 与 `MLDSA44-ED25519` 文件，
     * 在加载后会被 `validateImportedKeyPair` 拒绝并抛出 `InvalidKeyException`。
     */
    @Test
    @DisplayName("密钥导入校验-明文外层公钥与内层私钥不匹配抛出 InvalidKeyException")
    fun testPlainMismatchedOpenSshKeysRejected(@TempDir tempDir: Path) {
        val edA = KeyUtils.generateKeyPair(KeyPairProvider.SSH_ED25519, 256)
        val edB = KeyUtils.generateKeyPair(KeyPairProvider.SSH_ED25519, 256)
        assertMismatchedRejected(tempDir.resolve("forged_ed25519_plain"), edA, edB, encryption = null)

        val mldsaA = MlDsa44Ed25519.generateKeyPair()
        val mldsaB = MlDsa44Ed25519.generateKeyPair()
        assertMismatchedRejected(tempDir.resolve("forged_mldsa_plain"), mldsaA, mldsaB, encryption = null)

        val edSkA = generateEd25519SkKeyPair()
        val edSkB = generateEd25519SkKeyPair()
        assertMismatchedRejected(tempDir.resolve("forged_ed25519_sk_plain"), edSkA, edSkB, encryption = null)

        val ecSkA = generateEcdsaSkKeyPair()
        val ecSkB = generateEcdsaSkKeyPair()
        assertMismatchedRejected(tempDir.resolve("forged_ecdsa_sk_plain"), ecSkA, ecSkB, encryption = null)
    }

    /**
     * 验证外层公钥属于密钥对 A、AES-CTR 加密内层私钥块属于密钥对 B 的 `Ed25519` 与 `MLDSA44-ED25519` 文件，
     * 在正确解密加载后仍会被 `validateImportedKeyPair` 拒绝并抛出 `InvalidKeyException`。
     */
    @Test
    @DisplayName("密钥导入校验-加密外层公钥与内层私钥不匹配抛出 InvalidKeyException")
    fun testEncryptedMismatchedOpenSshKeysRejected(@TempDir tempDir: Path) {
        val encryption = encryptionContext("forged-secret")

        val edA = KeyUtils.generateKeyPair(KeyPairProvider.SSH_ED25519, 256)
        val edB = KeyUtils.generateKeyPair(KeyPairProvider.SSH_ED25519, 256)
        assertMismatchedRejected(tempDir.resolve("forged_ed25519_enc"), edA, edB, encryption = encryption)

        val mldsaA = MlDsa44Ed25519.generateKeyPair()
        val mldsaB = MlDsa44Ed25519.generateKeyPair()
        assertMismatchedRejected(tempDir.resolve("forged_mldsa_enc"), mldsaA, mldsaB, encryption = encryption)
    }

    /**
     * 验证 RSA 密钥对外层公钥与内层私钥不匹配时同样被 `validateImportedKeyPair` 拒绝。
     */
    @Test
    @DisplayName("密钥导入校验-RSA 外层公钥与内层私钥不匹配抛出 InvalidKeyException")
    fun testRsaMismatchedOpenSshKeyRejected(@TempDir tempDir: Path) {
        val rsaA = KeyUtils.generateKeyPair(KeyPairProvider.SSH_RSA, 2048)
        val rsaB = KeyUtils.generateKeyPair(KeyPairProvider.SSH_RSA, 2048)
        assertMismatchedRejected(tempDir.resolve("forged_rsa_plain"), rsaA, rsaB, encryption = null)
    }

    /**
     * 验证 ECDSA（P-256 / P-384 / P-521）外层公钥与内层私钥不匹配时均会被 `validateImportedKeyPair` 拒绝。
     */
    @Test
    @DisplayName("密钥导入校验-ECDSA 外层公钥与内层私钥不匹配抛出 InvalidKeyException")
    fun testEcdsaMismatchedOpenSshKeyRejected(@TempDir tempDir: Path) {
        val curves = listOf(
            KeyPairProvider.ECDSA_SHA2_NISTP256 to 256,
            KeyPairProvider.ECDSA_SHA2_NISTP384 to 384,
            KeyPairProvider.ECDSA_SHA2_NISTP521 to 521,
        )
        for ((keyType, bits) in curves) {
            val ecA = KeyUtils.generateKeyPair(keyType, bits)
            val ecB = KeyUtils.generateKeyPair(keyType, bits)
            assertMismatchedRejected(tempDir.resolve("forged_ec_$bits"), ecA, ecB, encryption = null)
        }
    }

    /**
     * 验证 `createImportedOhKeyPair` 为全部支持密钥类型（RSA / Ed25519 / ECDSA 三曲线 / `MLDSA44-ED25519`）
     * 直接生成准确的类型常量、密钥位数并可被 `OhKeyPairKeyPairProvider` 正确还原；对无法恢复公钥的未知私钥明确报错。
     */
    @Test
    @DisplayName("密钥导入-按解析密钥直接生成六类 OhKeyPair 模型并拒绝未知私钥")
    fun testCreateImportedOhKeyPairAllSupportedTypesAndRejectUnrecoverable() {
        val cases = listOf(
            Triple(KeyUtils.generateKeyPair(KeyPairProvider.SSH_RSA, 2048), OhKeyPair.TYPE_RSA, 2048),
            Triple(KeyUtils.generateKeyPair(KeyPairProvider.SSH_ED25519, 256), OhKeyPair.TYPE_ED25519, 256),
            Triple(
                KeyUtils.generateKeyPair(KeyPairProvider.ECDSA_SHA2_NISTP256, 256),
                OhKeyPair.TYPE_ECDSA_SHA2_NISTP256,
                256,
            ),
            Triple(
                KeyUtils.generateKeyPair(KeyPairProvider.ECDSA_SHA2_NISTP384, 384),
                OhKeyPair.TYPE_ECDSA_SHA2_NISTP384,
                384,
            ),
            Triple(
                KeyUtils.generateKeyPair(KeyPairProvider.ECDSA_SHA2_NISTP521, 521),
                OhKeyPair.TYPE_ECDSA_SHA2_NISTP521,
                521,
            ),
            Triple(
                MlDsa44Ed25519.generateKeyPair(),
                OhKeyPair.TYPE_MLDSA44_ED25519,
                MlDsa44Ed25519.KEY_SIZE_BITS,
            ),
            Triple(
                generateEd25519SkKeyPair(),
                OhKeyPair.TYPE_ED25519_SK,
                SshSkKeys.KEY_SIZE_BITS,
            ),
            Triple(
                generateEcdsaSkKeyPair(),
                OhKeyPair.TYPE_ECDSA_SK,
                SshSkKeys.KEY_SIZE_BITS,
            ),
        )

        for ((kp, expectedType, expectedLength) in cases) {
            val imported = createImportedOhKeyPair(kp, name = "key-$expectedType", remark = "remark")
            assertEquals(expectedType, imported.type)
            assertEquals(expectedLength, imported.length)
            assertEquals("key-$expectedType", imported.name)
            val restored = OhKeyPairKeyPairProvider.generateKeyPair(imported)
            assertTrue(KeyUtils.compareKeys(kp.public, restored.public))
            assertEquals(kp.private, restored.private)
        }

        val unknownPrivate = object : PrivateKey {
            override fun getAlgorithm(): String = "UNKNOWN"
            override fun getFormat(): String? = null
            override fun getEncoded(): ByteArray? = null
        }
        val edPublic = KeyUtils.generateKeyPair(KeyPairProvider.SSH_ED25519, 256).public
        assertFailsWith<InvalidKeyException> {
            validateImportedKeyPair(KeyPair(edPublic, unknownPrivate))
        }
    }

    /**
     * 验证将 `WINDOWS_HELLO` 的 `ECDSA-SK` 密钥导出为标准 OpenSSH 文件后再按指定来源重新导入时，
     * 能完整恢复 `Fido2Source.WINDOWS_HELLO`；默认未指定时保持 `EXTERNAL_USB`，且 `ED25519-SK` 拒绝平台绑定来源。
     */
    @Test
    @DisplayName("密钥导入导出-ECDSA-SK 允许恢复平台安全密钥来源且默认保持外置钥匙")
    fun testEcdsaSkExportImportPreservesChosenSource(@TempDir tempDir: Path) {
        val delegate = KeyUtils.generateKeyPair(KeyPairProvider.ECDSA_SHA2_NISTP256, 256)
        val helloCred = Fido2Credential(
            algorithm = Fido2Algorithm.ECDSA_P256,
            application = "ssh:hello",
            flags = (Fido2Flags.USER_PRESENCE.toInt() or Fido2Flags.USER_VERIFICATION.toInt()).toByte(),
            keyHandle = byteArrayOf(21, 22, 23, 24, 25, 26),
            publicKeyRaw = SshSkKeys.encodeRawNistP256PublicKey(delegate.public as java.security.interfaces.ECPublicKey),
            source = Fido2Source.WINDOWS_HELLO,
        )
        val storedHello = SshSkKeys.encodeOhKeyPair(helloCred, name = "win-hello")
        val originalKp = OhKeyPairKeyPairProvider.generateKeyPair(storedHello)

        val exportedFile = tempDir.resolve("id_ecdsa_sk_hello")
        Files.newOutputStream(exportedFile).use { out ->
            OpenSSHKeyPairResourceWriter.INSTANCE.writePrivateKey(originalKp, "win-hello", null, out)
        }
        val decoded = loadSingleKeyPair(exportedFile, passphrase = null)

        // 不指定来源时按 OpenSSH 标准默认回退为 EXTERNAL_USB
        val defaultImported = createImportedOhKeyPair(decoded, name = "reimport-usb", remark = "")
        assertEquals(Fido2Source.EXTERNAL_USB, SshSkKeys.inspectMetadata(defaultImported)?.source)

        // 指定为 WINDOWS_HELLO 后持久化与还原均恢复 WINDOWS_HELLO
        val helloImported = createImportedOhKeyPair(
            decoded,
            name = "reimport-hello",
            remark = "",
            skSource = Fido2Source.WINDOWS_HELLO,
        )
        assertEquals(Fido2Source.WINDOWS_HELLO, SshSkKeys.inspectMetadata(helloImported)?.source)
        val restored = OhKeyPairKeyPairProvider.generateKeyPair(helloImported)
        assertEquals(originalKp.private, restored.private)

        // 校验平台可导入来源列表与 ED25519-SK 来源限制
        assertEquals(
            listOf(Fido2Source.EXTERNAL_USB, Fido2Source.WINDOWS_HELLO),
            importableSkSourcesFor(OhKeyPair.TYPE_ECDSA_SK, isWindows = true, isMacOS = false),
        )
        assertEquals(
            listOf(Fido2Source.EXTERNAL_USB, Fido2Source.MAC_SECURE_ENCLAVE),
            importableSkSourcesFor(OhKeyPair.TYPE_ECDSA_SK, isWindows = false, isMacOS = true),
        )
        assertEquals(
            listOf(Fido2Source.EXTERNAL_USB),
            importableSkSourcesFor(OhKeyPair.TYPE_ECDSA_SK, isWindows = false, isMacOS = false),
        )
        assertEquals(
            listOf(Fido2Source.EXTERNAL_USB),
            importableSkSourcesFor(OhKeyPair.TYPE_ED25519_SK, isWindows = true, isMacOS = true),
        )

        val edSkKp = generateEd25519SkKeyPair()
        assertFailsWith<InvalidKeyException> {
            createImportedOhKeyPair(edSkKp, name = "bad-ed-source", remark = "", skSource = Fido2Source.WINDOWS_HELLO)
        }
    }

    private fun generateEd25519SkKeyPair(): KeyPair {
        val delegate = KeyUtils.generateKeyPair(KeyPairProvider.SSH_ED25519, 256)
        return SshSkKeys.credentialToKeyPair(
            Fido2Credential(
                algorithm = Fido2Algorithm.ED25519,
                application = "ssh:",
                flags = Fido2Flags.USER_PRESENCE,
                keyHandle = byteArrayOf(1, 2, 3, 4, 5, 6),
                publicKeyRaw = SshSkKeys.encodeRawEd25519PublicKey(delegate.public),
                source = Fido2Source.EXTERNAL_USB,
            )
        )
    }

    private fun generateEcdsaSkKeyPair(): KeyPair {
        val delegate = KeyUtils.generateKeyPair(KeyPairProvider.ECDSA_SHA2_NISTP256, 256)
        return SshSkKeys.credentialToKeyPair(
            Fido2Credential(
                algorithm = Fido2Algorithm.ECDSA_P256,
                application = "ssh:test",
                flags = Fido2Flags.USER_PRESENCE,
                keyHandle = byteArrayOf(7, 8, 9, 10, 11, 12),
                publicKeyRaw = SshSkKeys.encodeRawNistP256PublicKey(delegate.public as java.security.interfaces.ECPublicKey),
                source = Fido2Source.EXTERNAL_USB,
            )
        )
    }

    private fun assertMismatchedRejected(
        file: Path,
        outerKeyPair: KeyPair,
        innerKeyPair: KeyPair,
        encryption: OpenSSHKeyEncryptionContext?,
    ) {
        val forgedBytes = buildMismatchedOpenSshPem(outerKeyPair.public, innerKeyPair, encryption)
        Files.write(file, forgedBytes)

        val loaded = loadSingleKeyPair(file, encryption?.password)
        assertTrue(KeyUtils.compareKeys(outerKeyPair.public, loaded.public))
        assertFalse(KeyUtils.compareKeys(innerKeyPair.public, loaded.public))

        assertFailsWith<InvalidKeyException> {
            validateImportedKeyPair(loaded)
        }
    }

    private fun loadSingleKeyPair(file: Path, passphrase: String?): KeyPair {
        val provider = FileKeyPairProvider(file)
        if (passphrase != null) {
            provider.passwordFinder = FilePasswordProvider.of(passphrase)
        }
        val keys = provider.loadKeys(null).toList()
        assertEquals(1, keys.size)
        return keys.single()
    }

    private fun encryptionContext(passphrase: String): OpenSSHKeyEncryptionContext {
        return OpenSSHKeyEncryptionContext().apply {
            cipherName = OpenSSHKeyEncryptionContext.AES
            cipherType = "256"
            cipherMode = "CTR"
            password = passphrase
        }
    }

    /**
     * 构造外层公钥为 [outerPublicKey]、内层私钥块来自 [innerKeyPair] 的 OpenSSH `openssh-key-v1` PEM 数据，
     * 保持加解密头与内层私钥结构完整，仅替换外层公钥。
     */
    private fun buildMismatchedOpenSshPem(
        outerPublicKey: PublicKey,
        innerKeyPair: KeyPair,
        encryption: OpenSSHKeyEncryptionContext?,
    ): ByteArray {
        val originalPem = ByteArrayOutputStream().use { out ->
            OpenSSHKeyPairResourceWriter.INSTANCE.writePrivateKey(innerKeyPair, "crafted", encryption, out)
            out.toString(StandardCharsets.UTF_8)
        }
        val base64Body = originalPem.lineSequence()
            .filter { it.isNotBlank() && !it.startsWith("-----") }
            .joinToString("")
        val raw = Base64.getMimeDecoder().decode(base64Body)
        val magic = "openssh-key-v1\u0000".toByteArray(StandardCharsets.US_ASCII)
        assertTrue(raw.size > magic.size && raw.copyOfRange(0, magic.size).contentEquals(magic))

        val reader = ByteArrayBuffer(raw)
        reader.rpos(magic.size)
        val cipherName = reader.string
        val kdfName = reader.string
        val kdfOptions = reader.bytes
        val keyCount = reader.int
        assertEquals(1, keyCount)
        reader.bytes
        val innerPrivateBlock = reader.bytes
        assertEquals(0, reader.available())

        val outerKeyType = KeyUtils.getKeyType(outerPublicKey)
            ?: error("Unsupported outer public key: ${outerPublicKey.javaClass.name}")
        val forgedOuterPub = OpenSSHKeyPairResourceWriter.encodePublicKey(outerPublicKey, outerKeyType)

        val forgedBinary = ByteArrayBuffer().apply {
            putRawBytes(magic)
            putString(cipherName)
            putString(kdfName)
            putBytes(kdfOptions)
            putUInt(1L)
            putBytes(forgedOuterPub)
            putBytes(innerPrivateBlock)
        }.compactData

        return ByteArrayOutputStream().apply {
            write("-----BEGIN OPENSSH PRIVATE KEY-----\n".toByteArray(StandardCharsets.US_ASCII))
            OpenSSHKeyPairResourceWriter.write(this, forgedBinary, OpenSSHKeyPairResourceWriter.LINE_LENGTH)
            write("-----END OPENSSH PRIVATE KEY-----\n".toByteArray(StandardCharsets.US_ASCII))
        }.toByteArray()
    }
}
