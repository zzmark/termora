package app.termora.fido2

import java.awt.Window

/**
 * Internal SPI implemented by platform-specific FIDO2 authenticators.
 *
 * External callers outside `app.termora.fido2` MUST interact only with [Fido2Service] and
 * [Fido2Models].
 */
internal interface Fido2Provider {
    val source: Fido2Source
    val usesSystemDialog: Boolean

    fun capabilities(forceRefresh: Boolean = false): Fido2ProviderCapabilities

    fun enroll(request: Fido2EnrollRequest, interaction: Fido2Interaction): Fido2Credential

    fun sign(request: Fido2SignRequest, interaction: Fido2Interaction): Fido2Assertion

    fun listResident(application: String, interaction: Fido2Interaction): List<Fido2Credential>

    fun enrollHmacSecret(
        request: Fido2HmacEnrollRequest,
        interaction: Fido2Interaction,
    ): Fido2HmacCredential {
        throw Fido2Exception.CapabilityUnavailable(
            reason = Fido2UnavailableReason.UNSUPPORTED_BY_PLATFORM,
            source = source,
            operation = Fido2Operation.HMAC_SECRET,
            message = "FIDO2 hmac-secret is not supported by $source",
        )
    }

    fun evaluateHmacSecret(
        request: Fido2HmacSecretRequest,
        interaction: Fido2Interaction,
    ): Fido2HmacSecretResult {
        throw Fido2Exception.CapabilityUnavailable(
            reason = Fido2UnavailableReason.UNSUPPORTED_BY_PLATFORM,
            source = source,
            operation = Fido2Operation.HMAC_SECRET,
            message = "FIDO2 hmac-secret is not supported by $source",
        )
    }
}

/**
 * Internal UI/interaction bridge passed to [Fido2Provider] operations.
 */
internal interface Fido2Interaction {
    fun ownerWindow(): Window?

    fun onWaiting(prompt: Fido2WaitPrompt, cancel: () -> Unit)

    fun onWaitingDone()

    fun requestPin(retriesRemaining: Int?): CharArray?

    fun selectDevice(devices: List<Fido2DeviceInfo>): Fido2DeviceInfo?
}
