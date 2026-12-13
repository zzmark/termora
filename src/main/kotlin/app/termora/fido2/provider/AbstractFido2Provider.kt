package app.termora.fido2.provider

import app.termora.fido2.Fido2Assertion
import app.termora.fido2.Fido2CapabilityStatus
import app.termora.fido2.Fido2Credential
import app.termora.fido2.Fido2EnrollRequest
import app.termora.fido2.Fido2Exception
import app.termora.fido2.Fido2HmacCredential
import app.termora.fido2.Fido2HmacEnrollRequest
import app.termora.fido2.Fido2HmacSecretRequest
import app.termora.fido2.Fido2HmacSecretResult
import app.termora.fido2.Fido2Interaction
import app.termora.fido2.Fido2Operation
import app.termora.fido2.Fido2Provider
import app.termora.fido2.Fido2ProviderCapabilities
import app.termora.fido2.Fido2SignRequest
import app.termora.fido2.Fido2Source
import app.termora.fido2.Fido2UnavailableReason
import app.termora.fido2.Fido2WaitPrompt
import org.slf4j.LoggerFactory
import java.util.Arrays
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Template base class for all platform [Fido2Provider] implementations.
 *
 * Implements the 2-layer capability gate:
 * 1. [checkOsVersionGate] validates minimum OS version requirements before loading native code.
 * 2. [probeRuntimeCapabilities] probes native DLLs/dylibs/hardware and safely maps linkage or
 *    runtime errors into structured [Fido2CapabilityStatus] results.
 *
 * Also enforces pre-operation capability/parameter checks and guarantees matched
 * [Fido2Interaction.onWaiting] / [Fido2Interaction.onWaitingDone] lifecycle callbacks with
 * race-free cancellation registration.
 */
internal abstract class AbstractFido2Provider(
    final override val source: Fido2Source,
    final override val usesSystemDialog: Boolean,
) : Fido2Provider {

    private val log = LoggerFactory.getLogger(javaClass)
    private val capabilitiesLock = Any()

    @Volatile
    private var cachedCapabilities: Fido2ProviderCapabilities? = null

    final override fun capabilities(forceRefresh: Boolean): Fido2ProviderCapabilities {
        if (!forceRefresh) {
            cachedCapabilities?.let { return it }
        }
        synchronized(capabilitiesLock) {
            if (!forceRefresh) {
                cachedCapabilities?.let { return it }
            }
            val computed = computeCapabilities()
            cachedCapabilities = computed
            return computed
        }
    }

    private fun computeCapabilities(): Fido2ProviderCapabilities {
        val osGate = try {
            checkOsVersionGate()
        } catch (t: Throwable) {
            log.warn("OS version gate check failed for FIDO2 provider {}", source, t)
            Fido2CapabilityStatus.unavailable(
                reason = Fido2UnavailableReason.OS_VERSION_TOO_LOW,
                detail = t.message ?: "Failed to verify operating system version",
            )
        }

        if (!osGate.available) {
            return unavailableCapabilities(osGate, apiDetail = osGate.detail)
        }

        return try {
            probeRuntimeCapabilities()
        } catch (e: UnsatisfiedLinkError) {
            log.warn("Native library unavailable for FIDO2 provider {}", source, e)
            val status = Fido2CapabilityStatus.unavailable(
                reason = Fido2UnavailableReason.LIBRARY_MISSING,
                detail = e.message ?: "Required native FIDO2 library could not be loaded",
            )
            unavailableCapabilities(status, apiDetail = status.detail)
        } catch (e: LinkageError) {
            log.warn("Native linkage error for FIDO2 provider {}", source, e)
            val status = Fido2CapabilityStatus.unavailable(
                reason = Fido2UnavailableReason.LIBRARY_MISSING,
                detail = e.message ?: "Required native FIDO2 library failed to link",
            )
            unavailableCapabilities(status, apiDetail = status.detail)
        } catch (e: SecurityException) {
            log.warn("Permission denied probing FIDO2 provider {}", source, e)
            val status = Fido2CapabilityStatus.unavailable(
                reason = Fido2UnavailableReason.PERMISSION_DENIED,
                detail = e.message ?: "Permission denied while probing FIDO2 authenticator",
            )
            unavailableCapabilities(status, apiDetail = status.detail)
        } catch (e: Exception) {
            log.warn("Runtime capability probe failed for FIDO2 provider {}", source, e)
            val status = Fido2CapabilityStatus.unavailable(
                reason = Fido2UnavailableReason.HARDWARE_UNAVAILABLE,
                detail = e.message ?: "Failed to probe FIDO2 authenticator capabilities",
            )
            unavailableCapabilities(status, apiDetail = status.detail)
        }
    }

    final override fun enroll(request: Fido2EnrollRequest, interaction: Fido2Interaction): Fido2Credential {
        if (request.source != source) {
            throw Fido2Exception.OperationFailed(
                message = "Enroll request source ${request.source} does not match provider $source",
            )
        }
        if (request.application.isBlank()) {
            throw Fido2Exception.OperationFailed(
                message = "FIDO2 application (RP ID) must not be blank",
            )
        }
        val caps = requireOperationAvailable(Fido2Operation.ENROLL)
        if (request.algorithm !in caps.supportedAlgorithms) {
            throw Fido2Exception.CapabilityUnavailable(
                reason = Fido2UnavailableReason.UNSUPPORTED_BY_PLATFORM,
                source = source,
                operation = Fido2Operation.ENROLL,
                message = "Algorithm ${request.algorithm} is not supported by $source",
            )
        }
        if (request.residentKey && !caps.supportsResidentOption) {
            throw Fido2Exception.CapabilityUnavailable(
                reason = Fido2UnavailableReason.UNSUPPORTED_BY_PLATFORM,
                source = source,
                operation = Fido2Operation.ENROLL,
                message = "Resident (discoverable) credentials are not supported by $source",
            )
        }
        if (request.requireUserVerification && !caps.supportsVerifyRequiredOption) {
            throw Fido2Exception.CapabilityUnavailable(
                reason = Fido2UnavailableReason.UNSUPPORTED_BY_PLATFORM,
                source = source,
                operation = Fido2Operation.ENROLL,
                message = "User verification requirement is not supported by $source",
            )
        }
        if (!request.requireUserPresence && !caps.supportsNoTouchOption) {
            throw Fido2Exception.CapabilityUnavailable(
                reason = Fido2UnavailableReason.UNSUPPORTED_BY_PLATFORM,
                source = source,
                operation = Fido2Operation.ENROLL,
                message = "Disabling user presence (no-touch-required) is not supported by $source",
            )
        }

        return runWithWaiting(Fido2Operation.ENROLL, interaction) { cancelContext ->
            doEnroll(request, interaction, cancelContext)
        }
    }

    final override fun sign(request: Fido2SignRequest, interaction: Fido2Interaction): Fido2Assertion {
        val credential = request.credential
        if (credential.source != source) {
            throw Fido2Exception.OperationFailed(
                message = "Sign request credential source ${credential.source} does not match provider $source",
            )
        }
        if (credential.application.isBlank()) {
            throw Fido2Exception.OperationFailed(
                message = "FIDO2 credential application (RP ID) must not be blank",
            )
        }
        if (credential.keyHandle.isEmpty()) {
            throw Fido2Exception.OperationFailed(
                message = "FIDO2 credential key handle must not be empty",
            )
        }
        val caps = requireOperationAvailable(Fido2Operation.SIGN)
        if (credential.algorithm !in caps.supportedAlgorithms) {
            throw Fido2Exception.CapabilityUnavailable(
                reason = Fido2UnavailableReason.UNSUPPORTED_BY_PLATFORM,
                source = source,
                operation = Fido2Operation.SIGN,
                message = "Algorithm ${credential.algorithm} is not supported by $source",
            )
        }

        return runWithWaiting(Fido2Operation.SIGN, interaction) { cancelContext ->
            doSign(request, interaction, cancelContext)
        }
    }

    final override fun listResident(application: String, interaction: Fido2Interaction): List<Fido2Credential> {
        if (application.isBlank()) {
            throw Fido2Exception.OperationFailed(
                message = "FIDO2 application (RP ID) must not be blank",
            )
        }
        requireOperationAvailable(Fido2Operation.LIST_RESIDENT)

        return runWithWaiting(Fido2Operation.LIST_RESIDENT, interaction) { cancelContext ->
            doListResident(application, interaction, cancelContext)
        }
    }

    final override fun enrollHmacSecret(
        request: Fido2HmacEnrollRequest,
        interaction: Fido2Interaction,
    ): Fido2HmacCredential {
        if (request.source != source) {
            throw Fido2Exception.OperationFailed(
                message = "HMAC-secret enroll request source ${request.source} does not match provider $source",
            )
        }
        if (request.application.isBlank()) {
            throw Fido2Exception.OperationFailed(
                message = "FIDO2 application (RP ID) must not be blank",
            )
        }
        val caps = requireOperationAvailable(Fido2Operation.HMAC_SECRET)
        if (request.residentKey && !caps.supportsResidentOption) {
            throw Fido2Exception.CapabilityUnavailable(
                reason = Fido2UnavailableReason.UNSUPPORTED_BY_PLATFORM,
                source = source,
                operation = Fido2Operation.HMAC_SECRET,
                message = "Resident (discoverable) credentials are not supported by $source",
            )
        }
        if (request.requireUserVerification && !caps.supportsVerifyRequiredOption) {
            throw Fido2Exception.CapabilityUnavailable(
                reason = Fido2UnavailableReason.UNSUPPORTED_BY_PLATFORM,
                source = source,
                operation = Fido2Operation.HMAC_SECRET,
                message = "User verification requirement is not supported by $source",
            )
        }
        return runWithWaiting(Fido2Operation.HMAC_SECRET, interaction) { cancelContext ->
            doEnrollHmacSecret(request, interaction, cancelContext)
        }
    }

    final override fun evaluateHmacSecret(
        request: Fido2HmacSecretRequest,
        interaction: Fido2Interaction,
    ): Fido2HmacSecretResult {
        val credential = request.credential
        if (credential.source != source) {
            throw Fido2Exception.OperationFailed(
                message = "HMAC-secret credential source ${credential.source} does not match provider $source",
            )
        }
        if (credential.application.isBlank()) {
            throw Fido2Exception.OperationFailed(
                message = "FIDO2 credential application (RP ID) must not be blank",
            )
        }
        if (credential.credentialId.isEmpty()) {
            throw Fido2Exception.OperationFailed(
                message = "FIDO2 credential ID must not be empty",
            )
        }
        requireOperationAvailable(Fido2Operation.HMAC_SECRET)
        val result = runWithWaiting(Fido2Operation.HMAC_SECRET, interaction) { cancelContext ->
            doEvaluateHmacSecret(request, interaction, cancelContext)
        }
        val requireUv = credential.requireUserVerification || source == Fido2Source.WINDOWS_HELLO
        if (requireUv && !result.userVerified) {
            Arrays.fill(result.secret, 0.toByte())
            throw Fido2Exception.OperationFailed(
                message = "User verification was required for hmac-secret evaluation, but authenticator did not verify the user",
            )
        }
        return result
    }

    protected fun unavailableCapabilities(
        status: Fido2CapabilityStatus,
        apiDetail: String = status.detail,
    ): Fido2ProviderCapabilities {
        val opMap = Fido2Operation.entries.associateWith { status }
        return Fido2ProviderCapabilities(
            source = source,
            usesSystemDialog = usesSystemDialog,
            available = false,
            status = status,
            supportedAlgorithms = emptySet(),
            operations = opMap,
            supportsResidentOption = false,
            supportsVerifyRequiredOption = false,
            supportsNoTouchOption = false,
            apiDetail = apiDetail,
        )
    }

    protected open fun waitMessageFor(operation: Fido2Operation): String {
        return when (operation) {
            Fido2Operation.ENROLL -> when (source) {
                Fido2Source.WINDOWS_HELLO -> "Waiting for Windows Hello verification to create security key..."
                Fido2Source.MAC_SECURE_ENCLAVE -> "Waiting for Touch ID to create Secure Enclave key..."
                Fido2Source.EXTERNAL_USB -> "Touch your security key to create credential..."
            }

            Fido2Operation.SIGN -> when (source) {
                Fido2Source.WINDOWS_HELLO -> "Waiting for Windows Hello verification to sign..."
                Fido2Source.MAC_SECURE_ENCLAVE -> "Waiting for Touch ID to sign..."
                Fido2Source.EXTERNAL_USB -> "Touch your security key to verify..."
            }

            Fido2Operation.LIST_RESIDENT -> when (source) {
                Fido2Source.MAC_SECURE_ENCLAVE -> "Reading Secure Enclave resident keys..."
                else -> "Reading resident keys from security key..."
            }

            Fido2Operation.HMAC_SECRET -> when (source) {
                Fido2Source.WINDOWS_HELLO -> "Waiting for Windows Hello verification..."
                Fido2Source.MAC_SECURE_ENCLAVE -> "Waiting for Touch ID verification..."
                Fido2Source.EXTERNAL_USB -> "Touch your security key to verify..."
            }
        }
    }

    protected abstract fun checkOsVersionGate(): Fido2CapabilityStatus

    protected abstract fun probeRuntimeCapabilities(): Fido2ProviderCapabilities

    protected abstract fun doEnroll(
        request: Fido2EnrollRequest,
        interaction: Fido2Interaction,
        cancelContext: CancelContext,
    ): Fido2Credential

    protected abstract fun doSign(
        request: Fido2SignRequest,
        interaction: Fido2Interaction,
        cancelContext: CancelContext,
    ): Fido2Assertion

    protected abstract fun doListResident(
        application: String,
        interaction: Fido2Interaction,
        cancelContext: CancelContext,
    ): List<Fido2Credential>

    protected open fun doEnrollHmacSecret(
        request: Fido2HmacEnrollRequest,
        interaction: Fido2Interaction,
        cancelContext: CancelContext,
    ): Fido2HmacCredential {
        throw Fido2Exception.CapabilityUnavailable(
            reason = Fido2UnavailableReason.UNSUPPORTED_BY_PLATFORM,
            source = source,
            operation = Fido2Operation.HMAC_SECRET,
            message = "FIDO2 hmac-secret enrollment is not supported by $source",
        )
    }

    protected open fun doEvaluateHmacSecret(
        request: Fido2HmacSecretRequest,
        interaction: Fido2Interaction,
        cancelContext: CancelContext,
    ): Fido2HmacSecretResult {
        throw Fido2Exception.CapabilityUnavailable(
            reason = Fido2UnavailableReason.UNSUPPORTED_BY_PLATFORM,
            source = source,
            operation = Fido2Operation.HMAC_SECRET,
            message = "FIDO2 hmac-secret evaluation is not supported by $source",
        )
    }

    private fun requireOperationAvailable(operation: Fido2Operation): Fido2ProviderCapabilities {
        val caps = capabilities(forceRefresh = false)
        if (!caps.available) {
            val reason = caps.status.reason ?: Fido2UnavailableReason.UNSUPPORTED_BY_PLATFORM
            val detail = caps.status.detail.ifBlank { "FIDO2 source $source is unavailable ($reason)" }
            throw Fido2Exception.CapabilityUnavailable(
                reason = reason,
                source = source,
                operation = operation,
                message = detail,
            )
        }
        val opStatus = caps.operationStatus(operation)
        if (!opStatus.available) {
            val reason = opStatus.reason ?: Fido2UnavailableReason.UNSUPPORTED_BY_PLATFORM
            val detail = opStatus.detail.ifBlank { "Operation $operation is unavailable for $source ($reason)" }
            throw Fido2Exception.CapabilityUnavailable(
                reason = reason,
                source = source,
                operation = operation,
                message = detail,
            )
        }
        return caps
    }

    private fun <T> runWithWaiting(
        operation: Fido2Operation,
        interaction: Fido2Interaction,
        block: (CancelContext) -> T,
    ): T {
        val cancelContext = CancelContext()
        val prompt = Fido2WaitPrompt(
            source = source,
            operation = operation,
            message = waitMessageFor(operation),
            usesSystemDialog = usesSystemDialog,
            cancellable = true,
        )
        interaction.onWaiting(prompt) { cancelContext.cancel() }
        return try {
            if (cancelContext.isCancelled) {
                throw Fido2Exception.Cancelled()
            }
            val result = block(cancelContext)
            if (!cancelContext.completeIfNotCancelled()) {
                if (result is Fido2HmacSecretResult) {
                    Arrays.fill(result.secret, 0.toByte())
                }
                throw Fido2Exception.Cancelled()
            }
            result
        } finally {
            cancelContext.markCompleted()
            interaction.onWaitingDone()
        }
    }

    /**
     * Thread-safe cancellation coordinator linking [Fido2Interaction.onWaiting]'s cancel callback
     * to a provider's native cancellation hook (e.g., `WebAuthNCancelCurrentOperation` or
     * `fido_dev_cancel`).
     */
    internal class CancelContext {
        private val state = AtomicInteger(STATE_ACTIVE)
        private val nativeCancelAction = AtomicReference<(() -> Unit)?>(null)

        val isCancelled: Boolean
            get() = state.get() == STATE_CANCELLED

        fun registerCancelHandler(action: () -> Unit) {
            nativeCancelAction.set(action)
            if (state.get() == STATE_CANCELLED) {
                nativeCancelAction.getAndSet(null)?.invoke()
            }
        }

        fun cancel() {
            if (state.compareAndSet(STATE_ACTIVE, STATE_CANCELLED)) {
                nativeCancelAction.getAndSet(null)?.invoke()
            }
        }

        fun completeIfNotCancelled(): Boolean {
            val won = state.compareAndSet(STATE_ACTIVE, STATE_COMPLETED)
            nativeCancelAction.set(null)
            return won
        }

        fun markCompleted() {
            state.compareAndSet(STATE_ACTIVE, STATE_COMPLETED)
            nativeCancelAction.set(null)
        }

        private companion object {
            const val STATE_ACTIVE = 0
            const val STATE_CANCELLED = 1
            const val STATE_COMPLETED = 2
        }
    }
}
