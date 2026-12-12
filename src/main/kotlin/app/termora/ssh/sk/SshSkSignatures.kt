package app.termora.ssh.sk

import app.termora.fido2.Fido2Algorithm
import app.termora.fido2.Fido2Assertion
import app.termora.fido2.Fido2Service
import app.termora.fido2.Fido2SignRequest
import org.apache.sshd.client.SshClient
import org.apache.sshd.common.AttributeRepository
import org.apache.sshd.common.NamedFactory
import org.apache.sshd.common.session.Session
import org.apache.sshd.common.session.SessionContext
import org.apache.sshd.common.signature.BuiltinSignatures
import org.apache.sshd.common.signature.Signature
import org.apache.sshd.common.signature.SignatureFactory
import org.apache.sshd.common.util.buffer.ByteArrayBuffer
import org.slf4j.LoggerFactory
import java.awt.Window
import java.io.ByteArrayOutputStream
import java.security.InvalidKeyException
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SignatureException

/**
 * OpenSSH `sk-ssh-ed25519@openssh.com` 与 `sk-ecdsa-sha2-nistp256@openssh.com` 客户端签名工厂。
 *
 * - 验签路径完全委托 MINA SSHD 内置 [BuiltinSignatures.sk_ssh_ed25519] / [BuiltinSignatures.sk_ecdsa_sha2_nistp256]。
 * - 签名路径收集原始未哈希待签字节（严禁预哈希），通过 [Fido2Service] 请求硬件安全密钥签名，
 *   并按 MINA SSHD `UserAuthPublicKey.appendSignature` 的 `putRawBytes` 约定编码返回：
 *   - Ed25519-SK: `string rawSig[64] || uint8 flags || uint32 counter`
 *   - ECDSA-SK: `string (mpint r || mpint s) || uint8 flags || uint32 counter`
 */
object SshSkSignatures {
    private val log = LoggerFactory.getLogger(SshSkSignatures::class.java)

    /** 会话级回调：进入硬件安全密钥等待签名时触发（传入状态提示文本）。 */
    val SK_SIGNING_REPORTER = AttributeRepository.AttributeKey<(String) -> Unit>()

    /** 仅测试使用的会话级 [Fido2Service] 注入钩子。 */
    internal val FIDO2_SERVICE_OVERRIDE = AttributeRepository.AttributeKey<Fido2Service>()

    val ED25519_SK_FACTORY: SignatureFactory = SshSkClientSignatureFactory(
        keyType = SshSkKeys.KEY_TYPE_ED25519_SK,
        delegateVerifierFactory = BuiltinSignatures.sk_ssh_ed25519,
    )

    val ECDSA_SK_FACTORY: SignatureFactory = SshSkClientSignatureFactory(
        keyType = SshSkKeys.KEY_TYPE_ECDSA_SK,
        delegateVerifierFactory = BuiltinSignatures.sk_ecdsa_sha2_nistp256,
    )

    fun clientSignatureFactory(name: String): NamedFactory<Signature>? {
        val factory = when {
            name.equals(SshSkKeys.KEY_TYPE_ED25519_SK, ignoreCase = true) -> ED25519_SK_FACTORY
            name.equals(SshSkKeys.KEY_TYPE_ECDSA_SK, ignoreCase = true) -> ECDSA_SK_FACTORY
            else -> null
        }
        return factory?.takeIf { it.isSupported }
    }

    internal fun encodeAssertionSignature(algorithm: Fido2Algorithm, assertion: Fido2Assertion): ByteArray {
        val rawSigPayload = when (algorithm) {
            Fido2Algorithm.ED25519 -> {
                if (assertion.signatureRaw.size != 64) {
                    throw SignatureException("Expected 64-byte raw Ed25519 signature, got ${assertion.signatureRaw.size}")
                }
                assertion.signatureRaw
            }

            Fido2Algorithm.ECDSA_P256 -> {
                if (assertion.signatureRaw.size != 64) {
                    throw SignatureException("Expected 64-byte raw ECDSA P-256 signature, got ${assertion.signatureRaw.size}")
                }
                ByteArrayBuffer().apply {
                    putMPInt(assertion.ecdsaRBigInteger())
                    putMPInt(assertion.ecdsaSBigInteger())
                }.compactData
            }
        }

        return ByteArrayBuffer().apply {
            putBytes(rawSigPayload)
            putByte(assertion.flags)
            putUInt(assertion.counter)
        }.compactData
    }

    private class SshSkClientSignatureFactory(
        private val keyType: String,
        private val delegateVerifierFactory: SignatureFactory,
    ) : SignatureFactory {
        override fun getName(): String = keyType
        override fun isSupported(): Boolean = delegateVerifierFactory.isSupported
        override fun create(): Signature = SshSkClientSignature(keyType, delegateVerifierFactory)
    }

    private class SshSkClientSignature(
        private val keyType: String,
        private val delegateVerifierFactory: SignatureFactory,
    ) : Signature {
        private val rawMessageBuffer = ByteArrayOutputStream()
        private var privateKey: SshSkPrivateKey? = null
        private var delegateVerifier: Signature? = null

        override fun getAlgorithm(): String = keyType

        override fun initVerifier(session: SessionContext?, key: PublicKey?) {
            val verifier = delegateVerifierFactory.create()
            verifier.initVerifier(session, key)
            delegateVerifier = verifier
            privateKey = null
            rawMessageBuffer.reset()
        }

        override fun initSigner(session: SessionContext?, key: PrivateKey?) {
            val skKey = key as? SshSkPrivateKey
                ?: throw InvalidKeyException("Not an SshSkPrivateKey: ${key?.javaClass?.name}")
            if (skKey.keyType != keyType) {
                throw InvalidKeyException("Mismatched SK private key type: expected=$keyType, actual=${skKey.keyType}")
            }
            privateKey = skKey
            delegateVerifier = null
            rawMessageBuffer.reset()
        }

        override fun update(session: SessionContext?, hash: ByteArray, off: Int, len: Int) {
            val verifier = delegateVerifier
            if (verifier != null) {
                verifier.update(session, hash, off, len)
                return
            }
            if (privateKey == null) {
                throw IllegalStateException("Signature not initialized")
            }
            // 严禁预哈希：OpenSSH PROTOCOL.u2f 要求把原始待签消息交给 Fido2Service 执行单次 SHA-256
            rawMessageBuffer.write(hash, off, len)
        }

        override fun verify(session: SessionContext?, sig: ByteArray): Boolean {
            val verifier = delegateVerifier ?: throw IllegalStateException("Verifier not initialized")
            return verifier.verify(session, sig)
        }

        override fun sign(session: SessionContext?): ByteArray {
            val key = privateKey ?: throw IllegalStateException("Signer not initialized")
            val rawMessage = rawMessageBuffer.toByteArray()
            val service = session?.getAttribute(FIDO2_SERVICE_OVERRIDE) ?: Fido2Service.getInstance()
            val reporter = session?.getAttribute(SK_SIGNING_REPORTER)
            val owner = ((session as? Session)?.factoryManager as? SshClient)?.properties?.get("owner") as? Window

            val assertion = service.sign(
                request = Fido2SignRequest(
                    credential = key.toFido2Credential(),
                    message = rawMessage,
                ),
                owner = owner,
                onStatus = { status ->
                    try {
                        reporter?.invoke(status)
                    } catch (e: Exception) {
                        log.warn("Failed to report SK signing status", e)
                    }
                },
            )
            return encodeAssertionSignature(key.algorithmType, assertion)
        }
    }
}
