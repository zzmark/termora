package app.termora.fido2.provider.windows

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.WString
import com.sun.jna.platform.win32.Guid
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APITypeMapper

/**
 * Win32 constants and HRESULT codes matching Microsoft's `webauthn.h` and `winerror.h`.
 */
internal object WinWebAuthnConstants {
    /** Minimum Windows OS build required: Windows 11 22H2 (Build 22621). */
    const val MIN_OS_BUILD = 22621

    /** Minimum Windows WebAuthn API version required (`WEBAUTHN_API_VERSION_4`). */
    const val MIN_API_VERSION = 4

    const val RP_ENTITY_INFO_CURRENT_VERSION = 1
    const val USER_ENTITY_INFO_CURRENT_VERSION = 1
    const val COSE_CREDENTIAL_PARAM_CURRENT_VERSION = 1
    const val CLIENT_DATA_CURRENT_VERSION = 1
    const val CREDENTIAL_CURRENT_VERSION = 1
    const val CREDENTIAL_EX_CURRENT_VERSION = 1

    /** `WEBAUTHN_AUTHENTICATOR_MAKE_CREDENTIAL_OPTIONS_VERSION_4` (supported by API >= 3). */
    const val MAKE_CREDENTIAL_OPTIONS_VERSION_4 = 4

    /** `WEBAUTHN_AUTHENTICATOR_GET_ASSERTION_OPTIONS_VERSION_4` (supported by API >= 2). */
    const val GET_ASSERTION_OPTIONS_VERSION_4 = 4

    /** `WEBAUTHN_AUTHENTICATOR_GET_ASSERTION_OPTIONS_VERSION_6` (supported by API >= 4). */
    const val GET_ASSERTION_OPTIONS_VERSION_6 = 6

    const val CREDENTIAL_ATTESTATION_VERSION_2 = 2
    const val ASSERTION_VERSION_3 = 3

    const val CREDENTIAL_TYPE_PUBLIC_KEY = "public-key"
    const val HASH_ALGORITHM_SHA_256 = "SHA-256"
    const val EXTENSIONS_IDENTIFIER_HMAC_SECRET = "hmac-secret"
    const val AUTHENTICATOR_HMAC_SECRET_VALUES_FLAG = 0x00100000
    const val CTAP_ONE_HMAC_SECRET_LENGTH = 32
    const val CRED_LARGE_BLOB_OPERATION_NONE = 0

    const val AUTHENTICATOR_ATTACHMENT_ANY = 0
    const val AUTHENTICATOR_ATTACHMENT_PLATFORM = 1
    const val AUTHENTICATOR_ATTACHMENT_CROSS_PLATFORM = 2

    const val USER_VERIFICATION_ANY = 0
    const val USER_VERIFICATION_REQUIRED = 1
    const val USER_VERIFICATION_PREFERRED = 2
    const val USER_VERIFICATION_DISCOURAGED = 3

    const val ATTESTATION_CONVEYANCE_ANY = 0
    const val ATTESTATION_CONVEYANCE_NONE = 1
    const val ATTESTATION_CONVEYANCE_INDIRECT = 2
    const val ATTESTATION_CONVEYANCE_DIRECT = 3

    const val ENTERPRISE_ATTESTATION_NONE = 0
    const val LARGE_BLOB_SUPPORT_NONE = 0

    const val CTAP_TRANSPORT_USB = 0x00000001
    const val CTAP_TRANSPORT_NFC = 0x00000002
    const val CTAP_TRANSPORT_BLE = 0x00000004
    const val CTAP_TRANSPORT_INTERNAL = 0x00000010

    const val DEFAULT_TIMEOUT_MS = 120_000

    // Standard Win32 / CNG HRESULT codes
    const val S_OK = 0x00000000
    const val E_ACCESSDENIED = 0x80070005.toInt()
    const val E_INVALIDARG = 0x80070057.toInt()
    const val HRESULT_ERROR_NOT_SUPPORTED = 0x80070032.toInt()
    const val HRESULT_ERROR_CANCELLED = 0x800704C7.toInt()
    const val HRESULT_ERROR_TIMEOUT = 0x800705B4.toInt()

    const val NTE_EXISTS = 0x8009000F.toInt()
    const val NTE_NOT_FOUND = 0x80090011.toInt()
    const val NTE_INVALID_PARAMETER = 0x80090027.toInt()
    const val NTE_NOT_SUPPORTED = 0x80090029.toInt()
    const val NTE_DEVICE_NOT_READY = 0x80090030.toInt()
    const val NTE_INCORRECT_PASSWORD = 0x80090033.toInt()
    const val NTE_DEVICE_NOT_FOUND = 0x80090035.toInt()
    const val NTE_USER_CANCELLED = 0x80090036.toInt()
    const val NTE_AUTHENTICATION_IGNORED = 0x80090037.toInt()
}

/**
 * `RTL_OSVERSIONINFOW` struct passed to `ntdll.RtlGetVersion`.
 *
 * Unlike `System.getProperty("os.version")` or manifest-shimmed `GetVersionEx`, `RtlGetVersion`
 * always reports the true Windows major/minor/build numbers.
 */
@Structure.FieldOrder(
    "dwOSVersionInfoSize",
    "dwMajorVersion",
    "dwMinorVersion",
    "dwBuildNumber",
    "dwPlatformId",
    "szCSDVersion",
)
internal open class RtlOsVersionInfoW : Structure() {
    @JvmField var dwOSVersionInfoSize: Int = 0
    @JvmField var dwMajorVersion: Int = 0
    @JvmField var dwMinorVersion: Int = 0
    @JvmField var dwBuildNumber: Int = 0
    @JvmField var dwPlatformId: Int = 0
    @JvmField var szCSDVersion: CharArray = CharArray(128)

    init {
        dwOSVersionInfoSize = size()
    }
}

/**
 * `WEBAUTHN_RP_ENTITY_INFORMATION` (`webauthn.h`).
 */
@Structure.FieldOrder(
    "dwVersion",
    "pwszId",
    "pwszName",
    "pwszIcon",
)
internal open class WebAuthnRpEntityInformation : Structure() {
    @JvmField var dwVersion: Int = WinWebAuthnConstants.RP_ENTITY_INFO_CURRENT_VERSION
    @JvmField var pwszId: WString? = null
    @JvmField var pwszName: WString? = null
    @JvmField var pwszIcon: WString? = null
}

/**
 * `WEBAUTHN_USER_ENTITY_INFORMATION` (`webauthn.h`).
 *
 * Note field order in `webauthn.h`: `pwszIcon` precedes `pwszDisplayName`.
 */
@Structure.FieldOrder(
    "dwVersion",
    "cbId",
    "pbId",
    "pwszName",
    "pwszIcon",
    "pwszDisplayName",
)
internal open class WebAuthnUserEntityInformation : Structure() {
    @JvmField var dwVersion: Int = WinWebAuthnConstants.USER_ENTITY_INFO_CURRENT_VERSION
    @JvmField var cbId: Int = 0
    @JvmField var pbId: Pointer? = null
    @JvmField var pwszName: WString? = null
    @JvmField var pwszIcon: WString? = null
    @JvmField var pwszDisplayName: WString? = null
}

/**
 * `WEBAUTHN_COSE_CREDENTIAL_PARAMETER` (`webauthn.h`).
 */
@Structure.FieldOrder(
    "dwVersion",
    "pwszCredentialType",
    "lAlg",
)
internal open class WebAuthnCoseCredentialParameter : Structure() {
    @JvmField var dwVersion: Int = WinWebAuthnConstants.COSE_CREDENTIAL_PARAM_CURRENT_VERSION
    @JvmField var pwszCredentialType: WString? = WString(WinWebAuthnConstants.CREDENTIAL_TYPE_PUBLIC_KEY)
    @JvmField var lAlg: Int = 0
}

/**
 * `WEBAUTHN_COSE_CREDENTIAL_PARAMETERS` (`webauthn.h`).
 */
@Structure.FieldOrder(
    "cCredentialParameters",
    "pCredentialParameters",
)
internal open class WebAuthnCoseCredentialParameters : Structure() {
    @JvmField var cCredentialParameters: Int = 0
    @JvmField var pCredentialParameters: Pointer? = null
}

/**
 * `WEBAUTHN_CLIENT_DATA` (`webauthn.h`).
 */
@Structure.FieldOrder(
    "dwVersion",
    "cbClientDataJSON",
    "pbClientDataJSON",
    "pwszHashAlgId",
)
internal open class WebAuthnClientData : Structure() {
    @JvmField var dwVersion: Int = WinWebAuthnConstants.CLIENT_DATA_CURRENT_VERSION
    @JvmField var cbClientDataJSON: Int = 0
    @JvmField var pbClientDataJSON: Pointer? = null
    @JvmField var pwszHashAlgId: WString? = WString(WinWebAuthnConstants.HASH_ALGORITHM_SHA_256)
}

/**
 * `WEBAUTHN_CREDENTIAL` (`webauthn.h`).
 */
@Structure.FieldOrder(
    "dwVersion",
    "cbId",
    "pbId",
    "pwszCredentialType",
)
internal open class WebAuthnCredential : Structure() {
    @JvmField var dwVersion: Int = WinWebAuthnConstants.CREDENTIAL_CURRENT_VERSION
    @JvmField var cbId: Int = 0
    @JvmField var pbId: Pointer? = null
    @JvmField var pwszCredentialType: WString? = null

    class ByValue : WebAuthnCredential(), Structure.ByValue
}

/**
 * `WEBAUTHN_CREDENTIALS` (`webauthn.h`).
 */
@Structure.FieldOrder(
    "cCredentials",
    "pCredentials",
)
internal open class WebAuthnCredentials : Structure() {
    @JvmField var cCredentials: Int = 0
    @JvmField var pCredentials: Pointer? = null

    class ByValue : WebAuthnCredentials(), Structure.ByValue
}

/**
 * `WEBAUTHN_CREDENTIAL_EX` (`webauthn.h`).
 */
@Structure.FieldOrder(
    "dwVersion",
    "cbId",
    "pbId",
    "pwszCredentialType",
    "dwTransports",
)
internal open class WebAuthnCredentialEx : Structure() {
    @JvmField var dwVersion: Int = WinWebAuthnConstants.CREDENTIAL_EX_CURRENT_VERSION
    @JvmField var cbId: Int = 0
    @JvmField var pbId: Pointer? = null
    @JvmField var pwszCredentialType: WString? = WString(WinWebAuthnConstants.CREDENTIAL_TYPE_PUBLIC_KEY)
    @JvmField var dwTransports: Int = 0
}

/**
 * `WEBAUTHN_CREDENTIAL_LIST` (`webauthn.h`).
 *
 * IMPORTANT: `ppCredentials` points to a contiguous array of `PWEBAUTHN_CREDENTIAL_EX` pointers
 * (double pointer `WEBAUTHN_CREDENTIAL_EX**`), NOT an inline array of structs.
 */
@Structure.FieldOrder(
    "cCredentials",
    "ppCredentials",
)
internal open class WebAuthnCredentialList : Structure() {
    @JvmField var cCredentials: Int = 0
    @JvmField var ppCredentials: Pointer? = null
}

/**
 * `WEBAUTHN_EXTENSIONS` (`webauthn.h`).
 */
@Structure.FieldOrder(
    "cExtensions",
    "pExtensions",
)
internal open class WebAuthnExtensions : Structure() {
    @JvmField var cExtensions: Int = 0
    @JvmField var pExtensions: Pointer? = null

    class ByValue : WebAuthnExtensions(), Structure.ByValue
}

/**
 * Input `WEBAUTHN_EXTENSION` (`webauthn.h`).
 */
@Structure.FieldOrder(
    "pwszExtensionIdentifier",
    "cbExtension",
    "pvExtension",
)
internal open class WebAuthnExtension : Structure() {
    @JvmField var pwszExtensionIdentifier: WString? = null
    @JvmField var cbExtension: Int = 0
    @JvmField var pvExtension: Pointer? = null
}

/**
 * Output `WEBAUTHN_EXTENSION` (`webauthn.h`) read from native OS memory.
 */
@Structure.FieldOrder(
    "pwszExtensionIdentifier",
    "cbExtension",
    "pvExtension",
)
internal open class WebAuthnExtensionOut : Structure {
    @JvmField var pwszExtensionIdentifier: Pointer? = null
    @JvmField var cbExtension: Int = 0
    @JvmField var pvExtension: Pointer? = null

    constructor() : super()

    constructor(pointer: Pointer) : super(pointer) {
        read()
    }
}

/**
 * `WEBAUTHN_HMAC_SECRET_SALT` (`webauthn.h`).
 */
@Structure.FieldOrder(
    "cbFirst",
    "pbFirst",
    "cbSecond",
    "pbSecond",
)
internal open class WebAuthnHmacSecretSalt : Structure {
    @JvmField var cbFirst: Int = 0
    @JvmField var pbFirst: Pointer? = null
    @JvmField var cbSecond: Int = 0
    @JvmField var pbSecond: Pointer? = null

    constructor() : super()

    constructor(pointer: Pointer) : super(pointer) {
        read()
    }
}

/**
 * `WEBAUTHN_CRED_WITH_HMAC_SECRET_SALT` (`webauthn.h`).
 */
@Structure.FieldOrder(
    "cbCredID",
    "pbCredID",
    "pHmacSecretSalt",
)
internal open class WebAuthnCredWithHmacSecretSalt : Structure() {
    @JvmField var cbCredID: Int = 0
    @JvmField var pbCredID: Pointer? = null
    @JvmField var pHmacSecretSalt: Pointer? = null
}

/**
 * `WEBAUTHN_HMAC_SECRET_SALT_VALUES` (`webauthn.h`).
 */
@Structure.FieldOrder(
    "pGlobalHmacSalt",
    "cCredWithHmacSecretSaltList",
    "pCredWithHmacSecretSaltList",
)
internal open class WebAuthnHmacSecretSaltValues : Structure() {
    @JvmField var pGlobalHmacSalt: Pointer? = null
    @JvmField var cCredWithHmacSecretSaltList: Int = 0
    @JvmField var pCredWithHmacSecretSaltList: Pointer? = null
}

/**
 * `WEBAUTHN_AUTHENTICATOR_MAKE_CREDENTIAL_OPTIONS` up through Version 4 (`webauthn.h`).
 */
@Structure.FieldOrder(
    "dwVersion",
    "dwTimeoutMilliseconds",
    "CredentialList",
    "Extensions",
    "dwAuthenticatorAttachment",
    "bRequireResidentKey",
    "dwUserVerificationRequirement",
    "dwAttestationConveyancePreference",
    "dwFlags",
    "pCancellationId",
    "pExcludeCredentialList",
    "dwEnterpriseAttestation",
    "dwLargeBlobSupport",
    "bPreferResidentKey",
)
internal open class WebAuthnAuthenticatorMakeCredentialOptions : Structure() {
    @JvmField var dwVersion: Int = WinWebAuthnConstants.MAKE_CREDENTIAL_OPTIONS_VERSION_4
    @JvmField var dwTimeoutMilliseconds: Int = WinWebAuthnConstants.DEFAULT_TIMEOUT_MS
    @JvmField var CredentialList: WebAuthnCredentials.ByValue = WebAuthnCredentials.ByValue()
    @JvmField var Extensions: WebAuthnExtensions.ByValue = WebAuthnExtensions.ByValue()
    @JvmField var dwAuthenticatorAttachment: Int = WinWebAuthnConstants.AUTHENTICATOR_ATTACHMENT_ANY
    @JvmField var bRequireResidentKey: Int = 0
    @JvmField var dwUserVerificationRequirement: Int = WinWebAuthnConstants.USER_VERIFICATION_ANY
    @JvmField var dwAttestationConveyancePreference: Int = WinWebAuthnConstants.ATTESTATION_CONVEYANCE_NONE
    @JvmField var dwFlags: Int = 0
    @JvmField var pCancellationId: Pointer? = null
    @JvmField var pExcludeCredentialList: Pointer? = null
    @JvmField var dwEnterpriseAttestation: Int = WinWebAuthnConstants.ENTERPRISE_ATTESTATION_NONE
    @JvmField var dwLargeBlobSupport: Int = WinWebAuthnConstants.LARGE_BLOB_SUPPORT_NONE
    @JvmField var bPreferResidentKey: Int = 0
}

/**
 * `WEBAUTHN_AUTHENTICATOR_GET_ASSERTION_OPTIONS` up through Version 4 (`webauthn.h`).
 */
@Structure.FieldOrder(
    "dwVersion",
    "dwTimeoutMilliseconds",
    "CredentialList",
    "Extensions",
    "dwAuthenticatorAttachment",
    "dwUserVerificationRequirement",
    "dwFlags",
    "pwszU2fAppId",
    "pbU2fAppId",
    "pCancellationId",
    "pAllowCredentialList",
)
internal open class WebAuthnAuthenticatorGetAssertionOptions : Structure() {
    @JvmField var dwVersion: Int = WinWebAuthnConstants.GET_ASSERTION_OPTIONS_VERSION_4
    @JvmField var dwTimeoutMilliseconds: Int = WinWebAuthnConstants.DEFAULT_TIMEOUT_MS
    @JvmField var CredentialList: WebAuthnCredentials.ByValue = WebAuthnCredentials.ByValue()
    @JvmField var Extensions: WebAuthnExtensions.ByValue = WebAuthnExtensions.ByValue()
    @JvmField var dwAuthenticatorAttachment: Int = WinWebAuthnConstants.AUTHENTICATOR_ATTACHMENT_ANY
    @JvmField var dwUserVerificationRequirement: Int = WinWebAuthnConstants.USER_VERIFICATION_ANY
    @JvmField var dwFlags: Int = 0
    @JvmField var pwszU2fAppId: WString? = null
    @JvmField var pbU2fAppId: Pointer? = null
    @JvmField var pCancellationId: Pointer? = null
    @JvmField var pAllowCredentialList: Pointer? = null
}

/**
 * `WEBAUTHN_AUTHENTICATOR_GET_ASSERTION_OPTIONS` up through Version 6 (`webauthn.h`).
 */
@Structure.FieldOrder(
    "dwVersion",
    "dwTimeoutMilliseconds",
    "CredentialList",
    "Extensions",
    "dwAuthenticatorAttachment",
    "dwUserVerificationRequirement",
    "dwFlags",
    "pwszU2fAppId",
    "pbU2fAppId",
    "pCancellationId",
    "pAllowCredentialList",
    "dwCredLargeBlobOperation",
    "cbCredLargeBlob",
    "pbCredLargeBlob",
    "pHmacSecretSaltValues",
    "bBrowserInPrivateMode",
)
internal open class WebAuthnAuthenticatorGetAssertionOptionsV6 : Structure() {
    @JvmField var dwVersion: Int = WinWebAuthnConstants.GET_ASSERTION_OPTIONS_VERSION_6
    @JvmField var dwTimeoutMilliseconds: Int = WinWebAuthnConstants.DEFAULT_TIMEOUT_MS
    @JvmField var CredentialList: WebAuthnCredentials.ByValue = WebAuthnCredentials.ByValue()
    @JvmField var Extensions: WebAuthnExtensions.ByValue = WebAuthnExtensions.ByValue()
    @JvmField var dwAuthenticatorAttachment: Int = WinWebAuthnConstants.AUTHENTICATOR_ATTACHMENT_ANY
    @JvmField var dwUserVerificationRequirement: Int = WinWebAuthnConstants.USER_VERIFICATION_ANY
    @JvmField var dwFlags: Int = 0
    @JvmField var pwszU2fAppId: WString? = null
    @JvmField var pbU2fAppId: Pointer? = null
    @JvmField var pCancellationId: Pointer? = null
    @JvmField var pAllowCredentialList: Pointer? = null
    @JvmField var dwCredLargeBlobOperation: Int = WinWebAuthnConstants.CRED_LARGE_BLOB_OPERATION_NONE
    @JvmField var cbCredLargeBlob: Int = 0
    @JvmField var pbCredLargeBlob: Pointer? = null
    @JvmField var pHmacSecretSaltValues: Pointer? = null
    @JvmField var bBrowserInPrivateMode: Int = 0
}

/**
 * Version 1 prefix of `WEBAUTHN_CREDENTIAL_ATTESTATION` (`webauthn.h`).
 *
 * Output structure allocated by `webauthn.dll` and freed via `WebAuthNFreeCredentialAttestation`.
 * All higher `dwVersion` revisions are strictly append-only extensions of this prefix.
 */
@Structure.FieldOrder(
    "dwVersion",
    "pwszFormatType",
    "cbAuthenticatorData",
    "pbAuthenticatorData",
    "cbAttestation",
    "pbAttestation",
    "dwAttestationDecodeType",
    "pvAttestationDecode",
    "cbAttestationObject",
    "pbAttestationObject",
    "cbCredentialId",
    "pbCredentialId",
)
internal open class WebAuthnCredentialAttestation : Structure {
    @JvmField var dwVersion: Int = 0
    @JvmField var pwszFormatType: Pointer? = null
    @JvmField var cbAuthenticatorData: Int = 0
    @JvmField var pbAuthenticatorData: Pointer? = null
    @JvmField var cbAttestation: Int = 0
    @JvmField var pbAttestation: Pointer? = null
    @JvmField var dwAttestationDecodeType: Int = 0
    @JvmField var pvAttestationDecode: Pointer? = null
    @JvmField var cbAttestationObject: Int = 0
    @JvmField var pbAttestationObject: Pointer? = null
    @JvmField var cbCredentialId: Int = 0
    @JvmField var pbCredentialId: Pointer? = null

    constructor() : super()

    constructor(pointer: Pointer) : super(pointer) {
        read()
    }
}

/**
 * Version 2 prefix of `WEBAUTHN_CREDENTIAL_ATTESTATION` (`webauthn.h`).
 * Only read when `dwVersion >= 2`.
 */
@Structure.FieldOrder(
    "dwVersion",
    "pwszFormatType",
    "cbAuthenticatorData",
    "pbAuthenticatorData",
    "cbAttestation",
    "pbAttestation",
    "dwAttestationDecodeType",
    "pvAttestationDecode",
    "cbAttestationObject",
    "pbAttestationObject",
    "cbCredentialId",
    "pbCredentialId",
    "Extensions",
)
internal open class WebAuthnCredentialAttestationV2 : Structure {
    @JvmField var dwVersion: Int = 0
    @JvmField var pwszFormatType: Pointer? = null
    @JvmField var cbAuthenticatorData: Int = 0
    @JvmField var pbAuthenticatorData: Pointer? = null
    @JvmField var cbAttestation: Int = 0
    @JvmField var pbAttestation: Pointer? = null
    @JvmField var dwAttestationDecodeType: Int = 0
    @JvmField var pvAttestationDecode: Pointer? = null
    @JvmField var cbAttestationObject: Int = 0
    @JvmField var pbAttestationObject: Pointer? = null
    @JvmField var cbCredentialId: Int = 0
    @JvmField var pbCredentialId: Pointer? = null
    @JvmField var Extensions: WebAuthnExtensions.ByValue = WebAuthnExtensions.ByValue()

    constructor() : super()

    constructor(pointer: Pointer) : super(pointer) {
        read()
    }
}

/**
 * Version 1 prefix of `WEBAUTHN_ASSERTION` (`webauthn.h`).
 *
 * Output structure allocated by `webauthn.dll` and freed via `WebAuthNFreeAssertion`.
 * All higher `dwVersion` revisions are strictly append-only extensions of this prefix.
 */
@Structure.FieldOrder(
    "dwVersion",
    "cbAuthenticatorData",
    "pbAuthenticatorData",
    "cbSignature",
    "pbSignature",
    "Credential",
    "cbUserId",
    "pbUserId",
)
internal open class WebAuthnAssertion : Structure {
    @JvmField var dwVersion: Int = 0
    @JvmField var cbAuthenticatorData: Int = 0
    @JvmField var pbAuthenticatorData: Pointer? = null
    @JvmField var cbSignature: Int = 0
    @JvmField var pbSignature: Pointer? = null
    @JvmField var Credential: WebAuthnCredential.ByValue = WebAuthnCredential.ByValue()
    @JvmField var cbUserId: Int = 0
    @JvmField var pbUserId: Pointer? = null

    constructor() : super()

    constructor(pointer: Pointer) : super(pointer) {
        read()
    }
}

/**
 * Version 3 prefix of `WEBAUTHN_ASSERTION` (`webauthn.h`).
 * Only read when `dwVersion >= 3`.
 */
@Structure.FieldOrder(
    "dwVersion",
    "cbAuthenticatorData",
    "pbAuthenticatorData",
    "cbSignature",
    "pbSignature",
    "Credential",
    "cbUserId",
    "pbUserId",
    "Extensions",
    "cbCredLargeBlob",
    "pbCredLargeBlob",
    "dwCredLargeBlobStatus",
    "pHmacSecret",
)
internal open class WebAuthnAssertionV3 : Structure {
    @JvmField var dwVersion: Int = 0
    @JvmField var cbAuthenticatorData: Int = 0
    @JvmField var pbAuthenticatorData: Pointer? = null
    @JvmField var cbSignature: Int = 0
    @JvmField var pbSignature: Pointer? = null
    @JvmField var Credential: WebAuthnCredential.ByValue = WebAuthnCredential.ByValue()
    @JvmField var cbUserId: Int = 0
    @JvmField var pbUserId: Pointer? = null
    @JvmField var Extensions: WebAuthnExtensions.ByValue = WebAuthnExtensions.ByValue()
    @JvmField var cbCredLargeBlob: Int = 0
    @JvmField var pbCredLargeBlob: Pointer? = null
    @JvmField var dwCredLargeBlobStatus: Int = 0
    @JvmField var pHmacSecret: Pointer? = null

    constructor() : super()

    constructor(pointer: Pointer) : super(pointer) {
        read()
    }
}

internal interface NtdllLibrary : StdCallLibrary {
    fun RtlGetVersion(lpVersionInformation: RtlOsVersionInfoW): Int
}

internal interface WebAuthnLibrary : StdCallLibrary {
    fun WebAuthNGetApiVersionNumber(): Int

    fun WebAuthNIsUserVerifyingPlatformAuthenticatorAvailable(
        isUserVerifyingPlatformAuthenticatorAvailable: IntByReference,
    ): Int

    fun WebAuthNAuthenticatorMakeCredential(
        hWnd: WinDef.HWND?,
        pRpInformation: WebAuthnRpEntityInformation,
        pUserInformation: WebAuthnUserEntityInformation,
        pPubKeyCredParams: WebAuthnCoseCredentialParameters,
        pWebAuthNClientData: WebAuthnClientData,
        pWebAuthNMakeCredentialOptions: WebAuthnAuthenticatorMakeCredentialOptions?,
        ppWebAuthNCredentialAttestation: PointerByReference,
    ): Int

    fun WebAuthNAuthenticatorGetAssertion(
        hWnd: WinDef.HWND?,
        pwszRpId: WString,
        pWebAuthNClientData: WebAuthnClientData,
        pWebAuthNGetAssertionOptions: WebAuthnAuthenticatorGetAssertionOptions?,
        ppWebAuthNAssertion: PointerByReference,
    ): Int

    fun WebAuthNAuthenticatorGetAssertion(
        hWnd: WinDef.HWND?,
        pwszRpId: WString,
        pWebAuthNClientData: WebAuthnClientData,
        pWebAuthNGetAssertionOptions: WebAuthnAuthenticatorGetAssertionOptionsV6?,
        ppWebAuthNAssertion: PointerByReference,
    ): Int

    fun WebAuthNFreeCredentialAttestation(pWebAuthNCredentialAttestation: Pointer?)

    fun WebAuthNFreeAssertion(pWebAuthNAssertion: Pointer?)

    fun WebAuthNGetCancellationId(pCancellationId: Guid.GUID): Int

    fun WebAuthNCancelCurrentOperation(pCancellationId: Guid.GUID): Int

    fun WebAuthNGetErrorName(hr: Int): Pointer?
}

internal object WinWebAuthnBindings {
    private val unicodeTypeMapperOptions: Map<String, Any> = mapOf(
        Library.OPTION_TYPE_MAPPER to W32APITypeMapper.UNICODE,
    )

    val ntdll: NtdllLibrary by lazy {
        Native.load("ntdll", NtdllLibrary::class.java, unicodeTypeMapperOptions)
    }

    val webauthn: WebAuthnLibrary by lazy {
        Native.load("webauthn", WebAuthnLibrary::class.java, unicodeTypeMapperOptions)
    }

    fun copyToNativeMemory(bytes: ByteArray): Memory {
        // Allocate at least 1 byte so callers always receive a non-null native pointer even for empty buffers.
        val mem = Memory(maxOf(1, bytes.size).toLong())
        if (bytes.isNotEmpty()) {
            mem.write(0, bytes, 0, bytes.size)
        } else {
            mem.setByte(0, 0)
        }
        return mem
    }

    fun readBytes(pointer: Pointer?, length: Int): ByteArray {
        if (pointer == null || length <= 0) return ByteArray(0)
        return pointer.getByteArray(0, length)
    }

    fun readWideString(pointer: Pointer?): String? {
        return pointer?.getWideString(0)
    }
}
