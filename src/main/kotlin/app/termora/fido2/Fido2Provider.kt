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
