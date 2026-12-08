package app.termora.plugin.internal.ssh

import org.eclipse.jgit.internal.transport.sshd.agent.connector.PageantConnector
import org.eclipse.jgit.internal.transport.sshd.agent.connector.UnixDomainSocketConnector

/**
 * Resolves the local SSH agent without allowing platform-specific endpoints to
 * become portable Host configuration.
 */
internal object SshAgentConfiguration {

    fun persistedValue(value: String?, isWindows: Boolean): String {
        // Agent endpoints are local process details. Keep the Windows value for
        // the local UI, but macOS must never persist SSH_AUTH_SOCK.
        return if (isWindows) value.orEmpty() else String()
    }

    fun resolve(
        persistedValue: String?,
        isWindows: Boolean,
        isMacOS: Boolean,
        specialMacSocket: String? = null,
    ): String? {
        if (isMacOS && !specialMacSocket.isNullOrBlank()) {
            return specialMacSocket
        }

        val value = persistedValue?.trim().orEmpty()
        if (value.isBlank() || value == UnixDomainSocketConnector.DESCRIPTOR.identityAgent) {
            // No IdentityAgent property means JGit uses the platform default.
            return null
        }

        if (isWindows) {
            return if (isWindowsEndpoint(value)) value else null
        }

        return when {
            // Legacy Windows data (including forward-slash pipe syntax like //./pipe/...)
            // must not be treated as a Unix socket path.
            isWindowsEndpoint(value) -> null
            // Preserve a legacy custom Unix socket, if one was explicitly saved.
            value.startsWith("/") -> value
            else -> null
        }
    }

    private fun isWindowsEndpoint(value: String): Boolean {
        val normalized = value.replace('/', '\\')
        return normalized.equals(PageantConnector.DESCRIPTOR.identityAgent, ignoreCase = true)
            || normalized.startsWith("\\\\.\\pipe\\", ignoreCase = true)
    }
}
