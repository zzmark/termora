package app.termora.fido2

import app.termora.ApplicationScope
import app.termora.fido2.provider.libfido2.LibFido2Bindings
import app.termora.fido2.provider.linux.LinuxLibFido2Provider
import app.termora.fido2.provider.macos.MacLibFido2Provider
import app.termora.fido2.provider.macos.MacSecureEnclaveProvider
import app.termora.fido2.provider.macos.MacSshKeychainBindings
import app.termora.fido2.ui.SwingFido2Interaction
import java.awt.Window
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class Fido2ServiceTest {

    private class StubProvider(
        override val source: Fido2Source,
        override val usesSystemDialog: Boolean = true,
        private val caps: Fido2ProviderCapabilities = defaultAvailableCaps(source, usesSystemDialog),
    ) : Fido2Provider {
        var lastForceRefresh: Boolean? = null
        var signedRequests = mutableListOf<Fido2SignRequest>()
        var enrolledRequests = mutableListOf<Fido2EnrollRequest>()

        override fun capabilities(forceRefresh: Boolean): Fido2ProviderCapabilities {
            lastForceRefresh = forceRefresh
            return caps
        }

        override fun enroll(request: Fido2EnrollRequest, interaction: Fido2Interaction): Fido2Credential {
            enrolledRequests.add(request)
            interaction.onWaiting(
                Fido2WaitPrompt(source, Fido2Operation.ENROLL, "enroll status", usesSystemDialog),
            ) {}
            try {
                return Fido2Credential(
                    algorithm = request.algorithm,
                    application = request.application,
                    flags = Fido2Flags.USER_PRESENCE,
                    keyHandle = byteArrayOf(1, 2, 3),
                    publicKeyRaw = ByteArray(if (request.algorithm == Fido2Algorithm.ED25519) 32 else 65),
                    source = source,
                )
            } finally {
                interaction.onWaitingDone()
            }
        }

        override fun sign(request: Fido2SignRequest, interaction: Fido2Interaction): Fido2Assertion {
            signedRequests.add(request)
            interaction.onWaiting(
                Fido2WaitPrompt(source, Fido2Operation.SIGN, "sign status", usesSystemDialog),
            ) {}
            try {
                return Fido2Assertion(ByteArray(64) { 0x42 }, Fido2Flags.USER_PRESENCE, 10L)
            } finally {
                interaction.onWaitingDone()
            }
        }

        override fun listResident(application: String, interaction: Fido2Interaction): List<Fido2Credential> {
            return emptyList()
        }

        override fun enrollHmacSecret(
            request: Fido2HmacEnrollRequest,
            interaction: Fido2Interaction,
        ): Fido2HmacCredential {
            interaction.onWaiting(
                Fido2WaitPrompt(source, Fido2Operation.HMAC_SECRET, "hmac enroll", usesSystemDialog),
            ) {}
            try {
                return Fido2HmacCredential(
                    source = source,
                    application = request.application,
                    credentialId = byteArrayOf(0x0A, 0x0B),
                    requireUserVerification = request.requireUserVerification,
                    label = request.userName,
                )
            } finally {
                interaction.onWaitingDone()
            }
        }

        override fun evaluateHmacSecret(
            request: Fido2HmacSecretRequest,
            interaction: Fido2Interaction,
        ): Fido2HmacSecretResult {
            interaction.onWaiting(
                Fido2WaitPrompt(source, Fido2Operation.HMAC_SECRET, "hmac eval", usesSystemDialog),
            ) {}
            try {
                return Fido2HmacSecretResult(
                    secret = ByteArray(32) { idx -> (request.salt[idx].toInt() xor 0x55).toByte() },
                    userVerified = request.credential.requireUserVerification,
                )
            } finally {
                interaction.onWaitingDone()
            }
        }
    }

    @Test
    fun `default platform provider assembly matches Windows, macOS, and Linux specifications`() {
        val winSources = Fido2Service.createDefaultProviders(Fido2Service.PlatformOs.WINDOWS).map { it.source }
        assertEquals(listOf(Fido2Source.EXTERNAL_USB, Fido2Source.WINDOWS_HELLO), winSources)

        val macSources = Fido2Service.createDefaultProviders(Fido2Service.PlatformOs.MACOS).map { it.source }
        assertEquals(listOf(Fido2Source.MAC_SECURE_ENCLAVE, Fido2Source.EXTERNAL_USB), macSources)

        val linuxSources = Fido2Service.createDefaultProviders(Fido2Service.PlatformOs.LINUX).map { it.source }
        assertEquals(listOf(Fido2Source.EXTERNAL_USB), linuxSources)
    }

    @Test
    fun `cross-device platform key guard blocks Mac Secure Enclave keys on Windows and Linux`() {
        val macCred = Fido2Credential(
            algorithm = Fido2Algorithm.ECDSA_P256,
            application = "ssh:",
            flags = Fido2Flags.USER_PRESENCE,
            keyHandle = byteArrayOf(1, 2, 3, 4),
            publicKeyRaw = ByteArray(65).apply { this[0] = 0x04 },
            source = Fido2Source.MAC_SECURE_ENCLAVE,
        )

        for (os in listOf(Fido2Service.PlatformOs.WINDOWS, Fido2Service.PlatformOs.LINUX)) {
            val service = Fido2Service(
                providers = listOf(StubProvider(Fido2Source.EXTERNAL_USB)),
                platformOs = os,
            )
            val ex = assertFailsWith<Fido2Exception.CapabilityUnavailable> {
                service.sign(Fido2SignRequest(macCred, "challenge".toByteArray()))
            }
            assertEquals(Fido2UnavailableReason.UNSUPPORTED_BY_PLATFORM, ex.reason)
            assertEquals(Fido2Source.MAC_SECURE_ENCLAVE, ex.source)
            assertEquals(Fido2Operation.SIGN, ex.operation)
            assertTrue(ex.message.contains("Secure Enclave", ignoreCase = true))
        }
    }

    @Test
    fun `cross-device platform key guard blocks Windows Hello keys on macOS and Linux`() {
        val helloCred = Fido2Credential(
            algorithm = Fido2Algorithm.ECDSA_P256,
            application = "ssh:",
            flags = Fido2Flags.USER_PRESENCE,
            keyHandle = byteArrayOf(5, 6, 7, 8),
            publicKeyRaw = ByteArray(65).apply { this[0] = 0x04 },
            source = Fido2Source.WINDOWS_HELLO,
        )

        for (os in listOf(Fido2Service.PlatformOs.MACOS, Fido2Service.PlatformOs.LINUX)) {
            val service = Fido2Service(
                providers = listOf(StubProvider(Fido2Source.EXTERNAL_USB)),
                platformOs = os,
            )
            val ex = assertFailsWith<Fido2Exception.CapabilityUnavailable> {
                service.sign(Fido2SignRequest(helloCred, "challenge".toByteArray()))
            }
            assertEquals(Fido2UnavailableReason.UNSUPPORTED_BY_PLATFORM, ex.reason)
            assertEquals(Fido2Source.WINDOWS_HELLO, ex.source)
            assertEquals(Fido2Operation.SIGN, ex.operation)
            assertTrue(ex.message.contains("Windows Hello", ignoreCase = true))
        }
    }

    @Test
    fun `probeAll, capabilitiesFor, and public enroll and sign emit status callbacks`() {
        val usbProvider = StubProvider(Fido2Source.EXTERNAL_USB, usesSystemDialog = true)
        val service = Fido2Service(
            providers = listOf(usbProvider),
            platformOs = Fido2Service.PlatformOs.WINDOWS,
        )

        val all = service.probeAll(forceRefresh = true)
        assertEquals(1, all.size)
        assertEquals(true, usbProvider.lastForceRefresh)

        val missing = service.capabilitiesFor(Fido2Source.MAC_SECURE_ENCLAVE)
        assertFalse(missing.available)
        assertEquals(Fido2UnavailableReason.UNSUPPORTED_BY_PLATFORM, missing.status.reason)

        val statuses = mutableListOf<String>()
        val cred = service.enroll(
            request = Fido2EnrollRequest(Fido2Source.EXTERNAL_USB, Fido2Algorithm.ED25519),
            onStatus = { statuses.add(it) },
        )
        val assertion = service.sign(
            request = Fido2SignRequest(cred, byteArrayOf(1, 2, 3)),
            onStatus = { statuses.add(it) },
        )

        assertEquals(listOf("enroll status", "sign status"), statuses)
        assertEquals(10L, assertion.counter)
    }

    @Test
    fun `hmac-secret enroll and evaluate round-trip and enforce cross-platform guard`() {
        val usbProvider = StubProvider(Fido2Source.EXTERNAL_USB, usesSystemDialog = true)
        val service = Fido2Service(
            providers = listOf(usbProvider),
            platformOs = Fido2Service.PlatformOs.LINUX,
        )

        val cred = service.enrollHmacSecret(Fido2HmacEnrollRequest(Fido2Source.EXTERNAL_USB))
        val salt = ByteArray(32) { it.toByte() }
        val r1 = service.evaluateHmacSecret(Fido2HmacSecretRequest(cred, salt))
        val r2 = service.evaluateHmacSecret(Fido2HmacSecretRequest(cred, salt))
        assertContentEquals(r1.secret, r2.secret)

        val helloCred = Fido2HmacCredential(
            source = Fido2Source.WINDOWS_HELLO,
            application = "termora:master-password",
            credentialId = byteArrayOf(1, 2, 3),
            requireUserVerification = true,
        )
        assertFailsWith<Fido2Exception.CapabilityUnavailable> {
            service.evaluateHmacSecret(Fido2HmacSecretRequest(helloCred, salt))
        }
    }

    @Test
    fun `getInstance does not block while ApplicationScope monitor is held`() {
        val scope = ApplicationScope.forApplicationScope()
        val lockAcquired = CountDownLatch(1)
        val releaseLock = CountDownLatch(1)
        val holder = Thread {
            synchronized(scope) {
                lockAcquired.countDown()
                releaseLock.await(5, TimeUnit.SECONDS)
            }
        }
        holder.start()
        assertTrue(lockAcquired.await(2, TimeUnit.SECONDS))

        val instanceRef = AtomicReference<Fido2Service?>()
        val getter = Thread {
            instanceRef.set(Fido2Service.getInstance())
        }
        getter.start()
        getter.join(2000)
        releaseLock.countDown()
        holder.join(2000)

        assertTrue(!getter.isAlive && instanceRef.get() != null)
    }

    @Test
    fun `macOS and Linux provider stubs enforce OS gates and report NOT_IMPLEMENTED on supported hosts`() {
        // macOS Secure Enclave: < 26 fails OS gate; >= 26 returns NOT_IMPLEMENTED
        val macSeOld = MacSecureEnclaveProvider(isMacOsHost = { true }, osVersionSupplier = { "15.4.1" })
        assertEquals(Fido2UnavailableReason.OS_VERSION_TOO_LOW, macSeOld.capabilities().status.reason)

        val macSe26 = MacSecureEnclaveProvider(isMacOsHost = { true }, osVersionSupplier = { "26.0" })
        assertEquals(Fido2UnavailableReason.NOT_IMPLEMENTED, macSe26.capabilities().status.reason)
        assertFalse(macSe26.capabilities().available)

        val macSeNonMac = MacSecureEnclaveProvider(isMacOsHost = { false }, osVersionSupplier = { "26.0" })
        assertEquals(Fido2UnavailableReason.UNSUPPORTED_BY_PLATFORM, macSeNonMac.capabilities().status.reason)

        // macOS libfido2: < 26 fails OS gate; >= 26 returns NOT_IMPLEMENTED
        val macFidoOld = MacLibFido2Provider(isMacOsHost = { true }, osVersionSupplier = { "25.9" })
        assertEquals(Fido2UnavailableReason.OS_VERSION_TOO_LOW, macFidoOld.capabilities().status.reason)

        val macFido26 = MacLibFido2Provider(isMacOsHost = { true }, osVersionSupplier = { "26.1.0" })
        assertEquals(Fido2UnavailableReason.NOT_IMPLEMENTED, macFido26.capabilities().status.reason)

        // Linux libfido2: kernel < 4.19 fails OS gate; >= 4.19 returns NOT_IMPLEMENTED
        val linuxOld = LinuxLibFido2Provider(isLinuxHost = { true }, kernelReleaseSupplier = { "4.18.0-generic" })
        assertEquals(Fido2UnavailableReason.OS_VERSION_TOO_LOW, linuxOld.capabilities().status.reason)

        val linuxMin = LinuxLibFido2Provider(isLinuxHost = { true }, kernelReleaseSupplier = { "4.19.128" })
        assertEquals(Fido2UnavailableReason.NOT_IMPLEMENTED, linuxMin.capabilities().status.reason)

        val linuxNew = LinuxLibFido2Provider(isLinuxHost = { true }, kernelReleaseSupplier = { "6.8.0-45-generic" })
        assertEquals(Fido2UnavailableReason.NOT_IMPLEMENTED, linuxNew.capabilities().status.reason)

        val linuxNonLinux = LinuxLibFido2Provider(isLinuxHost = { false }, kernelReleaseSupplier = { "6.8.0" })
        assertEquals(Fido2UnavailableReason.UNSUPPORTED_BY_PLATFORM, linuxNonLinux.capabilities().status.reason)
    }

    @Test
    fun `SwingFido2Interaction invokes onStatus without popping dialog for system dialogs and in headless mode`() {
        val messages = mutableListOf<String>()
        val interaction = SwingFido2Interaction(
            owner = null,
            onStatus = { messages.add(it) },
            isHeadless = { true },
        )

        interaction.onWaiting(
            Fido2WaitPrompt(
                source = Fido2Source.WINDOWS_HELLO,
                operation = Fido2Operation.SIGN,
                message = "Waiting for Windows Hello...",
                usesSystemDialog = true,
            ),
        ) {}
        interaction.onWaitingDone()

        assertEquals(listOf("Waiting for Windows Hello..."), messages)
        assertEquals(null, interaction.ownerWindow())
        assertEquals(null, interaction.requestPin(3))

        val single = Fido2DeviceInfo(path = "/dev/hidraw0", productName = "YubiKey")
        assertEquals(single, interaction.selectDevice(listOf(single)))
        assertEquals(null, interaction.selectDevice(emptyList()))
    }

    @Test
    fun `model value equality handles ByteArray fields properly`() {
        val c1 = Fido2Credential(
            algorithm = Fido2Algorithm.ED25519,
            application = "ssh:",
            flags = Fido2Flags.USER_PRESENCE,
            keyHandle = byteArrayOf(1, 2, 3),
            publicKeyRaw = ByteArray(32) { 7 },
            source = Fido2Source.EXTERNAL_USB,
            label = "key1",
        )
        val c2 = Fido2Credential(
            algorithm = Fido2Algorithm.ED25519,
            application = "ssh:",
            flags = Fido2Flags.USER_PRESENCE,
            keyHandle = byteArrayOf(1, 2, 3),
            publicKeyRaw = ByteArray(32) { 7 },
            source = Fido2Source.EXTERNAL_USB,
            label = "key1",
        )
        val c3 = c2.copy(keyHandle = byteArrayOf(1, 2, 4))
        assertEquals(c1, c2)
        assertEquals(c1.hashCode(), c2.hashCode())
        assertNotEquals(c1, c3)

        val r1 = Fido2SignRequest(c1, byteArrayOf(9, 8, 7))
        val r2 = Fido2SignRequest(c2, byteArrayOf(9, 8, 7))
        assertEquals(r1, r2)
        assertEquals(r1.hashCode(), r2.hashCode())

        val a1 = Fido2Assertion(ByteArray(64) { 3 }, Fido2Flags.USER_PRESENCE, 5L)
        val a2 = Fido2Assertion(ByteArray(64) { 3 }, Fido2Flags.USER_PRESENCE, 5L)
        assertEquals(a1, a2)
        assertEquals(a1.hashCode(), a2.hashCode())
    }

    @Test
    fun `app termora fido2 package contains zero org apache sshd imports`() {
        val fido2Dir = File("src/main/kotlin/app/termora/fido2")
        assertTrue(fido2Dir.isDirectory, "Expected fido2 source directory at ${fido2Dir.absolutePath}")
        val files = fido2Dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue(files.isNotEmpty())
        for (file in files) {
            val content = file.readText()
            assertFalse(
                content.contains("org.apache.sshd"),
                "Forbidden org.apache.sshd reference found in ${file.path}",
            )
        }
    }

    @Test
    fun `macos and libfido2 stub constants match upstream C definitions and OS paths`() {
        assertEquals(0, LibFido2Bindings.FIDO_OPT_OMIT)
        assertEquals(1, LibFido2Bindings.FIDO_OPT_FALSE)
        assertEquals(2, LibFido2Bindings.FIDO_OPT_TRUE)
        assertEquals("/usr/lib/ssh-keychain.dylib", MacSshKeychainBindings.DYLIB_PATH)
        assertEquals("/usr/sbin/sc_auth", MacSshKeychainBindings.SC_AUTH_PATH)
    }

    companion object {
        private fun defaultAvailableCaps(source: Fido2Source, usesSystemDialog: Boolean): Fido2ProviderCapabilities {
            val ok = Fido2CapabilityStatus.available("ok")
            return Fido2ProviderCapabilities(
                source = source,
                usesSystemDialog = usesSystemDialog,
                available = true,
                status = ok,
                supportedAlgorithms = setOf(Fido2Algorithm.ED25519, Fido2Algorithm.ECDSA_P256),
                operations = mapOf(
                    Fido2Operation.ENROLL to ok,
                    Fido2Operation.SIGN to ok,
                    Fido2Operation.LIST_RESIDENT to ok,
                    Fido2Operation.HMAC_SECRET to ok,
                ),
                supportsResidentOption = true,
                supportsVerifyRequiredOption = true,
                supportsNoTouchOption = false,
            )
        }
    }
}
