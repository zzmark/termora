package app.termora.fido2

import app.termora.fido2.provider.linux.LinuxLibFido2Provider
import app.termora.fido2.provider.macos.MacLibFido2Provider
import app.termora.fido2.provider.macos.MacSecureEnclaveProvider
import app.termora.fido2.provider.windows.WinWebAuthnProvider
import app.termora.fido2.ui.SwingFido2Interaction
import com.formdev.flatlaf.util.SystemInfo
import java.awt.Window

/**
 * Pure FIDO2 / WebAuthn service facade exposed by `app.termora.fido2`.
 *
 * This class and [Fido2Models] form the complete public API surface of the FIDO2 module.
 * All providers, native bindings, CBOR/COSE parsers, and Swing interaction helpers remain
 * strictly `internal`.
 */
class Fido2Service internal constructor(
    private val providers: List<Fido2Provider>,
    private val platformOs: PlatformOs = PlatformOs.current(),
) {

    internal enum class PlatformOs {
        WINDOWS,
        MACOS,
        LINUX,
        OTHER;

        companion object {
            fun current(): PlatformOs = when {
                SystemInfo.isWindows -> WINDOWS
                SystemInfo.isMacOS -> MACOS
                SystemInfo.isLinux -> LINUX
                else -> OTHER
            }
        }
    }

    private val providersBySource: Map<Fido2Source, Fido2Provider> =
        providers.associateBy { it.source }

    companion object {
        private val defaultInstance: Fido2Service by lazy {
            Fido2Service(createDefaultProviders())
        }

        /**
         * Returns the process-wide [Fido2Service] without acquiring [app.termora.ApplicationScope]'s
         * monitor, so startup unlock dialogs running while `DatabaseManager.init` holds that lock
         * cannot deadlock.
         */
        fun getInstance(): Fido2Service = defaultInstance

        internal fun createDefaultProviders(platformOs: PlatformOs = PlatformOs.current()): List<Fido2Provider> {
            return when (platformOs) {
                PlatformOs.WINDOWS -> listOf(
                    WinWebAuthnProvider(Fido2Source.EXTERNAL_USB),
                    WinWebAuthnProvider(Fido2Source.WINDOWS_HELLO),
                )

                PlatformOs.MACOS -> listOf(
                    MacSecureEnclaveProvider(),
                    MacLibFido2Provider(),
                )

                PlatformOs.LINUX -> listOf(
                    LinuxLibFido2Provider(),
                )

                PlatformOs.OTHER -> emptyList()
            }
        }
    }

    /**
     * Probes capabilities for every FIDO2 provider registered on the current operating system.
     */
    fun probeAll(forceRefresh: Boolean = false): List<Fido2ProviderCapabilities> {
        return providers.map { it.capabilities(forceRefresh) }
    }

    /**
     * Returns probed capabilities for a specific [Fido2Source]. If the source is not supported on
     * the current operating system, returns a structured unavailable capability summary.
     */
    fun capabilitiesFor(source: Fido2Source, forceRefresh: Boolean = false): Fido2ProviderCapabilities {
        val provider = providersBySource[source]
        if (provider != null) {
            return provider.capabilities(forceRefresh)
        }
        val status = Fido2CapabilityStatus.unavailable(
            reason = Fido2UnavailableReason.UNSUPPORTED_BY_PLATFORM,
            detail = unsupportedSourceMessage(source),
        )
        return Fido2ProviderCapabilities(
            source = source,
            usesSystemDialog = source != Fido2Source.EXTERNAL_USB,
            available = false,
            status = status,
            supportedAlgorithms = emptySet(),
            operations = Fido2Operation.entries.associateWith { status },
            supportsResidentOption = false,
            supportsVerifyRequiredOption = false,
            supportsNoTouchOption = false,
            apiDetail = status.detail,
        )
    }

    /**
     * Creates (enrolls) a new FIDO2 credential using the requested [Fido2EnrollRequest.source].
     */
    fun enroll(
        request: Fido2EnrollRequest,
        owner: Window? = null,
        onStatus: ((String) -> Unit)? = null,
    ): Fido2Credential {
        return enroll(request, SwingFido2Interaction(owner = owner, onStatus = onStatus))
    }

    /**
     * Produces a FIDO2 assertion signature over raw unhashed [Fido2SignRequest.message] bytes.
     */
    fun sign(
        request: Fido2SignRequest,
        owner: Window? = null,
        onStatus: ((String) -> Unit)? = null,
    ): Fido2Assertion {
        return sign(request, SwingFido2Interaction(owner = owner, onStatus = onStatus))
    }

    /**
     * Lists resident (discoverable) credentials for [application] stored on [source].
     */
    fun listResident(
        source: Fido2Source,
        application: String = "ssh:",
        owner: Window? = null,
        onStatus: ((String) -> Unit)? = null,
    ): List<Fido2Credential> {
        return listResident(
            source = source,
            application = application,
            interaction = SwingFido2Interaction(owner = owner, onStatus = onStatus),
        )
    }

    internal fun enroll(
        request: Fido2EnrollRequest,
        interaction: Fido2Interaction,
    ): Fido2Credential {
        guardPlatformBoundSource(request.source, Fido2Operation.ENROLL)
        val provider = requireProvider(request.source, Fido2Operation.ENROLL)
        return provider.enroll(request, interaction)
    }

    internal fun sign(
        request: Fido2SignRequest,
        interaction: Fido2Interaction,
    ): Fido2Assertion {
        val source = request.credential.source
        guardPlatformBoundSource(source, Fido2Operation.SIGN)
        val provider = requireProvider(source, Fido2Operation.SIGN)
        return provider.sign(request, interaction)
    }

    internal fun listResident(
        source: Fido2Source,
        application: String = "ssh:",
        interaction: Fido2Interaction,
    ): List<Fido2Credential> {
        guardPlatformBoundSource(source, Fido2Operation.LIST_RESIDENT)
        val provider = requireProvider(source, Fido2Operation.LIST_RESIDENT)
        return provider.listResident(application, interaction)
    }

    /**
     * Creates (enrolls) a new FIDO2 credential with `hmac-secret` capability.
     */
    fun enrollHmacSecret(
        request: Fido2HmacEnrollRequest,
        owner: Window? = null,
        onStatus: ((String) -> Unit)? = null,
        onCancelReady: ((() -> Unit) -> Unit)? = null,
    ): Fido2HmacCredential {
        return enrollHmacSecret(
            request = request,
            interaction = SwingFido2Interaction(
                owner = owner,
                onStatus = onStatus,
                onCancelReady = onCancelReady,
            ),
        )
    }

    /**
     * Evaluates deterministic 32-byte `hmac-secret` output for [Fido2HmacSecretRequest.salt].
     */
    fun evaluateHmacSecret(
        request: Fido2HmacSecretRequest,
        owner: Window? = null,
        onStatus: ((String) -> Unit)? = null,
        onCancelReady: ((() -> Unit) -> Unit)? = null,
    ): Fido2HmacSecretResult {
        return evaluateHmacSecret(
            request = request,
            interaction = SwingFido2Interaction(
                owner = owner,
                onStatus = onStatus,
                onCancelReady = onCancelReady,
            ),
        )
    }

    internal fun enrollHmacSecret(
        request: Fido2HmacEnrollRequest,
        interaction: Fido2Interaction,
    ): Fido2HmacCredential {
        guardPlatformBoundSource(request.source, Fido2Operation.HMAC_SECRET)
        val provider = requireProvider(request.source, Fido2Operation.HMAC_SECRET)
        return provider.enrollHmacSecret(request, interaction)
    }

    internal fun evaluateHmacSecret(
        request: Fido2HmacSecretRequest,
        interaction: Fido2Interaction,
    ): Fido2HmacSecretResult {
        val source = request.credential.source
        guardPlatformBoundSource(source, Fido2Operation.HMAC_SECRET)
        val provider = requireProvider(source, Fido2Operation.HMAC_SECRET)
        return provider.evaluateHmacSecret(request, interaction)
    }

    private fun guardPlatformBoundSource(source: Fido2Source, operation: Fido2Operation) {
        if (source == Fido2Source.MAC_SECURE_ENCLAVE && platformOs != PlatformOs.MACOS) {
            throw Fido2Exception.CapabilityUnavailable(
                reason = Fido2UnavailableReason.UNSUPPORTED_BY_PLATFORM,
                source = source,
                operation = operation,
                message = "macOS Secure Enclave (Touch ID) keys are hardware-bound to the original Mac " +
                    "and cannot be used on this operating system.",
            )
        }
        if (source == Fido2Source.WINDOWS_HELLO && platformOs != PlatformOs.WINDOWS) {
            throw Fido2Exception.CapabilityUnavailable(
                reason = Fido2UnavailableReason.UNSUPPORTED_BY_PLATFORM,
                source = source,
                operation = operation,
                message = "Windows Hello keys are hardware-bound to the original Windows device " +
                    "and cannot be used on this operating system.",
            )
        }
    }

    private fun requireProvider(source: Fido2Source, operation: Fido2Operation): Fido2Provider {
        return providersBySource[source]
            ?: throw Fido2Exception.CapabilityUnavailable(
                reason = Fido2UnavailableReason.UNSUPPORTED_BY_PLATFORM,
                source = source,
                operation = operation,
                message = unsupportedSourceMessage(source),
            )
    }

    private fun unsupportedSourceMessage(source: Fido2Source): String {
        return when (source) {
            Fido2Source.MAC_SECURE_ENCLAVE ->
                "macOS Secure Enclave (Touch ID) is only available on macOS."

            Fido2Source.WINDOWS_HELLO ->
                "Windows Hello is only available on Windows."

            Fido2Source.EXTERNAL_USB ->
                "External FIDO2 security keys are not supported on this operating system."
        }
    }
}
