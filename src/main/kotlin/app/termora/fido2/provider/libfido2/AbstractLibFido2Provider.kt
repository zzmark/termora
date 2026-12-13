package app.termora.fido2.provider.libfido2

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
import app.termora.fido2.Fido2PermissionGuide
import app.termora.fido2.Fido2ProviderCapabilities
import app.termora.fido2.Fido2SignRequest
import app.termora.fido2.Fido2Source
import app.termora.fido2.Fido2UnavailableReason
import app.termora.fido2.provider.AbstractFido2Provider

/**
 * Shared abstract base class for `libfido2`-backed external USB/NFC security key providers
 * on macOS ([app.termora.fido2.provider.macos.MacLibFido2Provider]) and Linux
 * ([app.termora.fido2.provider.linux.LinuxLibFido2Provider]).
 *
 * Currently a clean compiling TODO stub. Implement on macOS / Linux alongside [LibFido2Bindings].
 *
 * TODO(macos, linux): Implementation checklist for this base class:
 * 1. `probeRuntimeCapabilities()`:
 *    - Resolve and load the platform library via [nativeLibraryName] (`libfido2.dylib` / `libfido2.so.1`).
 *    - Verify `libfido2 >= 1.8` required symbols exist; otherwise return `LIBRARY_MISSING`.
 *    - Run a non-intrusive `fido_dev_info_manifest` probe; if OS permission errors occur
 *      (macOS `kIOReturnNotPermitted`, Linux `EACCES` on `/dev/hidraw*`), return `PERMISSION_DENIED`.
 *    - Report `available = true`, `supportedAlgorithms = setOf(ED25519, ECDSA_P256)`,
 *      `operations = {ENROLL: available, SIGN: available, LIST_RESIDENT: available}`,
 *      `supportsResidentOption = true`, `supportsVerifyRequiredOption = true`,
 *      `supportsNoTouchOption = true`.
 *
 * 2. Device selection & cancellation helper:
 *    - Enumerate attached HID FIDO2 devices via `fido_dev_info_manifest`.
 *    - If empty -> throw `Fido2Exception.DeviceNotFound`.
 *    - If multiple -> call `interaction.selectDevice(devices)`; `null` throws `Fido2Exception.Cancelled`.
 *    - Open selected path with `fido_dev_open(dev, path)` (map OS permission error via
 *      [buildPermissionGuide] -> `Fido2Exception.PermissionDenied`), and register
 *      `cancelContext.registerCancelHandler { fido_dev_cancel(dev) }`.
 *    - Always `fido_dev_close` + `fido_dev_free` in `finally`.
 *
 * 3. PIN retry loop:
 *    - Attempt operation with `pin = null` first (or prompt immediately when UV/credman requires PIN).
 *    - On `FIDO_ERR_PIN_REQUIRED` or `FIDO_ERR_PIN_INVALID`:
 *      query `fido_dev_get_retry_count(dev, &retries)`, call `interaction.requestPin(retries)`
 *      (`null` -> throw `Fido2Exception.Cancelled`), convert `CharArray` to UTF-8 buffer,
 *      retry native call, and zeroize `CharArray` (`pinChars.fill('\u0000')`) + native buffer in `finally`.
 *
 * 4. `doEnroll` / `doSign` / `doListResident`:
 *    - Use `fido_cred_set_clientdata` and `fido_assert_set_clientdata` (RAW bytes, NEVER `_hash`).
 *    - For ECDSA P-256 enrollment, prepend `0x04` to `fido_cred_pubkey_ptr` (64B `x||y` -> 65B SEC1).
 *    - For ECDSA P-256 signing, decode ASN.1 DER signature via `CborCoseParser.derEcdsaToRaw64`.
 *    - For `doListResident`, enumerate via `fido_credman_get_dev_rp` + `fido_credman_get_dev_rk`
 *      filtered by `application` (RP ID).
 */
internal abstract class AbstractLibFido2Provider : AbstractFido2Provider(
    source = Fido2Source.EXTERNAL_USB,
    usesSystemDialog = false,
) {

    protected abstract val platformLabel: String

    protected abstract val nativeLibraryName: String

    protected abstract fun buildPermissionGuide(): Fido2PermissionGuide

    override fun probeRuntimeCapabilities(): Fido2ProviderCapabilities {
        // TODO(macos, linux): Load native library, verify >= 1.8 symbols, and probe HID access.
        val status = Fido2CapabilityStatus.unavailable(
            reason = Fido2UnavailableReason.NOT_IMPLEMENTED,
            detail = "$platformLabel libfido2 provider ($nativeLibraryName) is not yet implemented",
        )
        return unavailableCapabilities(
            status = status,
            apiDetail = "$platformLabel / $nativeLibraryName (TODO stub)",
        )
    }

    override fun doEnroll(
        request: Fido2EnrollRequest,
        interaction: Fido2Interaction,
        cancelContext: CancelContext,
    ): Fido2Credential {
        // TODO(macos, linux): Implement enrollment via `fido_dev_make_cred` + PIN retry loop.
        throw notImplemented(Fido2Operation.ENROLL)
    }

    override fun doSign(
        request: Fido2SignRequest,
        interaction: Fido2Interaction,
        cancelContext: CancelContext,
    ): Fido2Assertion {
        // TODO(macos, linux): Implement signing via `fido_dev_get_assert` with raw `fido_assert_set_clientdata`.
        throw notImplemented(Fido2Operation.SIGN)
    }

    override fun doListResident(
        application: String,
        interaction: Fido2Interaction,
        cancelContext: CancelContext,
    ): List<Fido2Credential> {
        // TODO(macos, linux): Implement resident key listing via `fido_credman_get_dev_rp` / `fido_credman_get_dev_rk`.
        throw notImplemented(Fido2Operation.LIST_RESIDENT)
    }

    override fun doEnrollHmacSecret(
        request: Fido2HmacEnrollRequest,
        interaction: Fido2Interaction,
        cancelContext: CancelContext,
    ): Fido2HmacCredential {
        // TODO(macos, linux): Implement hmac-secret enrollment via `fido_cred_set_extensions(cred, FIDO_EXT_HMAC_SECRET)`.
        throw notImplemented(Fido2Operation.HMAC_SECRET)
    }

    override fun doEvaluateHmacSecret(
        request: Fido2HmacSecretRequest,
        interaction: Fido2Interaction,
        cancelContext: CancelContext,
    ): Fido2HmacSecretResult {
        // TODO(macos, linux): Implement hmac-secret evaluation via `fido_assert_set_extensions` / `fido_assert_set_hmac_salt`.
        throw notImplemented(Fido2Operation.HMAC_SECRET)
    }

    private fun notImplemented(operation: Fido2Operation): Fido2Exception.CapabilityUnavailable {
        return Fido2Exception.CapabilityUnavailable(
            reason = Fido2UnavailableReason.NOT_IMPLEMENTED,
            source = source,
            operation = operation,
            message = "$platformLabel libfido2 provider ($nativeLibraryName) has not been implemented yet",
        )
    }
}
