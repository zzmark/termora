package app.termora.plugin.internal.ssh

import org.apache.sshd.agent.SshAgent
import org.apache.sshd.agent.SshAgentFactory as MinaSshAgentFactory
import org.apache.sshd.agent.SshAgentServer
import org.apache.sshd.agent.local.ChannelAgentForwardingFactory
import org.apache.sshd.client.auth.pubkey.UserAuthPublicKey
import org.apache.sshd.common.FactoryManager
import org.apache.sshd.common.channel.ChannelFactory
import org.apache.sshd.common.session.ConnectionService
import org.apache.sshd.common.session.Session
import org.eclipse.jgit.internal.transport.sshd.JGitClientSession
import org.eclipse.jgit.transport.SshConstants
import org.eclipse.jgit.transport.sshd.agent.ConnectorFactory
import java.io.File
import java.io.IOException

internal class SshAgentFactory(
    private val factory: ConnectorFactory,
    private val homeDir: File? = null,
) : MinaSshAgentFactory {

    override fun getChannelForwardingFactories(manager: FactoryManager?): List<ChannelFactory> {
        return listOf(ChannelAgentForwardingFactory.OPENSSH, ChannelAgentForwardingFactory.IETF)
    }

    @Throws(IOException::class)
    override fun createClient(session: Session?, manager: FactoryManager?): SshAgent? {
        val identityAgent = resolveIdentityAgent(session)
        if (SshConstants.NONE == identityAgent) {
            return null
        }
        return TermoraSshAgentClient(factory.create(identityAgent, homeDir))
    }

    @Throws(IOException::class)
    override fun createServer(service: ConnectionService?): SshAgentServer? {
        return null
    }

    internal fun resolveIdentityAgent(session: Session?): String? {
        if (session is JGitClientSession) {
            session.hostConfigEntry?.getProperty(SshConstants.IDENTITY_AGENT, null)?.let { return it }
        }
        return session?.getAttribute(UserAuthPublicKey.IDENTITY_AGENT)?.takeIf { it.isNotEmpty() }
    }
}
