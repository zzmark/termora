package app.termora.fido2.provider.windows

import app.termora.fido2.Fido2Algorithm
import app.termora.fido2.Fido2Assertion
import app.termora.fido2.Fido2CapabilityStatus
import app.termora.fido2.Fido2Credential
import app.termora.fido2.Fido2EnrollRequest
import app.termora.fido2.Fido2Exception
import app.termora.fido2.Fido2Flags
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
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.platform.win32.Guid
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import java.awt.Window
import java.lang.ref.Reference
import java.security.SecureRandom
import java.util.Arrays

/**
 * Low-level native gateway abstracting `ntdll.dll` and `webauthn.dll` calls so
 * [WinWebAuthnProvider] can be unit-tested deterministically without triggering system UI.
 */
internal interface WinWebAuthnGateway {
    data class OsVersion(
        val major: Int,
        val minor: Int,
        val build: Int,
    )

    data class MakeCredentialParams(
        val ownerWindow: Window?,
        val rpId: String,
        val rpName: String,
        val userId: ByteArray,
        val userName: String,
        val userDisplayName: String,
        val coseAlgorithm: Int,
        val clientDataRaw: ByteArray,
        val hashAlgId: String,
        val attachment: Int,
        val requireResidentKey: Boolean,
        val userVerificationRequirement: Int,
        val cancellationId: Guid.GUID?,
        val coseAlgorithms: List<Int> = listOf(coseAlgorithm),
        /** 在进入阻塞的原生调用前最后一次检查取消，弥补取消早于 webauthn.dll 注册操作时被忽略的窗口 */
        val isCancelled: () -> Boolean = { false },
        val requestHmacSecret: Boolean = false,
    )

    data class MakeCredentialResult(
        val authenticatorData: ByteArray,
        val attestationObject: ByteArray,
        val credentialId: ByteArray,
        val hmacSecretCreated: Boolean = false,
    )

    data class GetAssertionParams(
        val ownerWindow: Window?,
        val rpId: String,
        val clientDataRaw: ByteArray,
        val hashAlgId: String,
        val allowCredentialId: ByteArray,
        val transports: Int,
        val attachment: Int,
        val userVerificationRequirement: Int,
        val cancellationId: Guid.GUID?,
        val hmacSecretSalt: ByteArray? = null,
        /** 在进入阻塞的原生调用前最后一次检查取消，弥补取消早于 webauthn.dll 注册操作时被忽略的窗口 */
        val isCancelled: () -> Boolean = { false },
    )

    data class GetAssertionResult(
        val authenticatorData: ByteArray,
        val signature: ByteArray,
        val credentialId: ByteArray,
        val hmacSecretOutput: ByteArray? = null,
    )

    fun isWindowsHost(): Boolean

    fun queryOsVersion(): OsVersion

    fun getApiVersionNumber(): Int

    fun isUserVerifyingPlatformAuthenticatorAvailable(): Boolean

    fun getCancellationId(): Guid.GUID?

    fun cancelCurrentOperation(cancellationId: Guid.GUID)

    fun getErrorName(hr: Int): String?

    fun makeCredential(params: MakeCredentialParams): MakeCredentialResult

    fun getAssertion(params: GetAssertionParams): GetAssertionResult
}

internal class NativeWinWebAuthnException(
    val hresult: Int,
    val errorName: String?,
    message: String,
) : RuntimeException(message)

/**
 * Production JNA implementation of [WinWebAuthnGateway] targeting `ntdll.dll` and `webauthn.dll`.
 *
 * Uses zero elevated privileges (never opens raw HID handles on Windows).
 */
internal object JnaWinWebAuthnGateway : WinWebAuthnGateway {

    override fun isWindowsHost(): Boolean = SystemInfo.isWindows

    override fun queryOsVersion(): WinWebAuthnGateway.OsVersion {
        val info = RtlOsVersionInfoW()
        val status = WinWebAuthnBindings.ntdll.RtlGetVersion(info)
        if (status != 0) {
            throw IllegalStateException(
                "ntdll.RtlGetVersion failed with NTSTATUS 0x${status.toUInt().toString(16).uppercase()}",
            )
        }
        return WinWebAuthnGateway.OsVersion(
            major = info.dwMajorVersion,
            minor = info.dwMinorVersion,
            build = info.dwBuildNumber,
        )
    }

    override fun getApiVersionNumber(): Int {
        return WinWebAuthnBindings.webauthn.WebAuthNGetApiVersionNumber()
    }

    override fun isUserVerifyingPlatformAuthenticatorAvailable(): Boolean {
        val availableRef = IntByReference(0)
        val hr = WinWebAuthnBindings.webauthn.WebAuthNIsUserVerifyingPlatformAuthenticatorAvailable(availableRef)
        if (hr != WinWebAuthnConstants.S_OK) {
            return false
        }
        return availableRef.value != 0
    }

    override fun getCancellationId(): Guid.GUID? {
        val guid = Guid.GUID()
        val hr = WinWebAuthnBindings.webauthn.WebAuthNGetCancellationId(guid)
        return if (hr == WinWebAuthnConstants.S_OK) guid else null
    }

    override fun cancelCurrentOperation(cancellationId: Guid.GUID) {
        runCatching {
            WinWebAuthnBindings.webauthn.WebAuthNCancelCurrentOperation(cancellationId)
        }
    }

    override fun getErrorName(hr: Int): String? {
        return runCatching {
            WinWebAuthnBindings.readWideString(WinWebAuthnBindings.webauthn.WebAuthNGetErrorName(hr))
        }.getOrNull()
    }

    override fun makeCredential(
        params: WinWebAuthnGateway.MakeCredentialParams,
    ): WinWebAuthnGateway.MakeCredentialResult {
        val pinned = mutableListOf<Any>()

        val userIdMem = WinWebAuthnBindings.copyToNativeMemory(params.userId)
        val clientDataMem = WinWebAuthnBindings.copyToNativeMemory(params.clientDataRaw)
        pinned.add(userIdMem)
        pinned.add(clientDataMem)

        val rpInfo = WebAuthnRpEntityInformation().apply {
            dwVersion = WinWebAuthnConstants.RP_ENTITY_INFO_CURRENT_VERSION
            pwszId = WString(params.rpId)
            pwszName = WString(params.rpName)
            pwszIcon = null
        }

        val userInfo = WebAuthnUserEntityInformation().apply {
            dwVersion = WinWebAuthnConstants.USER_ENTITY_INFO_CURRENT_VERSION
            cbId = params.userId.size
            pbId = userIdMem
            pwszName = WString(params.userName)
            pwszIcon = null
            pwszDisplayName = WString(params.userDisplayName)
        }

        val algs = params.coseAlgorithms.ifEmpty { listOf(params.coseAlgorithm) }
        @Suppress("UNCHECKED_CAST")
        val coseArray = WebAuthnCoseCredentialParameter().toArray(algs.size) as Array<WebAuthnCoseCredentialParameter>
        for ((index, alg) in algs.withIndex()) {
            coseArray[index].apply {
                dwVersion = WinWebAuthnConstants.COSE_CREDENTIAL_PARAM_CURRENT_VERSION
                pwszCredentialType = WString(WinWebAuthnConstants.CREDENTIAL_TYPE_PUBLIC_KEY)
                lAlg = alg
                write()
            }
        }
        pinned.add(coseArray)

        val pubKeyCredParams = WebAuthnCoseCredentialParameters().apply {
            cCredentialParameters = algs.size
            pCredentialParameters = coseArray[0].pointer
        }

        val clientData = WebAuthnClientData().apply {
            dwVersion = WinWebAuthnConstants.CLIENT_DATA_CURRENT_VERSION
            cbClientDataJSON = params.clientDataRaw.size
            pbClientDataJSON = clientDataMem
            pwszHashAlgId = WString(params.hashAlgId)
        }

        val cancellationGuid = params.cancellationId
        if (cancellationGuid != null) {
            pinned.add(cancellationGuid)
        }

        val options = WebAuthnAuthenticatorMakeCredentialOptions().apply {
            dwVersion = WinWebAuthnConstants.MAKE_CREDENTIAL_OPTIONS_VERSION_4
            dwTimeoutMilliseconds = WinWebAuthnConstants.DEFAULT_TIMEOUT_MS
            dwAuthenticatorAttachment = params.attachment
            bRequireResidentKey = if (params.requireResidentKey) 1 else 0
            dwUserVerificationRequirement = params.userVerificationRequirement
            dwAttestationConveyancePreference = WinWebAuthnConstants.ATTESTATION_CONVEYANCE_NONE
            dwFlags = 0
            pCancellationId = cancellationGuid?.pointer
            pExcludeCredentialList = null
            dwEnterpriseAttestation = WinWebAuthnConstants.ENTERPRISE_ATTESTATION_NONE
            dwLargeBlobSupport = WinWebAuthnConstants.LARGE_BLOB_SUPPORT_NONE
            bPreferResidentKey = if (params.requireResidentKey) 1 else 0
        }

        if (params.requestHmacSecret) {
            val boolMem = Memory(4).apply { setInt(0, 1) }
            pinned.add(boolMem)
            val ext = WebAuthnExtension().apply {
                pwszExtensionIdentifier = WString(WinWebAuthnConstants.EXTENSIONS_IDENTIFIER_HMAC_SECRET)
                cbExtension = 4
                pvExtension = boolMem
                write()
            }
            pinned.add(ext)
            options.Extensions.cExtensions = 1
            options.Extensions.pExtensions = ext.pointer
        }

        val hwnd = resolveOwnerHwnd(params.ownerWindow)
        // webauthn.dll 不会排队早于操作开始的取消请求，因此在真正调用前再检查一次
        if (params.isCancelled()) throw Fido2Exception.Cancelled()
        val outPtrRef = PointerByReference()
        val hr = try {
            WinWebAuthnBindings.webauthn.WebAuthNAuthenticatorMakeCredential(
                hWnd = hwnd,
                pRpInformation = rpInfo,
                pUserInformation = userInfo,
                pPubKeyCredParams = pubKeyCredParams,
                pWebAuthNClientData = clientData,
                pWebAuthNMakeCredentialOptions = options,
                ppWebAuthNCredentialAttestation = outPtrRef,
            )
        } finally {
            Reference.reachabilityFence(pinned)
        }

        val attestationPtr = outPtrRef.value
        try {
            if (hr != WinWebAuthnConstants.S_OK) {
                throw nativeError("WebAuthNAuthenticatorMakeCredential", hr)
            }
            if (attestationPtr == null) {
                throw NativeWinWebAuthnException(
                    hresult = hr,
                    errorName = null,
                    message = "WebAuthNAuthenticatorMakeCredential succeeded but returned null attestation pointer",
                )
            }

            val attestation = WebAuthnCredentialAttestation(attestationPtr)
            var hmacSecretCreated = false
            if (attestation.dwVersion >= WinWebAuthnConstants.CREDENTIAL_ATTESTATION_VERSION_2) {
                val attestationV2 = WebAuthnCredentialAttestationV2(attestationPtr)
                val extCount = attestationV2.Extensions.cExtensions
                val extPtr = attestationV2.Extensions.pExtensions
                if (extCount > 0 && extPtr != null) {
                    val structSize = WebAuthnExtensionOut().size()
                    for (i in 0 until extCount) {
                        val extOut = WebAuthnExtensionOut(extPtr.share(i.toLong() * structSize))
                        val extId = WinWebAuthnBindings.readWideString(extOut.pwszExtensionIdentifier)
                        if (extId == WinWebAuthnConstants.EXTENSIONS_IDENTIFIER_HMAC_SECRET &&
                            extOut.cbExtension >= 4 &&
                            extOut.pvExtension != null
                        ) {
                            hmacSecretCreated = extOut.pvExtension!!.getInt(0) != 0
                        }
                    }
                }
            }
            return WinWebAuthnGateway.MakeCredentialResult(
                authenticatorData = WinWebAuthnBindings.readBytes(
                    attestation.pbAuthenticatorData,
                    attestation.cbAuthenticatorData,
                ),
                attestationObject = WinWebAuthnBindings.readBytes(
                    attestation.pbAttestationObject,
                    attestation.cbAttestationObject,
                ),
                credentialId = WinWebAuthnBindings.readBytes(
                    attestation.pbCredentialId,
                    attestation.cbCredentialId,
                ),
                hmacSecretCreated = hmacSecretCreated,
            )
        } finally {
            if (attestationPtr != null) {
                WinWebAuthnBindings.webauthn.WebAuthNFreeCredentialAttestation(attestationPtr)
            }
        }
    }

    override fun getAssertion(
        params: WinWebAuthnGateway.GetAssertionParams,
    ): WinWebAuthnGateway.GetAssertionResult {
        val pinned = mutableListOf<Any>()

        val clientDataMem = WinWebAuthnBindings.copyToNativeMemory(params.clientDataRaw)
        val credIdMem = WinWebAuthnBindings.copyToNativeMemory(params.allowCredentialId)
        pinned.add(clientDataMem)
        pinned.add(credIdMem)

        val credEx = WebAuthnCredentialEx().apply {
            dwVersion = WinWebAuthnConstants.CREDENTIAL_EX_CURRENT_VERSION
            cbId = params.allowCredentialId.size
            pbId = credIdMem
            pwszCredentialType = WString(WinWebAuthnConstants.CREDENTIAL_TYPE_PUBLIC_KEY)
            dwTransports = params.transports
            write()
        }
        pinned.add(credEx)

        // WEBAUTHN_CREDENTIAL_LIST.ppCredentials is a pointer to an array of PWEBAUTHN_CREDENTIAL_EX pointers.
        val credExPtrArray = Memory(Native.POINTER_SIZE.toLong())
        credExPtrArray.setPointer(0, credEx.pointer)
        pinned.add(credExPtrArray)

        val allowCredList = WebAuthnCredentialList().apply {
            cCredentials = 1
            ppCredentials = credExPtrArray
            write()
        }
        pinned.add(allowCredList)

        val clientData = WebAuthnClientData().apply {
            dwVersion = WinWebAuthnConstants.CLIENT_DATA_CURRENT_VERSION
            cbClientDataJSON = params.clientDataRaw.size
            pbClientDataJSON = clientDataMem
            pwszHashAlgId = WString(params.hashAlgId)
        }

        val cancellationGuid = params.cancellationId
        if (cancellationGuid != null) {
            pinned.add(cancellationGuid)
        }

        val hwnd = resolveOwnerHwnd(params.ownerWindow)
        // webauthn.dll 不会排队早于操作开始的取消请求，因此在真正调用前再检查一次
        if (params.isCancelled()) throw Fido2Exception.Cancelled()
        val outPtrRef = PointerByReference()
        val salt = params.hmacSecretSalt
        val hr = if (salt == null) {
            val options = WebAuthnAuthenticatorGetAssertionOptions().apply {
                dwVersion = WinWebAuthnConstants.GET_ASSERTION_OPTIONS_VERSION_4
                dwTimeoutMilliseconds = WinWebAuthnConstants.DEFAULT_TIMEOUT_MS
                dwAuthenticatorAttachment = params.attachment
                dwUserVerificationRequirement = params.userVerificationRequirement
                dwFlags = 0
                pwszU2fAppId = null
                pbU2fAppId = null
                pCancellationId = cancellationGuid?.pointer
                pAllowCredentialList = allowCredList.pointer
            }
            try {
                WinWebAuthnBindings.webauthn.WebAuthNAuthenticatorGetAssertion(
                    hWnd = hwnd,
                    pwszRpId = WString(params.rpId),
                    pWebAuthNClientData = clientData,
                    pWebAuthNGetAssertionOptions = options,
                    ppWebAuthNAssertion = outPtrRef,
                )
            } finally {
                Reference.reachabilityFence(pinned)
            }
        } else {
            require(salt.size == WinWebAuthnConstants.CTAP_ONE_HMAC_SECRET_LENGTH) {
                "hmac-secret salt must be ${WinWebAuthnConstants.CTAP_ONE_HMAC_SECRET_LENGTH} bytes, got ${salt.size}"
            }
            val saltMem = WinWebAuthnBindings.copyToNativeMemory(salt)
            pinned.add(saltMem)
            val hmacSalt = WebAuthnHmacSecretSalt().apply {
                cbFirst = salt.size
                pbFirst = saltMem
                cbSecond = 0
                pbSecond = null
                write()
            }
            pinned.add(hmacSalt)
            val hmacSaltValues = WebAuthnHmacSecretSaltValues().apply {
                pGlobalHmacSalt = hmacSalt.pointer
                cCredWithHmacSecretSaltList = 0
                pCredWithHmacSecretSaltList = null
                write()
            }
            pinned.add(hmacSaltValues)
            val optionsV6 = WebAuthnAuthenticatorGetAssertionOptionsV6().apply {
                dwVersion = WinWebAuthnConstants.GET_ASSERTION_OPTIONS_VERSION_6
                dwTimeoutMilliseconds = WinWebAuthnConstants.DEFAULT_TIMEOUT_MS
                dwAuthenticatorAttachment = params.attachment
                dwUserVerificationRequirement = params.userVerificationRequirement
                // Pass raw 32-byte CTAP2 hmac-secret salt directly instead of hashing as WebAuthn PRF input.
                dwFlags = WinWebAuthnConstants.AUTHENTICATOR_HMAC_SECRET_VALUES_FLAG
                pwszU2fAppId = null
                pbU2fAppId = null
                pCancellationId = cancellationGuid?.pointer
                pAllowCredentialList = allowCredList.pointer
                dwCredLargeBlobOperation = WinWebAuthnConstants.CRED_LARGE_BLOB_OPERATION_NONE
                cbCredLargeBlob = 0
                pbCredLargeBlob = null
                pHmacSecretSaltValues = hmacSaltValues.pointer
                bBrowserInPrivateMode = 0
            }
            try {
                WinWebAuthnBindings.webauthn.WebAuthNAuthenticatorGetAssertion(
                    hWnd = hwnd,
                    pwszRpId = WString(params.rpId),
                    pWebAuthNClientData = clientData,
                    pWebAuthNGetAssertionOptions = optionsV6,
                    ppWebAuthNAssertion = outPtrRef,
                )
            } finally {
                Reference.reachabilityFence(pinned)
            }
        }

        val assertionPtr = outPtrRef.value
        try {
            if (hr != WinWebAuthnConstants.S_OK) {
                throw nativeError("WebAuthNAuthenticatorGetAssertion", hr)
            }
            if (assertionPtr == null) {
                throw NativeWinWebAuthnException(
                    hresult = hr,
                    errorName = null,
                    message = "WebAuthNAuthenticatorGetAssertion succeeded but returned null assertion pointer",
                )
            }

            val assertion = WebAuthnAssertion(assertionPtr)
            var hmacSecretOutput: ByteArray? = null
            if (salt != null && assertion.dwVersion >= WinWebAuthnConstants.ASSERTION_VERSION_3) {
                val assertionV3 = WebAuthnAssertionV3(assertionPtr)
                val outSaltPtr = assertionV3.pHmacSecret
                if (outSaltPtr != null) {
                    val outSalt = WebAuthnHmacSecretSalt(outSaltPtr)
                    if (outSalt.pbFirst != null && outSalt.cbFirst > 0) {
                        hmacSecretOutput = WinWebAuthnBindings.readBytes(outSalt.pbFirst, outSalt.cbFirst)
                    }
                }
            }
            return WinWebAuthnGateway.GetAssertionResult(
                authenticatorData = WinWebAuthnBindings.readBytes(
                    assertion.pbAuthenticatorData,
                    assertion.cbAuthenticatorData,
                ),
                signature = WinWebAuthnBindings.readBytes(
                    assertion.pbSignature,
                    assertion.cbSignature,
                ),
                credentialId = WinWebAuthnBindings.readBytes(
                    assertion.Credential.pbId,
                    assertion.Credential.cbId,
                ),
                hmacSecretOutput = hmacSecretOutput,
            )
        } finally {
            if (assertionPtr != null) {
                WinWebAuthnBindings.webauthn.WebAuthNFreeAssertion(assertionPtr)
            }
        }
    }

    private fun resolveOwnerHwnd(owner: Window?): WinDef.HWND? {
        if (owner != null && owner.isDisplayable) {
            val ptr = runCatching { Native.getComponentPointer(owner) }.getOrNull()
            if (ptr != null && Pointer.nativeValue(ptr) != 0L) {
                return WinDef.HWND(ptr)
            }
        }
        return runCatching { User32.INSTANCE.GetForegroundWindow() }.getOrNull()
            ?: runCatching { User32.INSTANCE.GetDesktopWindow() }.getOrNull()
    }

    private fun nativeError(apiName: String, hr: Int): NativeWinWebAuthnException {
        val errorName = getErrorName(hr)
        val hex = "0x${hr.toUInt().toString(16).uppercase().padStart(8, '0')}"
        val suffix = if (errorName.isNullOrBlank()) "" else " ($errorName)"
        return NativeWinWebAuthnException(
            hresult = hr,
            errorName = errorName,
            message = "$apiName failed with HRESULT $hex$suffix",
        )
    }
}

/**
 * Windows FIDO2 provider backed exclusively by `webauthn.dll` (zero admin privileges; raw HID is
 * intentionally excluded on Windows).
 *
 * Supports two logical [Fido2Source] configurations:
 * - [Fido2Source.EXTERNAL_USB]: cross-platform roaming keys (USB / NFC / BLE), supporting
 *   [Fido2Algorithm.ED25519] and [Fido2Algorithm.ECDSA_P256].
 * - [Fido2Source.WINDOWS_HELLO]: platform authenticator (Windows Hello / TPM), supporting
 *   [Fido2Algorithm.ECDSA_P256] only.
 *
 * Gates enforced:
 * - Windows OS build >= `22621` (Windows 11 22H2+, queried via `ntdll.RtlGetVersion`)
 * - `WebAuthNGetApiVersionNumber() >= 4` (`WEBAUTHN_API_VERSION_4`)
 *
 * Resident key enumeration (`LIST_RESIDENT`) is marked [Fido2UnavailableReason.UNSUPPORTED_BY_PLATFORM]
 * because Windows `webauthn.dll` does not expose external CTAP2 `credManagement` enumeration without
 * raw administrator HID access.
 */
internal class WinWebAuthnProvider(
    source: Fido2Source,
    private val gateway: WinWebAuthnGateway = JnaWinWebAuthnGateway,
    private val secureRandom: SecureRandom = SecureRandom(),
) : AbstractFido2Provider(
    source = source,
    usesSystemDialog = true,
) {
    init {
        require(source == Fido2Source.EXTERNAL_USB || source == Fido2Source.WINDOWS_HELLO) {
            "WinWebAuthnProvider only supports EXTERNAL_USB or WINDOWS_HELLO, got $source"
        }
    }

    override fun checkOsVersionGate(): Fido2CapabilityStatus {
        if (!gateway.isWindowsHost()) {
            return Fido2CapabilityStatus.unavailable(
                reason = Fido2UnavailableReason.UNSUPPORTED_BY_PLATFORM,
                detail = "Windows WebAuthn provider is only supported on Windows",
            )
        }
        val osVersion = gateway.queryOsVersion()
        if (osVersion.build < WinWebAuthnConstants.MIN_OS_BUILD) {
            return Fido2CapabilityStatus.unavailable(
                reason = Fido2UnavailableReason.OS_VERSION_TOO_LOW,
                detail = "Windows 11 22H2 (Build ${WinWebAuthnConstants.MIN_OS_BUILD}+) is required; " +
                    "detected Windows ${osVersion.major}.${osVersion.minor} Build ${osVersion.build}",
            )
        }
        return Fido2CapabilityStatus.available(
            detail = "Windows ${osVersion.major}.${osVersion.minor} Build ${osVersion.build}",
        )
    }

    override fun probeRuntimeCapabilities(): Fido2ProviderCapabilities {
        val osVersion = gateway.queryOsVersion()
        val apiVersion = gateway.getApiVersionNumber()
        val apiDetail = "Windows Build ${osVersion.build}, webauthn.dll API v$apiVersion"

        if (apiVersion < WinWebAuthnConstants.MIN_API_VERSION) {
            val status = Fido2CapabilityStatus.unavailable(
                reason = Fido2UnavailableReason.OS_VERSION_TOO_LOW,
                detail = "Windows WebAuthn API v${WinWebAuthnConstants.MIN_API_VERSION}+ is required; " +
                    "detected v$apiVersion",
            )
            return unavailableCapabilities(status, apiDetail = apiDetail)
        }

        if (source == Fido2Source.WINDOWS_HELLO && !gateway.isUserVerifyingPlatformAuthenticatorAvailable()) {
            val status = Fido2CapabilityStatus.unavailable(
                reason = Fido2UnavailableReason.HARDWARE_UNAVAILABLE,
                detail = "Windows Hello platform authenticator is not configured or unavailable on this device",
            )
            return unavailableCapabilities(status, apiDetail = apiDetail)
        }

        val supportedAlgs = when (source) {
            Fido2Source.EXTERNAL_USB -> setOf(Fido2Algorithm.ED25519, Fido2Algorithm.ECDSA_P256)
            Fido2Source.WINDOWS_HELLO -> setOf(Fido2Algorithm.ECDSA_P256)
            else -> emptySet()
        }

        val okStatus = Fido2CapabilityStatus.available(apiDetail)
        val listResidentStatus = Fido2CapabilityStatus.unavailable(
            reason = Fido2UnavailableReason.UNSUPPORTED_BY_PLATFORM,
            detail = "Windows webauthn.dll does not support listing resident keys without raw HID access",
        )

        return Fido2ProviderCapabilities(
            source = source,
            usesSystemDialog = true,
            available = true,
            status = okStatus,
            supportedAlgorithms = supportedAlgs,
            operations = mapOf(
                Fido2Operation.ENROLL to okStatus,
                Fido2Operation.SIGN to okStatus,
                Fido2Operation.LIST_RESIDENT to listResidentStatus,
                Fido2Operation.HMAC_SECRET to okStatus,
            ),
            supportsResidentOption = true,
            supportsVerifyRequiredOption = true,
            supportsNoTouchOption = false,
            apiDetail = apiDetail,
        )
    }

    override fun doEnroll(
        request: Fido2EnrollRequest,
        interaction: Fido2Interaction,
        cancelContext: CancelContext,
    ): Fido2Credential {
        val cancellationId = gateway.getCancellationId()
        if (cancellationId != null) {
            cancelContext.registerCancelHandler { gateway.cancelCurrentOperation(cancellationId) }
        }
        if (cancelContext.isCancelled) {
            throw Fido2Exception.Cancelled()
        }

        val userId = ByteArray(32).also { secureRandom.nextBytes(it) }
        val challenge = ByteArray(32).also { secureRandom.nextBytes(it) }
        val displayUser = request.userName.ifBlank { "termora" }

        val attachment = attachmentForSource()
        val uvRequirement = when {
            request.requireUserVerification -> WinWebAuthnConstants.USER_VERIFICATION_REQUIRED
            source == Fido2Source.WINDOWS_HELLO -> WinWebAuthnConstants.USER_VERIFICATION_PREFERRED
            else -> WinWebAuthnConstants.USER_VERIFICATION_DISCOURAGED
        }

        val nativeResult = try {
            gateway.makeCredential(
                WinWebAuthnGateway.MakeCredentialParams(
                    ownerWindow = interaction.ownerWindow(),
                    rpId = request.application,
                    rpName = request.application,
                    userId = userId,
                    userName = displayUser,
                    userDisplayName = displayUser,
                    coseAlgorithm = request.algorithm.coseAlg,
                    clientDataRaw = challenge,
                    hashAlgId = WinWebAuthnConstants.HASH_ALGORITHM_SHA_256,
                    attachment = attachment,
                    requireResidentKey = request.residentKey,
                    userVerificationRequirement = uvRequirement,
                    cancellationId = cancellationId,
                    isCancelled = { cancelContext.isCancelled },
                ),
            )
        } catch (e: NativeWinWebAuthnException) {
            throw mapNativeException(e, Fido2Operation.ENROLL)
        }

        val parsedAuthData = try {
            when {
                nativeResult.authenticatorData.isNotEmpty() ->
                    CborCoseParser.parseAuthenticatorData(nativeResult.authenticatorData)

                nativeResult.attestationObject.isNotEmpty() ->
                    CborCoseParser.parseAttestationObject(nativeResult.attestationObject)

                else -> throw IllegalArgumentException(
                    "webauthn.dll returned empty authenticatorData and attestationObject",
                )
            }
        } catch (e: IllegalArgumentException) {
            throw Fido2Exception.OperationFailed(
                message = "Failed to parse WebAuthn attestation response: ${e.message}",
                cause = e,
            )
        }

        val credentialId = when {
            nativeResult.credentialId.isNotEmpty() -> nativeResult.credentialId
            parsedAuthData.credentialId != null && parsedAuthData.credentialId.isNotEmpty() ->
                parsedAuthData.credentialId

            else -> throw Fido2Exception.OperationFailed(
                message = "WebAuthn attestation response did not include a credential ID",
            )
        }

        val actualAlg = parsedAuthData.algorithm
            ?: throw Fido2Exception.OperationFailed(
                message = "WebAuthn attestation response did not contain a COSE public key",
            )
        if (actualAlg != request.algorithm) {
            throw Fido2Exception.OperationFailed(
                message = "Authenticator returned algorithm $actualAlg, expected ${request.algorithm}",
            )
        }
        val publicKeyRaw = parsedAuthData.publicKeyRaw
            ?: throw Fido2Exception.OperationFailed(
                message = "WebAuthn attestation response did not contain raw public key bytes",
            )

        var credentialFlags = 0
        if (request.requireUserPresence) {
            credentialFlags = credentialFlags or Fido2Flags.USER_PRESENCE.toInt()
        }
        if (request.requireUserVerification) {
            credentialFlags = credentialFlags or Fido2Flags.USER_VERIFICATION.toInt()
        }
        if (request.residentKey) {
            credentialFlags = credentialFlags or Fido2Flags.RESIDENT_KEY.toInt()
        }

        return Fido2Credential(
            algorithm = actualAlg,
            application = request.application,
            flags = credentialFlags.toByte(),
            keyHandle = credentialId,
            publicKeyRaw = publicKeyRaw,
            source = source,
            label = displayUser,
        )
    }

    override fun doSign(
        request: Fido2SignRequest,
        interaction: Fido2Interaction,
        cancelContext: CancelContext,
    ): Fido2Assertion {
        val cancellationId = gateway.getCancellationId()
        if (cancellationId != null) {
            cancelContext.registerCancelHandler { gateway.cancelCurrentOperation(cancellationId) }
        }
        if (cancelContext.isCancelled) {
            throw Fido2Exception.Cancelled()
        }

        val credential = request.credential
        val requireUv = Fido2Flags.hasFlag(credential.flags, Fido2Flags.USER_VERIFICATION)
        val uvRequirement = when {
            requireUv -> WinWebAuthnConstants.USER_VERIFICATION_REQUIRED
            source == Fido2Source.WINDOWS_HELLO -> WinWebAuthnConstants.USER_VERIFICATION_PREFERRED
            else -> WinWebAuthnConstants.USER_VERIFICATION_DISCOURAGED
        }

        // CRITICAL: Pass raw unhashed `request.message` as `clientDataRaw` with `SHA-256` so
        // `webauthn.dll` hashes it ONCE to `SHA256(message)` matching OpenSSH `PROTOCOL.u2f`.
        val nativeResult = try {
            gateway.getAssertion(
                WinWebAuthnGateway.GetAssertionParams(
                    ownerWindow = interaction.ownerWindow(),
                    rpId = credential.application,
                    clientDataRaw = request.message,
                    hashAlgId = WinWebAuthnConstants.HASH_ALGORITHM_SHA_256,
                    allowCredentialId = credential.keyHandle,
                    transports = transportsForSource(),
                    attachment = attachmentForSource(),
                    userVerificationRequirement = uvRequirement,
                    cancellationId = cancellationId,
                    isCancelled = { cancelContext.isCancelled },
                ),
            )
        } catch (e: NativeWinWebAuthnException) {
            throw mapNativeException(e, Fido2Operation.SIGN)
        }

        val parsedAuthData = try {
            CborCoseParser.parseAuthenticatorData(nativeResult.authenticatorData)
        } catch (e: IllegalArgumentException) {
            throw Fido2Exception.OperationFailed(
                message = "Failed to parse WebAuthn assertion authenticatorData: ${e.message}",
                cause = e,
            )
        }

        val normalizedSignature = try {
            when (credential.algorithm) {
                Fido2Algorithm.ED25519 -> {
                    require(nativeResult.signature.size == 64) {
                        "Invalid Ed25519 signature length: expected 64 bytes, got ${nativeResult.signature.size}"
                    }
                    nativeResult.signature.copyOf()
                }

                Fido2Algorithm.ECDSA_P256 -> {
                    CborCoseParser.derEcdsaToRaw64(nativeResult.signature)
                }
            }
        } catch (e: IllegalArgumentException) {
            throw Fido2Exception.OperationFailed(
                message = "Failed to decode WebAuthn assertion signature: ${e.message}",
                cause = e,
            )
        }

        return Fido2Assertion(
            signatureRaw = normalizedSignature,
            flags = parsedAuthData.flags,
            counter = parsedAuthData.signCount,
        )
    }

    override fun doListResident(
        application: String,
        interaction: Fido2Interaction,
        cancelContext: CancelContext,
    ): List<Fido2Credential> {
        throw Fido2Exception.CapabilityUnavailable(
            reason = Fido2UnavailableReason.UNSUPPORTED_BY_PLATFORM,
            source = source,
            operation = Fido2Operation.LIST_RESIDENT,
            message = "Windows webauthn.dll does not support listing resident keys without raw HID access",
        )
    }

    override fun doEnrollHmacSecret(
        request: Fido2HmacEnrollRequest,
        interaction: Fido2Interaction,
        cancelContext: CancelContext,
    ): Fido2HmacCredential {
        val cancellationId = gateway.getCancellationId()
        if (cancellationId != null) {
            cancelContext.registerCancelHandler { gateway.cancelCurrentOperation(cancellationId) }
        }
        if (cancelContext.isCancelled) {
            throw Fido2Exception.Cancelled()
        }

        val userId = ByteArray(32).also { secureRandom.nextBytes(it) }
        val challenge = ByteArray(32).also { secureRandom.nextBytes(it) }
        val displayUser = request.userName.ifBlank { "termora" }
        val effectiveUv = request.requireUserVerification || source == Fido2Source.WINDOWS_HELLO
        val uvRequirement = if (effectiveUv) {
            WinWebAuthnConstants.USER_VERIFICATION_REQUIRED
        } else {
            WinWebAuthnConstants.USER_VERIFICATION_DISCOURAGED
        }
        val algs = if (source == Fido2Source.WINDOWS_HELLO) {
            listOf(Fido2Algorithm.ECDSA_P256.coseAlg)
        } else {
            listOf(Fido2Algorithm.ECDSA_P256.coseAlg, Fido2Algorithm.ED25519.coseAlg)
        }

        val nativeResult = try {
            gateway.makeCredential(
                WinWebAuthnGateway.MakeCredentialParams(
                    ownerWindow = interaction.ownerWindow(),
                    rpId = request.application,
                    rpName = request.application,
                    userId = userId,
                    userName = displayUser,
                    userDisplayName = displayUser,
                    coseAlgorithm = algs.first(),
                    coseAlgorithms = algs,
                    clientDataRaw = challenge,
                    hashAlgId = WinWebAuthnConstants.HASH_ALGORITHM_SHA_256,
                    attachment = attachmentForSource(),
                    requireResidentKey = request.residentKey,
                    userVerificationRequirement = uvRequirement,
                    cancellationId = cancellationId,
                    isCancelled = { cancelContext.isCancelled },
                    requestHmacSecret = true,
                ),
            )
        } catch (e: NativeWinWebAuthnException) {
            throw mapNativeException(e, Fido2Operation.HMAC_SECRET)
        }

        if (!nativeResult.hmacSecretCreated) {
            throw Fido2Exception.CapabilityUnavailable(
                reason = Fido2UnavailableReason.UNSUPPORTED_BY_PLATFORM,
                source = source,
                operation = Fido2Operation.HMAC_SECRET,
                message = "The selected authenticator does not support CTAP2 hmac-secret extension",
            )
        }

        val parsedAuthData = when {
            nativeResult.authenticatorData.isNotEmpty() ->
                runCatching { CborCoseParser.parseAuthenticatorData(nativeResult.authenticatorData) }.getOrNull()
            nativeResult.attestationObject.isNotEmpty() ->
                runCatching { CborCoseParser.parseAttestationObject(nativeResult.attestationObject) }.getOrNull()
            else -> null
        }
        if (effectiveUv) {
            val uvVerified = parsedAuthData != null &&
                Fido2Flags.hasFlag(parsedAuthData.flags, Fido2Flags.USER_VERIFICATION)
            if (!uvVerified) {
                throw Fido2Exception.OperationFailed(
                    message = "User verification was required during hmac-secret enrollment, " +
                        "but authenticator did not verify the user",
                )
            }
        }

        val credentialId = when {
            nativeResult.credentialId.isNotEmpty() -> nativeResult.credentialId
            parsedAuthData?.credentialId != null && parsedAuthData.credentialId.isNotEmpty() ->
                parsedAuthData.credentialId
            else -> null
        }?.takeIf { it.isNotEmpty() }
            ?: throw Fido2Exception.OperationFailed(
                message = "WebAuthn hmac-secret enrollment response did not include a credential ID",
            )

        return Fido2HmacCredential(
            source = source,
            application = request.application,
            credentialId = credentialId,
            requireUserVerification = effectiveUv,
            label = displayUser,
        )
    }

    override fun doEvaluateHmacSecret(
        request: Fido2HmacSecretRequest,
        interaction: Fido2Interaction,
        cancelContext: CancelContext,
    ): Fido2HmacSecretResult {
        val cancellationId = gateway.getCancellationId()
        if (cancellationId != null) {
            cancelContext.registerCancelHandler { gateway.cancelCurrentOperation(cancellationId) }
        }
        if (cancelContext.isCancelled) {
            throw Fido2Exception.Cancelled()
        }

        val credential = request.credential
        val challenge = ByteArray(32).also { secureRandom.nextBytes(it) }
        val effectiveUv = credential.requireUserVerification || source == Fido2Source.WINDOWS_HELLO
        val uvRequirement = if (effectiveUv) {
            WinWebAuthnConstants.USER_VERIFICATION_REQUIRED
        } else {
            WinWebAuthnConstants.USER_VERIFICATION_DISCOURAGED
        }

        val nativeResult = try {
            gateway.getAssertion(
                WinWebAuthnGateway.GetAssertionParams(
                    ownerWindow = interaction.ownerWindow(),
                    rpId = credential.application,
                    clientDataRaw = challenge,
                    hashAlgId = WinWebAuthnConstants.HASH_ALGORITHM_SHA_256,
                    allowCredentialId = credential.credentialId,
                    transports = transportsForSource(),
                    attachment = attachmentForSource(),
                    userVerificationRequirement = uvRequirement,
                    cancellationId = cancellationId,
                    isCancelled = { cancelContext.isCancelled },
                    hmacSecretSalt = request.salt,
                ),
            )
        } catch (e: NativeWinWebAuthnException) {
            throw mapNativeException(e, Fido2Operation.HMAC_SECRET)
        }

        val output = nativeResult.hmacSecretOutput
            ?: throw Fido2Exception.CapabilityUnavailable(
                reason = Fido2UnavailableReason.UNSUPPORTED_BY_PLATFORM,
                source = source,
                operation = Fido2Operation.HMAC_SECRET,
                message = "Authenticator did not return an hmac-secret output",
            )
        if (output.size != WinWebAuthnConstants.CTAP_ONE_HMAC_SECRET_LENGTH) {
            val size = output.size
            Arrays.fill(output, 0.toByte())
            throw Fido2Exception.OperationFailed(
                message = "Unexpected hmac-secret output length: expected ${WinWebAuthnConstants.CTAP_ONE_HMAC_SECRET_LENGTH}, got $size",
            )
        }

        val userVerified = if (nativeResult.authenticatorData.isNotEmpty()) {
            val parsed = runCatching { CborCoseParser.parseAuthenticatorData(nativeResult.authenticatorData) }.getOrNull()
            parsed != null && Fido2Flags.hasFlag(parsed.flags, Fido2Flags.USER_VERIFICATION)
        } else {
            false
        }

        if (effectiveUv && !userVerified) {
            Arrays.fill(output, 0.toByte())
            throw Fido2Exception.OperationFailed(
                message = "User verification was required for hmac-secret evaluation, " +
                    "but authenticator did not verify the user",
            )
        }

        return Fido2HmacSecretResult(
            secret = output,
            userVerified = userVerified,
        )
    }

    private fun attachmentForSource(): Int = when (source) {
        Fido2Source.WINDOWS_HELLO -> WinWebAuthnConstants.AUTHENTICATOR_ATTACHMENT_PLATFORM
        Fido2Source.EXTERNAL_USB -> WinWebAuthnConstants.AUTHENTICATOR_ATTACHMENT_CROSS_PLATFORM
        else -> WinWebAuthnConstants.AUTHENTICATOR_ATTACHMENT_ANY
    }

    private fun transportsForSource(): Int = when (source) {
        Fido2Source.WINDOWS_HELLO -> WinWebAuthnConstants.CTAP_TRANSPORT_INTERNAL
        // Leave transport unrestricted (0) for cross-platform roaming keys so USB, NFC, BLE, and
        // hybrid roaming authenticators are all accepted while `CROSS_PLATFORM` excludes Hello.
        Fido2Source.EXTERNAL_USB -> 0
        else -> 0
    }

    private fun mapNativeException(
        e: NativeWinWebAuthnException,
        operation: Fido2Operation,
    ): Fido2Exception {
        return when (e.hresult) {
            WinWebAuthnConstants.NTE_USER_CANCELLED,
            WinWebAuthnConstants.HRESULT_ERROR_CANCELLED,
            WinWebAuthnConstants.NTE_AUTHENTICATION_IGNORED,
            -> Fido2Exception.Cancelled(
                message = e.message ?: "Windows WebAuthn operation cancelled by user",
                cause = e,
            )

            WinWebAuthnConstants.NTE_DEVICE_NOT_FOUND,
            WinWebAuthnConstants.NTE_NOT_FOUND,
            WinWebAuthnConstants.NTE_DEVICE_NOT_READY,
            -> Fido2Exception.DeviceNotFound(
                message = e.message ?: "No matching FIDO2 authenticator or credential found",
                cause = e,
            )

            WinWebAuthnConstants.E_ACCESSDENIED -> Fido2Exception.PermissionDenied(
                message = e.message ?: "Access denied by Windows WebAuthn service",
                cause = e,
            )

            WinWebAuthnConstants.NTE_NOT_SUPPORTED,
            WinWebAuthnConstants.HRESULT_ERROR_NOT_SUPPORTED,
            -> Fido2Exception.CapabilityUnavailable(
                reason = Fido2UnavailableReason.UNSUPPORTED_BY_PLATFORM,
                source = source,
                operation = operation,
                message = e.message ?: "Requested FIDO2 option or algorithm is not supported by authenticator",
                cause = e,
            )

            WinWebAuthnConstants.NTE_INCORRECT_PASSWORD -> Fido2Exception.PinInvalid(
                message = e.message ?: "Authenticator PIN verification failed",
                cause = e,
            )

            else -> Fido2Exception.OperationFailed(
                nativeErrorCode = e.hresult,
                nativeErrorName = e.errorName,
                message = e.message ?: "Windows WebAuthn operation failed",
                cause = e,
            )
        }
    }
}
