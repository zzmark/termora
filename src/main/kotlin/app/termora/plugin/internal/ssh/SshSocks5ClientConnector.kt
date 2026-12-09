package app.termora.plugin.internal.ssh

import org.apache.sshd.client.session.ClientSession
import org.apache.sshd.common.io.IoSession
import org.apache.sshd.common.util.Readable
import org.apache.sshd.common.util.buffer.BufferUtils
import org.apache.sshd.common.util.buffer.ByteArrayBuffer
import org.eclipse.jgit.internal.transport.sshd.proxy.AbstractClientProxyConnector
import org.eclipse.jgit.transport.SshConstants
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.IDN
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.CharBuffer
import java.util.Arrays

/**
 * RFC 1928 / RFC 1929 SOCKS5 proxy connector for Apache MINA SSHD / JGit sessions.
 *
 * Replaces JGit 7.8.1's `Socks5ClientConnector`, which stops after reading only `VER` and `REP`
 * of the CONNECT reply and forwards the unread `RSV + ATYP + BND.ADDR + BND.PORT` bytes into
 * the SSH stream ahead of the server identification banner.
 */
internal class SshSocks5ClientConnector(
    proxyAddress: InetSocketAddress,
    remoteAddress: InetSocketAddress,
    proxyUser: String? = null,
    proxyPassword: CharArray? = null,
) : AbstractClientProxyConnector(proxyAddress, remoteAddress, proxyUser, proxyPassword) {

    private enum class ProtocolState {
        NONE,
        AWAITING_METHOD,
        AWAITING_AUTH_REPLY,
        AWAITING_CONNECT_REPLY,
        CONNECTED,
        FAILED,
    }

    private sealed interface StepAction {
        data object NeedMoreData : StepAction
        data object SendPasswordAuth : StepAction
        data object SendConnectRequest : StepAction
        class Completed(val trailingBytes: ByteArray?) : StepAction
    }

    private val stateLock = Any()
    private val pending = ByteArrayOutputStream()
    private var state = ProtocolState.NONE
    private var offeredMethods = ByteArray(0)

    override fun sendClientProxyMetadata(sshSession: ClientSession) {
        init(sshSession)
        val ioSession = sshSession.ioSession
        val methods = if (!proxyUser.isNullOrBlank()) {
            byteArrayOf(AUTH_PASSWORD, AUTH_NONE)
        } else {
            byteArrayOf(AUTH_NONE)
        }
        val packet = ByteArrayBuffer(2 + methods.size, false).apply {
            putByte(SOCKS_VERSION_5)
            putByte(methods.size.toByte())
            putRawBytes(methods)
        }
        synchronized(stateLock) {
            pending.reset()
            offeredMethods = methods
            state = ProtocolState.AWAITING_METHOD
        }
        try {
            try {
                ioSession.writeBuffer(packet).verify(getTimeout())
            } finally {
                packet.clear(true)
            }
        } catch (e: Exception) {
            fail(e)
            throw e
        }
    }

    override fun messageReceived(session: IoSession, buffer: Readable) {
        val available = buffer.available()
        if (available <= 0) return
        val chunk = ByteArray(available)
        buffer.getRawBytes(chunk, 0, available)

        try {
            val action = synchronized(stateLock) {
                if (state == ProtocolState.CONNECTED || state == ProtocolState.FAILED) {
                    throw IOException("Unexpected SOCKS5 data in state $state from $proxyAddress (${BufferUtils.toHex(*chunk)})")
                }
                pending.write(chunk)
                val bytes = pending.toByteArray()
                when (state) {
                    ProtocolState.AWAITING_METHOD -> handleMethodSelection(bytes)
                    ProtocolState.AWAITING_AUTH_REPLY -> handleAuthReply(bytes)
                    ProtocolState.AWAITING_CONNECT_REPLY -> handleConnectReply(bytes)
                    ProtocolState.NONE, ProtocolState.CONNECTED, ProtocolState.FAILED ->
                        throw IOException("Invalid SOCKS5 state $state for $proxyAddress")
                }
            }

            when (action) {
                StepAction.NeedMoreData -> Unit
                StepAction.SendPasswordAuth -> sendPasswordAuth(session)
                StepAction.SendConnectRequest -> {
                    clearPassword()
                    sendConnectRequest(session)
                }
                is StepAction.Completed -> {
                    clearPassword()
                    val trailingBuffer = action.trailingBytes?.let { ByteArrayBuffer(it) }
                    setDone(true, trailingBuffer)
                }
            }
        } catch (e: Exception) {
            fail(e)
            throw e
        }
    }

    private fun handleMethodSelection(bytes: ByteArray): StepAction {
        if (bytes.size < 2) return StepAction.NeedMoreData
        if (bytes[0] != SOCKS_VERSION_5) {
            throw IOException("Unexpected SOCKS version ${bytes[0].toInt() and 0xFF} from $proxyAddress")
        }
        val selectedMethod = bytes[1]
        if (selectedMethod == AUTH_NO_ACCEPTABLE || offeredMethods.none { it == selectedMethod }) {
            throw IOException(
                "SOCKS5 proxy $proxyAddress rejected authentication methods (selected=0x%02x)".format(selectedMethod.toInt() and 0xFF)
            )
        }
        consumePrefix(bytes, 2)
        return when (selectedMethod) {
            AUTH_NONE -> {
                state = ProtocolState.AWAITING_CONNECT_REPLY
                StepAction.SendConnectRequest
            }
            AUTH_PASSWORD -> {
                state = ProtocolState.AWAITING_AUTH_REPLY
                StepAction.SendPasswordAuth
            }
            else -> throw IOException("Unsupported SOCKS5 auth method 0x%02x from $proxyAddress".format(selectedMethod.toInt() and 0xFF))
        }
    }

    private fun handleAuthReply(bytes: ByteArray): StepAction {
        if (bytes.size < 2) return StepAction.NeedMoreData
        val authVersion = bytes[0]
        val status = bytes[1]
        consumePrefix(bytes, 2)
        if (authVersion != AUTH_USERNAME_PASSWORD_VERSION || status != REPLY_SUCCESS) {
            throw IOException(
                "SOCKS5 username/password authentication failed at $proxyAddress (version=${authVersion.toInt() and 0xFF}, status=0x%02x)"
                    .format(status.toInt() and 0xFF)
            )
        }
        state = ProtocolState.AWAITING_CONNECT_REPLY
        return StepAction.SendConnectRequest
    }

    private fun handleConnectReply(bytes: ByteArray): StepAction {
        if (bytes.size < 4) return StepAction.NeedMoreData
        if (bytes[0] != SOCKS_VERSION_5) {
            throw IOException("Unexpected SOCKS version ${bytes[0].toInt() and 0xFF} in CONNECT reply from $proxyAddress")
        }
        val reply = bytes[1]
        if (reply != REPLY_SUCCESS) {
            throw IOException(connectFailureMessage(reply))
        }
        val atyp = bytes[3]
        val replyLength = when (atyp) {
            ADDR_IPV4 -> 4 + 4 + 2
            ADDR_IPV6 -> 4 + 16 + 2
            ADDR_FQDN -> {
                if (bytes.size < 5) return StepAction.NeedMoreData
                4 + 1 + (bytes[4].toInt() and 0xFF) + 2
            }
            else -> throw IOException("Unsupported SOCKS5 bound address type 0x%02x from $proxyAddress".format(atyp.toInt() and 0xFF))
        }
        if (bytes.size < replyLength) return StepAction.NeedMoreData

        val trailing = if (bytes.size > replyLength) bytes.copyOfRange(replyLength, bytes.size) else null
        pending.reset()
        state = ProtocolState.CONNECTED
        return StepAction.Completed(trailing)
    }

    private fun sendPasswordAuth(ioSession: IoSession) {
        val userBytes = (proxyUser ?: "").toByteArray(Charsets.UTF_8)
        val passByteBuf = Charsets.UTF_8.encode(CharBuffer.wrap(proxyPassword ?: CharArray(0)))
        val passBytes = ByteArray(passByteBuf.remaining())
        passByteBuf.get(passBytes)
        if (passByteBuf.hasArray()) {
            Arrays.fill(passByteBuf.array(), 0)
        }
        var packet: ByteArrayBuffer? = null
        try {
            if (userBytes.size !in 1..255) {
                throw IOException("SOCKS5 username length ${userBytes.size} out of range (1..255) for $proxyAddress")
            }
            if (passBytes.size > 255) {
                throw IOException("SOCKS5 password length ${passBytes.size} exceeds 255 bytes for $proxyAddress")
            }
            packet = ByteArrayBuffer(3 + userBytes.size + passBytes.size, false).apply {
                putByte(AUTH_USERNAME_PASSWORD_VERSION)
                putByte(userBytes.size.toByte())
                putRawBytes(userBytes)
                putByte(passBytes.size.toByte())
                putRawBytes(passBytes)
            }
            ioSession.writeBuffer(packet).verify(getTimeout())
        } finally {
            packet?.clear(true)
            Arrays.fill(userBytes, 0)
            Arrays.fill(passBytes, 0)
            clearPassword()
        }
    }

    private fun sendConnectRequest(ioSession: IoSession) {
        val rawHost = remoteAddress.hostString?.trim().orEmpty()
        if (rawHost.isEmpty()) {
            throw IOException("Missing target host for SOCKS5 proxy $proxyAddress")
        }
        val literal = parseIpLiteral(rawHost)
        val fqdnBytes = if (literal == null) {
            val normalized = rawHost.removePrefix("[").removeSuffix("]")
            val asciiHost = IDN.toASCII(normalized)
            asciiHost.toByteArray(Charsets.US_ASCII).also {
                if (it.size !in 1..255) {
                    throw IOException("Target host name length ${it.size} out of range (1..255) for SOCKS5: $rawHost")
                }
            }
        } else null

        val addressLength = literal?.size ?: (1 + fqdnBytes!!.size)
        val packet = ByteArrayBuffer(4 + addressLength + 2, false).apply {
            putByte(SOCKS_VERSION_5)
            putByte(CMD_CONNECT)
            putByte(0)
            when {
                literal != null -> {
                    putByte(if (literal.size == 4) ADDR_IPV4 else ADDR_IPV6)
                    putRawBytes(literal)
                }
                else -> {
                    putByte(ADDR_FQDN)
                    putByte(fqdnBytes!!.size.toByte())
                    putRawBytes(fqdnBytes)
                }
            }
            val port = remoteAddress.port.takeIf { it in 1..65535 } ?: SshConstants.SSH_DEFAULT_PORT
            putByte(((port ushr 8) and 0xFF).toByte())
            putByte((port and 0xFF).toByte())
        }
        try {
            ioSession.writeBuffer(packet).verify(getTimeout())
        } finally {
            packet.clear(true)
        }
    }

    private fun consumePrefix(bytes: ByteArray, length: Int) {
        pending.reset()
        if (bytes.size > length) {
            pending.write(bytes, length, bytes.size - length)
        }
    }

    private fun fail(cause: Exception) {
        synchronized(stateLock) {
            if (state == ProtocolState.FAILED || state == ProtocolState.CONNECTED) return
            state = ProtocolState.FAILED
            pending.reset()
        }
        clearPassword()
        try {
            setDone(false, null)
        } catch (inner: Exception) {
            cause.addSuppressed(inner)
        }
    }

    private fun connectFailureMessage(reply: Byte): String {
        val reason = when (reply) {
            REPLY_GENERAL_FAILURE -> "general SOCKS server failure"
            REPLY_NOT_ALLOWED -> "connection not allowed by ruleset"
            REPLY_NETWORK_UNREACHABLE -> "network unreachable"
            REPLY_HOST_UNREACHABLE -> "host unreachable"
            REPLY_CONNECTION_REFUSED -> "connection refused"
            REPLY_TTL_EXPIRED -> "TTL expired"
            REPLY_COMMAND_NOT_SUPPORTED -> "command not supported"
            REPLY_ADDRESS_TYPE_NOT_SUPPORTED -> "address type not supported"
            else -> "unknown reply code 0x%02x".format(reply.toInt() and 0xFF)
        }
        return "SOCKS5 proxy $proxyAddress failed to connect to $remoteAddress: $reason"
    }

    companion object {
        private const val SOCKS_VERSION_5: Byte = 5
        private const val CMD_CONNECT: Byte = 1
        private const val AUTH_NONE: Byte = 0
        private const val AUTH_PASSWORD: Byte = 2
        private const val AUTH_NO_ACCEPTABLE: Byte = (-1).toByte()
        private const val AUTH_USERNAME_PASSWORD_VERSION: Byte = 1
        private const val ADDR_IPV4: Byte = 1
        private const val ADDR_FQDN: Byte = 3
        private const val ADDR_IPV6: Byte = 4

        private const val REPLY_SUCCESS: Byte = 0
        private const val REPLY_GENERAL_FAILURE: Byte = 1
        private const val REPLY_NOT_ALLOWED: Byte = 2
        private const val REPLY_NETWORK_UNREACHABLE: Byte = 3
        private const val REPLY_HOST_UNREACHABLE: Byte = 4
        private const val REPLY_CONNECTION_REFUSED: Byte = 5
        private const val REPLY_TTL_EXPIRED: Byte = 6
        private const val REPLY_COMMAND_NOT_SUPPORTED: Byte = 7
        private const val REPLY_ADDRESS_TYPE_NOT_SUPPORTED: Byte = 8

        internal fun parseIpLiteral(host: String): ByteArray? {
            val trimmed = host.trim()
            val unwrapped = if (trimmed.startsWith("[") && trimmed.endsWith("]") && trimmed.length >= 2) {
                trimmed.substring(1, trimmed.length - 1)
            } else {
                trimmed
            }
            if (unwrapped.isEmpty()) return null
            return runCatching { InetAddress.ofLiteral(unwrapped).address }.getOrNull()
        }
    }
}
