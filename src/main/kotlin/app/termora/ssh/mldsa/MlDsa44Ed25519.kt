package app.termora.ssh.mldsa

import org.apache.sshd.common.config.keys.*
import org.apache.sshd.common.config.keys.impl.AbstractKeyEntryResolver
import org.apache.sshd.common.config.keys.loader.openssh.OpenSSHKeyPairResourceParser
import org.apache.sshd.common.session.SessionContext
import org.apache.sshd.common.signature.BuiltinSignatures
import org.apache.sshd.common.signature.Signature
import org.apache.sshd.common.signature.SignatureFactory
import org.apache.sshd.common.util.buffer.Buffer
import org.apache.sshd.common.util.buffer.BufferException
import org.apache.sshd.common.util.buffer.ByteArrayBuffer
import org.apache.sshd.common.util.buffer.keys.AbstractBufferPublicKeyParser
import org.apache.sshd.common.util.buffer.keys.BufferPublicKeyParser
import org.apache.sshd.common.util.io.output.SecureByteArrayOutputStream
import org.bouncycastle.crypto.digests.SHA512Digest
import org.bouncycastle.crypto.params.*
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.bouncycastle.crypto.signers.MLDSASigner
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.security.*
import java.util.function.ToIntFunction

/**
 * OpenSSH 10.6 `ssh-mldsa44-ed25519`（ML-DSA-44 + Ed25519 组合签名，draft-ietf-sshm-composite-sigs）。
 *
 * 公钥 1344 字节（ML-DSA-44 公钥 1312 + Ed25519 公钥 32），私钥仅保存 64 字节双种子，签名 2484 字节（2420 + 64）。
 */
object MlDsa44Ed25519 {
    const val KEY_TYPE = "ssh-mldsa44-ed25519"

    const val MLDSA44_PUBLIC_KEY_SIZE = 1312
    const val ED25519_PUBLIC_KEY_SIZE = 32
    const val COMPOSITE_PUBLIC_KEY_SIZE = MLDSA44_PUBLIC_KEY_SIZE + ED25519_PUBLIC_KEY_SIZE

    const val MLDSA44_SEED_SIZE = 32
    const val ED25519_SEED_SIZE = 32
    const val COMPOSITE_PRIVATE_KEY_SIZE = MLDSA44_SEED_SIZE + ED25519_SEED_SIZE

    const val MLDSA44_SIGNATURE_SIZE = 2420
    const val ED25519_SIGNATURE_SIZE = 64
    const val COMPOSITE_SIGNATURE_SIZE = MLDSA44_SIGNATURE_SIZE + ED25519_SIGNATURE_SIZE

    /** OpenSSH 10.6 `ssh-keygen -lf` 报告的位数 */
    const val KEY_SIZE_BITS = 512

    val COMPOSITE_PREFIX: ByteArray = "CompositeAlgorithmSignatures2025".toByteArray(StandardCharsets.US_ASCII)
    val COMPOSITE_LABEL: ByteArray = "COMPSIG-MLDSA44-Ed25519-SHA512".toByteArray(StandardCharsets.US_ASCII)

    fun generateKeyPair(): KeyPair = MlDsa44Ed25519Crypto.generateKeyPair()
}

class MlDsa44Ed25519PublicKey(rawPublicKey: ByteArray) : SshPublicKey {
    private val raw: ByteArray
    private val mldsaParams: MLDSAPublicKeyParameters
    private val ed25519Params: Ed25519PublicKeyParameters

    init {
        require(rawPublicKey.size == MlDsa44Ed25519.COMPOSITE_PUBLIC_KEY_SIZE) {
            "Invalid ${MlDsa44Ed25519.KEY_TYPE} public key length: ${rawPublicKey.size}"
        }
        raw = rawPublicKey.copyOf()
        // 校验 ML-DSA-44 与 Ed25519 公钥分量格式合法并缓存参数对象
        mldsaParams = MLDSAPublicKeyParameters(
            MLDSAParameters.ml_dsa_44,
            raw.copyOfRange(0, MlDsa44Ed25519.MLDSA44_PUBLIC_KEY_SIZE)
        )
        ed25519Params = Ed25519PublicKeyParameters(raw, MlDsa44Ed25519.MLDSA44_PUBLIC_KEY_SIZE)
    }

    fun rawBytes(): ByteArray = raw.copyOf()

    fun mldsaPublicKey(): MLDSAPublicKeyParameters = mldsaParams

    fun ed25519PublicKey(): Ed25519PublicKeyParameters = ed25519Params

    override fun getKeyType(): String = MlDsa44Ed25519.KEY_TYPE
    override fun getAlgorithm(): String = MlDsa44Ed25519.KEY_TYPE
    override fun getFormat(): String = "RAW"
    override fun getEncoded(): ByteArray = raw.copyOf()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MlDsa44Ed25519PublicKey) return false
        return raw.contentEquals(other.raw)
    }

    override fun hashCode(): Int = raw.contentHashCode()

    override fun toString(): String = "${MlDsa44Ed25519.KEY_TYPE} public key"
}

class MlDsa44Ed25519PrivateKey(rawPrivateKey: ByteArray) : PrivateKey {
    private val seed: ByteArray

    @Volatile
    private var destroyed = false

    init {
        require(rawPrivateKey.size == MlDsa44Ed25519.COMPOSITE_PRIVATE_KEY_SIZE) {
            "Invalid ${MlDsa44Ed25519.KEY_TYPE} private key length: ${rawPrivateKey.size}"
        }
        seed = rawPrivateKey.copyOf()
    }

    private fun checkNotDestroyed() {
        check(!destroyed) { "Private key has been destroyed" }
    }

    /** 64 字节双种子的副本：`mldsa_seed[32] || ed25519_seed[32]`，调用方负责清零 */
    fun rawBytes(): ByteArray {
        checkNotDestroyed()
        return seed.copyOf()
    }

    /** 32 字节 ML-DSA-44 种子的副本，调用方负责清零 */
    fun mldsaSeed(): ByteArray {
        checkNotDestroyed()
        return seed.copyOfRange(0, MlDsa44Ed25519.MLDSA44_SEED_SIZE)
    }

    /** 32 字节 Ed25519 种子的副本，调用方负责清零 */
    fun ed25519Seed(): ByteArray {
        checkNotDestroyed()
        return seed.copyOfRange(MlDsa44Ed25519.MLDSA44_SEED_SIZE, seed.size)
    }

    fun derivePublicKey(): MlDsa44Ed25519PublicKey {
        val mldsaSeed = mldsaSeed()
        val ed25519Seed = ed25519Seed()
        try {
            val mldsaPublic = MLDSAPrivateKeyParameters(MLDSAParameters.ml_dsa_44, mldsaSeed)
                .publicKeyParameters.encoded
            val ed25519Public = Ed25519PrivateKeyParameters(ed25519Seed, 0).generatePublicKey().encoded
            return MlDsa44Ed25519PublicKey(mldsaPublic + ed25519Public)
        } finally {
            mldsaSeed.fill(0)
            ed25519Seed.fill(0)
        }
    }

    override fun getAlgorithm(): String = MlDsa44Ed25519.KEY_TYPE
    override fun getFormat(): String = "RAW"
    override fun getEncoded(): ByteArray = rawBytes()

    override fun destroy() {
        destroyed = true
        seed.fill(0)
    }

    override fun isDestroyed(): Boolean = destroyed

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MlDsa44Ed25519PrivateKey) return false
        if (destroyed || other.destroyed) return false
        return MessageDigest.isEqual(seed, other.seed)
    }

    override fun hashCode(): Int = if (destroyed) 0 else seed.contentHashCode()

    override fun toString(): String = "${MlDsa44Ed25519.KEY_TYPE} private key"
}

internal object MlDsa44Ed25519Crypto {
    private val secureRandom by lazy { SecureRandom() }

    fun generateKeyPair(random: SecureRandom = secureRandom): KeyPair {
        val seed = ByteArray(MlDsa44Ed25519.COMPOSITE_PRIVATE_KEY_SIZE)
        try {
            random.nextBytes(seed)
            val privateKey = MlDsa44Ed25519PrivateKey(seed)
            return KeyPair(privateKey.derivePublicKey(), privateKey)
        } finally {
            seed.fill(0)
        }
    }

    /** `M' = Prefix || Label || len(ctx) || ctx || SHA512(M)`，SSH 下 ctx 为空 */
    fun messageRepresentative(sha512: ByteArray): ByteArray {
        require(sha512.size == 64) { "SHA-512 digest expected" }
        return MlDsa44Ed25519.COMPOSITE_PREFIX + MlDsa44Ed25519.COMPOSITE_LABEL + byteArrayOf(0) + sha512
    }

    fun signPreHashed(
        privateKey: MlDsa44Ed25519PrivateKey,
        sha512: ByteArray,
        random: SecureRandom = secureRandom,
    ): ByteArray {
        val mldsaSeed = privateKey.mldsaSeed()
        val ed25519Seed = privateKey.ed25519Seed()
        try {
            val m = messageRepresentative(sha512)

            val mldsa = MLDSASigner()
            mldsa.init(
                true,
                ParametersWithContext(
                    ParametersWithRandom(MLDSAPrivateKeyParameters(MLDSAParameters.ml_dsa_44, mldsaSeed), random),
                    MlDsa44Ed25519.COMPOSITE_LABEL
                )
            )
            mldsa.update(m, 0, m.size)
            val mldsaSignature = mldsa.generateSignature()

            val ed25519 = Ed25519Signer()
            ed25519.init(true, Ed25519PrivateKeyParameters(ed25519Seed, 0))
            ed25519.update(m, 0, m.size)
            val ed25519Signature = ed25519.generateSignature()

            check(mldsaSignature.size == MlDsa44Ed25519.MLDSA44_SIGNATURE_SIZE) { "Unexpected ML-DSA-44 signature size" }
            check(ed25519Signature.size == MlDsa44Ed25519.ED25519_SIGNATURE_SIZE) { "Unexpected Ed25519 signature size" }
            return mldsaSignature + ed25519Signature
        } finally {
            mldsaSeed.fill(0)
            ed25519Seed.fill(0)
        }
    }

    fun verifyPreHashed(publicKey: MlDsa44Ed25519PublicKey, sha512: ByteArray, signature: ByteArray): Boolean {
        if (signature.size != MlDsa44Ed25519.COMPOSITE_SIGNATURE_SIZE) return false
        val m = messageRepresentative(sha512)
        val mldsaSignature = signature.copyOfRange(0, MlDsa44Ed25519.MLDSA44_SIGNATURE_SIZE)
        val ed25519Signature = signature.copyOfRange(MlDsa44Ed25519.MLDSA44_SIGNATURE_SIZE, signature.size)

        val mldsa = MLDSASigner()
        mldsa.init(false, ParametersWithContext(publicKey.mldsaPublicKey(), MlDsa44Ed25519.COMPOSITE_LABEL))
        mldsa.update(m, 0, m.size)
        val mldsaOk = mldsa.verifySignature(mldsaSignature)

        val ed25519 = Ed25519Signer()
        ed25519.init(false, publicKey.ed25519PublicKey())
        ed25519.update(m, 0, m.size)
        val ed25519Ok = ed25519.verifySignature(ed25519Signature)

        // 两个分量必须都验证通过
        return mldsaOk && ed25519Ok
    }
}

internal abstract class MlDsa44Ed25519KeyEntryResolver :
    AbstractKeyEntryResolver<MlDsa44Ed25519PublicKey, MlDsa44Ed25519PrivateKey>(
        MlDsa44Ed25519PublicKey::class.java,
        MlDsa44Ed25519PrivateKey::class.java,
        listOf(MlDsa44Ed25519.KEY_TYPE)
    ) {
    override fun clonePublicKey(key: MlDsa44Ed25519PublicKey?): MlDsa44Ed25519PublicKey? {
        return key?.let { MlDsa44Ed25519PublicKey(it.rawBytes()) }
    }

    override fun clonePrivateKey(key: MlDsa44Ed25519PrivateKey?): MlDsa44Ed25519PrivateKey? {
        if (key == null) return null
        val raw = key.rawBytes()
        try {
            return MlDsa44Ed25519PrivateKey(raw)
        } finally {
            raw.fill(0)
        }
    }

    override fun getKeyPairGenerator(): KeyPairGenerator {
        throw UnsupportedOperationException("${MlDsa44Ed25519.KEY_TYPE} does not use a JCA KeyPairGenerator")
    }

    override fun getKeyFactoryInstance(): KeyFactory {
        throw UnsupportedOperationException("${MlDsa44Ed25519.KEY_TYPE} does not use a JCA KeyFactory")
    }

    override fun generateKeyPair(keySize: Int): KeyPair = MlDsa44Ed25519Crypto.generateKeyPair()
}

internal class MlDsa44Ed25519PublicKeyDecoder :
    MlDsa44Ed25519KeyEntryResolver(),
    PublicKeyEntryDecoder<MlDsa44Ed25519PublicKey, MlDsa44Ed25519PrivateKey> {
    override fun encodePublicKey(s: OutputStream, key: MlDsa44Ed25519PublicKey): String {
        KeyEntryResolver.encodeString(s, MlDsa44Ed25519.KEY_TYPE)
        val raw = key.rawBytes()
        KeyEntryResolver.writeRLEBytes(s, raw, 0, raw.size)
        return MlDsa44Ed25519.KEY_TYPE
    }

    override fun decodePublicKey(
        session: SessionContext?,
        keyType: String?,
        keyData: InputStream,
        headers: MutableMap<String, String>?,
    ): MlDsa44Ed25519PublicKey {
        if (keyType != MlDsa44Ed25519.KEY_TYPE) {
            throw InvalidKeyException("Unsupported key type: $keyType")
        }
        val raw = KeyEntryResolver.readRLEBytes(keyData, MlDsa44Ed25519.COMPOSITE_PUBLIC_KEY_SIZE * 2)
        if (raw.size != MlDsa44Ed25519.COMPOSITE_PUBLIC_KEY_SIZE) {
            throw InvalidKeyException("Unexpected ${MlDsa44Ed25519.KEY_TYPE} public key size: ${raw.size}")
        }
        return MlDsa44Ed25519PublicKey(raw)
    }
}

internal class MlDsa44Ed25519PrivateKeyDecoder :
    MlDsa44Ed25519KeyEntryResolver(),
    PrivateKeyEntryDecoder<MlDsa44Ed25519PublicKey, MlDsa44Ed25519PrivateKey> {
    override fun decodePrivateKey(
        session: SessionContext?,
        keyType: String?,
        passwordProvider: FilePasswordProvider?,
        keyData: InputStream,
    ): MlDsa44Ed25519PrivateKey {
        if (keyType != MlDsa44Ed25519.KEY_TYPE) {
            throw InvalidKeyException("Unsupported key type: $keyType")
        }

        // openssh-key-v1: string pk[1344], string sk[64] (mldsa_seed || ed25519_seed)
        var pk = ByteArray(0)
        var sk = ByteArray(0)
        try {
            pk = KeyEntryResolver.readRLEBytes(keyData, MlDsa44Ed25519.COMPOSITE_PUBLIC_KEY_SIZE * 2)
            sk = KeyEntryResolver.readRLEBytes(keyData, MlDsa44Ed25519.COMPOSITE_PRIVATE_KEY_SIZE * 2)
            if (pk.size != MlDsa44Ed25519.COMPOSITE_PUBLIC_KEY_SIZE) {
                throw InvalidKeyException("Unexpected ${MlDsa44Ed25519.KEY_TYPE} public key size: ${pk.size}")
            }
            if (sk.size != MlDsa44Ed25519.COMPOSITE_PRIVATE_KEY_SIZE) {
                throw InvalidKeyException("Unexpected ${MlDsa44Ed25519.KEY_TYPE} private key size: ${sk.size}")
            }
            val privateKey = MlDsa44Ed25519PrivateKey(sk)
            if (!privateKey.derivePublicKey().rawBytes().contentEquals(pk)) {
                privateKey.destroy()
                throw InvalidKeyException("The provided public key does NOT match the private key seeds")
            }
            return privateKey
        } finally {
            sk.fill(0)
        }
    }

    override fun encodePrivateKey(
        s: SecureByteArrayOutputStream,
        key: MlDsa44Ed25519PrivateKey,
        pubKey: MlDsa44Ed25519PublicKey?,
    ): String {
        val pk = (pubKey ?: key.derivePublicKey()).rawBytes()
        val sk = key.rawBytes()
        try {
            KeyEntryResolver.writeRLEBytes(s, pk, 0, pk.size)
            KeyEntryResolver.writeRLEBytes(s, sk, 0, sk.size)
            return MlDsa44Ed25519.KEY_TYPE
        } finally {
            sk.fill(0)
        }
    }

    override fun isPublicKeyRecoverySupported(): Boolean = true

    override fun recoverPublicKey(prvKey: MlDsa44Ed25519PrivateKey): MlDsa44Ed25519PublicKey {
        return prvKey.derivePublicKey()
    }
}

internal class MlDsa44Ed25519BufferPublicKeyParser :
    AbstractBufferPublicKeyParser<MlDsa44Ed25519PublicKey>(
        MlDsa44Ed25519PublicKey::class.java,
        MlDsa44Ed25519.KEY_TYPE
    ) {
    override fun getRawPublicKey(keyType: String, buffer: Buffer): MlDsa44Ed25519PublicKey {
        val raw = buffer.bytes
        if (raw.size != MlDsa44Ed25519.COMPOSITE_PUBLIC_KEY_SIZE) {
            throw InvalidKeyException("Unexpected ${MlDsa44Ed25519.KEY_TYPE} public key size: ${raw.size}")
        }
        return MlDsa44Ed25519PublicKey(raw)
    }
}

internal class MlDsa44Ed25519Signature : Signature {
    private val digest = SHA512Digest()
    private var privateKey: MlDsa44Ed25519PrivateKey? = null
    private var publicKey: MlDsa44Ed25519PublicKey? = null

    override fun getAlgorithm(): String = MlDsa44Ed25519.KEY_TYPE

    override fun initVerifier(session: SessionContext?, key: PublicKey?) {
        publicKey = key as? MlDsa44Ed25519PublicKey
            ?: throw InvalidKeyException("Not a ${MlDsa44Ed25519.KEY_TYPE} public key: ${key?.javaClass?.name}")
        privateKey = null
        digest.reset()
    }

    override fun initSigner(session: SessionContext?, key: PrivateKey?) {
        privateKey = key as? MlDsa44Ed25519PrivateKey
            ?: throw InvalidKeyException("Not a ${MlDsa44Ed25519.KEY_TYPE} private key: ${key?.javaClass?.name}")
        publicKey = null
        digest.reset()
    }

    override fun update(session: SessionContext?, hash: ByteArray, off: Int, len: Int) {
        digest.update(hash, off, len)
    }

    override fun sign(session: SessionContext?): ByteArray {
        val key = privateKey ?: throw IllegalStateException("Signer not initialized")
        val hash = ByteArray(digest.digestSize)
        digest.doFinal(hash, 0)
        return MlDsa44Ed25519Crypto.signPreHashed(key, hash)
    }

    override fun verify(session: SessionContext?, sig: ByteArray): Boolean {
        val key = publicKey ?: throw IllegalStateException("Verifier not initialized")
        val hash = ByteArray(digest.digestSize)
        digest.doFinal(hash, 0)
        val raw = extractRawSignature(sig)
        return MlDsa44Ed25519Crypto.verifyPreHashed(key, hash, raw)
    }

    /**
     * 兼容两种形式：原始 2484 字节，或 SSH 封包 `string algo || string signature`。
     */
    private fun extractRawSignature(sig: ByteArray): ByteArray {
        if (sig.size == MlDsa44Ed25519.COMPOSITE_SIGNATURE_SIZE) {
            return sig
        }
        val buffer = ByteArrayBuffer(sig)
        val algo: String
        val raw: ByteArray
        try {
            algo = buffer.string
            raw = buffer.bytes
        } catch (e: BufferException) {
            throw SignatureException("Truncated or malformed ${MlDsa44Ed25519.KEY_TYPE} signature", e)
        }
        if (algo != MlDsa44Ed25519.KEY_TYPE) {
            throw SignatureException("Mismatched signature algorithm: $algo")
        }
        if (buffer.available() != 0) {
            throw SignatureException("Unexpected trailing data in signature")
        }
        if (raw.size != MlDsa44Ed25519.COMPOSITE_SIGNATURE_SIZE) {
            throw SignatureException("Unexpected ${MlDsa44Ed25519.KEY_TYPE} signature size: ${raw.size}")
        }
        return raw
    }
}

internal object MlDsa44Ed25519SignatureFactory : SignatureFactory {
    override fun getName(): String = MlDsa44Ed25519.KEY_TYPE
    override fun isSupported(): Boolean = true
    override fun create(): Signature = MlDsa44Ed25519Signature()
}

private val mldsaKeySizeResolver = ToIntFunction<Key> { key ->
    if (key is MlDsa44Ed25519PublicKey || key is MlDsa44Ed25519PrivateKey) {
        MlDsa44Ed25519.KEY_SIZE_BITS
    } else {
        -1
    }
}

/**
 * 把 `ssh-mldsa44-ed25519` 注册到 Apache MINA SSHD（需要 `src/main/java/org/apache/sshd` 下的 3 个扩展补丁类）。
 */
internal fun registerMlDsa44Ed25519() {
    KeyUtils.registerPublicKeyEntryDecoder(MlDsa44Ed25519PublicKeyDecoder())
    KeyUtils.registerKeySizeResolver(mldsaKeySizeResolver)
    OpenSSHKeyPairResourceParser.registerPrivateKeyEntryDecoder(MlDsa44Ed25519PrivateKeyDecoder())
    BufferPublicKeyParser.registerParser(MlDsa44Ed25519BufferPublicKeyParser())
    BuiltinSignatures.registerExtension(MlDsa44Ed25519SignatureFactory)
}
