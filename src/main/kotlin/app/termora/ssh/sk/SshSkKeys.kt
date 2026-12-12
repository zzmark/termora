package app.termora.ssh.sk

import app.termora.fido2.Fido2Algorithm
import app.termora.fido2.Fido2Credential
import app.termora.fido2.Fido2Flags
import app.termora.fido2.Fido2Source
import app.termora.keymgr.OhKeyPair
import app.termora.randomUUID
import org.apache.commons.codec.binary.Base64
import org.apache.sshd.common.cipher.ECCurves
import org.apache.sshd.common.config.keys.FilePasswordProvider
import org.apache.sshd.common.config.keys.KeyEntryResolver
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.config.keys.PrivateKeyEntryDecoder
import org.apache.sshd.common.config.keys.PublicKeyEntryDecoder
import org.apache.sshd.common.config.keys.impl.AbstractKeyEntryResolver
import org.apache.sshd.common.config.keys.impl.ECDSAPublicKeyEntryDecoder
import org.apache.sshd.common.config.keys.impl.SkECDSAPublicKeyEntryDecoder
import org.apache.sshd.common.config.keys.impl.SkED25519PublicKeyEntryDecoder
import org.apache.sshd.common.config.keys.u2f.SecurityKeyPublicKey
import org.apache.sshd.common.config.keys.u2f.SkED25519PublicKey
import org.apache.sshd.common.config.keys.u2f.SkEcdsaPublicKey
import org.apache.sshd.common.config.keys.writer.openssh.OpenSSHKeyPairResourceWriter
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.common.session.SessionContext
import org.apache.sshd.common.util.buffer.BufferException
import org.apache.sshd.common.util.buffer.ByteArrayBuffer
import org.apache.sshd.common.util.io.output.SecureByteArrayOutputStream
import org.apache.sshd.common.util.security.SecurityUtils
import org.apache.sshd.common.util.security.eddsa.generic.EdDSAUtils
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.security.InvalidKeyException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.interfaces.ECPublicKey

/**
 * OpenSSH `PROTOCOL.u2f` 安全密钥（`sk-ssh-ed25519@openssh.com`、`sk-ecdsa-sha2-nistp256@openssh.com`）
 * 常量、凭据转换及 `OhKeyPair` 编解码辅助工具。
 */
object SshSkKeys {
    const val KEY_TYPE_ED25519_SK = SkED25519PublicKeyEntryDecoder.KEY_TYPE
    const val KEY_TYPE_ECDSA_SK = SkECDSAPublicKeyEntryDecoder.KEY_TYPE
    const val KEY_SIZE_BITS = 256
    const val DEFAULT_APPLICATION = "ssh:"

    internal const val ENCODED_FORMAT = "TERMORA-SK-V1"
    internal const val ENCODED_MAGIC = "termora-sk-v1"
    internal const val ED25519_PUBLIC_KEY_SIZE = 32
    internal const val ECDSA_P256_PUBLIC_KEY_SIZE = 65
    internal const val MAX_KEY_HANDLE_LENGTH = 64 * 1024
    internal const val MAX_RESERVED_LENGTH = 64 * 1024

    fun isSkKeyType(ohKeyPairType: String): Boolean {
        return ohKeyPairType == OhKeyPair.TYPE_ED25519_SK || ohKeyPairType == OhKeyPair.TYPE_ECDSA_SK
    }

    fun isSshSkKeyType(sshKeyType: String?): Boolean {
        return sshKeyType == KEY_TYPE_ED25519_SK || sshKeyType == KEY_TYPE_ECDSA_SK
    }

    fun toFido2Algorithm(ohKeyPairType: String): Fido2Algorithm? {
        return when (ohKeyPairType) {
            OhKeyPair.TYPE_ED25519_SK -> Fido2Algorithm.ED25519
            OhKeyPair.TYPE_ECDSA_SK -> Fido2Algorithm.ECDSA_P256
            else -> null
        }
    }

    fun toFido2AlgorithmFromSshKeyType(sshKeyType: String?): Fido2Algorithm? {
        return when (sshKeyType) {
            KEY_TYPE_ED25519_SK -> Fido2Algorithm.ED25519
            KEY_TYPE_ECDSA_SK -> Fido2Algorithm.ECDSA_P256
            else -> null
        }
    }

    fun toOhKeyPairType(algorithm: Fido2Algorithm): String {
        return when (algorithm) {
            Fido2Algorithm.ED25519 -> OhKeyPair.TYPE_ED25519_SK
            Fido2Algorithm.ECDSA_P256 -> OhKeyPair.TYPE_ECDSA_SK
        }
    }

    fun toOhKeyPairTypeFromSshKeyType(sshKeyType: String?): String? {
        return when (sshKeyType) {
            KEY_TYPE_ED25519_SK -> OhKeyPair.TYPE_ED25519_SK
            KEY_TYPE_ECDSA_SK -> OhKeyPair.TYPE_ECDSA_SK
            else -> null
        }
    }

    fun toSshKeyType(algorithm: Fido2Algorithm): String {
        return when (algorithm) {
            Fido2Algorithm.ED25519 -> KEY_TYPE_ED25519_SK
            Fido2Algorithm.ECDSA_P256 -> KEY_TYPE_ECDSA_SK
        }
    }

    fun toSshKeyTypeFromOhKeyPairType(ohKeyPairType: String): String? {
        return when (ohKeyPairType) {
            OhKeyPair.TYPE_ED25519_SK -> KEY_TYPE_ED25519_SK
            OhKeyPair.TYPE_ECDSA_SK -> KEY_TYPE_ECDSA_SK
            else -> null
        }
    }

    fun credentialToKeyPair(credential: Fido2Credential): KeyPair {
        if (credential.application.isBlank()) {
            throw InvalidKeyException("Security key application must not be blank")
        }
        if (credential.keyHandle.isEmpty()) {
            throw InvalidKeyException("Security key handle must not be empty")
        }
        return when (credential.algorithm) {
            Fido2Algorithm.ED25519 -> {
                val delegate = decodeRawEd25519PublicKey(credential.publicKeyRaw)
                val pub = SkED25519PublicKey(credential.application, false, false, delegate)
                val prv = SshSkEd25519PrivateKey(
                    application = credential.application,
                    flags = credential.flags,
                    keyHandle = credential.keyHandle,
                    source = credential.source,
                    publicKey = pub,
                )
                KeyPair(pub, prv)
            }

            Fido2Algorithm.ECDSA_P256 -> {
                val delegate = decodeRawNistP256PublicKey(credential.publicKeyRaw)
                val pub = SkEcdsaPublicKey(credential.application, false, false, delegate)
                val prv = SshSkEcdsaPrivateKey(
                    application = credential.application,
                    flags = credential.flags,
                    keyHandle = credential.keyHandle,
                    source = credential.source,
                    publicKey = pub,
                )
                KeyPair(pub, prv)
            }
        }
    }

    fun encodePublicKey(publicKey: SecurityKeyPublicKey<*>): ByteArray {
        val keyType = publicKey.keyType
        if (!isSshSkKeyType(keyType)) {
            throw InvalidKeyException("Unsupported security key public key type: $keyType")
        }
        return OpenSSHKeyPairResourceWriter.encodePublicKey(publicKey, keyType)
    }

    fun decodePublicKey(encoded: ByteArray, expectedKeyType: String? = null): SecurityKeyPublicKey<*> {
        val input = ByteArrayInputStream(encoded)
        val keyType = KeyEntryResolver.decodeString(input, 128)
        if (expectedKeyType != null && keyType != expectedKeyType) {
            throw InvalidKeyException("Mismatched security key public key type: expected=$expectedKeyType, actual=$keyType")
        }
        val decoded: SecurityKeyPublicKey<*> = when (keyType) {
            KEY_TYPE_ED25519_SK -> SkED25519PublicKeyEntryDecoder.INSTANCE.decodePublicKey(null, keyType, input, null)
            KEY_TYPE_ECDSA_SK -> SkECDSAPublicKeyEntryDecoder.INSTANCE.decodePublicKey(null, keyType, input, null)
            else -> throw InvalidKeyException("Unsupported security key public key type: $keyType")
        }
        if (input.available() != 0) {
            throw InvalidKeyException("Unexpected trailing data in encoded security key public key")
        }
        return decoded
    }

    fun decodePrivateKey(encoded: ByteArray, expectedKeyType: String? = null): SshSkPrivateKey {
        val buffer = ByteArrayBuffer(encoded)
        val magic: String
        val keyType: String
        val sourceName: String
        val application: String
        val flags: Byte
        val keyHandle: ByteArray
        val reserved: ByteArray
        val publicKeyBlob: ByteArray
        try {
            magic = buffer.string
            keyType = buffer.string
            sourceName = buffer.string
            application = buffer.string
            flags = buffer.byte
            keyHandle = buffer.bytes
            reserved = buffer.bytes
            publicKeyBlob = buffer.bytes
        } catch (e: BufferException) {
            throw InvalidKeyException("Malformed encoded security key private handle", e)
        }
        if (magic != ENCODED_MAGIC) {
            throw InvalidKeyException("Invalid security key private handle magic: $magic")
        }
        if (buffer.available() != 0) {
            throw InvalidKeyException("Unexpected trailing data in encoded security key private handle")
        }
        if (expectedKeyType != null && keyType != expectedKeyType) {
            throw InvalidKeyException("Mismatched security key private key type: expected=$expectedKeyType, actual=$keyType")
        }
        val source = Fido2Source.entries.firstOrNull { it.name == sourceName }
            ?: throw InvalidKeyException("Unknown FIDO2 source in private key handle: $sourceName")
        val publicKey = decodePublicKey(publicKeyBlob, keyType)
        if (publicKey.appName != application) {
            throw InvalidKeyException("Security key private handle application does not match embedded public key")
        }
        return SshSkPrivateKey.create(
            keyType = keyType,
            application = application,
            flags = flags,
            keyHandle = keyHandle,
            source = source,
            publicKey = publicKey,
            reserved = reserved,
        )
    }

    fun encodeOhKeyPair(
        credential: Fido2Credential,
        name: String,
        remark: String = "",
        id: String = randomUUID(),
        sort: Long = System.currentTimeMillis(),
    ): OhKeyPair {
        return encodeOhKeyPair(
            keyPair = credentialToKeyPair(credential),
            name = name,
            remark = remark,
            id = id,
            sort = sort,
        )
    }

    fun encodeOhKeyPair(
        keyPair: KeyPair,
        name: String,
        remark: String = "",
        id: String = randomUUID(),
        sort: Long = System.currentTimeMillis(),
    ): OhKeyPair {
        val publicKey = keyPair.public as? SecurityKeyPublicKey<*>
            ?: throw InvalidKeyException("Public key is not a SecurityKeyPublicKey: ${keyPair.public?.javaClass?.name}")
        val privateKey = keyPair.private as? SshSkPrivateKey
            ?: throw InvalidKeyException("Private key is not an SshSkPrivateKey: ${keyPair.private?.javaClass?.name}")
        if (publicKey.keyType != privateKey.keyType) {
            throw InvalidKeyException("Mismatched SK public (${publicKey.keyType}) and private (${privateKey.keyType}) key types")
        }
        val ohKeyType = toOhKeyPairTypeFromSshKeyType(privateKey.keyType)
            ?: throw InvalidKeyException("Unsupported security key type: ${privateKey.keyType}")
        return OhKeyPair(
            id = id,
            publicKey = Base64.encodeBase64String(encodePublicKey(publicKey)),
            privateKey = Base64.encodeBase64String(privateKey.encoded),
            type = ohKeyType,
            name = name,
            remark = remark,
            length = KEY_SIZE_BITS,
            sort = sort,
        )
    }

    fun decodeKeyPair(ohKeyPair: OhKeyPair): KeyPair {
        val expectedSshType = toSshKeyTypeFromOhKeyPairType(ohKeyPair.type)
            ?: throw UnsupportedOperationException("${ohKeyPair.type} is not an SK key type")
        val publicKey = decodePublicKey(Base64.decodeBase64(ohKeyPair.publicKey), expectedSshType)
        val privateKey = decodePrivateKey(Base64.decodeBase64(ohKeyPair.privateKey), expectedSshType)
        if (!KeyUtils.compareKeys(publicKey, privateKey.publicKey)) {
            throw InvalidKeyException("Stored security key public key does not match private key handle")
        }
        return KeyPair(publicKey, privateKey)
    }

    fun inspectMetadata(privateKey: SshSkPrivateKey): SshSkMetadata {
        return SshSkMetadata(
            keyType = privateKey.keyType,
            algorithm = privateKey.algorithmType,
            source = privateKey.source,
            application = privateKey.application,
            flags = privateKey.flags,
        )
    }

    fun inspectMetadata(ohKeyPair: OhKeyPair): SshSkMetadata? {
        if (!isSkKeyType(ohKeyPair.type)) return null
        return runCatching {
            val expectedSshType = toSshKeyTypeFromOhKeyPairType(ohKeyPair.type)
            val privateKey = decodePrivateKey(Base64.decodeBase64(ohKeyPair.privateKey), expectedSshType)
            inspectMetadata(privateKey)
        }.getOrNull()
    }

    internal fun decodeRawEd25519PublicKey(raw: ByteArray): PublicKey {
        if (raw.size != ED25519_PUBLIC_KEY_SIZE) {
            throw InvalidKeyException("Invalid Ed25519 public key length: ${raw.size}")
        }
        val out = ByteArrayOutputStream(raw.size + 4)
        KeyEntryResolver.writeRLEBytes(out, raw, 0, raw.size)
        return SecurityUtils.getEDDSAPublicKeyEntryDecoder().decodePublicKey(
            null,
            KeyPairProvider.SSH_ED25519,
            ByteArrayInputStream(out.toByteArray()),
            null,
        )
    }

    internal fun encodeRawEd25519PublicKey(publicKey: PublicKey): ByteArray {
        val raw = EdDSAUtils.getBytes(publicKey)
        if (raw.size != ED25519_PUBLIC_KEY_SIZE) {
            throw InvalidKeyException("Unexpected Ed25519 public key length: ${raw.size}")
        }
        return raw
    }

    internal fun decodeRawNistP256PublicKey(raw: ByteArray): ECPublicKey {
        if (raw.size != ECDSA_P256_PUBLIC_KEY_SIZE ||
            raw[0] != ECDSAPublicKeyEntryDecoder.ECPOINT_UNCOMPRESSED_FORM_INDICATOR
        ) {
            throw InvalidKeyException("Invalid uncompressed NIST P-256 public key point (length=${raw.size})")
        }
        val out = ByteArrayOutputStream(raw.size + 32)
        KeyEntryResolver.encodeString(out, ECCurves.nistp256.name)
        KeyEntryResolver.writeRLEBytes(out, raw, 0, raw.size)
        return ECDSAPublicKeyEntryDecoder.INSTANCE.decodePublicKey(
            null,
            ECCurves.nistp256.keyType,
            ByteArrayInputStream(out.toByteArray()),
            null,
        )
    }

    internal fun encodeRawNistP256PublicKey(publicKey: ECPublicKey): ByteArray {
        val encoded = ECCurves.encodeECPoint(publicKey.w, ECCurves.nistp256.parameters)
        if (encoded.size != ECDSA_P256_PUBLIC_KEY_SIZE ||
            encoded[0] != ECDSAPublicKeyEntryDecoder.ECPOINT_UNCOMPRESSED_FORM_INDICATOR
        ) {
            throw InvalidKeyException("Unexpected encoded NIST P-256 point length: ${encoded.size}")
        }
        return encoded
    }
}

/**
 * 供密钥管理器与设置界面展示的 FIDO2 安全密钥元数据摘要。
 */
data class SshSkMetadata(
    val keyType: String,
    val algorithm: Fido2Algorithm,
    val source: Fido2Source,
    val application: String,
    val flags: Byte,
) {
    val userPresenceRequired: Boolean get() = Fido2Flags.hasFlag(flags, Fido2Flags.USER_PRESENCE)
    val userVerificationRequired: Boolean get() = Fido2Flags.hasFlag(flags, Fido2Flags.USER_VERIFICATION)
    val residentKey: Boolean get() = Fido2Flags.hasFlag(flags, Fido2Flags.RESIDENT_KEY)
}

/**
 * OpenSSH 安全密钥私钥句柄（仅保存硬件凭据元数据与 `keyHandle`，不含原始私钥材料）。
 *
 * 按算法拆分为 [SshSkEd25519PrivateKey] 与 [SshSkEcdsaPrivateKey] 两个具体子类，
 * 以便 `KeyUtils.getKeyType(Key)` 通过精确类匹配准确返回各自的 `sk-*` 算法名。
 */
sealed class SshSkPrivateKey(
    val keyType: String,
    val application: String,
    val flags: Byte,
    keyHandle: ByteArray,
    val source: Fido2Source,
    val publicKey: SecurityKeyPublicKey<*>,
    reserved: ByteArray = byteArrayOf(),
) : PrivateKey {

    private val rawKeyHandle: ByteArray = keyHandle.copyOf()
    private val rawReserved: ByteArray = reserved.copyOf()

    init {
        require(SshSkKeys.isSshSkKeyType(keyType)) { "Unsupported SK key type: $keyType" }
        require(application.isNotBlank()) { "SK application must not be blank" }
        require(rawKeyHandle.isNotEmpty()) { "SK keyHandle must not be empty" }
        require(publicKey.keyType == keyType) {
            "SK publicKey type (${publicKey.keyType}) does not match keyType ($keyType)"
        }
        require(publicKey.appName == application) {
            "SK publicKey application (${publicKey.appName}) does not match application ($application)"
        }
    }

    val keyHandle: ByteArray
        get() = rawKeyHandle.copyOf()

    val reserved: ByteArray
        get() = rawReserved.copyOf()

    /**
     * 基于当前句柄副本构造仅替换 [source] 的安全密钥私钥实例。
     */
    fun withSource(newSource: Fido2Source): SshSkPrivateKey {
        if (newSource == source) return this
        return create(
            keyType = keyType,
            application = application,
            flags = flags,
            keyHandle = rawKeyHandle,
            source = newSource,
            publicKey = publicKey,
            reserved = rawReserved,
        )
    }

    val algorithmType: Fido2Algorithm
        get() = when (keyType) {
            SshSkKeys.KEY_TYPE_ED25519_SK -> Fido2Algorithm.ED25519
            SshSkKeys.KEY_TYPE_ECDSA_SK -> Fido2Algorithm.ECDSA_P256
            else -> throw IllegalStateException("Unsupported SK key type: $keyType")
        }

    fun toFido2Credential(label: String = ""): Fido2Credential {
        val publicKeyRaw = when (this) {
            is SshSkEd25519PrivateKey -> SshSkKeys.encodeRawEd25519PublicKey(skPublicKey.delegatePublicKey)
            is SshSkEcdsaPrivateKey -> SshSkKeys.encodeRawNistP256PublicKey(skPublicKey.delegatePublicKey)
        }
        return Fido2Credential(
            algorithm = algorithmType,
            application = application,
            flags = flags,
            keyHandle = rawKeyHandle.copyOf(),
            publicKeyRaw = publicKeyRaw,
            source = source,
            label = label,
        )
    }

    override fun getAlgorithm(): String = keyType

    override fun getFormat(): String = SshSkKeys.ENCODED_FORMAT

    /**
     * 确定性序列化安全密钥凭据句柄元数据（不含原始私钥材料），用于持久化到 `OhKeyPair`。
     */
    override fun getEncoded(): ByteArray {
        val publicKeyBlob = SshSkKeys.encodePublicKey(publicKey)
        return ByteArrayBuffer().apply {
            putString(SshSkKeys.ENCODED_MAGIC)
            putString(keyType)
            putString(source.name)
            putString(application)
            putByte(flags)
            putBytes(rawKeyHandle)
            putBytes(rawReserved)
            putBytes(publicKeyBlob)
        }.compactData
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SshSkPrivateKey) return false
        return keyType == other.keyType &&
            application == other.application &&
            flags == other.flags &&
            rawKeyHandle.contentEquals(other.rawKeyHandle) &&
            source == other.source &&
            KeyUtils.compareKeys(publicKey, other.publicKey) &&
            rawReserved.contentEquals(other.rawReserved)
    }

    override fun hashCode(): Int {
        var result = keyType.hashCode()
        result = 31 * result + application.hashCode()
        result = 31 * result + flags.hashCode()
        result = 31 * result + rawKeyHandle.contentHashCode()
        result = 31 * result + source.hashCode()
        result = 31 * result + publicKey.hashCode()
        result = 31 * result + rawReserved.contentHashCode()
        return result
    }

    override fun toString(): String {
        return "${javaClass.simpleName}(keyType=$keyType, application='$application', source=$source, flags=0x${
            (flags.toInt() and 0xFF).toString(16).padStart(2, '0')
        }, keyHandleSize=${rawKeyHandle.size})"
    }

    companion object {
        fun create(
            keyType: String,
            application: String,
            flags: Byte,
            keyHandle: ByteArray,
            source: Fido2Source,
            publicKey: SecurityKeyPublicKey<*>,
            reserved: ByteArray = byteArrayOf(),
        ): SshSkPrivateKey {
            return when (keyType) {
                SshSkKeys.KEY_TYPE_ED25519_SK -> {
                    val edPub = publicKey as? SkED25519PublicKey
                        ?: throw InvalidKeyException("Expected SkED25519PublicKey for $keyType")
                    SshSkEd25519PrivateKey(application, flags, keyHandle, source, edPub, reserved)
                }

                SshSkKeys.KEY_TYPE_ECDSA_SK -> {
                    val ecPub = publicKey as? SkEcdsaPublicKey
                        ?: throw InvalidKeyException("Expected SkEcdsaPublicKey for $keyType")
                    SshSkEcdsaPrivateKey(application, flags, keyHandle, source, ecPub, reserved)
                }

                else -> throw InvalidKeyException("Unsupported SK key type: $keyType")
            }
        }
    }
}

class SshSkEd25519PrivateKey(
    application: String,
    flags: Byte,
    keyHandle: ByteArray,
    source: Fido2Source,
    publicKey: SkED25519PublicKey,
    reserved: ByteArray = byteArrayOf(),
) : SshSkPrivateKey(
    keyType = SshSkKeys.KEY_TYPE_ED25519_SK,
    application = application,
    flags = flags,
    keyHandle = keyHandle,
    source = source,
    publicKey = publicKey,
    reserved = reserved,
) {
    val skPublicKey: SkED25519PublicKey
        get() = publicKey as SkED25519PublicKey
}

class SshSkEcdsaPrivateKey(
    application: String,
    flags: Byte,
    keyHandle: ByteArray,
    source: Fido2Source,
    publicKey: SkEcdsaPublicKey,
    reserved: ByteArray = byteArrayOf(),
) : SshSkPrivateKey(
    keyType = SshSkKeys.KEY_TYPE_ECDSA_SK,
    application = application,
    flags = flags,
    keyHandle = keyHandle,
    source = source,
    publicKey = publicKey,
    reserved = reserved,
) {
    val skPublicKey: SkEcdsaPublicKey
        get() = publicKey as SkEcdsaPublicKey
}

internal abstract class SshSkKeyEntryResolver<PUB : SecurityKeyPublicKey<*>, PRV : SshSkPrivateKey>(
    pubType: Class<PUB>,
    prvType: Class<PRV>,
    keyType: String,
) : AbstractKeyEntryResolver<PUB, PRV>(pubType, prvType, listOf(keyType)) {
    override fun getKeyPairGenerator(): KeyPairGenerator {
        throw UnsupportedOperationException("Hardware security keys must be generated via Fido2Service")
    }

    override fun getKeyFactoryInstance(): KeyFactory {
        throw UnsupportedOperationException("Hardware security keys do not use a JCA KeyFactory")
    }

    override fun generateKeyPair(keySize: Int): KeyPair {
        throw UnsupportedOperationException("Hardware security keys must be generated via Fido2Service")
    }
}

/**
 * 包装 MINA 内置 [SkED25519PublicKeyEntryDecoder]，在不破坏既有公钥编解码行为的前提下
 * 将 [SshSkEd25519PrivateKey] 关联到 `sk-ssh-ed25519@openssh.com`，使 `KeyUtils.getKeyType` 精确识别私钥类型。
 */
internal object SkEd25519PublicKeyDecoderAdapter :
    SshSkKeyEntryResolver<SkED25519PublicKey, SshSkEd25519PrivateKey>(
        SkED25519PublicKey::class.java,
        SshSkEd25519PrivateKey::class.java,
        SshSkKeys.KEY_TYPE_ED25519_SK,
    ),
    PublicKeyEntryDecoder<SkED25519PublicKey, SshSkEd25519PrivateKey> {

    override fun decodePublicKey(
        session: SessionContext?,
        keyType: String?,
        keyData: InputStream,
        headers: MutableMap<String, String>?,
    ): SkED25519PublicKey {
        return SkED25519PublicKeyEntryDecoder.INSTANCE.decodePublicKey(session, keyType, keyData, headers)
    }

    override fun encodePublicKey(s: OutputStream, key: SkED25519PublicKey): String {
        return SkED25519PublicKeyEntryDecoder.INSTANCE.encodePublicKey(s, key)
    }

    override fun clonePublicKey(key: SkED25519PublicKey?): SkED25519PublicKey? {
        return SkED25519PublicKeyEntryDecoder.INSTANCE.clonePublicKey(key)
    }

    override fun clonePrivateKey(key: SshSkEd25519PrivateKey?): SshSkEd25519PrivateKey? {
        if (key == null) return null
        return SshSkEd25519PrivateKey(
            application = key.application,
            flags = key.flags,
            keyHandle = key.keyHandle,
            source = key.source,
            publicKey = SkED25519PublicKeyEntryDecoder.INSTANCE.clonePublicKey(key.skPublicKey),
            reserved = key.reserved,
        )
    }
}

/**
 * 包装 MINA 内置 [SkECDSAPublicKeyEntryDecoder]，在不破坏既有公钥编解码行为的前提下
 * 将 [SshSkEcdsaPrivateKey] 关联到 `sk-ecdsa-sha2-nistp256@openssh.com`，使 `KeyUtils.getKeyType` 精确识别私钥类型。
 */
internal object SkEcdsaPublicKeyDecoderAdapter :
    SshSkKeyEntryResolver<SkEcdsaPublicKey, SshSkEcdsaPrivateKey>(
        SkEcdsaPublicKey::class.java,
        SshSkEcdsaPrivateKey::class.java,
        SshSkKeys.KEY_TYPE_ECDSA_SK,
    ),
    PublicKeyEntryDecoder<SkEcdsaPublicKey, SshSkEcdsaPrivateKey> {

    override fun decodePublicKey(
        session: SessionContext?,
        keyType: String?,
        keyData: InputStream,
        headers: MutableMap<String, String>?,
    ): SkEcdsaPublicKey {
        return SkECDSAPublicKeyEntryDecoder.INSTANCE.decodePublicKey(session, keyType, keyData, headers)
    }

    override fun encodePublicKey(s: OutputStream, key: SkEcdsaPublicKey): String {
        return SkECDSAPublicKeyEntryDecoder.INSTANCE.encodePublicKey(s, key)
    }

    override fun clonePublicKey(key: SkEcdsaPublicKey?): SkEcdsaPublicKey? {
        return SkECDSAPublicKeyEntryDecoder.INSTANCE.clonePublicKey(key)
    }

    override fun clonePrivateKey(key: SshSkEcdsaPrivateKey?): SshSkEcdsaPrivateKey? {
        if (key == null) return null
        return SshSkEcdsaPrivateKey(
            application = key.application,
            flags = key.flags,
            keyHandle = key.keyHandle,
            source = key.source,
            publicKey = SkECDSAPublicKeyEntryDecoder.INSTANCE.clonePublicKey(key.skPublicKey),
            reserved = key.reserved,
        )
    }
}

/**
 * OpenSSH `openssh-key-v1` `sk-ssh-ed25519@openssh.com` 私钥条目编解码器。
 *
 * 布局（OpenSSH `PROTOCOL.u2f`）：
 * `string pk[32] || string application || uint8 flags || string keyHandle || string reserved`
 */
internal object SkEd25519PrivateKeyDecoder :
    SshSkKeyEntryResolver<SkED25519PublicKey, SshSkEd25519PrivateKey>(
        SkED25519PublicKey::class.java,
        SshSkEd25519PrivateKey::class.java,
        SshSkKeys.KEY_TYPE_ED25519_SK,
    ),
    PrivateKeyEntryDecoder<SkED25519PublicKey, SshSkEd25519PrivateKey> {

    override fun decodePrivateKey(
        session: SessionContext?,
        keyType: String?,
        passwordProvider: FilePasswordProvider?,
        keyData: InputStream,
    ): SshSkEd25519PrivateKey {
        if (keyType != SshSkKeys.KEY_TYPE_ED25519_SK) {
            throw InvalidKeyException("Unsupported key type: $keyType")
        }
        val pk = KeyEntryResolver.readRLEBytes(keyData, SshSkKeys.ED25519_PUBLIC_KEY_SIZE * 2)
        val application = KeyEntryResolver.decodeString(keyData, SkED25519PublicKeyEntryDecoder.MAX_APP_NAME_LENGTH)
        val flagsInt = keyData.read()
        if (flagsInt < 0) {
            throw EOFException("Premature EOF while reading SK flags for $keyType")
        }
        val keyHandle = KeyEntryResolver.readRLEBytes(keyData, SshSkKeys.MAX_KEY_HANDLE_LENGTH)
        val reserved = KeyEntryResolver.readRLEBytes(keyData, SshSkKeys.MAX_RESERVED_LENGTH)
        if (application.isBlank()) {
            throw InvalidKeyException("Blank application in $keyType private key")
        }
        if (keyHandle.isEmpty()) {
            throw InvalidKeyException("Empty keyHandle in $keyType private key")
        }
        val delegatePub = SshSkKeys.decodeRawEd25519PublicKey(pk)
        val skPub = SkED25519PublicKey(application, false, false, delegatePub)
        return SshSkEd25519PrivateKey(
            application = application,
            flags = flagsInt.toByte(),
            keyHandle = keyHandle,
            source = Fido2Source.EXTERNAL_USB,
            publicKey = skPub,
            reserved = reserved,
        )
    }

    override fun encodePrivateKey(
        s: SecureByteArrayOutputStream,
        key: SshSkEd25519PrivateKey,
        pubKey: SkED25519PublicKey?,
    ): String {
        val effectivePub = pubKey ?: key.skPublicKey
        val pk = SshSkKeys.encodeRawEd25519PublicKey(effectivePub.delegatePublicKey)
        val handle = key.keyHandle
        val reserved = key.reserved
        KeyEntryResolver.writeRLEBytes(s, pk, 0, pk.size)
        KeyEntryResolver.encodeString(s, key.application)
        s.write(key.flags.toInt() and 0xFF)
        KeyEntryResolver.writeRLEBytes(s, handle, 0, handle.size)
        KeyEntryResolver.writeRLEBytes(s, reserved, 0, reserved.size)
        return SshSkKeys.KEY_TYPE_ED25519_SK
    }

    override fun isPublicKeyRecoverySupported(): Boolean = true

    override fun recoverPublicKey(prvKey: SshSkEd25519PrivateKey): SkED25519PublicKey = prvKey.skPublicKey

    override fun clonePublicKey(key: SkED25519PublicKey?): SkED25519PublicKey? {
        return SkEd25519PublicKeyDecoderAdapter.clonePublicKey(key)
    }

    override fun clonePrivateKey(key: SshSkEd25519PrivateKey?): SshSkEd25519PrivateKey? {
        return SkEd25519PublicKeyDecoderAdapter.clonePrivateKey(key)
    }
}

/**
 * OpenSSH `openssh-key-v1` `sk-ecdsa-sha2-nistp256@openssh.com` 私钥条目编解码器。
 *
 * 布局（OpenSSH `PROTOCOL.u2f`）：
 * `string "nistp256" || string q[65] || string application || uint8 flags || string keyHandle || string reserved`
 */
internal object SkEcdsaPrivateKeyDecoder :
    SshSkKeyEntryResolver<SkEcdsaPublicKey, SshSkEcdsaPrivateKey>(
        SkEcdsaPublicKey::class.java,
        SshSkEcdsaPrivateKey::class.java,
        SshSkKeys.KEY_TYPE_ECDSA_SK,
    ),
    PrivateKeyEntryDecoder<SkEcdsaPublicKey, SshSkEcdsaPrivateKey> {

    override fun decodePrivateKey(
        session: SessionContext?,
        keyType: String?,
        passwordProvider: FilePasswordProvider?,
        keyData: InputStream,
    ): SshSkEcdsaPrivateKey {
        if (keyType != SshSkKeys.KEY_TYPE_ECDSA_SK) {
            throw InvalidKeyException("Unsupported key type: $keyType")
        }
        val curveName = KeyEntryResolver.decodeString(keyData, ECDSAPublicKeyEntryDecoder.MAX_CURVE_NAME_LENGTH)
        if (curveName != ECCurves.nistp256.name) {
            throw InvalidKeyException("Unsupported curve for $keyType: $curveName")
        }
        val q = KeyEntryResolver.readRLEBytes(keyData, ECDSAPublicKeyEntryDecoder.MAX_ALLOWED_POINT_SIZE)
        val application = KeyEntryResolver.decodeString(keyData, SkECDSAPublicKeyEntryDecoder.MAX_APP_NAME_LENGTH)
        val flagsInt = keyData.read()
        if (flagsInt < 0) {
            throw EOFException("Premature EOF while reading SK flags for $keyType")
        }
        val keyHandle = KeyEntryResolver.readRLEBytes(keyData, SshSkKeys.MAX_KEY_HANDLE_LENGTH)
        val reserved = KeyEntryResolver.readRLEBytes(keyData, SshSkKeys.MAX_RESERVED_LENGTH)
        if (application.isBlank()) {
            throw InvalidKeyException("Blank application in $keyType private key")
        }
        if (keyHandle.isEmpty()) {
            throw InvalidKeyException("Empty keyHandle in $keyType private key")
        }
        val delegatePub = SshSkKeys.decodeRawNistP256PublicKey(q)
        val skPub = SkEcdsaPublicKey(application, false, false, delegatePub)
        return SshSkEcdsaPrivateKey(
            application = application,
            flags = flagsInt.toByte(),
            keyHandle = keyHandle,
            source = Fido2Source.EXTERNAL_USB,
            publicKey = skPub,
            reserved = reserved,
        )
    }

    override fun encodePrivateKey(
        s: SecureByteArrayOutputStream,
        key: SshSkEcdsaPrivateKey,
        pubKey: SkEcdsaPublicKey?,
    ): String {
        val effectivePub = pubKey ?: key.skPublicKey
        val q = SshSkKeys.encodeRawNistP256PublicKey(effectivePub.delegatePublicKey)
        val handle = key.keyHandle
        val reserved = key.reserved
        KeyEntryResolver.encodeString(s, ECCurves.nistp256.name)
        KeyEntryResolver.writeRLEBytes(s, q, 0, q.size)
        KeyEntryResolver.encodeString(s, key.application)
        s.write(key.flags.toInt() and 0xFF)
        KeyEntryResolver.writeRLEBytes(s, handle, 0, handle.size)
        KeyEntryResolver.writeRLEBytes(s, reserved, 0, reserved.size)
        return SshSkKeys.KEY_TYPE_ECDSA_SK
    }

    override fun isPublicKeyRecoverySupported(): Boolean = true

    override fun recoverPublicKey(prvKey: SshSkEcdsaPrivateKey): SkEcdsaPublicKey = prvKey.skPublicKey

    override fun clonePublicKey(key: SkEcdsaPublicKey?): SkEcdsaPublicKey? {
        return SkEcdsaPublicKeyDecoderAdapter.clonePublicKey(key)
    }

    override fun clonePrivateKey(key: SshSkEcdsaPrivateKey?): SshSkEcdsaPrivateKey? {
        return SkEcdsaPublicKeyDecoderAdapter.clonePrivateKey(key)
    }
}
