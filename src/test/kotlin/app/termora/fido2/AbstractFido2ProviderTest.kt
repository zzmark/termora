package app.termora.fido2

import app.termora.fido2.provider.AbstractFido2Provider
import java.awt.Window
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AbstractFido2ProviderTest {

    private class RecordingInteraction(
        private val cancelImmediately: Boolean = false,
    ) : Fido2Interaction {
        val prompts = mutableListOf<Fido2WaitPrompt>()
        val waitingDoneCount = AtomicInteger(0)
        var lastCancelCallback: (() -> Unit)? = null

        override fun ownerWindow(): Window? = null

        override fun onWaiting(prompt: Fido2WaitPrompt, cancel: () -> Unit) {
            prompts.add(prompt)
            lastCancelCallback = cancel
            if (cancelImmediately) {
                cancel()
            }
        }

        override fun onWaitingDone() {
            waitingDoneCount.incrementAndGet()
        }

        override fun requestPin(retriesRemaining: Int?): CharArray? = null

        override fun selectDevice(devices: List<Fido2DeviceInfo>): Fido2DeviceInfo? = devices.firstOrNull()
    }

    private class TestProvider(
        source: Fido2Source = Fido2Source.EXTERNAL_USB,
        usesSystemDialog: Boolean = true,
        var osGateProvider: () -> Fido2CapabilityStatus = { Fido2CapabilityStatus.available("ok") },
        var runtimeProbe: () -> Fido2ProviderCapabilities = {
            val ok = Fido2CapabilityStatus.available("ready")
            Fido2ProviderCapabilities(
                source = source,
                usesSystemDialog = usesSystemDialog,
                available = true,
                status = ok,
                supportedAlgorithms = setOf(Fido2Algorithm.ED25519),
                operations = mapOf(
                    Fido2Operation.ENROLL to ok,
                    Fido2Operation.SIGN to ok,
                    Fido2Operation.LIST_RESIDENT to Fido2CapabilityStatus.unavailable(
                        Fido2UnavailableReason.UNSUPPORTED_BY_PLATFORM,
                        "no resident list",
                    ),
                    Fido2Operation.HMAC_SECRET to ok,
                ),
                supportsResidentOption = false,
                supportsVerifyRequiredOption = true,
                supportsNoTouchOption = false,
                apiDetail = "test-api",
            )
        },
        var enrollBlock: (Fido2EnrollRequest, CancelContext) -> Fido2Credential = { req, _ ->
            Fido2Credential(
                algorithm = req.algorithm,
                application = req.application,
                flags = Fido2Flags.USER_PRESENCE,
                keyHandle = byteArrayOf(1, 2, 3),
                publicKeyRaw = ByteArray(32) { 0x07 },
                source = req.source,
            )
        },
        var signBlock: (Fido2SignRequest, CancelContext) -> Fido2Assertion = { _, _ ->
            Fido2Assertion(ByteArray(64) { 0x09 }, Fido2Flags.USER_PRESENCE, 1L)
        },
        var evaluateHmacBlock: (Fido2HmacSecretRequest, CancelContext) -> Fido2HmacSecretResult = { _, _ ->
            Fido2HmacSecretResult(ByteArray(32) { 0x22 }, userVerified = true)
        },
    ) : AbstractFido2Provider(source, usesSystemDialog) {

        var osGateCalls = 0
        var runtimeProbeCalls = 0

        override fun checkOsVersionGate(): Fido2CapabilityStatus {
            osGateCalls++
            return osGateProvider()
        }

        override fun probeRuntimeCapabilities(): Fido2ProviderCapabilities {
            runtimeProbeCalls++
            return runtimeProbe()
        }

        override fun doEnroll(
            request: Fido2EnrollRequest,
            interaction: Fido2Interaction,
            cancelContext: CancelContext,
        ): Fido2Credential = enrollBlock(request, cancelContext)

        override fun doSign(
            request: Fido2SignRequest,
            interaction: Fido2Interaction,
            cancelContext: CancelContext,
        ): Fido2Assertion = signBlock(request, cancelContext)

        override fun doListResident(
            application: String,
            interaction: Fido2Interaction,
            cancelContext: CancelContext,
        ): List<Fido2Credential> = emptyList()

        override fun doEvaluateHmacSecret(
            request: Fido2HmacSecretRequest,
            interaction: Fido2Interaction,
            cancelContext: CancelContext,
        ): Fido2HmacSecretResult = evaluateHmacBlock(request, cancelContext)
    }

    @Test
    fun `layer 1 OS gate failure short-circuits layer 2 and caches until forceRefresh`() {
        val provider = TestProvider(
            osGateProvider = {
                Fido2CapabilityStatus.unavailable(Fido2UnavailableReason.OS_VERSION_TOO_LOW, "too old")
            },
        )

        val first = provider.capabilities()
        val second = provider.capabilities()
        assertFalse(first.available)
        assertEquals(Fido2UnavailableReason.OS_VERSION_TOO_LOW, first.status.reason)
        assertEquals(1, provider.osGateCalls)
        assertEquals(0, provider.runtimeProbeCalls)
        assertEquals(first, second)

        val refreshed = provider.capabilities(forceRefresh = true)
        assertFalse(refreshed.available)
        assertEquals(2, provider.osGateCalls)
        assertEquals(0, provider.runtimeProbeCalls)
    }

    @Test
    fun `maps runtime linkage, security, and general errors safely into Fido2CapabilityStatus`() {
        val linkProvider = TestProvider(runtimeProbe = { throw UnsatisfiedLinkError("missing dll") })
        val linkCaps = linkProvider.capabilities()
        assertFalse(linkCaps.available)
        assertEquals(Fido2UnavailableReason.LIBRARY_MISSING, linkCaps.status.reason)

        val secProvider = TestProvider(runtimeProbe = { throw SecurityException("tcc denied") })
        val secCaps = secProvider.capabilities()
        assertFalse(secCaps.available)
        assertEquals(Fido2UnavailableReason.PERMISSION_DENIED, secCaps.status.reason)

        val errProvider = TestProvider(runtimeProbe = { throw IllegalStateException("hw fail") })
        val errCaps = errProvider.capabilities()
        assertFalse(errCaps.available)
        assertEquals(Fido2UnavailableReason.HARDWARE_UNAVAILABLE, errCaps.status.reason)
    }

    @Test
    fun `validates enroll options, algorithm, and application before entering waiting state`() {
        val provider = TestProvider()
        val interaction = RecordingInteraction()

        // Blank application
        assertFailsWith<Fido2Exception.OperationFailed> {
            provider.enroll(
                Fido2EnrollRequest(Fido2Source.EXTERNAL_USB, Fido2Algorithm.ED25519, application = "   "),
                interaction,
            )
        }
        // Unsupported algorithm (ECDSA_P256 not in supportedAlgorithms)
        val algErr = assertFailsWith<Fido2Exception.CapabilityUnavailable> {
            provider.enroll(
                Fido2EnrollRequest(Fido2Source.EXTERNAL_USB, Fido2Algorithm.ECDSA_P256),
                interaction,
            )
        }
        assertEquals(Fido2UnavailableReason.UNSUPPORTED_BY_PLATFORM, algErr.reason)
        // Resident key disabled
        assertFailsWith<Fido2Exception.CapabilityUnavailable> {
            provider.enroll(
                Fido2EnrollRequest(Fido2Source.EXTERNAL_USB, Fido2Algorithm.ED25519, residentKey = true),
                interaction,
            )
        }
        // No-touch disabled
        assertFailsWith<Fido2Exception.CapabilityUnavailable> {
            provider.enroll(
                Fido2EnrollRequest(Fido2Source.EXTERNAL_USB, Fido2Algorithm.ED25519, requireUserPresence = false),
                interaction,
            )
        }
        // listResident disabled
        assertFailsWith<Fido2Exception.CapabilityUnavailable> {
            provider.listResident("ssh:", interaction)
        }
        // None of the rejected pre-checks should have popped waiting UI
        assertTrue(interaction.prompts.isEmpty())
        assertEquals(0, interaction.waitingDoneCount.get())
    }

    @Test
    fun `always calls onWaitingDone even when doSign throws`() {
        val provider = TestProvider(
            signBlock = { _, _ -> throw Fido2Exception.DeviceNotFound("unplugged") },
        )
        val interaction = RecordingInteraction()
        val cred = Fido2Credential(
            algorithm = Fido2Algorithm.ED25519,
            application = "ssh:",
            flags = Fido2Flags.USER_PRESENCE,
            keyHandle = byteArrayOf(1, 2),
            publicKeyRaw = ByteArray(32),
            source = Fido2Source.EXTERNAL_USB,
        )

        assertFailsWith<Fido2Exception.DeviceNotFound> {
            provider.sign(Fido2SignRequest(cred, byteArrayOf(9, 9)), interaction)
        }
        assertEquals(1, interaction.prompts.size)
        assertEquals(Fido2Operation.SIGN, interaction.prompts.first().operation)
        assertEquals(1, interaction.waitingDoneCount.get())
    }

    @Test
    fun `cancellation during waiting invokes native cancel once and aborts with Cancelled even if block returns`() {
        val cancelInvocations = AtomicInteger(0)
        val interaction = RecordingInteraction()

        val provider = TestProvider(
            enrollBlock = { req, cancelCtx ->
                cancelCtx.registerCancelHandler { cancelInvocations.incrementAndGet() }
                // Simulate user clicking Cancel while native operation is active
                interaction.lastCancelCallback?.invoke()
                // Repeated cancel calls are idempotent
                interaction.lastCancelCallback?.invoke()
                Fido2Credential(
                    algorithm = req.algorithm,
                    application = req.application,
                    flags = Fido2Flags.USER_PRESENCE,
                    keyHandle = byteArrayOf(1),
                    publicKeyRaw = ByteArray(32),
                    source = req.source,
                )
            },
        )

        assertFailsWith<Fido2Exception.Cancelled> {
            provider.enroll(Fido2EnrollRequest(Fido2Source.EXTERNAL_USB, Fido2Algorithm.ED25519), interaction)
        }
        assertEquals(1, cancelInvocations.get())
        assertEquals(1, interaction.waitingDoneCount.get())

        // Cancel callback after completion must NOT trigger handler again
        interaction.lastCancelCallback?.invoke()
        assertEquals(1, cancelInvocations.get())
    }

    @Test
    fun `post-completion cancel callback does not trigger native cancel after normal completion`() {
        val cancelInvocations = AtomicInteger(0)
        val interaction = RecordingInteraction()

        val provider = TestProvider(
            enrollBlock = { req, cancelCtx ->
                cancelCtx.registerCancelHandler { cancelInvocations.incrementAndGet() }
                Fido2Credential(
                    algorithm = req.algorithm,
                    application = req.application,
                    flags = Fido2Flags.USER_PRESENCE,
                    keyHandle = byteArrayOf(1),
                    publicKeyRaw = ByteArray(32),
                    source = req.source,
                )
            },
        )

        provider.enroll(Fido2EnrollRequest(Fido2Source.EXTERNAL_USB, Fido2Algorithm.ED25519), interaction)
        assertEquals(0, cancelInvocations.get())
        interaction.lastCancelCallback?.invoke()
        assertEquals(0, cancelInvocations.get())
    }

    @Test
    fun `evaluateHmacSecret enforces UV and zeroizes secret on UV failure or post-block cancellation`() {
        val interaction = RecordingInteraction()
        val unverifiedSecret = ByteArray(32) { 0x6B }
        val provider = TestProvider(
            evaluateHmacBlock = { _, _ ->
                Fido2HmacSecretResult(unverifiedSecret, userVerified = false)
            },
        )
        val cred = Fido2HmacCredential(
            source = Fido2Source.EXTERNAL_USB,
            application = "termora:master-password",
            credentialId = byteArrayOf(1, 2, 3),
            requireUserVerification = true,
        )

        assertFailsWith<Fido2Exception.OperationFailed> {
            provider.evaluateHmacSecret(Fido2HmacSecretRequest(cred, ByteArray(32)), interaction)
        }
        assertContentEquals(ByteArray(32), unverifiedSecret)

        val cancelledSecret = ByteArray(32) { 0x4C }
        val cancellingProvider = TestProvider(
            evaluateHmacBlock = { _, cancelCtx ->
                cancelCtx.registerCancelHandler { }
                interaction.lastCancelCallback?.invoke()
                Fido2HmacSecretResult(cancelledSecret, userVerified = true)
            },
        )
        assertFailsWith<Fido2Exception.Cancelled> {
            cancellingProvider.evaluateHmacSecret(Fido2HmacSecretRequest(cred, ByteArray(32)), interaction)
        }
        assertContentEquals(ByteArray(32), cancelledSecret)
    }

    @Test
    fun `immediate cancel during onWaiting aborts before doEnroll executes`() {
        var enrollExecuted = false
        val provider = TestProvider(
            enrollBlock = { req, _ ->
                enrollExecuted = true
                Fido2Credential(
                    algorithm = req.algorithm,
                    application = req.application,
                    flags = Fido2Flags.USER_PRESENCE,
                    keyHandle = byteArrayOf(1),
                    publicKeyRaw = ByteArray(32),
                    source = req.source,
                )
            },
        )
        val interaction = RecordingInteraction(cancelImmediately = true)

        assertFailsWith<Fido2Exception.Cancelled> {
            provider.enroll(Fido2EnrollRequest(Fido2Source.EXTERNAL_USB, Fido2Algorithm.ED25519), interaction)
        }
        assertFalse(enrollExecuted)
        assertEquals(1, interaction.waitingDoneCount.get())
    }
}
