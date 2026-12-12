package app.termora.plugin.internal.ssh

import app.termora.I18n
import org.apache.sshd.client.SshClient
import org.apache.sshd.client.auth.pubkey.UserAuthPublicKey
import org.apache.sshd.client.auth.pubkey.UserAuthPublicKeyFactory
import org.apache.sshd.client.session.ClientSession
import org.apache.sshd.common.AttributeRepository
import org.apache.sshd.common.NamedFactory
import org.apache.sshd.common.SshException
import org.apache.sshd.common.signature.Signature
import org.apache.sshd.common.util.buffer.Buffer
import java.awt.Window
import java.security.PublicKey
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

internal val PUBKEY_AUTH_ENDPOINT_KEY = AttributeRepository.AttributeKey<String>()
internal val AUTH_ABORT_EXCEPTION = AttributeRepository.AttributeKey<SshException>()
private val CONFIRMED_PUBKEY_AUTH_ALGORITHMS = AttributeRepository.AttributeKey<MutableSet<String>>()

internal class PolicyUserAuthPublicKeyFactory(
    factories: List<NamedFactory<Signature>>,
) : UserAuthPublicKeyFactory(factories) {
    override fun createUserAuth(session: ClientSession): UserAuthPublicKey {
        return PolicyUserAuthPublicKey(signatureFactories)
    }
}

private class PolicyUserAuthPublicKey(
    factories: List<NamedFactory<Signature>>?,
) : UserAuthPublicKey(factories) {
    override fun appendSignature(
        session: ClientSession,
        service: String,
        name: String,
        username: String,
        algo: String,
        key: PublicKey,
        serverKey: PublicKey?,
        buffer: Buffer,
    ): ByteArray {
        if (SshAlgorithms.isPubKeyAuthWarningAlgorithm(algo) && !isPubKeyAuthAlgorithmConfirmed(session, algo)) {
            val host = session.getAttribute(SshClients.HOST_KEY)
            val hostName = host?.name.orEmpty()
            val endpointDisplay = session.getAttribute(PUBKEY_AUTH_ENDPOINT_KEY)
                ?: host?.let { sshEndpointDisplay(it.host, it.port) }
                ?: session.connectAddress?.toString().orEmpty()
            val owner = (session.factoryManager as? SshClient)?.properties?.get("owner") as? Window
            val confirmed = SshAlgorithmWarningDialog.confirmPublicKeyAuth(
                owner = owner,
                hostName = hostName,
                address = endpointDisplay,
                algorithm = algo,
            )
            if (!confirmed) {
                val cancelException = SshException(I18n.getString("termora.ssh.warning.cancelled"))
                session.setAttribute(AUTH_ABORT_EXCEPTION, cancelException)
                session.close(true)
                throw cancelException
            }
            markPubKeyAuthAlgorithmConfirmed(session, algo)
        }
        return super.appendSignature(session, service, name, username, algo, key, serverKey, buffer)
    }

    private fun isPubKeyAuthAlgorithmConfirmed(session: ClientSession, algorithm: String): Boolean {
        val confirmed = session.getAttribute(CONFIRMED_PUBKEY_AUTH_ALGORITHMS) ?: return false
        return algorithm.lowercase(Locale.ROOT) in confirmed
    }

    private fun markPubKeyAuthAlgorithmConfirmed(session: ClientSession, algorithm: String) {
        val normalized = algorithm.lowercase(Locale.ROOT)
        synchronized(session) {
            val confirmed = session.getAttribute(CONFIRMED_PUBKEY_AUTH_ALGORITHMS)
                ?: ConcurrentHashMap.newKeySet<String>().also {
                    session.setAttribute(CONFIRMED_PUBKEY_AUTH_ALGORITHMS, it)
                }
            confirmed.add(normalized)
        }
    }
}
