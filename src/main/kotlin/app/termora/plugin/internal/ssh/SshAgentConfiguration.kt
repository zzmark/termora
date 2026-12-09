package app.termora.plugin.internal.ssh

import org.eclipse.jgit.internal.transport.sshd.agent.connector.PageantConnector
import org.eclipse.jgit.internal.transport.sshd.agent.connector.UnixDomainSocketConnector

/**
 * Resolves the local SSH agent across Host > Settings-SSH > platform defaults,
 * keeping platform-incompatible endpoints non-destructive on Host edits.
 */
internal object SshAgentConfiguration {

    fun isCompatible(value: String?, isWindows: Boolean): Boolean {
        val trimmed = value?.trim().orEmpty()
        if (trimmed.isEmpty()) {
            return true
        }
        if (isWindows) {
            return isWindowsEndpoint(trimmed)
        }
        return trimmed == UnixDomainSocketConnector.DESCRIPTOR.identityAgent ||
            (!isWindowsEndpoint(trimmed) && trimmed.startsWith("/"))
    }

    fun normalizeExplicit(value: String?, isWindows: Boolean): String? {
        val trimmed = value?.trim().orEmpty()
        if (trimmed.isEmpty()) {
            return null
        }
        if (isWindows) {
            return trimmed.takeIf(::isWindowsEndpoint)
        }
        if (trimmed == UnixDomainSocketConnector.DESCRIPTOR.identityAgent) {
            return null
        }
        return trimmed.takeIf { !isWindowsEndpoint(it) && it.startsWith("/") }
    }

    fun persistedValue(value: String?, isWindows: Boolean): String {
        return normalizeExplicit(value, isWindows).orEmpty()
    }

    fun persistedHostValue(
        selectedExplicitValue: String?,
        userModified: Boolean,
        originalPersistedValue: String?,
        isWindows: Boolean,
    ): String {
        if (!userModified && !originalPersistedValue.isNullOrBlank() && !isCompatible(originalPersistedValue, isWindows)) {
            return originalPersistedValue
        }
        return normalizeExplicit(selectedExplicitValue, isWindows).orEmpty()
    }

    fun effectiveDefaultDisplay(
        defaultSettingValue: String?,
        isWindows: Boolean,
        isMacOS: Boolean,
        specialMacSocket: String? = null,
    ): String? {
        normalizeExplicit(defaultSettingValue, isWindows)?.let { return it }
        if (isMacOS && !specialMacSocket.isNullOrBlank()) {
            return specialMacSocket
        }
        return null
    }

    fun resolve(
        persistedValue: String?,
        isWindows: Boolean,
        isMacOS: Boolean,
        specialMacSocket: String? = null,
        defaultSettingValue: String? = null,
    ): String? {
        normalizeExplicit(persistedValue, isWindows)?.let { return it }
        normalizeExplicit(defaultSettingValue, isWindows)?.let { return it }
        if (isMacOS && !specialMacSocket.isNullOrBlank()) {
            return specialMacSocket
        }
        // No IdentityAgent property means JGit uses the platform default.
        return null
    }

    private fun isWindowsEndpoint(value: String): Boolean {
        val normalized = value.replace('/', '\\')
        return normalized.equals(PageantConnector.DESCRIPTOR.identityAgent, ignoreCase = true)
            || normalized.startsWith("\\\\.\\pipe\\", ignoreCase = true)
    }
}
