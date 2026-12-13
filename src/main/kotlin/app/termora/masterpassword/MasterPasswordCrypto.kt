package app.termora.masterpassword

import app.termora.Application
import app.termora.AES
import app.termora.PBKDF2
import app.termora.AES.decodeBase64
import app.termora.AES.encodeBase64String
import java.security.MessageDigest
import java.util.Arrays
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 主密码相关的纯加解密函数。无 DB、无 UI 依赖，完全可单测。
 *
 * 存储格式：base64( iv[12] || AES-GCM-ciphertext )
 */
object MasterPasswordCrypto {

    private const val IV_SIZE = 12
    const val DEFAULT_PBKDF2_ITERATIONS = 210_000
    private const val KEY_LENGTH_BITS = 256
    private val FIDO2_HMAC_HKDF_INFO = "termora-master-password-fido2-hmac-v1".toByteArray(Charsets.UTF_8)

    /** 生成新的 PBKDF2 salt（base64，16 字节随机）。 */
    fun newKdfSalt(): String = AES.randomBytes(16).encodeBase64String()

    /** 生成新的 FIDO2 hmac-secret 输入 salt（32 字节随机）。 */
    fun newHmacSalt(): ByteArray = AES.randomBytes(32)

    /** main-password → DbSecret 加密。 */
    fun encryptWithMainPassword(
        mainPassword: CharArray,
        kdfSalt: String,
        secret: DbSecret,
        iterations: Int = DEFAULT_PBKDF2_ITERATIONS,
    ): String {
        val key = deriveMainKey(mainPassword, kdfSalt, iterations)
        return try {
            encryptWithKey(key, secret)
        } finally {
            Arrays.fill(key, 0.toByte())
        }
    }

    /** main-password 解密；GCM 校验失败（密码错）返回 null。 */
    fun decryptWithMainPassword(
        mainPassword: CharArray,
        kdfSalt: String,
        enc: String,
        iterations: Int = DEFAULT_PBKDF2_ITERATIONS,
    ): DbSecret? {
        val key = deriveMainKey(mainPassword, kdfSalt, iterations)
        return try {
            decryptWithKey(key, enc)
        } finally {
            Arrays.fill(key, 0.toByte())
        }
    }

    /** ssh-key 签名 → AES key（SHA-256，确定性）。 */
    fun deriveSshKey(signature: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(signature)

    /**
     * FIDO2 hmac-secret 32B 输出 → 32B AES-256 KEK（带域分离的 HKDF-SHA256-Expand 单块）。
     */
    fun deriveFido2HmacKey(hmacSecret: ByteArray): ByteArray {
        require(hmacSecret.size == 32) { "FIDO2 hmac-secret must be 32 bytes" }
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(hmacSecret, "HmacSHA256"))
        mac.update(FIDO2_HMAC_HKDF_INFO)
        mac.update(0x01)
        return mac.doFinal()
    }

    /** 通用 key → DbSecret 加密。 */
    fun encryptWithKey(key: ByteArray, secret: DbSecret): String {
        require(key.size == 32) { "AES-256 key must be 32 bytes" }
        val iv = AES.randomBytes(IV_SIZE)
        val plaintext = Application.ohMyJson.encodeToString(DbSecret.serializer(), secret).toByteArray(Charsets.UTF_8)
        val ct = AES.GCM.encrypt(key, iv, plaintext)
        return (iv + ct).encodeBase64String()
    }

    /** 通用 key 解密；失败返回 null。 */
    fun decryptWithKey(key: ByteArray, enc: String): DbSecret? {
        require(key.size == 32) { "AES-256 key must be 32 bytes" }
        return runCatching {
            val blob = enc.decodeBase64()
            val iv = blob.copyOfRange(0, IV_SIZE)
            val ct = blob.copyOfRange(IV_SIZE, blob.size)
            val plain = AES.GCM.decrypt(key, iv, ct)
            Application.ohMyJson.decodeFromString(DbSecret.serializer(), plain.toString(Charsets.UTF_8))
        }.getOrNull()
    }

    private fun deriveMainKey(mainPassword: CharArray, kdfSalt: String, iterations: Int): ByteArray =
        PBKDF2.hash(kdfSalt.decodeBase64(), mainPassword, iterations, KEY_LENGTH_BITS)
}
