package app.termora.fido2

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
import app.termora.fido2.Fido2Interaction
import app.termora.fido2.Fido2Operation
import app.termora.fido2.Fido2ProviderCapabilities
import app.termora.fido2.Fido2SignRequest
import app.termora.fido2.Fido2Source
import app.termora.fido2.Fido2UnavailableReason
import app.termora.fido2.provider.windows.JnaWinWebAuthnGateway
import app.termora.fido2.provider.windows.NativeWinWebAuthnException
import app.termora.fido2.provider.windows.RtlOsVersionInfoW
import app.termora.fido2.provider.windows.WebAuthnAssertion
import app.termora.fido2.provider.windows.WebAuthnAssertionV3
import app.termora.fido2.provider.windows.WebAuthnAuthenticatorGetAssertionOptions
import app.termora.fido2.provider.windows.WebAuthnAuthenticatorGetAssertionOptionsV6
import app.termora.fido2.provider.windows.WebAuthnAuthenticatorMakeCredentialOptions
import app.termora.fido2.provider.windows.WebAuthnClientData
import app.termora.fido2.provider.windows.WebAuthnCoseCredentialParameter
import app.termora.fido2.provider.windows.WebAuthnCoseCredentialParameters
import app.termora.fido2.provider.windows.WebAuthnCredWithHmacSecretSalt
import app.termora.fido2.provider.windows.WebAuthnCredential
import app.termora.fido2.provider.windows.WebAuthnCredentialAttestation
import app.termora.fido2.provider.windows.WebAuthnCredentialAttestationV2
import app.termora.fido2.provider.windows.WebAuthnCredentialEx
import app.termora.fido2.provider.windows.WebAuthnCredentialList
import app.termora.fido2.provider.windows.WebAuthnCredentials
import app.termora.fido2.provider.windows.WebAuthnExtension
import app.termora.fido2.provider.windows.WebAuthnExtensionOut
import app.termora.fido2.provider.windows.WebAuthnExtensions
import app.termora.fido2.provider.windows.WebAuthnHmacSecretSalt
import app.termora.fido2.provider.windows.WebAuthnHmacSecretSaltValues
import app.termora.fido2.provider.windows.WebAuthnRpEntityInformation
import app.termora.fido2.provider.windows.WebAuthnUserEntityInformation
import app.termora.fido2.provider.windows.WinWebAuthnConstants
import app.termora.fido2.provider.windows.WinWebAuthnGateway
import app.termora.fido2.provider.windows.WinWebAuthnProvider
import com.formdev.flatlaf.util.SystemInfo
import com.sun.jna.Native
import com.sun.jna.platform.win32.Guid
import org.junit.jupiter.api.Assumptions
import java.awt.Window
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class WinWebAuthnProviderTest {

    private class FakeWinWebAuthnGateway(
        var windowsHost: Boolean = true,
        var osVersion: WinWebAuthnGateway.OsVersion = WinWebAuthnGateway.OsVersion(10, 0, 22621),
        var apiVersion: Int = 4,
        var platformAvailable: Boolean = true,
        var throwOnApiVersion: Throwable? = null,
        var makeCredentialHandler: (WinWebAuthnGateway.MakeCredentialParams) -> WinWebAuthnGateway.MakeCredentialResult = {
            error("Unexpected makeCredential call")
        },
        var getAssertionHandler: (WinWebAuthnGateway.GetAssertionParams) -> WinWebAuthnGateway.GetAssertionResult = {
            error("Unexpected getAssertion call")
        },
    ) : WinWebAuthnGateway {

        var apiVersionCalls = 0
        var cancelledGuids = mutableListOf<Guid.GUID>()
        var lastMakeCredentialParams: WinWebAuthnGateway.MakeCredentialParams? = null
        var lastGetAssertionParams: WinWebAuthnGateway.GetAssertionParams? = null

        override fun isWindowsHost(): Boolean = windowsHost

        override fun queryOsVersion(): WinWebAuthnGateway.OsVersion = osVersion

        override fun getApiVersionNumber(): Int {
            apiVersionCalls++
            throwOnApiVersion?.let { throw it }
            return apiVersion
        }

        override fun isUserVerifyingPlatformAuthenticatorAvailable(): Boolean = platformAvailable

        override fun getCancellationId(): Guid.GUID {
            return Guid.GUID().apply {
                Data1 = 0x11223344
                Data2 = 0x5566
                Data3 = 0x7788
                write()
            }
        }

        override fun cancelCurrentOperation(cancellationId: Guid.GUID) {
            cancelledGuids.add(cancellationId)
        }

        override fun getErrorName(hr: Int): String? = when (hr) {
            WinWebAuthnConstants.S_OK -> "Success"
            WinWebAuthnConstants.NTE_USER_CANCELLED -> "NotAllowedError"
            else -> "UnknownError"
        }

        override fun makeCredential(
            params: WinWebAuthnGateway.MakeCredentialParams,
        ): WinWebAuthnGateway.MakeCredentialResult {
            lastMakeCredentialParams = params
            return makeCredentialHandler(params)
        }

        override fun getAssertion(
            params: WinWebAuthnGateway.GetAssertionParams,
        ): WinWebAuthnGateway.GetAssertionResult {
            lastGetAssertionParams = params
            return getAssertionHandler(params)
        }
    }

    private class TestInteraction : Fido2Interaction {
        var lastCancel: (() -> Unit)? = null
        var waitingDoneCalls = 0

        override fun ownerWindow(): Window? = null

        override fun onWaiting(prompt: Fido2WaitPrompt, cancel: () -> Unit) {
            lastCancel = cancel
        }

        override fun onWaitingDone() {
            waitingDoneCalls++
        }

        override fun requestPin(retriesRemaining: Int?): CharArray? = null

        override fun selectDevice(devices: List<Fido2DeviceInfo>): Fido2DeviceInfo? = null
    }

    @Test
    fun `rejects Windows builds below 22621 without loading webauthn dll`() {
        for (build in listOf(19045, 22000, 22620)) {
            val gw = FakeWinWebAuthnGateway(osVersion = WinWebAuthnGateway.OsVersion(10, 0, build))
            val provider = WinWebAuthnProvider(Fido2Source.EXTERNAL_USB, gateway = gw)
            val caps = provider.capabilities()
            assertFalse(caps.available, "Build $build must be rejected")
            assertEquals(Fido2UnavailableReason.OS_VERSION_TOO_LOW, caps.status.reason)
            assertEquals(0, gw.apiVersionCalls, "webauthn.dll should not be queried when OS build gate fails")
        }
    }

    @Test
    fun `rejects WebAuthn API versions below 4 even on build 22621+`() {
        for (apiVer in listOf(0, 1, 2, 3)) {
            val gw = FakeWinWebAuthnGateway(
                osVersion = WinWebAuthnGateway.OsVersion(10, 0, 22621),
                apiVersion = apiVer,
            )
            val provider = WinWebAuthnProvider(Fido2Source.EXTERNAL_USB, gateway = gw)
            val caps = provider.capabilities()
            assertFalse(caps.available, "API version $apiVer must be rejected")
            assertEquals(Fido2UnavailableReason.OS_VERSION_TOO_LOW, caps.status.reason)
        }
    }

    @Test
    fun `maps missing webauthn dll to LIBRARY_MISSING`() {
        val gw = FakeWinWebAuthnGateway(throwOnApiVersion = UnsatisfiedLinkError("Unable to load library 'webauthn'"))
        val provider = WinWebAuthnProvider(Fido2Source.EXTERNAL_USB, gateway = gw)
        val caps = provider.capabilities()
        assertFalse(caps.available)
        assertEquals(Fido2UnavailableReason.LIBRARY_MISSING, caps.status.reason)
    }

    @Test
    fun `reports exact capabilities for EXTERNAL_USB and WINDOWS_HELLO when gates pass`() {
        val gw = FakeWinWebAuthnGateway(
            osVersion = WinWebAuthnGateway.OsVersion(10, 0, 22621),
            apiVersion = 4,
            platformAvailable = true,
        )

        val usbCaps = WinWebAuthnProvider(Fido2Source.EXTERNAL_USB, gateway = gw).capabilities()
        assertTrue(usbCaps.available)
        assertTrue(usbCaps.usesSystemDialog)
        assertEquals(setOf(Fido2Algorithm.ED25519, Fido2Algorithm.ECDSA_P256), usbCaps.supportedAlgorithms)
        assertTrue(usbCaps.operationStatus(Fido2Operation.ENROLL).available)
        assertTrue(usbCaps.operationStatus(Fido2Operation.SIGN).available)
        assertTrue(usbCaps.operationStatus(Fido2Operation.HMAC_SECRET).available)
        assertEquals(
            Fido2UnavailableReason.UNSUPPORTED_BY_PLATFORM,
            usbCaps.operationStatus(Fido2Operation.LIST_RESIDENT).reason,
        )
        assertTrue(usbCaps.supportsResidentOption)
        assertTrue(usbCaps.supportsVerifyRequiredOption)
        assertFalse(usbCaps.supportsNoTouchOption)

        val helloCaps = WinWebAuthnProvider(Fido2Source.WINDOWS_HELLO, gateway = gw).capabilities()
        assertTrue(helloCaps.available)
        assertTrue(helloCaps.usesSystemDialog)
        assertEquals(setOf(Fido2Algorithm.ECDSA_P256), helloCaps.supportedAlgorithms)
        assertTrue(helloCaps.operationStatus(Fido2Operation.HMAC_SECRET).available)
        assertEquals(
            Fido2UnavailableReason.UNSUPPORTED_BY_PLATFORM,
            helloCaps.operationStatus(Fido2Operation.LIST_RESIDENT).reason,
        )

        // Windows Hello unavailable when platform authenticator is not configured
        gw.platformAvailable = false
        val helloDisabled = WinWebAuthnProvider(Fido2Source.WINDOWS_HELLO, gateway = gw).capabilities()
        assertFalse(helloDisabled.available)
        assertEquals(Fido2UnavailableReason.HARDWARE_UNAVAILABLE, helloDisabled.status.reason)
    }

    @Test
    fun `enrolls Ed25519 on EXTERNAL_USB and ECDSA P-256 on WINDOWS_HELLO`() {
        val edPub = ByteArray(32) { (0x50 + it).toByte() }
        val credId = byteArrayOf(0x01, 0x02, 0x03, 0x04)
        val rpHash = ByteArray(32) { 0x11 }
        val aaguid = ByteArray(16) { 0x22 }

        val edAuthData = CborCoseParserTest.buildAuthData(
            rpIdHash = rpHash,
            flags = 0x45.toByte(),
            signCount = 0L,
            aaguid = aaguid,
            credId = credId,
            coseKey = CborCoseParserTest.cborEd25519Key(edPub),
        )
        val gw = FakeWinWebAuthnGateway(
            makeCredentialHandler = {
                WinWebAuthnGateway.MakeCredentialResult(
                    authenticatorData = edAuthData,
                    attestationObject = ByteArray(0),
                    credentialId = credId,
                )
            },
        )

        val usbProvider = WinWebAuthnProvider(Fido2Source.EXTERNAL_USB, gateway = gw)
        val interaction = TestInteraction()
        val cred = usbProvider.enroll(
            Fido2EnrollRequest(
                source = Fido2Source.EXTERNAL_USB,
                algorithm = Fido2Algorithm.ED25519,
                application = "ssh:prod",
                userName = "alice",
                requireUserPresence = true,
                requireUserVerification = true,
                residentKey = true,
            ),
            interaction,
        )

        val params = assertNotNull(gw.lastMakeCredentialParams)
        assertEquals("ssh:prod", params.rpId)
        assertEquals("alice", params.userName)
        assertEquals(-8, params.coseAlgorithm)
        assertEquals(WinWebAuthnConstants.HASH_ALGORITHM_SHA_256, params.hashAlgId)
        assertEquals(WinWebAuthnConstants.AUTHENTICATOR_ATTACHMENT_CROSS_PLATFORM, params.attachment)
        assertEquals(WinWebAuthnConstants.USER_VERIFICATION_REQUIRED, params.userVerificationRequirement)
        assertTrue(params.requireResidentKey)

        assertEquals(Fido2Algorithm.ED25519, cred.algorithm)
        assertEquals("ssh:prod", cred.application)
        assertEquals(
            (Fido2Flags.USER_PRESENCE.toInt() or Fido2Flags.USER_VERIFICATION.toInt() or Fido2Flags.RESIDENT_KEY.toInt()).toByte(),
            cred.flags,
        )
        assertContentEquals(credId, cred.keyHandle)
        assertContentEquals(edPub, cred.publicKeyRaw)
        assertEquals(1, interaction.waitingDoneCalls)

        // Windows Hello P-256 via attestationObject fallback
        val x = ByteArray(32) { (0x10 + it).toByte() }
        val y = ByteArray(32) { (0x30 + it).toByte() }
        val p256AuthData = CborCoseParserTest.buildAuthData(
            rpIdHash = rpHash,
            flags = 0x45.toByte(),
            signCount = 0L,
            aaguid = aaguid,
            credId = credId,
            coseKey = CborCoseParserTest.cborEc2P256Key(x, y),
        )
        val attestationObj = CborCoseParserTest.cborMap(
            CborCoseParserTest.cborText("fmt") to CborCoseParserTest.cborText("none"),
            CborCoseParserTest.cborText("attStmt") to CborCoseParserTest.cborMap(),
            CborCoseParserTest.cborText("authData") to CborCoseParserTest.cborBytes(p256AuthData),
        )
        gw.makeCredentialHandler = {
            WinWebAuthnGateway.MakeCredentialResult(
                authenticatorData = ByteArray(0),
                attestationObject = attestationObj,
                credentialId = ByteArray(0),
            )
        }

        val helloProvider = WinWebAuthnProvider(Fido2Source.WINDOWS_HELLO, gateway = gw)
        // Ed25519 must be rejected on Windows Hello
        assertFailsWith<Fido2Exception.CapabilityUnavailable> {
            helloProvider.enroll(
                Fido2EnrollRequest(Fido2Source.WINDOWS_HELLO, Fido2Algorithm.ED25519),
                interaction,
            )
        }
        val helloCred = helloProvider.enroll(
            Fido2EnrollRequest(Fido2Source.WINDOWS_HELLO, Fido2Algorithm.ECDSA_P256),
            interaction,
        )
        assertEquals(WinWebAuthnConstants.AUTHENTICATOR_ATTACHMENT_PLATFORM, gw.lastMakeCredentialParams?.attachment)
        assertEquals(65, helloCred.publicKeyRaw.size)
        assertEquals(0x04.toByte(), helloCred.publicKeyRaw[0])
        assertContentEquals(x, helloCred.publicKeyRaw.copyOfRange(1, 33))
        assertContentEquals(y, helloCred.publicKeyRaw.copyOfRange(33, 65))
        assertContentEquals(credId, helloCred.keyHandle)
    }

    @Test
    fun `sign passes raw unhashed message bytes with SHA-256 and decodes Ed25519 and DER ECDSA signatures`() {
        val rawMessage = "SSH_MSG_USERAUTH_REQUEST_RAW_UNHASHED_PAYLOAD".toByteArray()
        val edSig = ByteArray(64) { (0x60 + it).toByte() }
        val authData = CborCoseParserTest.buildAuthData(
            rpIdHash = ByteArray(32) { 0x33 },
            flags = 0x01.toByte(),
            signCount = 1234L,
        )

        val gw = FakeWinWebAuthnGateway(
            getAssertionHandler = {
                WinWebAuthnGateway.GetAssertionResult(
                    authenticatorData = authData,
                    signature = edSig,
                    credentialId = byteArrayOf(1, 2, 3),
                )
            },
        )
        val interaction = TestInteraction()
        val usbProvider = WinWebAuthnProvider(Fido2Source.EXTERNAL_USB, gateway = gw)

        val edCred = Fido2Credential(
            algorithm = Fido2Algorithm.ED25519,
            application = "ssh:",
            flags = Fido2Flags.USER_PRESENCE,
            keyHandle = byteArrayOf(1, 2, 3),
            publicKeyRaw = ByteArray(32),
            source = Fido2Source.EXTERNAL_USB,
        )

        val edAssertion = usbProvider.sign(Fido2SignRequest(edCred, rawMessage), interaction)
        val signParams = assertNotNull(gw.lastGetAssertionParams)
        assertContentEquals(rawMessage, signParams.clientDataRaw)
        assertEquals(WinWebAuthnConstants.HASH_ALGORITHM_SHA_256, signParams.hashAlgId)
        assertEquals("ssh:", signParams.rpId)
        assertContentEquals(edCred.keyHandle, signParams.allowCredentialId)
        assertEquals(WinWebAuthnConstants.USER_VERIFICATION_DISCOURAGED, signParams.userVerificationRequirement)

        assertContentEquals(edSig, edAssertion.signatureRaw)
        assertEquals(0x01.toByte(), edAssertion.flags)
        assertEquals(1234L, edAssertion.counter)

        // ECDSA P-256 DER signature -> 64-byte r||s + UV required flag
        val r = BigInteger(1, ByteArray(32) { 0x99.toByte() })
        val s = BigInteger(1, ByteArray(32) { 0x77.toByte() })
        val derSig = CborCoseParserTest.encodeDerEcdsa(r, s)
        val uvAuthData = CborCoseParserTest.buildAuthData(
            rpIdHash = ByteArray(32) { 0x33 },
            flags = 0x05.toByte(),
            signCount = 9999L,
        )
        gw.getAssertionHandler = {
            WinWebAuthnGateway.GetAssertionResult(
                authenticatorData = uvAuthData,
                signature = derSig,
                credentialId = byteArrayOf(9, 8, 7),
            )
        }

        val p256Cred = Fido2Credential(
            algorithm = Fido2Algorithm.ECDSA_P256,
            application = "ssh:",
            flags = (Fido2Flags.USER_PRESENCE.toInt() or Fido2Flags.USER_VERIFICATION.toInt()).toByte(),
            keyHandle = byteArrayOf(9, 8, 7),
            publicKeyRaw = ByteArray(65).apply { this[0] = 0x04 },
            source = Fido2Source.WINDOWS_HELLO,
        )
        val helloProvider = WinWebAuthnProvider(Fido2Source.WINDOWS_HELLO, gateway = gw)
        val p256Assertion = helloProvider.sign(Fido2SignRequest(p256Cred, rawMessage), interaction)

        val helloParams = assertNotNull(gw.lastGetAssertionParams)
        assertEquals(WinWebAuthnConstants.USER_VERIFICATION_REQUIRED, helloParams.userVerificationRequirement)
        assertEquals(WinWebAuthnConstants.CTAP_TRANSPORT_INTERNAL, helloParams.transports)
        assertEquals(r, p256Assertion.ecdsaRBigInteger())
        assertEquals(s, p256Assertion.ecdsaSBigInteger())
        assertEquals(0x05.toByte(), p256Assertion.flags)
        assertEquals(9999L, p256Assertion.counter)
    }

    @Test
    fun `maps Win32 WebAuthn HRESULT errors and wires cancellation ID`() {
        val interaction = TestInteraction()
        val gw = FakeWinWebAuthnGateway()
        val provider = WinWebAuthnProvider(Fido2Source.EXTERNAL_USB, gateway = gw)
        val cred = Fido2Credential(
            algorithm = Fido2Algorithm.ED25519,
            application = "ssh:",
            flags = Fido2Flags.USER_PRESENCE,
            keyHandle = byteArrayOf(1, 2),
            publicKeyRaw = ByteArray(32),
            source = Fido2Source.EXTERNAL_USB,
        )

        // Cancellation invoked during active assertion triggers gateway.cancelCurrentOperation
        gw.getAssertionHandler = { params ->
            interaction.lastCancel?.invoke()
            assertNotNull(params.cancellationId)
            throw NativeWinWebAuthnException(WinWebAuthnConstants.NTE_USER_CANCELLED, "NotAllowedError", "cancelled")
        }
        assertFailsWith<Fido2Exception.Cancelled> {
            provider.sign(Fido2SignRequest(cred, byteArrayOf(1)), interaction)
        }
        assertEquals(1, gw.cancelledGuids.size)

        // The gateway receives a live cancellation probe, checked right before the blocking native call
        gw.getAssertionHandler = { params ->
            assertFalse(params.isCancelled())
            interaction.lastCancel?.invoke()
            assertTrue(params.isCancelled())
            throw NativeWinWebAuthnException(WinWebAuthnConstants.NTE_USER_CANCELLED, "NotAllowedError", "cancelled")
        }
        assertFailsWith<Fido2Exception.Cancelled> {
            provider.sign(Fido2SignRequest(cred, byteArrayOf(1)), interaction)
        }

        // Device not found
        gw.getAssertionHandler = {
            throw NativeWinWebAuthnException(WinWebAuthnConstants.NTE_DEVICE_NOT_FOUND, "NotAllowedError", "no device")
        }
        assertFailsWith<Fido2Exception.DeviceNotFound> {
            provider.sign(Fido2SignRequest(cred, byteArrayOf(1)), interaction)
        }

        // Permission denied
        gw.getAssertionHandler = {
            throw NativeWinWebAuthnException(WinWebAuthnConstants.E_ACCESSDENIED, "NotAllowedError", "denied")
        }
        assertFailsWith<Fido2Exception.PermissionDenied> {
            provider.sign(Fido2SignRequest(cred, byteArrayOf(1)), interaction)
        }

        // Not supported
        gw.getAssertionHandler = {
            throw NativeWinWebAuthnException(WinWebAuthnConstants.NTE_NOT_SUPPORTED, "ConstraintError", "unsupported")
        }
        assertFailsWith<Fido2Exception.CapabilityUnavailable> {
            provider.sign(Fido2SignRequest(cred, byteArrayOf(1)), interaction)
        }

        // Unknown error preserves native HRESULT and error name
        gw.getAssertionHandler = {
            throw NativeWinWebAuthnException(WinWebAuthnConstants.NTE_EXISTS, "InvalidStateError", "exists")
        }
        val opErr = assertFailsWith<Fido2Exception.OperationFailed> {
            provider.sign(Fido2SignRequest(cred, byteArrayOf(1)), interaction)
        }
        assertEquals(WinWebAuthnConstants.NTE_EXISTS, opErr.nativeErrorCode)
        assertEquals("InvalidStateError", opErr.nativeErrorName)
    }

    @Test
    fun `enrolls and evaluates hmac-secret deterministically on EXTERNAL_USB and WINDOWS_HELLO`() {
        val credId = byteArrayOf(0x11, 0x22, 0x33, 0x44)
        val salt = ByteArray(32) { (it + 1).toByte() }
        val expectedSecret = ByteArray(32) { (0xA0 + it).toByte() }
        val interaction = TestInteraction()

        val gw = FakeWinWebAuthnGateway(
            makeCredentialHandler = {
                WinWebAuthnGateway.MakeCredentialResult(
                    authenticatorData = CborCoseParserTest.buildAuthData(
                        rpIdHash = ByteArray(32) { 0x11 },
                        flags = 0x05.toByte(),
                        signCount = 0L,
                    ),
                    attestationObject = ByteArray(0),
                    credentialId = credId,
                    hmacSecretCreated = true,
                )
            },
            getAssertionHandler = {
                WinWebAuthnGateway.GetAssertionResult(
                    authenticatorData = CborCoseParserTest.buildAuthData(
                        rpIdHash = ByteArray(32) { 0x11 },
                        flags = 0x05.toByte(),
                        signCount = 1L,
                    ),
                    signature = ByteArray(64),
                    credentialId = credId,
                    hmacSecretOutput = expectedSecret,
                )
            },
        )

        val usbProvider = WinWebAuthnProvider(Fido2Source.EXTERNAL_USB, gateway = gw)
        val usbCred = usbProvider.enrollHmacSecret(
            Fido2HmacEnrollRequest(
                source = Fido2Source.EXTERNAL_USB,
                application = "termora:master-password",
                userName = "YubiKey",
                requireUserVerification = true,
            ),
            interaction,
        )
        val enrollParams = assertNotNull(gw.lastMakeCredentialParams)
        assertTrue(enrollParams.requestHmacSecret)
        assertEquals(listOf(Fido2Algorithm.ECDSA_P256.coseAlg, Fido2Algorithm.ED25519.coseAlg), enrollParams.coseAlgorithms)
        assertEquals(WinWebAuthnConstants.USER_VERIFICATION_REQUIRED, enrollParams.userVerificationRequirement)
        assertContentEquals(credId, usbCred.credentialId)
        assertTrue(usbCred.requireUserVerification)

        val res = usbProvider.evaluateHmacSecret(Fido2HmacSecretRequest(usbCred, salt), interaction)
        val evalParams = assertNotNull(gw.lastGetAssertionParams)
        assertContentEquals(salt, evalParams.hmacSecretSalt)
        assertEquals(WinWebAuthnConstants.USER_VERIFICATION_REQUIRED, evalParams.userVerificationRequirement)
        assertContentEquals(expectedSecret, res.secret)
        assertTrue(res.userVerified)

        // Windows Hello forces P-256 and UV_REQUIRED
        val helloProvider = WinWebAuthnProvider(Fido2Source.WINDOWS_HELLO, gateway = gw)
        val helloCred = helloProvider.enrollHmacSecret(
            Fido2HmacEnrollRequest(
                source = Fido2Source.WINDOWS_HELLO,
                requireUserVerification = false,
            ),
            interaction,
        )
        assertTrue(helloCred.requireUserVerification)
        assertEquals(listOf(Fido2Algorithm.ECDSA_P256.coseAlg), gw.lastMakeCredentialParams?.coseAlgorithms)
        assertEquals(WinWebAuthnConstants.USER_VERIFICATION_REQUIRED, gw.lastMakeCredentialParams?.userVerificationRequirement)

        // Missing hmacSecretCreated -> CapabilityUnavailable
        gw.makeCredentialHandler = {
            WinWebAuthnGateway.MakeCredentialResult(
                authenticatorData = ByteArray(0),
                attestationObject = ByteArray(0),
                credentialId = credId,
                hmacSecretCreated = false,
            )
        }
        assertFailsWith<Fido2Exception.CapabilityUnavailable> {
            usbProvider.enrollHmacSecret(Fido2HmacEnrollRequest(Fido2Source.EXTERNAL_USB), interaction)
        }

        // Missing hmacSecretOutput -> CapabilityUnavailable; wrong length -> OperationFailed
        gw.getAssertionHandler = {
            WinWebAuthnGateway.GetAssertionResult(ByteArray(0), ByteArray(0), credId, hmacSecretOutput = null)
        }
        assertFailsWith<Fido2Exception.CapabilityUnavailable> {
            usbProvider.evaluateHmacSecret(Fido2HmacSecretRequest(usbCred, salt), interaction)
        }
        gw.getAssertionHandler = {
            WinWebAuthnGateway.GetAssertionResult(ByteArray(0), ByteArray(0), credId, hmacSecretOutput = ByteArray(16))
        }
        assertFailsWith<Fido2Exception.OperationFailed> {
            usbProvider.evaluateHmacSecret(Fido2HmacSecretRequest(usbCred, salt), interaction)
        }
    }

    @Test
    fun `rejects missing UV flag during hmac-secret enroll and evaluate when UV is required`() {
        val credId = byteArrayOf(0x11, 0x22, 0x33, 0x44)
        val salt = ByteArray(32) { (it + 1).toByte() }
        val interaction = TestInteraction()
        val upOnlyAuthData = CborCoseParserTest.buildAuthData(
            rpIdHash = ByteArray(32) { 0x11 },
            flags = 0x01.toByte(), // UP only, UV = false
            signCount = 1L,
        )
        val leakedSecret = ByteArray(32) { 0x7F }

        val gw = FakeWinWebAuthnGateway(
            makeCredentialHandler = {
                WinWebAuthnGateway.MakeCredentialResult(
                    authenticatorData = upOnlyAuthData,
                    attestationObject = ByteArray(0),
                    credentialId = credId,
                    hmacSecretCreated = true,
                )
            },
            getAssertionHandler = {
                WinWebAuthnGateway.GetAssertionResult(
                    authenticatorData = upOnlyAuthData,
                    signature = ByteArray(64),
                    credentialId = credId,
                    hmacSecretOutput = leakedSecret,
                )
            },
        )

        val usbProvider = WinWebAuthnProvider(Fido2Source.EXTERNAL_USB, gateway = gw)
        val helloProvider = WinWebAuthnProvider(Fido2Source.WINDOWS_HELLO, gateway = gw)

        // Enroll with UV required -> rejected for UP-only flags=0x01 and for empty authData
        assertFailsWith<Fido2Exception.OperationFailed> {
            usbProvider.enrollHmacSecret(
                Fido2HmacEnrollRequest(Fido2Source.EXTERNAL_USB, requireUserVerification = true),
                interaction,
            )
        }
        assertFailsWith<Fido2Exception.OperationFailed> {
            helloProvider.enrollHmacSecret(
                Fido2HmacEnrollRequest(Fido2Source.WINDOWS_HELLO, requireUserVerification = false),
                interaction,
            )
        }
        gw.makeCredentialHandler = {
            WinWebAuthnGateway.MakeCredentialResult(
                authenticatorData = ByteArray(0),
                attestationObject = ByteArray(0),
                credentialId = credId,
                hmacSecretCreated = true,
            )
        }
        assertFailsWith<Fido2Exception.OperationFailed> {
            usbProvider.enrollHmacSecret(
                Fido2HmacEnrollRequest(Fido2Source.EXTERNAL_USB, requireUserVerification = true),
                interaction,
            )
        }

        // Enroll without UV requirement on USB -> accepts flags=0x01
        gw.makeCredentialHandler = {
            WinWebAuthnGateway.MakeCredentialResult(
                authenticatorData = upOnlyAuthData,
                attestationObject = ByteArray(0),
                credentialId = credId,
                hmacSecretCreated = true,
            )
        }
        val noUvCred = usbProvider.enrollHmacSecret(
            Fido2HmacEnrollRequest(Fido2Source.EXTERNAL_USB, requireUserVerification = false),
            interaction,
        )
        assertFalse(noUvCred.requireUserVerification)

        // Evaluate with UV required -> rejects flags=0x01 and zeroizes returned secret buffer
        val uvCred = Fido2HmacCredential(
            source = Fido2Source.EXTERNAL_USB,
            application = "termora:master-password",
            credentialId = credId,
            requireUserVerification = true,
        )
        assertFailsWith<Fido2Exception.OperationFailed> {
            usbProvider.evaluateHmacSecret(Fido2HmacSecretRequest(uvCred, salt), interaction)
        }
        assertContentEquals(ByteArray(32), leakedSecret)

        val helloCred = Fido2HmacCredential(
            source = Fido2Source.WINDOWS_HELLO,
            application = "termora:master-password",
            credentialId = credId,
            requireUserVerification = false,
        )
        val helloSecret = ByteArray(32) { 0x5A }
        gw.getAssertionHandler = {
            WinWebAuthnGateway.GetAssertionResult(upOnlyAuthData, ByteArray(64), credId, helloSecret)
        }
        assertFailsWith<Fido2Exception.OperationFailed> {
            helloProvider.evaluateHmacSecret(Fido2HmacSecretRequest(helloCred, salt), interaction)
        }
        assertContentEquals(ByteArray(32), helloSecret)

        // Evaluate without UV requirement on USB -> accepts flags=0x01 and returns userVerified=false
        val usbSecret = ByteArray(32) { 0x33 }
        gw.getAssertionHandler = {
            WinWebAuthnGateway.GetAssertionResult(upOnlyAuthData, ByteArray(64), credId, usbSecret)
        }
        val ok = usbProvider.evaluateHmacSecret(Fido2HmacSecretRequest(noUvCred, salt), interaction)
        assertFalse(ok.userVerified)
        assertContentEquals(ByteArray(32) { 0x33 }, ok.secret)
    }

    @Test
    fun `verifies JNA struct sizes, layout, and live Windows ntdll and webauthn bindings`() {
        Assumptions.assumeTrue(SystemInfo.isWindows, "Live Windows WebAuthn JNA test runs on Windows only")

        // Verify exact Win32/x64 struct layout sizes against Microsoft webauthn.h
        val rtlInfo = RtlOsVersionInfoW()
        assertEquals(276, rtlInfo.size())
        assertEquals(276, rtlInfo.dwOSVersionInfoSize)

        val rpInfo = WebAuthnRpEntityInformation().also { it.write() }
        val userInfo = WebAuthnUserEntityInformation().also { it.write() }
        val coseParam = WebAuthnCoseCredentialParameter().also { it.write() }
        val coseParams = WebAuthnCoseCredentialParameters().also { it.write() }
        val clientData = WebAuthnClientData().also { it.write() }
        val cred = WebAuthnCredential().also { it.write() }
        val creds = WebAuthnCredentials().also { it.write() }
        val credEx = WebAuthnCredentialEx().also { it.write() }
        val credList = WebAuthnCredentialList().also { it.write() }
        val exts = WebAuthnExtensions().also { it.write() }
        val makeOpts = WebAuthnAuthenticatorMakeCredentialOptions().also { it.write() }
        val assertOpts = WebAuthnAuthenticatorGetAssertionOptions().also { it.write() }
        val attestation = WebAuthnCredentialAttestation().also { it.write() }
        val assertion = WebAuthnAssertion().also { it.write() }
        val ext = WebAuthnExtension().also { it.write() }
        val extOut = WebAuthnExtensionOut().also { it.write() }
        val hmacSalt = WebAuthnHmacSecretSalt().also { it.write() }
        val credWithSalt = WebAuthnCredWithHmacSecretSalt().also { it.write() }
        val hmacSaltValues = WebAuthnHmacSecretSaltValues().also { it.write() }
        val assertOptsV6 = WebAuthnAuthenticatorGetAssertionOptionsV6().also { it.write() }
        val attestationV2 = WebAuthnCredentialAttestationV2().also { it.write() }
        val assertionV3 = WebAuthnAssertionV3().also { it.write() }

        if (Native.POINTER_SIZE == 8) {
            assertEquals(32, rpInfo.size())
            assertEquals(40, userInfo.size())
            assertEquals(24, coseParam.size())
            assertEquals(16, coseParams.size())
            assertEquals(24, clientData.size())
            assertEquals(24, cred.size())
            assertEquals(16, creds.size())
            assertEquals(32, credEx.size())
            assertEquals(16, credList.size())
            assertEquals(16, exts.size())
            assertEquals(96, makeOpts.size())
            assertEquals(88, assertOpts.size())
            assertEquals(96, attestation.size())
            assertEquals(72, assertion.size())
            assertEquals(24, ext.size())
            assertEquals(24, extOut.size())
            assertEquals(32, hmacSalt.size())
            assertEquals(24, credWithSalt.size())
            assertEquals(24, hmacSaltValues.size())
            assertEquals(120, assertOptsV6.size())
            assertEquals(112, attestationV2.size())
            assertEquals(120, assertionV3.size())
        }

        // Live non-interactive Win32 calls on Windows host
        val osVersion = JnaWinWebAuthnGateway.queryOsVersion()
        assertTrue(osVersion.major >= 10, "Expected Windows 10/11 major >= 10, got $osVersion")
        assertTrue(osVersion.build > 0, "Expected positive Windows build number, got $osVersion")

        if (osVersion.build >= WinWebAuthnConstants.MIN_OS_BUILD) {
            val apiVersion = JnaWinWebAuthnGateway.getApiVersionNumber()
            assertTrue(apiVersion >= WinWebAuthnConstants.MIN_API_VERSION, "Expected WebAuthn API >= 4, got $apiVersion")
            assertEquals("Success", JnaWinWebAuthnGateway.getErrorName(WinWebAuthnConstants.S_OK))
            assertEquals("NotAllowedError", JnaWinWebAuthnGateway.getErrorName(WinWebAuthnConstants.NTE_USER_CANCELLED))
            assertNotNull(JnaWinWebAuthnGateway.getCancellationId())
            // Non-interactive capability probe for both Windows providers
            val usbCaps = WinWebAuthnProvider(Fido2Source.EXTERNAL_USB).capabilities(forceRefresh = true)
            assertTrue(usbCaps.available)
            val helloCaps = WinWebAuthnProvider(Fido2Source.WINDOWS_HELLO).capabilities(forceRefresh = true)
            assertEquals(Fido2Source.WINDOWS_HELLO, helloCaps.source)
        }
    }
}
