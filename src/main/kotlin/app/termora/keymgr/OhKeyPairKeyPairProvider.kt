package app.termora.keymgr

import app.termora.AES.decodeBase64
import app.termora.RSA
import app.termora.ssh.mldsa.MlDsa44Ed25519PrivateKey
import app.termora.ssh.mldsa.MlDsa44Ed25519PublicKey
import app.termora.ssh.sk.SshSkKeys
import org.apache.sshd.common.config.keys.impl.ECDSAPublicKeyEntryDecoder
import org.apache.sshd.common.keyprovider.AbstractResourceKeyPairProvider
import org.apache.sshd.common.session.SessionContext
import org.apache.sshd.common.util.security.eddsa.Ed25519PublicKeyDecoder
import org.slf4j.LoggerFactory
import java.security.Key
import java.security.KeyPair
import java.security.PrivateKey
import java.security.PublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.*
import java.util.concurrent.ConcurrentHashMap

class OhKeyPairKeyPairProvider(private val id: String) : AbstractResourceKeyPairProvider<String>() {
    companion object {
        private val log = LoggerFactory.getLogger(OhKeyPairKeyPairProvider::class.java)
        private val cache = ConcurrentHashMap<String, Key>()

        fun generateKeyPair(ohKeyPair: OhKeyPair): KeyPair {
            val expectedSkKeyType = SshSkKeys.toSshKeyTypeFromOhKeyPairType(ohKeyPair.type)
            val publicKey = cache.getOrPut(ohKeyPair.publicKey) {
                when (ohKeyPair.type) {
                    OhKeyPair.TYPE_RSA -> RSA.generatePublic(ohKeyPair.publicKey.decodeBase64())
                    OhKeyPair.TYPE_ED25519 -> Ed25519PublicKeyDecoder.INSTANCE.generatePublicKey((X509EncodedKeySpec(ohKeyPair.publicKey.decodeBase64())))
                    OhKeyPair.TYPE_ECDSA_SHA2_NISTP256,
                    OhKeyPair.TYPE_ECDSA_SHA2_NISTP384,
                    OhKeyPair.TYPE_ECDSA_SHA2_NISTP521 -> ECDSAPublicKeyEntryDecoder.INSTANCE.generatePublicKey(X509EncodedKeySpec(ohKeyPair.publicKey.decodeBase64()))

                    OhKeyPair.TYPE_MLDSA44_ED25519 -> MlDsa44Ed25519PublicKey(ohKeyPair.publicKey.decodeBase64())
                    OhKeyPair.TYPE_ED25519_SK,
                    OhKeyPair.TYPE_ECDSA_SK -> SshSkKeys.decodePublicKey(ohKeyPair.publicKey.decodeBase64(), expectedSkKeyType)
                    else -> throw UnsupportedOperationException("${ohKeyPair.type} is not supported")
                }
            } as PublicKey

            val privateKey = cache.getOrPut(ohKeyPair.privateKey) {
                when (ohKeyPair.type) {
                    OhKeyPair.TYPE_RSA -> RSA.generatePrivate(ohKeyPair.privateKey.decodeBase64())
                    OhKeyPair.TYPE_ED25519 -> Ed25519PublicKeyDecoder.INSTANCE.generatePrivateKey(PKCS8EncodedKeySpec(ohKeyPair.privateKey.decodeBase64()))
                    OhKeyPair.TYPE_ECDSA_SHA2_NISTP256,
                    OhKeyPair.TYPE_ECDSA_SHA2_NISTP384,
                    OhKeyPair.TYPE_ECDSA_SHA2_NISTP521 -> ECDSAPublicKeyEntryDecoder.INSTANCE.generatePrivateKey(PKCS8EncodedKeySpec(ohKeyPair.privateKey.decodeBase64()))

                    OhKeyPair.TYPE_MLDSA44_ED25519 -> MlDsa44Ed25519PrivateKey(ohKeyPair.privateKey.decodeBase64())
                    OhKeyPair.TYPE_ED25519_SK,
                    OhKeyPair.TYPE_ECDSA_SK -> SshSkKeys.decodePrivateKey(ohKeyPair.privateKey.decodeBase64(), expectedSkKeyType)
                    else -> throw UnsupportedOperationException("${ohKeyPair.type} is not supported")
                }
            } as PrivateKey

            return KeyPair(publicKey, privateKey)

        }
    }


    override fun loadKeys(session: SessionContext?): Iterable<KeyPair> {
        val log = OhKeyPairKeyPairProvider.log
        val ohKeyPair = KeyManager.getInstance().getOhKeyPair(id)
        if (ohKeyPair == null) {
            if (log.isErrorEnabled) {
                log.error("Oh KeyPair [$id] could not be loaded")
            }
            return emptyList()
        }

        return object : Iterable<KeyPair> {
            override fun iterator(): Iterator<KeyPair> {
                val result = kotlin.runCatching { generateKeyPair(ohKeyPair) }
                if (result.isSuccess) {
                    return listOf(result.getOrThrow()).iterator()
                } else if (log.isErrorEnabled) {
                    log.error("Oh KeyPair [$id] could not be loaded.", result.exceptionOrNull())
                }
                return Collections.emptyIterator()
            }
        }
    }
}