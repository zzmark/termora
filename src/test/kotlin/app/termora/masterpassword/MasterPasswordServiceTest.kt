package app.termora.masterpassword

import app.termora.AES.decodeBase64
import app.termora.AES.encodeBase64String
import app.termora.database.UnsafeSettingEntity
import app.termora.database.encryptedText
import app.termora.fido2.Fido2Algorithm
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
import app.termora.fido2.Fido2Provider
import app.termora.fido2.Fido2ProviderCapabilities
import app.termora.fido2.Fido2Service
import app.termora.fido2.Fido2SignRequest
import app.termora.fido2.Fido2Source
import app.termora.fido2.Fido2UnavailableReason
import app.termora.fido2.Fido2WaitPrompt
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.crypt.Algorithms
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.DisplayName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MasterPasswordServiceTest {

    private val secret = DbSecret("0123456789abcdef", "fedcba987654")
    private lateinit var dbFile: File
    private lateinit var db: Database
    private lateinit var repo: UnsafeSettingRepository

    private class EncryptedDataTable(secret: DbSecret) : Table("tb_data") {
        val id = char("id", length = 32)
        val data = encryptedText("data", Algorithms.AES_256_PBE_GCM(secret.password, secret.salt))
        override val primaryKey get() = PrimaryKey(id)
    }

    private class EncryptedSettingTable(secret: DbSecret) : Table("tb_setting") {
        val id = char("id", length = 32)
        val name = varchar("name", length = 128)
        val value = encryptedText("value", Algorithms.AES_256_PBE_GCM(secret.password, secret.salt))
        override val primaryKey get() = PrimaryKey(id)
    }

    private class FakeFido2Provider(
        override val source: Fido2Source,
        private val hmacSupported: Boolean = true,
        private val masterKeyPerCred: MutableMap<String, ByteArray> = mutableMapOf(),
        var forceUserVerified: Boolean? = null,
        var onEnrollStart: ((Fido2Interaction) -> Unit)? = null,
        var onEvaluateStart: ((Fido2Interaction) -> Unit)? = null,
    ) : Fido2Provider {
        override val usesSystemDialog: Boolean = true
        private var seq = 0

        override fun capabilities(forceRefresh: Boolean): Fido2ProviderCapabilities {
            val ok = Fido2CapabilityStatus.available("fake")
            val hmacStatus = if (hmacSupported) ok else Fido2CapabilityStatus.unavailable(
                Fido2UnavailableReason.UNSUPPORTED_BY_PLATFORM,
                "hmac-secret unsupported",
            )
            return Fido2ProviderCapabilities(
                source = source,
                usesSystemDialog = true,
                available = true,
                status = ok,
                supportedAlgorithms = setOf(Fido2Algorithm.ECDSA_P256, Fido2Algorithm.ED25519),
                operations = mapOf(
                    Fido2Operation.ENROLL to ok,
                    Fido2Operation.SIGN to ok,
                    Fido2Operation.LIST_RESIDENT to ok,
                    Fido2Operation.HMAC_SECRET to hmacStatus,
                ),
                supportsResidentOption = true,
                supportsVerifyRequiredOption = true,
                supportsNoTouchOption = false,
                apiDetail = "fake",
            )
        }

        override fun enroll(request: Fido2EnrollRequest, interaction: Fido2Interaction): Fido2Credential {
            throw UnsupportedOperationException()
        }

        override fun sign(request: Fido2SignRequest, interaction: Fido2Interaction) =
            throw UnsupportedOperationException()

        override fun listResident(application: String, interaction: Fido2Interaction): List<Fido2Credential> =
            emptyList()

        override fun enrollHmacSecret(
            request: Fido2HmacEnrollRequest,
            interaction: Fido2Interaction,
        ): Fido2HmacCredential {
            interaction.onWaiting(
                Fido2WaitPrompt(
                    source = source,
                    operation = Fido2Operation.HMAC_SECRET,
                    message = "fake enroll",
                    usesSystemDialog = usesSystemDialog,
                    cancellable = true,
                ),
            ) {}
            try {
                onEnrollStart?.invoke(interaction)
                if (!hmacSupported) {
                    throw Fido2Exception.CapabilityUnavailable(
                        reason = Fido2UnavailableReason.UNSUPPORTED_BY_PLATFORM,
                        source = source,
                        operation = Fido2Operation.HMAC_SECRET,
                        message = "Authenticator does not support hmac-secret",
                    )
                }
                seq++
                val credId = byteArrayOf(source.ordinal.toByte(), seq.toByte(), 0x42)
                val keyB64 = credId.encodeBase64String()
                masterKeyPerCred[keyB64] = ByteArray(32) { (seq * 17 + it).toByte() }
                return Fido2HmacCredential(
                    source = source,
                    application = request.application,
                    credentialId = credId,
                    requireUserVerification = request.requireUserVerification || source == Fido2Source.WINDOWS_HELLO,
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
                Fido2WaitPrompt(
                    source = source,
                    operation = Fido2Operation.HMAC_SECRET,
                    message = "fake evaluate",
                    usesSystemDialog = usesSystemDialog,
                    cancellable = true,
                ),
            ) {}
            try {
                onEvaluateStart?.invoke(interaction)
                val keyB64 = request.credential.credentialId.encodeBase64String()
                val deviceSecret = masterKeyPerCred[keyB64]
                    ?: throw Fido2Exception.DeviceNotFound("Unknown credential")
                val md = MessageDigest.getInstance("SHA-256")
                md.update(deviceSecret)
                md.update(request.salt)
                return Fido2HmacSecretResult(
                    secret = md.digest(),
                    userVerified = forceUserVerified ?: request.credential.requireUserVerification,
                )
            } finally {
                interaction.onWaitingDone()
            }
        }
    }

    private class FakeSshAgentSigner(
        private val acceptedPublicKey: String = FAKE_SSH_PUB,
        private val signingSecret: ByteArray = "ssh-fake-secret".toByteArray(),
        private val deterministic: Boolean = true,
        var onSignAttempt: ((callIndex: Int, triggerCancel: () -> Unit) -> Unit)? = null,
    ) : SshAgentSigner() {
        var signCalls = 0
            private set
        var cancelInvocations = 0
            private set

        override fun sign(
            publicKeyText: String,
            data: ByteArray,
            onCancelReady: ((() -> Unit) -> Unit)?,
        ): ByteArray {
            if (publicKeyText.trim() != acceptedPublicKey.trim()) {
                throw java.io.IOException("No such key in fake agent")
            }
            var cancelled = false
            val cancelFn = {
                cancelled = true
                cancelInvocations++
                Unit
            }
            onCancelReady?.invoke(cancelFn)
            val callIndex = ++signCalls
            onSignAttempt?.invoke(callIndex, cancelFn)
            if (cancelled) {
                throw SshAgentCancelledException()
            }
            val md = MessageDigest.getInstance("SHA-256")
            md.update(signingSecret)
            md.update(data)
            if (!deterministic) {
                md.update(callIndex.toByte())
            }
            return md.digest()
        }
    }

    /**
     * 每个用例独立临时文件 sqlite，通过构造函数显式创建 [MasterPasswordService] 实例。
     */
    private fun service(
        fido2Providers: List<Fido2Provider> = listOf(
            FakeFido2Provider(Fido2Source.EXTERNAL_USB),
            FakeFido2Provider(Fido2Source.WINDOWS_HELLO),
        ),
        platformOs: Fido2Service.PlatformOs = Fido2Service.PlatformOs.WINDOWS,
        platformName: String = "windows",
        machineId: String = "machine-a",
        signer: FakeSshAgentSigner = FakeSshAgentSigner(),
        currentSecret: DbSecret = secret,
    ): MasterPasswordService {
        dbFile = Files.createTempFile("termora-mps-", ".sqlite").toFile()
        dbFile.deleteOnExit()
        db = connectDb(dbFile)
        transaction(db) { SchemaUtils.create(UnsafeSettingEntity) }
        repo = UnsafeSettingRepository(db)
        val fido2 = Fido2Service(providers = fido2Providers, platformOs = platformOs)
        return MasterPasswordService(
            repo = repo,
            secretProvider = { currentSecret },
            fido2ServiceProvider = { fido2 },
            sshSignerFactory = { signer },
            platformSupplier = { platformName },
            machineIdSupplier = { machineId },
        )
    }

    private fun connectDb(file: File): Database = Database.connect(
        "jdbc:sqlite:${file.absolutePath}",
        driver = "org.sqlite.JDBC",
        user = "sa",
    )

    private fun createEncryptedTablesAndWriteSample(database: Database, dbSecret: DbSecret) {
        val dataTable = EncryptedDataTable(dbSecret)
        val settingTable = EncryptedSettingTable(dbSecret)
        transaction(database) {
            SchemaUtils.create(dataTable, settingTable)
            dataTable.insert {
                it[id] = "host-1"
                it[data] = """{"host":"prod.example.com","port":22}"""
            }
            settingTable.insert {
                it[id] = "set-1"
                it[name] = "theme"
                it[value] = "DarkFlat"
            }
        }
    }

    private fun assertEncryptedSampleReadable(database: Database, dbSecret: DbSecret) {
        val dataTable = EncryptedDataTable(dbSecret)
        val settingTable = EncryptedSettingTable(dbSecret)
        transaction(database) {
            val dataVal = dataTable.selectAll().single()[dataTable.data]
            val settingVal = settingTable.selectAll().single()[settingTable.value]
            assertEquals("""{"host":"prod.example.com","port":22}""", dataVal)
            assertEquals("DarkFlat", settingVal)
        }
    }

    @Test
    fun `enable writes v1 vault and removes plaintext`() {
        val s = service()
        repo.put(MasterPasswordService.K_PLAIN_PASSWORD, secret.password)
        repo.put(MasterPasswordService.K_PLAIN_SALT, secret.salt)

        s.enable("m4ster".toCharArray())

        assertTrue(s.isEnabled())
        assertNull(repo.get(MasterPasswordService.K_PLAIN_PASSWORD))
        assertNull(repo.get(MasterPasswordService.K_PLAIN_SALT))
        assertNotNull(repo.get(MasterPasswordService.K_SLOTS_V1))
        assertEquals(secret, s.verify("m4ster".toCharArray()))
    }

    @Test
    fun `disable restores plaintext and clears vault and legacy keys`() {
        val s = service()
        repo.put(MasterPasswordService.K_PLAIN_PASSWORD, secret.password)
        repo.put(MasterPasswordService.K_PLAIN_SALT, secret.salt)
        s.enable("m".toCharArray())
        s.addFido2HmacSlot(Fido2Source.EXTERNAL_USB, label = "YubiKey", setAsDefault = true)

        assertTrue(s.disable("m".toCharArray()))
        assertFalse(s.isEnabled())
        assertFalse(s.isSshKeyEnabled())
        assertNull(repo.get(MasterPasswordService.K_SLOTS_V1))
        assertEquals(secret.password, repo.get(MasterPasswordService.K_PLAIN_PASSWORD))
        assertEquals(secret.salt, repo.get(MasterPasswordService.K_PLAIN_SALT))
    }

    @Test
    fun `disable with wrong password fails`() {
        val s = service()
        s.enable("right".toCharArray())
        assertFalse(s.disable("wrong".toCharArray()))
        assertTrue(s.isEnabled())
    }

    @Test
    fun `load main encrypted secret round-trips`() {
        val s = service()
        s.enable("k".toCharArray())
        assertEquals(secret, s.loadMainPasswordEncryptedSecret("k".toCharArray()))
        assertNull(s.loadMainPasswordEncryptedSecret("nope".toCharArray()))
    }

    @Test
    fun `migrates legacy password-only v0 layout atomically to v1`() {
        val s = service()
        val salt = MasterPasswordCrypto.newKdfSalt()
        val enc = MasterPasswordCrypto.encryptWithMainPassword("legacy123".toCharArray(), salt, secret)
        repo.put(MasterPasswordService.K_KDF_SALT, salt)
        repo.put(MasterPasswordService.K_PASSWORD_ENC, enc)

        val vault = assertNotNull(s.loadOrMigrateVault())
        assertEquals(1, vault.version)
        assertEquals(1, vault.slots.size)
        assertEquals(KeySlotTypes.PASSWORD, vault.slots.first().type)
        assertNull(vault.defaultUnlockSlotId)
        assertNotNull(repo.get(MasterPasswordService.K_SLOTS_V1))
        assertNull(repo.get(MasterPasswordService.K_PASSWORD_ENC))
        assertNull(repo.get(MasterPasswordService.K_KDF_SALT))
        assertEquals(secret, s.unlockWithPassword(vault, "legacy123".toCharArray()))
    }

    @Test
    fun `migrates legacy password plus ssh-agent v0 layout preserving default slot`() {
        val signer = FakeSshAgentSigner()
        val s = service(signer = signer)

        val kdfSalt = MasterPasswordCrypto.newKdfSalt()
        val pwdEnc = MasterPasswordCrypto.encryptWithMainPassword("legacy-pw".toCharArray(), kdfSalt, secret)
        val challenge = MasterPasswordCrypto.newKdfSalt()
        val sig = signer.sign(FAKE_SSH_PUB, challenge.decodeBase64())
        val sshEnc = MasterPasswordCrypto.encryptWithKey(MasterPasswordCrypto.deriveSshKey(sig), secret)

        repo.put(MasterPasswordService.K_KDF_SALT, kdfSalt)
        repo.put(MasterPasswordService.K_PASSWORD_ENC, pwdEnc)
        repo.put(MasterPasswordService.K_SSH_CHALLENGE, challenge)
        repo.put(MasterPasswordService.K_SSH_PUBLICKEY, FAKE_SSH_PUB)
        repo.put(MasterPasswordService.K_SSH_AES_ENC, sshEnc)

        val vault = assertNotNull(s.loadOrMigrateVault())
        assertEquals(2, vault.slots.size)
        val sshSlot = vault.slots.first { it.type == KeySlotTypes.SSH_AGENT }
        assertEquals(sshSlot.id, vault.defaultUnlockSlotId)
        assertNull(repo.get(MasterPasswordService.K_PASSWORD_ENC))
        assertNull(repo.get(MasterPasswordService.K_SSH_AES_ENC))
        assertNull(repo.get(MasterPasswordService.K_SSH_PUBLICKEY))
        assertNull(repo.get(MasterPasswordService.K_SSH_CHALLENGE))

        assertEquals(secret, s.unlockWithPassword(vault, "legacy-pw".toCharArray()))
        assertEquals(secret, s.unlockWithSlot(sshSlot))
    }

    @Test
    fun `multiple fido2 hmac-secret slots unlock independently`() {
        val usbProvider = FakeFido2Provider(Fido2Source.EXTERNAL_USB)
        val s = service(fido2Providers = listOf(usbProvider))
        s.enable("main".toCharArray())

        val slot1 = s.addFido2HmacSlot(Fido2Source.EXTERNAL_USB, label = "YubiKey Primary", setAsDefault = true)
        val slot2 = s.addFido2HmacSlot(Fido2Source.EXTERNAL_USB, label = "YubiKey Backup", setAsDefault = false)

        assertEquals(slot1.id, s.getDefaultUnlockSlotId())
        assertEquals(secret, s.unlockWithSlot(slot1))
        assertEquals(secret, s.unlockWithSlot(slot2))
        assertTrue(s.testSlot(slot1.id))
        assertTrue(s.testSlot(slot2.id))

        val tampered = slot1.copy(wrappedSecret = "AAAA")
        assertNull(s.unlockWithSlot(tampered))
    }

    @Test
    fun `changeMainPassword updates password slot without invalidating fido2 or ssh slots`() {
        val s = service()
        s.enable("old-pass".toCharArray())
        val fidoSlot = s.addFido2HmacSlot(Fido2Source.EXTERNAL_USB, label = "Key", setAsDefault = true)
        val sshSlot = s.addSshAgentSlot(FAKE_SSH_PUB, label = "Agent", setAsDefault = false)

        assertFalse(s.changeMainPassword("wrong-old".toCharArray(), "new-pass".toCharArray()))
        assertEquals(secret, s.verify("old-pass".toCharArray()))

        assertTrue(s.changeMainPassword("old-pass".toCharArray(), "new-pass".toCharArray()))
        assertNull(s.verify("old-pass".toCharArray()))
        assertEquals(secret, s.verify("new-pass".toCharArray()))
        assertEquals(fidoSlot.id, s.getDefaultUnlockSlotId())
        assertEquals(secret, s.unlockWithSlot(fidoSlot))
        assertEquals(secret, s.unlockWithSlot(sshSlot))
    }

    @Test
    fun `removeSlot protects password slot and clears defaultUnlockSlotId when default removed`() {
        val s = service()
        s.enable("pw".toCharArray())
        val fidoSlot = s.addFido2HmacSlot(Fido2Source.EXTERNAL_USB, label = "Key", setAsDefault = true)
        val pwdSlot = s.listSlots().first { it.type == KeySlotTypes.PASSWORD }

        assertFalse(s.removeSlot(pwdSlot.id))
        assertTrue(s.removeSlot(fidoSlot.id))
        assertNull(s.getDefaultUnlockSlotId())
        assertEquals(1, s.listSlots().size)
    }

    @Test
    fun `forward compatibility skips unknown slot types while keeping known slots usable`() {
        val s = service()
        s.enable("pw".toCharArray())
        val existingVault = assertNotNull(s.loadOrMigrateVault())
        val unknownSlot = KeySlotRecord(
            id = "future-1",
            type = "piv-ecdh",
            label = "YubiKey PIV",
            wrappedSecret = "cipher",
            params = mapOf("slot" to "9d"),
        )
        val futureVault = existingVault.copy(
            defaultUnlockSlotId = unknownSlot.id,
            slots = existingVault.slots + unknownSlot,
        )
        repo.put(
            MasterPasswordService.K_SLOTS_V1,
            VaultJson.encodeToString(MasterPasswordVault.serializer(), futureVault),
        )

        val loaded = assertNotNull(s.loadOrMigrateVault())
        assertEquals(2, loaded.slots.size)
        val avail = s.availabilityFor(unknownSlot)
        assertFalse(avail.available)
        assertFalse(avail.autoAttemptAllowed)
        assertNull(s.unlockWithSlot(unknownSlot))
        assertEquals(secret, s.unlockWithPassword(loaded, "pw".toCharArray()))
    }

    @Test
    fun `windows hello slot checks platform and machineId availability`() {
        val sSame = service(platformOs = Fido2Service.PlatformOs.WINDOWS, platformName = "windows", machineId = "machine-a")
        sSame.enable("pw".toCharArray())
        val helloSlot = sSame.addFido2HmacSlot(Fido2Source.WINDOWS_HELLO, label = "Hello", setAsDefault = true)
        val vaultJson = assertNotNull(repo.get(MasterPasswordService.K_SLOTS_V1))

        val sameAvail = sSame.availabilityFor(helloSlot)
        assertTrue(sameAvail.available)
        assertTrue(sameAvail.autoAttemptAllowed)

        val sOtherWin = service(platformOs = Fido2Service.PlatformOs.WINDOWS, platformName = "windows", machineId = "machine-b")
        repo.put(MasterPasswordService.K_SLOTS_V1, vaultJson)
        val otherWinAvail = sOtherWin.availabilityFor(helloSlot)
        assertTrue(otherWinAvail.available)
        assertFalse(otherWinAvail.autoAttemptAllowed)

        val sMac = service(
            fido2Providers = listOf(FakeFido2Provider(Fido2Source.EXTERNAL_USB)),
            platformOs = Fido2Service.PlatformOs.MACOS,
            platformName = "macos",
            machineId = "machine-mac",
        )
        repo.put(MasterPasswordService.K_SLOTS_V1, vaultJson)
        val macAvail = sMac.availabilityFor(helloSlot)
        assertFalse(macAvail.available)
        assertFalse(macAvail.autoAttemptAllowed)
    }

    @Test
    fun `failed hmac-secret enrollment leaves vault untouched`() {
        val noHmacProvider = FakeFido2Provider(Fido2Source.EXTERNAL_USB, hmacSupported = false)
        val s = service(fido2Providers = listOf(noHmacProvider))
        s.enable("pw".toCharArray())
        val before = repo.get(MasterPasswordService.K_SLOTS_V1)

        assertFailsWith<Fido2Exception.CapabilityUnavailable> {
            s.addFido2HmacSlot(Fido2Source.EXTERNAL_USB, label = "Old U2F Key")
        }
        assertEquals(before, repo.get(MasterPasswordService.K_SLOTS_V1))
        assertEquals(1, s.listSlots().size)
    }

    // ---- Review #01：事务完整性、中断恢复与真实 AES_256_PBE_GCM 表重启解密 ----

    @Test
    fun `first launch writes plaintext password and salt atomically and round-trips across enable and disable restarts`() {
        val bootService = service()
        val initialSecret = assertNotNull(bootService.resolveStartupSecret { error("Unexpected unlock prompt on first launch") })
        assertEquals(16, initialSecret.password.length)
        assertEquals(12, initialSecret.salt.length)
        assertEquals(initialSecret.password, repo.get(MasterPasswordService.K_PLAIN_PASSWORD))
        assertEquals(initialSecret.salt, repo.get(MasterPasswordService.K_PLAIN_SALT))

        createEncryptedTablesAndWriteSample(db, initialSecret)

        // 开启主密码后重启
        MasterPasswordService(
            repo = repo,
            secretProvider = { initialSecret },
        ).enable("toggle-pw".toCharArray())

        val reopened1 = connectDb(dbFile)
        val startup1 = MasterPasswordService.forDatabase(reopened1)
        val unlocked1 = assertNotNull(startup1.resolveStartupSecret { vault ->
            startup1.unlockWithPassword(vault, "toggle-pw".toCharArray())
        })
        assertEquals(initialSecret, unlocked1)
        assertEncryptedSampleReadable(reopened1, unlocked1)

        // 关闭主密码后重启
        assertTrue(MasterPasswordService(repo = UnsafeSettingRepository(reopened1)).disable("toggle-pw".toCharArray()))

        val reopened2 = connectDb(dbFile)
        val startup2 = MasterPasswordService.forDatabase(reopened2)
        val unlocked2 = assertNotNull(startup2.resolveStartupSecret { error("Unexpected unlock prompt after disable") })
        assertEquals(initialSecret, unlocked2)
        assertEncryptedSampleReadable(reopened2, unlocked2)
    }

    @Test
    fun `interrupted disable leaving plain password without salt recovers from vault and decrypts real tables`() {
        val s = service()
        createEncryptedTablesAndWriteSample(db, secret)
        s.enable("crash-pw".toCharArray())

        // 模拟旧版三事务 disable 崩溃场景：写入了 __DB_PASSWORD 但尚未写入 __DB_SALT，密文仍存在
        repo.put(MasterPasswordService.K_PLAIN_PASSWORD, secret.password)
        assertNull(repo.get(MasterPasswordService.K_PLAIN_SALT))

        val reopened = connectDb(dbFile)
        val restartService = MasterPasswordService.forDatabase(reopened)
        var promptShown = false
        val recovered = assertNotNull(restartService.resolveStartupSecret { vault ->
            promptShown = true
            restartService.unlockWithPassword(vault, "crash-pw".toCharArray())
        })

        assertTrue(promptShown, "Interrupted toggle must still authenticate via encrypted vault")
        assertEquals(secret, recovered)
        assertEncryptedSampleReadable(reopened, recovered)
        // 解锁成功后清理残留明文键，避免半残状态长期滞留
        assertNull(repo.get(MasterPasswordService.K_PLAIN_PASSWORD))
        assertNull(repo.get(MasterPasswordService.K_PLAIN_SALT))
    }

    @Test
    fun `interrupted enable leaving both plaintext and encrypted keys still enforces unlock and decrypts real tables`() {
        val s = service()
        createEncryptedTablesAndWriteSample(db, secret)
        s.enable("enable-crash".toCharArray())

        // 模拟启用过程中明文尚未删除、密文已落盘的半写入状态
        repo.put(MasterPasswordService.K_PLAIN_PASSWORD, secret.password)
        repo.put(MasterPasswordService.K_PLAIN_SALT, secret.salt)

        val reopened = connectDb(dbFile)
        val restartService = MasterPasswordService.forDatabase(reopened)
        var promptShown = false
        val recovered = assertNotNull(restartService.resolveStartupSecret { vault ->
            promptShown = true
            restartService.unlockWithPassword(vault, "enable-crash".toCharArray())
        })

        assertTrue(promptShown, "Encrypted vault must take precedence over stale plaintext")
        assertEquals(secret, recovered)
        assertEncryptedSampleReadable(reopened, recovered)
        assertNull(repo.get(MasterPasswordService.K_PLAIN_PASSWORD))
        assertNull(repo.get(MasterPasswordService.K_PLAIN_SALT))
    }

    @Test
    fun `plaintext secret differing from unlocked vault secret is moved to a backup that survives disable`() {
        val s = service()
        s.enable("downgrade-pw".toCharArray())

        // 模拟降级到旧版：旧版找不到明文键与旧密文，另行生成了新的根密钥并写入明文键
        repo.put(MasterPasswordService.K_PLAIN_PASSWORD, "olderbuild012345")
        repo.put(MasterPasswordService.K_PLAIN_SALT, "oldersalt123")

        val recovered = assertNotNull(s.resolveStartupSecret { vault ->
            s.unlockWithPassword(vault, "downgrade-pw".toCharArray())
        })
        assertEquals(secret, recovered)
        assertNull(repo.get(MasterPasswordService.K_PLAIN_PASSWORD))
        assertNull(repo.get(MasterPasswordService.K_PLAIN_SALT))

        // 关闭主密码会改写明文键，但不得覆盖备份
        assertTrue(s.disable("downgrade-pw".toCharArray()))
        val backups = orphanBackups()
        assertEquals("olderbuild012345", backups.entries.single { it.key.endsWith("_" + MasterPasswordService.K_PLAIN_PASSWORD) }.value)
        assertEquals("oldersalt123", backups.entries.single { it.key.endsWith("_" + MasterPasswordService.K_PLAIN_SALT) }.value)
    }

    @Test
    fun `stale legacy ciphertext coexisting with the v1 vault is moved to a backup instead of deleted`() {
        val s = service()
        s.enable("v1-pw".toCharArray())

        // 模拟降级后旧版重新启用主密码：写入了包装另一把根密钥的 v0 密文
        repo.put(MasterPasswordService.K_KDF_SALT, "downgrade-kdf-salt")
        repo.put(MasterPasswordService.K_PASSWORD_ENC, "downgrade-ciphertext")

        val recovered = assertNotNull(s.resolveStartupSecret { vault ->
            s.unlockWithPassword(vault, "v1-pw".toCharArray())
        })
        assertEquals(secret, recovered)
        assertNull(repo.get(MasterPasswordService.K_PASSWORD_ENC))
        assertNull(repo.get(MasterPasswordService.K_KDF_SALT))
        val backups = orphanBackups()
        assertEquals("downgrade-ciphertext", backups.entries.single { it.key.endsWith("_" + MasterPasswordService.K_PASSWORD_ENC) }.value)
        assertEquals("downgrade-kdf-salt", backups.entries.single { it.key.endsWith("_" + MasterPasswordService.K_KDF_SALT) }.value)
    }

    @Test
    @DisplayName("主密码-两版密文并存时取消和错误口令保留旧键，解锁成功才搬移")
    fun testLegacyBackupAfterUnlock() {
        val s = service()
        s.enable("current".toCharArray())
        val legacy = DbSecret("olderbuild012345", "oldersalt123")
        val salt = MasterPasswordCrypto.newKdfSalt()
        val enc = MasterPasswordCrypto.encryptWithMainPassword("old".toCharArray(), salt, legacy)
        repo.put(MasterPasswordService.K_KDF_SALT, salt)
        repo.put(MasterPasswordService.K_PASSWORD_ENC, enc)
        repo.put(MasterPasswordService.K_SSH_PUBLICKEY, FAKE_SSH_PUB)
        val before = repo.getAll()
        assertNotNull(s.loadOrMigrateVault())
        assertNull(s.resolveStartupSecret { null })
        assertEquals(before, repo.getAll())
        assertNull(s.resolveStartupSecret { s.unlockWithPassword(it, "wrong".toCharArray()) })
        assertEquals(before, repo.getAll())
        assertEquals(secret, s.resolveStartupSecret { s.unlockWithPassword(it, "current".toCharArray()) })
        val backups = orphanBackups()
        fun backup(key: String) = backups.entries.single { it.key.endsWith("_" + key) }.value
        assertEquals(FAKE_SSH_PUB, backup(MasterPasswordService.K_SSH_PUBLICKEY))
        assertEquals(legacy, MasterPasswordCrypto.decryptWithMainPassword(
            "old".toCharArray(), backup(MasterPasswordService.K_KDF_SALT), backup(MasterPasswordService.K_PASSWORD_ENC)
        ))
        assertNull(repo.get(MasterPasswordService.K_SSH_PUBLICKEY))
    }

    private fun orphanBackups(): Map<String, String> =
        repo.getAll().filterKeys { it.startsWith(MasterPasswordService.K_ORPHANED_PREFIX) }

    @Test
    fun `legacy unencrypted database missing salt without encrypted keys backfills salt once`() {
        val s = service()
        repo.put(MasterPasswordService.K_PLAIN_PASSWORD, "legacy0123456789")
        assertNull(repo.get(MasterPasswordService.K_PLAIN_SALT))

        val resolved = assertNotNull(s.resolveStartupSecret { error("Unexpected unlock prompt for unencrypted legacy DB") })
        assertEquals("legacy0123456789", resolved.password)
        assertEquals(12, resolved.salt.length)
        assertEquals(resolved.salt, repo.get(MasterPasswordService.K_PLAIN_SALT))
    }

    // ---- Review #26：SSH Agent 签名可重复性校验 ----

    @Test
    @DisplayName("主密码-不同服务同时完成签名时两个新增槽位和默认项都保留")
    fun testConcurrentSlotCommits() {
        val s = service()
        s.enable("pw".toCharArray())
        val barrier = CyclicBarrier(2)
        fun add(label: String, default: Boolean): KeySlotRecord {
            val signer = FakeSshAgentSigner()
            signer.onSignAttempt = { step, _ ->
                if (step == 2) barrier.await(5, TimeUnit.SECONDS)
            }
            val other = MasterPasswordService(
                repo = UnsafeSettingRepository(db),
                secretProvider = { secret },
                sshSignerFactory = { signer },
            )
            return other.addSshAgentSlot(FAKE_SSH_PUB, label, default, commitGate = SlotOperationGate())
        }
        Executors.newFixedThreadPool(2).use { pool ->
            val first = pool.submit<KeySlotRecord> { add("first", true) }
            val second = pool.submit<KeySlotRecord> { add("second", false) }
            val a = first.get(10, TimeUnit.SECONDS)
            val b = second.get(10, TimeUnit.SECONDS)
            val saved = assertNotNull(MasterPasswordService.forDatabase(db).loadOrMigrateVault())
            assertEquals(a.id, saved.defaultUnlockSlotId)
            assertEquals(setOf(a.id, b.id), saved.slots.filter { it.type == KeySlotTypes.SSH_AGENT }.map { it.id }.toSet())
            assertEquals(secret, s.unlockWithPassword(saved, "pw".toCharArray()))
        }
    }

    @Test
    fun `cancel arriving after the last cancellation check still prevents the slot from being saved`() {
        val signer = FakeSshAgentSigner()
        val s = service(signer = signer)
        s.enable("pw".toCharArray())
        val beforeVault = repo.get(MasterPasswordService.K_SLOTS_V1)
        val gate = SlotOperationGate()
        // isCancelled 始终返回 false 模拟「检查已通过」，取消恰好落在检查与写库之间
        signer.onSignAttempt = { idx, _ -> if (idx == 2) assertTrue(gate.cancel()) }

        assertFailsWith<SshAgentCancelledException> {
            s.addSshAgentSlot(FAKE_SSH_PUB, label = "late-cancel", setAsDefault = true, isCancelled = { false }, commitGate = gate)
        }
        assertEquals(beforeVault, repo.get(MasterPasswordService.K_SLOTS_V1))
        assertNull(s.getDefaultUnlockSlotId())
    }

    @Test
    fun `cancel after commit has begun is rejected so the ui reports the real result`() {
        val s = service()
        s.enable("pw".toCharArray())
        val gate = SlotOperationGate()

        val slot = s.addSshAgentSlot(FAKE_SSH_PUB, label = "committed", commitGate = gate)

        assertFalse(gate.cancel())
        assertFalse(gate.isCancelled())
        assertTrue(s.listSlots().any { it.id == slot.id })
    }

    @Test
    fun `adding a slot re-reads the vault before saving and keeps changes made during the hardware interaction`() {
        val signer = FakeSshAgentSigner()
        val s = service(signer = signer)
        s.enable("pw".toCharArray())
        val first = s.addSshAgentSlot(FAKE_SSH_PUB, label = "first")

        // 交互期间另一操作删除了 first：写回时不得用旧快照把 first 复活
        var removedDuringSign = false
        signer.onSignAttempt = { _, _ ->
            if (!removedDuringSign) {
                removedDuringSign = true
                assertTrue(s.removeSlot(first.id))
            }
        }
        val second = s.addSshAgentSlot(FAKE_SSH_PUB, label = "second")

        val ids = s.listSlots().map { it.id }
        assertFalse(first.id in ids)
        assertTrue(second.id in ids)
    }

    @Test
    fun `ssh-agent slot verifies repeatability twice on creation and rejects non-deterministic signers`() {
        val deterministicSigner = FakeSshAgentSigner(deterministic = true)
        val sDet = service(signer = deterministicSigner)
        sDet.enable("pw".toCharArray())

        val slot = sDet.addSshAgentSlot(FAKE_SSH_PUB, label = "Ed25519 Agent", setAsDefault = true)
        assertEquals(2, deterministicSigner.signCalls)
        assertEquals(secret, sDet.unlockWithSlot(slot))

        val nonDeterministicSigner = FakeSshAgentSigner(deterministic = false)
        val sNonDet = service(signer = nonDeterministicSigner)
        sNonDet.enable("pw".toCharArray())
        val beforeVault = repo.get(MasterPasswordService.K_SLOTS_V1)

        assertFailsWith<NonDeterministicSshSignatureException> {
            sNonDet.addSshAgentSlot(FAKE_SSH_PUB, label = "Non-deterministic Key")
        }
        assertEquals(2, nonDeterministicSigner.signCalls)
        assertEquals(beforeVault, repo.get(MasterPasswordService.K_SLOTS_V1))
        assertFalse(sNonDet.enableSshKey(FAKE_SSH_PUB))
        assertEquals(beforeVault, repo.get(MasterPasswordService.K_SLOTS_V1))
    }

    // ---- Review 5 项：UV 校验、跨步取消、未知 JSON 保真与 SSH Agent 取消 ----

    @Test
    fun `fido2 slot provider rejects missing UV during enroll and unlock`() {
        val provider = FakeFido2Provider(Fido2Source.EXTERNAL_USB, forceUserVerified = false)
        val s = service(fido2Providers = listOf(provider))
        s.enable("pw".toCharArray())
        val beforeVault = repo.get(MasterPasswordService.K_SLOTS_V1)

        // 添加要求 UV 的槽位时，若 HMAC 未返回 userVerified=true 则拒绝且不落盘
        assertFailsWith<Fido2Exception.OperationFailed> {
            s.addFido2HmacSlot(
                source = Fido2Source.EXTERNAL_USB,
                label = "UV Key",
                requireUserVerification = true,
                setAsDefault = true,
            )
        }
        assertEquals(beforeVault, repo.get(MasterPasswordService.K_SLOTS_V1))
        assertNull(s.getDefaultUnlockSlotId())

        // 先以正常 UV=true 创建槽位，再模拟解锁时认证器仅 UP 返回 userVerified=false
        provider.forceUserVerified = true
        val slot = s.addFido2HmacSlot(
            source = Fido2Source.EXTERNAL_USB,
            label = "UV Key",
            requireUserVerification = true,
            setAsDefault = true,
        )
        provider.forceUserVerified = false
        val unlockResult = s.testSlotDetailed(slot.id)
        assertTrue(unlockResult is SlotUnlockResult.Failed && !unlockResult.cancelled)
    }

    @Test
    fun `cancelling addFido2HmacSlot during step1, between steps, step2, or pre-save leaves vault unchanged`() {
        val provider = FakeFido2Provider(Fido2Source.EXTERNAL_USB)
        val s = service(fido2Providers = listOf(provider))
        s.enable("pw".toCharArray())
        val existingSsh = s.addSshAgentSlot(FAKE_SSH_PUB, label = "Keep Default", setAsDefault = true)
        val initialVaultJson = repo.get(MasterPasswordService.K_SLOTS_V1)

        // 1) 在 step1 触发取消（即使底层 provider 没有立刻抛 Cancelled 而返回凭据），不能继续 step2 或写库
        var cancelDuringStep1: (() -> Unit)? = null
        provider.onEnrollStart = { cancelDuringStep1?.invoke() }
        assertFailsWith<Fido2Exception.Cancelled> {
            s.addFido2HmacSlot(
                source = Fido2Source.EXTERNAL_USB,
                label = "Cancelled-1",
                setAsDefault = true,
                onCancelReady = { cancelDuringStep1 = it },
            )
        }
        assertEquals(initialVaultJson, repo.get(MasterPasswordService.K_SLOTS_V1))
        assertEquals(existingSsh.id, s.getDefaultUnlockSlotId())

        // 2) 在 step2 触发取消（即使底层 provider 返回 HMAC 秘密），绝不能落盘或篡改默认槽位
        var cancelDuringStep2: (() -> Unit)? = null
        provider.onEnrollStart = null
        provider.onEvaluateStart = { cancelDuringStep2?.invoke() }
        assertFailsWith<Fido2Exception.Cancelled> {
            s.addFido2HmacSlot(
                source = Fido2Source.EXTERNAL_USB,
                label = "Cancelled-2a",
                setAsDefault = true,
                onCancelReady = { cancelDuringStep2 = it },
            )
        }
        assertEquals(initialVaultJson, repo.get(MasterPasswordService.K_SLOTS_V1))
        assertEquals(existingSsh.id, s.getDefaultUnlockSlotId())

        // 3) 在 step1 返回后、step2 返回的途中（pre-save）外部 isCancelled 置位，即使 step2 返回成功也不落盘
        var cancelAfterStep2 = false
        provider.onEnrollStart = null
        provider.onEvaluateStart = { cancelAfterStep2 = true }
        assertFailsWith<Fido2Exception.Cancelled> {
            s.addFido2HmacSlot(
                source = Fido2Source.EXTERNAL_USB,
                label = "Cancelled-2b",
                setAsDefault = true,
                isCancelled = { cancelAfterStep2 },
            )
        }
        assertEquals(initialVaultJson, repo.get(MasterPasswordService.K_SLOTS_V1))
        assertEquals(existingSsh.id, s.getDefaultUnlockSlotId())
    }

    @Test
    fun `vault preserves unknown top-level, slot-level, and non-string params JSON fields losslessly`() {
        val s = service()
        s.enable("old-pw".toCharArray())
        val baseJson = assertNotNull(repo.get(MasterPasswordService.K_SLOTS_V1))
        val futureVaultJson = """
            {
              "version": 1,
              "defaultUnlockSlotId": "future-1",
              "vaultFutureMeta": { "minAppVersion": 30, "flags": ["sync", "audit"] },
              "slots": [
                ${baseJson.substringAfter("\"slots\":[").substringBeforeLast("]").trim().trim(',')},
                {
                  "id": "future-1",
                  "type": "piv-ecdh",
                  "label": "Future Hardware",
                  "createdAt": 1700000000000,
                  "platform": null,
                  "machineId": null,
                  "wrappedSecret": "cipher-v99",
                  "params": {
                    "slot": "9d",
                    "nestedParam": { "algo": "p384", "pinRetry": 3 }
                  },
                  "futureData": { "nested": [1, 2, true], "note": "keep-me" },
                  "futureFlag": true
                }
              ]
            }
        """.trimIndent()
        repo.put(MasterPasswordService.K_SLOTS_V1, futureVaultJson)

        // 修改主密码、新增 SSH 槽位后，未知字段应完整保留
        assertTrue(s.changeMainPassword("old-pw".toCharArray(), "new-pw".toCharArray()))
        val sshSlot = s.addSshAgentSlot(FAKE_SSH_PUB, label = "Agent", setAsDefault = false)
        assertTrue(s.removeSlot(sshSlot.id))

        val savedRaw = assertNotNull(repo.get(MasterPasswordService.K_SLOTS_V1))
        val root = Json.parseToJsonElement(savedRaw).jsonObject
        val vaultFutureMeta = assertNotNull(root["vaultFutureMeta"]?.jsonObject)
        assertEquals("30", vaultFutureMeta["minAppVersion"]?.jsonPrimitive?.content)
        assertEquals("future-1", root["defaultUnlockSlotId"]?.jsonPrimitive?.content)

        val futureSlotObj = root["slots"]!!.jsonArray
            .first { it.jsonObject["id"]?.jsonPrimitive?.content == "future-1" }
            .jsonObject
        assertEquals("cipher-v99", futureSlotObj["wrappedSecret"]?.jsonPrimitive?.content)
        assertEquals("keep-me", futureSlotObj["futureData"]?.jsonObject?.get("note")?.jsonPrimitive?.content)
        assertEquals("true", futureSlotObj["futureFlag"]?.jsonPrimitive?.content)
        assertEquals(
            "p384",
            futureSlotObj["params"]?.jsonObject?.get("nestedParam")?.jsonObject?.get("algo")?.jsonPrimitive?.content,
        )
        assertEquals("9d", futureSlotObj["params"]?.jsonObject?.get("slot")?.jsonPrimitive?.content)
        assertEquals(secret, s.verify("new-pw".toCharArray()))
    }

    @Test
    fun `ssh-agent test, unlock, and add support cancellation callbacks without mutating vault`() {
        val signer = FakeSshAgentSigner()
        val s = service(signer = signer)
        s.enable("pw".toCharArray())
        val sshSlot = s.addSshAgentSlot(FAKE_SSH_PUB, label = "Agent", setAsDefault = true)

        // 测试/解锁期间触发取消回调 -> 通知 signer 取消并 返回 cancelled=true
        var testCancelFn: (() -> Unit)? = null
        signer.onSignAttempt = { _, cancelFn -> cancelFn() }
        val testRes = s.testSlotDetailed(
            slotId = sshSlot.id,
            onCancelReady = { testCancelFn = it },
        )
        assertTrue(testRes is SlotUnlockResult.Failed && testRes.cancelled)
        assertNotNull(testCancelFn)
        assertTrue(signer.cancelInvocations >= 1)

        // 添加 SSH 槽位在第二次签名途中取消 -> 抛出 SshAgentCancelledException，绝不落盘
        s.removeSlot(sshSlot.id)
        val beforeVault = repo.get(MasterPasswordService.K_SLOTS_V1)
        signer.onSignAttempt = { callIndex, cancelFn ->
            if (callIndex == 4) cancelFn() // 1..2 create above + 3 test above + 4 second call of add below
        }
        assertFailsWith<SshAgentCancelledException> {
            s.addSshAgentSlot(
                publicKeyText = FAKE_SSH_PUB,
                label = "Cancelled SSH",
                setAsDefault = true,
                onCancelReady = { },
            )
        }
        assertEquals(beforeVault, repo.get(MasterPasswordService.K_SLOTS_V1))
    }

    companion object {
        private val FAKE_SSH_PUB =
            "ssh-ed25519 " + java.util.Base64.getEncoder().encodeToString(
                "mock-ed25519-blob-for-unit-test".toByteArray(),
            ) + " fake@termora"
    }
}
