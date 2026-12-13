package app.termora.fido2.provider.macos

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
import app.termora.fido2.Fido2ProviderCapabilities
import app.termora.fido2.Fido2SignRequest
import app.termora.fido2.Fido2Source
import app.termora.fido2.Fido2UnavailableReason
import app.termora.fido2.provider.AbstractFido2Provider
import com.formdev.flatlaf.util.SystemInfo

/**
 * macOS built-in Secure Enclave (Touch ID) FIDO2 provider backed by `/usr/lib/ssh-keychain.dylib`
 * and `sc_auth` (requires macOS 26 Tahoe or newer).
 *
 * Currently a clean compiling TODO stub for non-macOS development hosts.
 *
 * TODO(macos): Complete implementation on macOS 26+:
 * - `probeRuntimeCapabilities()`:
 *   1. Verify `/usr/lib/ssh-keychain.dylib` exists and `sk_api_version()` matches major version 10.
 *   2. Verify `/usr/sbin/sc_auth` is executable and Touch ID / Secure Enclave is available.
 *   3. Return `available = true`, `supportedAlgorithms = setOf(Fido2Algorithm.ECDSA_P256)` only,
 *      `operations = {ENROLL: available, SIGN: available, LIST_RESIDENT: available}`,
 *      `supportsResidentOption = true`, `supportsVerifyRequiredOption = true`,
 *      `supportsNoTouchOption = false`.
 * - `doEnroll(...)`:
 *   1. Enforce `request.algorithm == Fido2Algorithm.ECDSA_P256`.
 *   2. Snapshot existing resident keys via `sk_load_resident_keys` (or match by label).
 *   3. Invoke `/usr/sbin/sc_auth create-ctk-identity -l <label> -k p-256-ne -t bio` via
 *      `ProcessBuilder` (wire `cancelContext` to `process.destroyForcibly()`).
 *   4. Call `sk_load_resident_keys` and return the newly created `Fido2Credential` with
 *      `source = Fido2Source.MAC_SECURE_ENCLAVE`, 65-byte uncompressed P-256 `publicKeyRaw`, and
 *      `keyHandle`.
 * - `doSign(...)`:
 *   1. Call `sk_sign` in `/usr/lib/ssh-keychain.dylib` with `alg = SSH_SK_ALG_ECDSA`, raw
 *      `request.message`, `credential.application`, `credential.keyHandle`, and `credential.flags`.
 *   2. Touch ID system prompt is shown natively by macOS (`usesSystemDialog = true`).
 *   3. Pack returned `(sig_r, sig_s)` into fixed 64-byte `r[32] || s[32]` (`Fido2Assertion`).
 * - `doListResident(...)`:
 *   1. Call `sk_load_resident_keys` and filter results matching `application`.
 */
internal class MacSecureEnclaveProvider(
    private val isMacOsHost: () -> Boolean = { SystemInfo.isMacOS },
    private val osVersionSupplier: () -> String? = { System.getProperty("os.version") },
) : AbstractFido2Provider(
    source = Fido2Source.MAC_SECURE_ENCLAVE,
    usesSystemDialog = true,
) {

    override fun checkOsVersionGate(): Fido2CapabilityStatus {
        if (!isMacOsHost()) {
            return Fido2CapabilityStatus.unavailable(
                reason = Fido2UnavailableReason.UNSUPPORTED_BY_PLATFORM,
                detail = "macOS Secure Enclave provider is only supported on macOS",
            )
        }
        val versionStr = osVersionSupplier()
        val major = MacSshKeychainBindings.parseMacOsMajorVersion(versionStr)
        if (major == null || major < MacSshKeychainBindings.MIN_MACOS_MAJOR_VERSION) {
            return Fido2CapabilityStatus.unavailable(
                reason = Fido2UnavailableReason.OS_VERSION_TOO_LOW,
                detail = "macOS ${MacSshKeychainBindings.MIN_MACOS_MAJOR_VERSION} (Tahoe) or newer is required; " +
                    "detected macOS ${versionStr ?: "unknown"}",
            )
        }
        return Fido2CapabilityStatus.available(detail = "macOS $versionStr")
    }

    override fun probeRuntimeCapabilities(): Fido2ProviderCapabilities {
        // TODO(macos): Probe /usr/lib/ssh-keychain.dylib (`sk_api_version`), `sc_auth`, and Touch ID.
        val status = Fido2CapabilityStatus.unavailable(
            reason = Fido2UnavailableReason.NOT_IMPLEMENTED,
            detail = "macOS Secure Enclave provider (/usr/lib/ssh-keychain.dylib + sc_auth) is not yet implemented",
        )
        return unavailableCapabilities(
            status = status,
            apiDetail = "${MacSshKeychainBindings.DYLIB_PATH} (TODO stub)",
        )
    }

    override fun doEnroll(
        request: Fido2EnrollRequest,
        interaction: Fido2Interaction,
        cancelContext: CancelContext,
    ): Fido2Credential {
        // TODO(macos): Create key via `/usr/sbin/sc_auth create-ctk-identity -l <label> -k p-256-ne -t bio`
        // and read handle/public key via `sk_load_resident_keys`.
        throw Fido2Exception.CapabilityUnavailable(
            reason = Fido2UnavailableReason.NOT_IMPLEMENTED,
            source = source,
            operation = Fido2Operation.ENROLL,
            message = "macOS Secure Enclave enrollment is not yet implemented",
        )
    }

    override fun doSign(
        request: Fido2SignRequest,
        interaction: Fido2Interaction,
        cancelContext: CancelContext,
    ): Fido2Assertion {
        // TODO(macos): Invoke `sk_sign` in `/usr/lib/ssh-keychain.dylib` and return 64-byte `r[32] || s[32]`.
        throw Fido2Exception.CapabilityUnavailable(
            reason = Fido2UnavailableReason.NOT_IMPLEMENTED,
            source = source,
            operation = Fido2Operation.SIGN,
            message = "macOS Secure Enclave signing is not yet implemented",
        )
    }

    override fun doListResident(
        application: String,
        interaction: Fido2Interaction,
        cancelContext: CancelContext,
    ): List<Fido2Credential> {
        // TODO(macos): Invoke `sk_load_resident_keys` in `/usr/lib/ssh-keychain.dylib`.
        throw Fido2Exception.CapabilityUnavailable(
            reason = Fido2UnavailableReason.NOT_IMPLEMENTED,
            source = source,
            operation = Fido2Operation.LIST_RESIDENT,
            message = "macOS Secure Enclave resident key listing is not yet implemented",
        )
    }

    override fun doEnrollHmacSecret(
        request: Fido2HmacEnrollRequest,
        interaction: Fido2Interaction,
        cancelContext: CancelContext,
    ): Fido2HmacCredential {
        throw Fido2Exception.CapabilityUnavailable(
            reason = Fido2UnavailableReason.UNSUPPORTED_BY_PLATFORM,
            source = source,
            operation = Fido2Operation.HMAC_SECRET,
            message = "macOS Secure Enclave OpenSSH sk-api does not support CTAP2 hmac-secret",
        )
    }

    override fun doEvaluateHmacSecret(
        request: Fido2HmacSecretRequest,
        interaction: Fido2Interaction,
        cancelContext: CancelContext,
    ): Fido2HmacSecretResult {
        throw Fido2Exception.CapabilityUnavailable(
            reason = Fido2UnavailableReason.UNSUPPORTED_BY_PLATFORM,
            source = source,
            operation = Fido2Operation.HMAC_SECRET,
            message = "macOS Secure Enclave OpenSSH sk-api does not support CTAP2 hmac-secret",
        )
    }
}
