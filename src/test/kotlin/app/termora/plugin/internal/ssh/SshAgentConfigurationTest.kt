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

    @Test
    fun threeLayerPriorityPrefersHostThenSettingsThenMacSocketThenSystemDefault() {
        assertEquals(
            "\\\\.\\pipe\\host-agent",
            SshAgentConfiguration.resolve(
                persistedValue = "\\\\.\\pipe\\host-agent",
                isWindows = true,
                isMacOS = false,
                defaultSettingValue = "\\\\.\\pipe\\settings-agent",
            ),
        )
        assertEquals(
            "\\\\.\\pipe\\settings-agent",
            SshAgentConfiguration.resolve(
                persistedValue = "",
                isWindows = true,
                isMacOS = false,
                defaultSettingValue = "\\\\.\\pipe\\settings-agent",
            ),
        )
        assertEquals(
            "/Users/mark/.1password/agent.sock",
            SshAgentConfiguration.resolve(
                persistedValue = "\\\\.\\pipe\\windows-only",
                isWindows = false,
                isMacOS = true,
                specialMacSocket = "/tmp/termora-agent.sock",
                defaultSettingValue = "/Users/mark/.1password/agent.sock",
            ),
        )
        assertEquals(
            "/tmp/termora-agent.sock",
            SshAgentConfiguration.resolve(
                persistedValue = "",
                isWindows = false,
                isMacOS = true,
                specialMacSocket = "/tmp/termora-agent.sock",
                defaultSettingValue = "",
            ),
        )
        assertNull(
            SshAgentConfiguration.resolve(
                persistedValue = "SSH_AUTH_SOCK",
                isWindows = false,
                isMacOS = false,
                defaultSettingValue = "\\\\.\\pipe\\windows-only",
            )
        )
    }

    @Test
    fun persistedHostValuePreservesIncompatibleCrossPlatformEndpointUnlessUserModified() {
        assertEquals(
            "\\\\.\\pipe\\openssh-ssh-agent",
            SshAgentConfiguration.persistedHostValue(
                selectedExplicitValue = "",
                userModified = false,
                originalPersistedValue = "\\\\.\\pipe\\openssh-ssh-agent",
                isWindows = false,
            ),
        )
        assertEquals(
            "",
            SshAgentConfiguration.persistedHostValue(
                selectedExplicitValue = "",
                userModified = true,
                originalPersistedValue = "\\\\.\\pipe\\openssh-ssh-agent",
                isWindows = false,
            ),
        )
        assertEquals(
            "/Users/mark/.1password/agent.sock",
            SshAgentConfiguration.persistedHostValue(
                selectedExplicitValue = "/Users/mark/.1password/agent.sock",
                userModified = true,
                originalPersistedValue = "\\\\.\\pipe\\openssh-ssh-agent",
                isWindows = false,
            ),
        )
    }

    @Test
    fun persistedValueAndEffectiveDefaultDisplaySupportCustomUnixSocket() {
        assertEquals(
            "/Users/mark/.1password/agent.sock",
            SshAgentConfiguration.persistedValue("/Users/mark/.1password/agent.sock", isWindows = false),
        )
        assertEquals(
            "",
            SshAgentConfiguration.persistedValue("SSH_AUTH_SOCK", isWindows = false),
        )
        assertEquals(
            "/Users/mark/.1password/agent.sock",
            SshAgentConfiguration.effectiveDefaultDisplay(
                defaultSettingValue = "/Users/mark/.1password/agent.sock",
                isWindows = false,
                isMacOS = true,
                specialMacSocket = "/tmp/termora-agent.sock",
            ),
        )
        assertEquals(
            "/tmp/termora-agent.sock",
            SshAgentConfiguration.effectiveDefaultDisplay(
                defaultSettingValue = "\\\\.\\pipe\\incompatible",
                isWindows = false,
                isMacOS = true,
                specialMacSocket = "/tmp/termora-agent.sock",
            ),
        )
        assertNull(
            SshAgentConfiguration.effectiveDefaultDisplay(
                defaultSettingValue = "",
                isWindows = true,
                isMacOS = false,
            )
        )
    }
}
