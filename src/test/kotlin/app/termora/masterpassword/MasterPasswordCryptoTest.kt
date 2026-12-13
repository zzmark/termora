package app.termora.masterpassword

import app.termora.AES.decodeBase64
import app.termora.AES.encodeBase64String
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MasterPasswordCryptoTest {

    private val secret = DbSecret("p4ssw0rdHex16", "saltHex12")

    @Test
    fun `main password encrypt then decrypt round-trips`() {
        val salt = MasterPasswordCrypto.newKdfSalt()
        val enc = MasterPasswordCrypto.encryptWithMainPassword("s3cret".toCharArray(), salt, secret)
        val back = MasterPasswordCrypto.decryptWithMainPassword("s3cret".toCharArray(), salt, enc)
        assertEquals(secret, back)
    }

    @Test
    fun `wrong main password returns null`() {
        val salt = MasterPasswordCrypto.newKdfSalt()
        val enc = MasterPasswordCrypto.encryptWithMainPassword("right".toCharArray(), salt, secret)
        assertNull(MasterPasswordCrypto.decryptWithMainPassword("wrong".toCharArray(), salt, enc))
    }

    @Test
    fun `different ciphertext each encryption due to random iv`() {
        val salt = MasterPasswordCrypto.newKdfSalt()
        val pwd = "pwd".toCharArray()
        val a = MasterPasswordCrypto.encryptWithMainPassword(pwd, salt, secret)
        val b = MasterPasswordCrypto.encryptWithMainPassword(pwd, salt, secret)
        assertNotEquals(a, b)                      // IV 不同 → 密文不同
        assertEquals(secret, MasterPasswordCrypto.decryptWithMainPassword(pwd, salt, a))
        assertEquals(secret, MasterPasswordCrypto.decryptWithMainPassword(pwd, salt, b))
    }

    @Test
    fun `tampered ciphertext fails to decrypt`() {
        val salt = MasterPasswordCrypto.newKdfSalt()
        val enc = MasterPasswordCrypto.encryptWithMainPassword("p".toCharArray(), salt, secret)
        val bytes = enc.decodeBase64()
        bytes[bytes.lastIndex] = (bytes.lastIndex.toByte().toInt() xor 0xFF).toByte()
        assertNull(MasterPasswordCrypto.decryptWithMainPassword("p".toCharArray(), salt, bytes.encodeBase64String()))
    }

    @Test
    fun `ssh key path round-trips and is deterministic`() {
        val key = MasterPasswordCrypto.deriveSshKey(byteArrayOf(1, 2, 3))
        val enc = MasterPasswordCrypto.encryptWithKey(key, secret)
        assertEquals(secret, MasterPasswordCrypto.decryptWithKey(key, enc))
        // 相同 signature 派生相同 key
        assertEquals(key.toList(), MasterPasswordCrypto.deriveSshKey(byteArrayOf(1, 2, 3)).toList())
        assertTrue(key.size == 32)
    }

    @Test
    fun `fido2 hmac key derivation is deterministic and domain-separated`() {
        val raw = ByteArray(32) { (0x10 + it).toByte() }
        val k1 = MasterPasswordCrypto.deriveFido2HmacKey(raw)
        val k2 = MasterPasswordCrypto.deriveFido2HmacKey(raw)
        assertEquals(32, k1.size)
        assertContentEquals(k1, k2)
        assertFalse(k1.contentEquals(raw))
        assertFalse(k1.contentEquals(MessageDigest.getInstance("SHA-256").digest(raw)))

        val enc = MasterPasswordCrypto.encryptWithKey(k1, secret)
        assertEquals(secret, MasterPasswordCrypto.decryptWithKey(k2, enc))

        assertFailsWith<IllegalArgumentException> {
            MasterPasswordCrypto.deriveFido2HmacKey(ByteArray(16))
        }
    }

    @Test
    fun `custom pbkdf2 iterations encrypt and decrypt round-trips`() {
        val salt = MasterPasswordCrypto.newKdfSalt()
        val enc = MasterPasswordCrypto.encryptWithMainPassword("pwd".toCharArray(), salt, secret, iterations = 10_000)
        assertEquals(secret, MasterPasswordCrypto.decryptWithMainPassword("pwd".toCharArray(), salt, enc, iterations = 10_000))
        assertNull(MasterPasswordCrypto.decryptWithMainPassword("pwd".toCharArray(), salt, enc, iterations = 20_000))
    }
}
