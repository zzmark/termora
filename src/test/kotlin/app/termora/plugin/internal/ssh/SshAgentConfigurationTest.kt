package app.termora.plugin.internal.ssh

import org.eclipse.jgit.internal.transport.sshd.agent.connector.PageantConnector
import org.eclipse.jgit.internal.transport.sshd.agent.connector.UnixDomainSocketConnector
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SshAgentConfigurationTest {

    @Test
    fun macOSDoesNotPersistSshAuthSock() {
        assertEquals(String(), SshAgentConfiguration.persistedValue(
            UnixDomainSocketConnector.DESCRIPTOR.identityAgent,
            isWindows = false,
        ))
    }

    @Test
    fun legacyUnixValueFallsBackToWindowsDefault() {
        assertNull(
            SshAgentConfiguration.resolve(
                UnixDomainSocketConnector.DESCRIPTOR.identityAgent,
                isWindows = true,
                isMacOS = false,
            )
        )
    }

    @Test
    fun legacyWindowsValueFallsBackToUnixDefault() {
        assertNull(
            SshAgentConfiguration.resolve(
                PageantConnector.DESCRIPTOR.identityAgent,
                isWindows = false,
                isMacOS = true,
            )
        )
    }

    @Test
    fun macOSSpecialSocketHasPriority() {
        assertEquals(
            "/tmp/termora-agent.sock",
            SshAgentConfiguration.resolve(
                PageantConnector.DESCRIPTOR.identityAgent,
                isWindows = false,
                isMacOS = true,
                specialMacSocket = "/tmp/termora-agent.sock",
            )
        )
    }

    @Test
    fun windowsAcceptsForwardSlashAndMixedCaseEndpoints() {
        for (endpoint in listOf("//./pipe/openssh-ssh-agent", "\\\\.\\PIPE\\openssh-ssh-agent", "\\\\.\\Pageant")) {
            assertEquals(
                endpoint,
                SshAgentConfiguration.resolve(endpoint, isWindows = true, isMacOS = false),
                endpoint,
            )
        }
    }

    @Test
    fun unixRejectsForwardSlashWindowsPipe() {
        assertNull(
            SshAgentConfiguration.resolve(
                "//./pipe/openssh-ssh-agent",
                isWindows = false,
                isMacOS = true,
            )
        )
    }

    @Test
    fun customUnixSocketPreservedOnUnixAndRejectedOnWindows() {
        assertEquals(
            "/tmp/custom-agent.sock",
            SshAgentConfiguration.resolve(
                "/tmp/custom-agent.sock",
                isWindows = false,
                isMacOS = true,
            )
        )
        assertNull(
            SshAgentConfiguration.resolve(
                "/tmp/custom-agent.sock",
                isWindows = true,
                isMacOS = false,
            )
        )
    }
}
