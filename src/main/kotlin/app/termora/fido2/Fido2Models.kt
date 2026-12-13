package app.termora.fido2

import java.math.BigInteger

/**
 * FIDO2/WebAuthn cryptographic algorithms supported for security key credentials.
 */
enum class Fido2Algorithm(val coseAlg: Int) {
    /** EdDSA over Ed25519 (RFC 8152 COSE algorithm -8). */
    ED25519(coseAlg = -8),

    /** ECDSA w/ SHA-256 over NIST P-256 (RFC 8152 COSE algorithm -7). */
    ECDSA_P256(coseAlg = -7);

    companion object {
        fun fromCoseAlg(coseAlg: Int): Fido2Algorithm? {
            return entries.firstOrNull { it.coseAlg == coseAlg }
        }
    }
}

/**
 * Logical authenticator source backing a FIDO2 credential.
 */
enum class Fido2Source {
    /** External roaming authenticator (USB / NFC / BLE security key, e.g., YubiKey). */
    EXTERNAL_USB,

    /** Windows built-in platform authenticator (Windows Hello / TPM). */
    WINDOWS_HELLO,

    /** macOS built-in platform authenticator (Secure Enclave / Touch ID). */
    MAC_SECURE_ENCLAVE,
}

/**
 * FIDO2 operations exposed by [Fido2Service].
 */
enum class Fido2Operation {
    ENROLL,
    SIGN,
    LIST_RESIDENT,
    HMAC_SECRET,
}

/**
 * Normalized reason why a FIDO2 source or operation is unavailable on the current host.
 */
enum class Fido2UnavailableReason {
    OS_VERSION_TOO_LOW,
    LIBRARY_MISSING,
    PERMISSION_DENIED,
    HARDWARE_UNAVAILABLE,
    UNSUPPORTED_BY_PLATFORM,
    NOT_IMPLEMENTED,
}

/**
 * Availability status for a FIDO2 provider or a single [Fido2Operation].
 */
data class Fido2CapabilityStatus(
    val available: Boolean,
    val reason: Fido2UnavailableReason? = null,
    val detail: String = "",
) {
    companion object {
        fun available(detail: String = ""): Fido2CapabilityStatus {
            return Fido2CapabilityStatus(available = true, reason = null, detail = detail)
        }

        fun unavailable(reason: Fido2UnavailableReason, detail: String = ""): Fido2CapabilityStatus {
            return Fido2CapabilityStatus(available = false, reason = reason, detail = detail)
        }
    }
}

/**
 * Probed capabilities and policy flags for a single [Fido2Source] on the current host.
 */
data class Fido2ProviderCapabilities(
    val source: Fido2Source,
    val usesSystemDialog: Boolean,
    val available: Boolean,
    val status: Fido2CapabilityStatus,
    val supportedAlgorithms: Set<Fido2Algorithm>,
    val operations: Map<Fido2Operation, Fido2CapabilityStatus>,
    val supportsResidentOption: Boolean,
    val supportsVerifyRequiredOption: Boolean,
    val supportsNoTouchOption: Boolean,
    val apiDetail: String = "",
) {
    fun operationStatus(operation: Fido2Operation): Fido2CapabilityStatus {
        return operations[operation] ?: Fido2CapabilityStatus.unavailable(
            reason = status.reason ?: Fido2UnavailableReason.UNSUPPORTED_BY_PLATFORM,
            detail = status.detail,
        )
    }

    fun supports(operation: Fido2Operation): Boolean {
        return available && operationStatus(operation).available
    }
}

/**
 * Standard FIDO2 / CTAP2 authenticator and credential flag bits.
 */
object Fido2Flags {
    /** User Presence (UP) flag bit (`0x01`). */
    const val USER_PRESENCE: Byte = 0x01

    /** User Verification (UV) flag bit (`0x04`). */
    const val USER_VERIFICATION: Byte = 0x04

    /** Resident / discoverable key flag bit (`0x20`). */
    const val RESIDENT_KEY: Byte = 0x20

    fun hasFlag(flags: Byte, flag: Byte): Boolean {
        return (flags.toInt() and flag.toInt()) != 0
    }
}

/**
 * Metadata describing an attached external FIDO2 authenticator device.
 */
data class Fido2DeviceInfo(
    val path: String,
    val productName: String = "",
    val manufacturer: String = "",
    val vendorId: Int = 0,
    val productId: Int = 0,
)

/**
 * User prompt metadata emitted while waiting for authenticator interaction.
 */
data class Fido2WaitPrompt(
    val source: Fido2Source,
    val operation: Fido2Operation,
    val message: String,
    val usesSystemDialog: Boolean,
    val cancellable: Boolean = true,
)

/**
 * Platform-specific remediation instructions when OS permissions block FIDO2 access.
 */
data class Fido2PermissionGuide(
    val source: Fido2Source,
    val title: String,
    val summary: String,
    val steps: List<String> = emptyList(),
    val settingsUri: String? = null,
)

/**
 * Parameters for creating (enrolling) a new FIDO2 credential.
 */
data class Fido2EnrollRequest(
    val source: Fido2Source,
    val algorithm: Fido2Algorithm,
    val application: String = "ssh:",
    val userName: String = "termora",
    val requireUserPresence: Boolean = true,
    val requireUserVerification: Boolean = false,
    val residentKey: Boolean = false,
)

/**
 * Enrolled or discovered FIDO2 credential.
 *
 * Raw public key encoding in [publicKeyRaw]:
 * - [Fido2Algorithm.ED25519]: 32-byte raw Ed25519 public key.
 * - [Fido2Algorithm.ECDSA_P256]: 65-byte uncompressed SEC1 point (`0x04 || x[32] || y[32]`).
 */
data class Fido2Credential(
    val algorithm: Fido2Algorithm,
    val application: String,
    val flags: Byte,
    val keyHandle: ByteArray,
    val publicKeyRaw: ByteArray,
    val source: Fido2Source,
    val label: String = "",
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Fido2Credential) return false
        return algorithm == other.algorithm &&
            application == other.application &&
            flags == other.flags &&
            keyHandle.contentEquals(other.keyHandle) &&
            publicKeyRaw.contentEquals(other.publicKeyRaw) &&
            source == other.source &&
            label == other.label
    }

    override fun hashCode(): Int {
        var result = algorithm.hashCode()
        result = 31 * result + application.hashCode()
        result = 31 * result + flags.hashCode()
        result = 31 * result + keyHandle.contentHashCode()
        result = 31 * result + publicKeyRaw.contentHashCode()
        result = 31 * result + source.hashCode()
        result = 31 * result + label.hashCode()
        return result
    }

    override fun toString(): String {
        return "Fido2Credential(algorithm=$algorithm, application='$application', flags=0x${
            (flags.toInt() and 0xFF).toString(16).padStart(2, '0')
        }, keyHandleSize=${keyHandle.size}, publicKeyRawSize=${publicKeyRaw.size}, source=$source, label='$label')"
    }
}

/**
 * Parameters for producing a FIDO2 assertion signature.
 *
 * IMPORTANT: [message] MUST contain the raw, unhashed payload bytes. The FIDO2 provider /
 * platform API hashes [message] with SHA-256 exactly once to derive `clientDataHash`.
 * Callers must NEVER pre-hash [message].
 */
data class Fido2SignRequest(
    val credential: Fido2Credential,
    val message: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Fido2SignRequest) return false
        return credential == other.credential && message.contentEquals(other.message)
    }

    override fun hashCode(): Int {
        var result = credential.hashCode()
        result = 31 * result + message.contentHashCode()
        return result
    }

    override fun toString(): String {
        return "Fido2SignRequest(credential=$credential, messageSize=${message.size})"
    }
}

/**
 * Result of a FIDO2 assertion (signing) operation.
 *
 * Signature format in [signatureRaw]:
 * - [Fido2Algorithm.ED25519]: 64-byte raw Ed25519 signature.
 * - [Fido2Algorithm.ECDSA_P256]: 64-byte fixed-width IEEE P1363 concatenation `r[32] || s[32]`
 *   (unsigned big-endian 32-byte integers, zero-padded on the left). Use [ecdsaR], [ecdsaS],
 *   [ecdsaRBigInteger], and [ecdsaSBigInteger] to extract the components directly.
 *
 * [flags] is the exact authenticator data flags byte signed by the authenticator.
 * [counter] is the unsigned 32-bit signature counter (`0L..0xFFFFFFFFL`) from authenticator data.
 */
data class Fido2Assertion(
    val signatureRaw: ByteArray,
    val flags: Byte,
    val counter: Long,
) {
    /**
     * Returns the unsigned 32-byte big-endian `r` component of an ECDSA P-256 signature.
     */
    fun ecdsaR(): ByteArray {
        require(signatureRaw.size == 64) {
            "Expected 64-byte raw signature (r[32] || s[32]), got ${signatureRaw.size} bytes"
        }
        return signatureRaw.copyOfRange(0, 32)
    }

    /**
     * Returns the unsigned 32-byte big-endian `s` component of an ECDSA P-256 signature.
     */
    fun ecdsaS(): ByteArray {
        require(signatureRaw.size == 64) {
            "Expected 64-byte raw signature (r[32] || s[32]), got ${signatureRaw.size} bytes"
        }
        return signatureRaw.copyOfRange(32, 64)
    }

    /**
     * Returns the positive `r` scalar as a [BigInteger] suitable for SSH `mpint` encoding.
     */
    fun ecdsaRBigInteger(): BigInteger = BigInteger(1, ecdsaR())

    /**
     * Returns the positive `s` scalar as a [BigInteger] suitable for SSH `mpint` encoding.
     */
    fun ecdsaSBigInteger(): BigInteger = BigInteger(1, ecdsaS())

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Fido2Assertion) return false
        return signatureRaw.contentEquals(other.signatureRaw) &&
            flags == other.flags &&
            counter == other.counter
    }

    override fun hashCode(): Int {
        var result = signatureRaw.contentHashCode()
        result = 31 * result + flags.hashCode()
        result = 31 * result + counter.hashCode()
        return result
    }

    override fun toString(): String {
        return "Fido2Assertion(signatureRawSize=${signatureRaw.size}, flags=0x${
            (flags.toInt() and 0xFF).toString(16).padStart(2, '0')
        }, counter=$counter)"
    }
}

/**
 * Typed exception hierarchy for all FIDO2 capability, permission, interaction, and native errors.
 */
sealed class Fido2Exception(
    override val message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {

    class CapabilityUnavailable(
        val reason: Fido2UnavailableReason,
        val source: Fido2Source? = null,
        val operation: Fido2Operation? = null,
        message: String,
        cause: Throwable? = null,
    ) : Fido2Exception(message, cause)

    class PermissionDenied(
        val guide: Fido2PermissionGuide? = null,
        message: String,
        cause: Throwable? = null,
    ) : Fido2Exception(message, cause)

    class Cancelled(
        message: String = "FIDO2 operation was cancelled by user",
        cause: Throwable? = null,
    ) : Fido2Exception(message, cause)

    class DeviceNotFound(
        message: String = "No compatible FIDO2 security key was found",
        cause: Throwable? = null,
    ) : Fido2Exception(message, cause)

    class PinRequired(
        val retriesRemaining: Int? = null,
        message: String = "FIDO2 authenticator PIN is required",
        cause: Throwable? = null,
    ) : Fido2Exception(message, cause)

    class PinInvalid(
        val retriesRemaining: Int? = null,
        message: String = "Invalid FIDO2 authenticator PIN",
        cause: Throwable? = null,
    ) : Fido2Exception(message, cause)

    class OperationFailed(
        val nativeErrorCode: Int? = null,
        val nativeErrorName: String? = null,
        message: String,
        cause: Throwable? = null,
    ) : Fido2Exception(message, cause)
}

/**
 * Parameters for creating (enrolling) a FIDO2 credential with CTAP2 `hmac-secret` support.
 */
data class Fido2HmacEnrollRequest(
    val source: Fido2Source,
    val application: String = "termora:master-password",
    val userName: String = "termora",
    val requireUserVerification: Boolean = false,
    val residentKey: Boolean = false,
)

/**
 * Enrolled FIDO2 credential capable of evaluating deterministic `hmac-secret` outputs.
 */
data class Fido2HmacCredential(
    val source: Fido2Source,
    val application: String,
    val credentialId: ByteArray,
    val requireUserVerification: Boolean,
    val label: String = "",
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Fido2HmacCredential) return false
        return source == other.source &&
            application == other.application &&
            credentialId.contentEquals(other.credentialId) &&
            requireUserVerification == other.requireUserVerification &&
            label == other.label
    }

    override fun hashCode(): Int {
        var result = source.hashCode()
        result = 31 * result + application.hashCode()
        result = 31 * result + credentialId.contentHashCode()
        result = 31 * result + requireUserVerification.hashCode()
        result = 31 * result + label.hashCode()
        return result
    }

    override fun toString(): String {
        return "Fido2HmacCredential(source=$source, application='$application', credentialIdSize=${credentialId.size}, requireUserVerification=$requireUserVerification, label='$label')"
    }
}

/**
 * Parameters for evaluating deterministic `hmac-secret` output for a 32-byte raw [salt].
 */
data class Fido2HmacSecretRequest(
    val credential: Fido2HmacCredential,
    val salt: ByteArray,
) {
    init {
        require(salt.size == 32) {
            "FIDO2 hmac-secret salt must be 32 bytes, got ${salt.size}"
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Fido2HmacSecretRequest) return false
        return credential == other.credential && salt.contentEquals(other.salt)
    }

    override fun hashCode(): Int {
        var result = credential.hashCode()
        result = 31 * result + salt.contentHashCode()
        return result
    }

    override fun toString(): String {
        return "Fido2HmacSecretRequest(credential=$credential, saltSize=${salt.size})"
    }
}

/**
 * Deterministic 32-byte `hmac-secret` output returned by a FIDO2 authenticator.
 */
data class Fido2HmacSecretResult(
    val secret: ByteArray,
    val userVerified: Boolean,
) {
    init {
        require(secret.size == 32) {
            "FIDO2 hmac-secret output must be 32 bytes, got ${secret.size}"
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Fido2HmacSecretResult) return false
        return secret.contentEquals(other.secret) && userVerified == other.userVerified
    }

    override fun hashCode(): Int {
        var result = secret.contentHashCode()
        result = 31 * result + userVerified.hashCode()
        return result
    }

    override fun toString(): String {
        return "Fido2HmacSecretResult(secretSize=${secret.size}, userVerified=$userVerified)"
    }
}
