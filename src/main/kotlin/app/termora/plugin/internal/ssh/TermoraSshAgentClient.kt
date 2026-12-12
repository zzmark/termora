package app.termora.plugin.internal.ssh

import org.apache.sshd.agent.SshAgent
import org.apache.sshd.agent.SshAgentConstants
import org.apache.sshd.agent.SshAgentKeyConstraint
import org.apache.sshd.common.SshException
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.config.keys.u2f.SecurityKeyPublicKey
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.common.session.SessionContext
import org.apache.sshd.common.util.buffer.Buffer
import org.apache.sshd.common.util.buffer.BufferException
import org.apache.sshd.common.util.buffer.BufferUtils
import org.apache.sshd.common.util.buffer.ByteArrayBuffer
import org.apache.sshd.common.util.buffer.keys.BufferPublicKeyParser
import org.apache.sshd.common.util.io.der.DERParser
import org.eclipse.jgit.transport.sshd.agent.Connector
import org.slf4j.LoggerFactory
import java.io.IOException
import java.security.KeyPair
import java.security.PublicKey
import java.util.AbstractMap
import java.util.Arrays
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Custom SSH2 [SshAgent] implementation backed by JGit's public [Connector] API.
 *
 * Compared with JGit's internal `SshAgentClient`, this client preserves the full trailing
 * payload (`string raw_sig || uint8 flags || uint32 counter`) for FIDO2/U2F
 * [SecurityKeyPublicKey] responses as expected by MINA SSHD's `UserAuthPublicKey` and
 * `AbstractAgentClient`, and notifies the active [SessionContext] before issuing a blocking
 * `SSH2_AGENTC_SIGN_REQUEST` RPC.
 */
internal class TermoraSshAgentClient(
    private val connector: Connector?,
) : SshAgent {

    private val closed = AtomicBoolean()

    private fun open(debugging: Boolean): Boolean {
        if (closed.get()) {
            if (debugging) {
                log.debug("SSH agent connection already closed")
            }
            return false
        }
        return try {
            val connected = connector != null && connector.connect()
            if (!connected && debugging) {
                log.debug("No SSH agent")
            }
            connected
        } catch (e: IOException) {
            if (debugging) {
                log.debug("No SSH agent", e)
            }
            throw e
        }
    }

    @Throws(IOException::class)
    override fun close() {
        if (!closed.getAndSet(true) && connector != null) {
            connector.close()
        }
    }

    override fun isOpen(): Boolean = !closed.get()

    @Throws(IOException::class)
    override fun getIdentities(): Iterable<Map.Entry<PublicKey, String>> {
        val debugging = log.isDebugEnabled
        if (!open(debugging)) {
            return emptyList()
        }
        if (debugging) {
            log.debug("Requesting identities from SSH agent")
        }
        return try {
            val reply = rpc(SshAgentConstants.SSH2_AGENTC_REQUEST_IDENTITIES)
            val cmd = reply.byte
            if (cmd != SshAgentConstants.SSH2_AGENT_IDENTITIES_ANSWER) {
                throw SshException(
                    "Unexpected SSH agent reply: ${SshAgentConstants.getCommandMessageName(cmd.toInt() and 0xFF)}"
                )
            }
            val numberOfKeys = reply.int
            if (numberOfKeys < 0 || numberOfKeys > MAX_NUMBER_OF_KEYS) {
                throw SshException("Invalid number of keys returned by SSH agent: $numberOfKeys")
            }
            if (numberOfKeys == 0) {
                if (debugging) {
                    log.debug("SSH agent has no keys")
                }
                return emptyList()
            }
            if (debugging) {
                log.debug("Got {} key(s) from the SSH agent", numberOfKeys)
            }
            val tracing = log.isTraceEnabled
            val keys = ArrayList<Map.Entry<PublicKey, String>>(numberOfKeys)
            repeat(numberOfKeys) {
                val key = readKey(reply)
                val comment = reply.string
                if (key != null) {
                    if (tracing) {
                        log.trace(
                            "Got SSH agent {} key: {} {}",
                            KeyUtils.getKeyType(key),
                            KeyUtils.getFingerPrint(key),
                            comment,
                        )
                    }
                    keys.add(AbstractMap.SimpleImmutableEntry(key, comment))
                }
            }
            keys
        } catch (e: BufferException) {
            throw SshException("Short read from SSH agent response", e)
        }
    }

    @Throws(IOException::class)
    override fun sign(
        session: SessionContext?,
        key: PublicKey,
        algo: String?,
        data: ByteArray,
    ): Map.Entry<String, ByteArray>? {
        val debugging = log.isDebugEnabled
        val keyType = KeyUtils.getKeyType(key)
            ?: throw IllegalArgumentException("Unsupported public key type: ${key.javaClass.name}")
        val signatureAlgorithm = if (!algo.isNullOrEmpty()) {
            if (KeyUtils.getCanonicalKeyType(algo) != keyType) {
                throw IllegalArgumentException(
                    "Invalid signature algorithm '$algo' for key type '$keyType'"
                )
            }
            algo
        } else {
            keyType
        }
        if (!open(debugging)) {
            return null
        }

        val flags = signFlagsFor(signatureAlgorithm)
        val msg = ByteArrayBuffer()
        msg.putInt(0L)
        msg.putByte(SshAgentConstants.SSH2_AGENTC_SIGN_REQUEST)
        msg.putPublicKey(key)
        msg.putBytes(data)
        msg.putInt(flags.toLong())

        if (debugging) {
            log.debug(
                "sign({}): signing request to SSH agent for {} key, {} signature; flags={}",
                session,
                keyType,
                signatureAlgorithm,
                flags,
            )
        }

        notifyAgentSigning(session)

        val reply = rpc(SshAgentConstants.SSH2_AGENTC_SIGN_REQUEST, msg.compactData)
        return try {
            val cmd = reply.byte
            if (cmd != SshAgentConstants.SSH2_AGENT_SIGN_RESPONSE) {
                throw SshException(
                    "Unexpected SSH agent reply: ${SshAgentConstants.getCommandMessageName(cmd.toInt() and 0xFF)}"
                )
            }
            val result = decodeSignResponse(key, reply.bytes)
            if (log.isTraceEnabled) {
                log.trace(
                    "sign({}): signature reply from SSH agent for {} key: {} signature={}",
                    session,
                    keyType,
                    result.key,
                    BufferUtils.toHex(result.value, 0, result.value.size, ':'),
                )
            } else if (debugging) {
                log.debug(
                    "sign({}): signature reply from SSH agent for {} key, {} signature",
                    session,
                    keyType,
                    result.key,
                )
            }
            result
        } catch (e: BufferException) {
            throw SshException("Short read from SSH agent response", e)
        }
    }

    @Throws(IOException::class)
    override fun addIdentity(
        key: KeyPair,
        comment: String?,
        vararg constraints: SshAgentKeyConstraint,
    ) {
        val debugging = log.isDebugEnabled
        if (!open(debugging)) {
            return
        }
        val requestCmd = if (constraints.isNotEmpty()) {
            SshAgentConstants.SSH2_AGENTC_ADD_ID_CONSTRAINED
        } else {
            SshAgentConstants.SSH2_AGENTC_ADD_IDENTITY
        }
        val msg = ByteArrayBuffer()
        val message: ByteArray
        try {
            msg.putInt(0L)
            msg.putByte(requestCmd)
            val keyType = KeyUtils.getKeyType(key)
            if (KeyPairProvider.SSH_ED25519 == keyType) {
                putEd25519Key(msg, key)
            } else {
                msg.putKeyPair(key)
            }
            msg.putString(comment ?: "")
            for (constraint in constraints) {
                constraint.put(msg)
            }
            if (debugging) {
                log.debug(
                    "addIdentity: adding {} key {} to SSH agent; comment {}",
                    keyType,
                    KeyUtils.getFingerPrint(key.public),
                    comment,
                )
            }
            message = msg.compactData
        } finally {
            msg.clear()
        }
        val reply = try {
            rpc(requestCmd, message)
        } finally {
            Arrays.fill(message, 0.toByte())
        }
        val replyLength = reply.available()
        if (replyLength != 1) {
            throw SshException("Unexpected SSH agent reply length: expected 1, got $replyLength")
        }
        val replyCmd = reply.byte
        if (replyCmd != SshAgentConstants.SSH_AGENT_SUCCESS) {
            throw SshException(
                "Unexpected SSH agent reply: ${SshAgentConstants.getCommandMessageName(replyCmd.toInt() and 0xFF)}"
            )
        }
    }

    override fun removeIdentity(key: PublicKey) {
        throw UnsupportedOperationException()
    }

    override fun removeAllIdentities() {
        throw UnsupportedOperationException()
    }

    private fun notifyAgentSigning(session: SessionContext?) {
        val reporter = session?.getAttribute(SshClients.AGENT_SIGNING_REPORTER) ?: return
        try {
            reporter.invoke()
        } catch (e: Exception) {
            log.warn("Failed to report SSH agent signing status", e)
        }
    }

    @Throws(IOException::class)
    private fun rpc(command: Byte, message: ByteArray): Buffer {
        val response = connector!!.rpc(command, message)
            ?: throw SshException(
                "SSH agent returned no response for ${SshAgentConstants.getCommandMessageName(command.toInt() and 0xFF)}"
            )
        return ByteArrayBuffer(response)
    }

    @Throws(IOException::class)
    private fun rpc(command: Byte): Buffer {
        val response = connector!!.rpc(command)
            ?: throw SshException(
                "SSH agent returned no response for ${SshAgentConstants.getCommandMessageName(command.toInt() and 0xFF)}"
            )
        return ByteArrayBuffer(response)
    }

    companion object {
        private val log = LoggerFactory.getLogger(TermoraSshAgentClient::class.java)

        // OpenSSH limit
        private const val MAX_NUMBER_OF_KEYS = 2048

        internal const val SSH_AGENT_RSA_SHA2_256 = 0x02
        internal const val SSH_AGENT_RSA_SHA2_512 = 0x04

        internal fun signFlagsFor(signatureAlgorithm: String): Int = when (signatureAlgorithm) {
            KeyUtils.RSA_SHA512_KEY_TYPE_ALIAS,
            KeyUtils.RSA_SHA512_CERT_TYPE_ALIAS -> SSH_AGENT_RSA_SHA2_512
            KeyUtils.RSA_SHA256_KEY_TYPE_ALIAS,
            KeyUtils.RSA_SHA256_CERT_TYPE_ALIAS -> SSH_AGENT_RSA_SHA2_256
            else -> 0
        }

        internal fun decodeSignResponse(
            key: PublicKey,
            signatureBlob: ByteArray,
        ): Map.Entry<String, ByteArray> {
            val signatureReply = ByteArrayBuffer(signatureBlob)
            val actualAlgorithm = signatureReply.string
            val signature = if (key is SecurityKeyPublicKey<*>) {
                val remaining = signatureReply.available()
                if (remaining <= 0) {
                    throw BufferException("Empty security key signature payload from SSH agent")
                }
                ByteArray(remaining).also { signatureReply.getRawBytes(it) }
            } else {
                signatureReply.bytes
            }
            return AbstractMap.SimpleImmutableEntry(actualAlgorithm, signature)
        }

        @Throws(BufferException::class)
        private fun readKey(buffer: Buffer): PublicKey? {
            val endOfBuffer = buffer.wpos()
            val keyLength = buffer.int
            if (keyLength <= 0 || keyLength > buffer.available()) {
                throw BufferException(
                    "Invalid SSH agent key length $keyLength at rpos=${buffer.rpos()}, wpos=$endOfBuffer"
                )
            }
            val afterKey = buffer.rpos() + keyLength
            buffer.wpos(afterKey)
            return try {
                buffer.getRawPublicKey(BufferPublicKeyParser.DEFAULT)
            } catch (e: Exception) {
                log.warn("Skipping unsupported key from SSH agent", e)
                null
            } finally {
                buffer.wpos(endOfBuffer)
                buffer.rpos(afterKey)
            }
        }

        @Throws(IOException::class)
        private fun putEd25519Key(msg: Buffer, key: KeyPair) {
            val tmp = ByteArrayBuffer(36)
            tmp.putRawPublicKeyBytes(key.public)
            val publicBytes = tmp.bytes
            msg.putString(KeyPairProvider.SSH_ED25519)
            msg.putBytes(publicBytes)
            val pk = key.private
            val format = pk.format
            if (!"PKCS#8".equals(format, ignoreCase = true)) {
                throw IOException("Unsupported Ed25519 private key format: $format")
            }
            var privateBytes: ByteArray? = null
            val encoded = pk.encoded
            try {
                privateBytes = asn1Parse(encoded, 32)
                val combined = privateBytes.copyOf(64)
                Arrays.fill(privateBytes, 0.toByte())
                privateBytes = combined
                System.arraycopy(publicBytes, 0, privateBytes, 32, 32)
                msg.putBytes(privateBytes)
            } finally {
                privateBytes?.let { Arrays.fill(it, 0.toByte()) }
                Arrays.fill(encoded, 0.toByte())
            }
        }

        @Throws(IOException::class)
        private fun asn1Parse(encoded: ByteArray, n: Int): ByteArray {
            var privateKey: ByteArray? = null
            try {
                DERParser(encoded, 0, encoded.size).use { byteParser ->
                    byteParser.readObject().createParser().use { oneAsymmetricKey ->
                        oneAsymmetricKey.readObject() // skip version
                        oneAsymmetricKey.readObject() // skip algorithm identifier
                        privateKey = oneAsymmetricKey.readObject().value
                        val raw = privateKey!!
                        return raw.copyOfRange(raw.size - n, raw.size)
                    }
                }
            } finally {
                privateKey?.let { Arrays.fill(it, 0.toByte()) }
            }
        }
    }
}
