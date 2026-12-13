package app.termora.masterpassword

import app.termora.I18n
import app.termora.database.DatabaseManager
import app.termora.database.DatabaseSecret
import app.termora.fido2.Fido2Exception
import app.termora.fido2.Fido2Service
import app.termora.fido2.Fido2Source
import org.apache.commons.codec.digest.DigestUtils
import org.apache.commons.lang3.RandomUtils
import org.apache.commons.lang3.StringUtils
import org.jetbrains.exposed.v1.jdbc.Database
import org.slf4j.LoggerFactory
import java.awt.Window
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 主密码机制的编排层：管理多槽位保管库（[K_SLOTS_V1]）、旧版 v0 存储迁移、
 * 启动期与恢复期密钥解析，以及各 [KeySlotProvider] 的封装/解封调度。
 *
 * 通过构造函数显式注入 [repo] 与 [secretProvider]，启动流程与设置页、单元测试复用同一实现，
 * 避免依赖全局可变状态。
 */
class MasterPasswordService(
    private val repo: UnsafeSettingRepository,
    private val secretProvider: () -> DbSecret = {
        throw IllegalStateException("Current DbSecret is not available in this context")
    },
    private val fido2ServiceProvider: () -> Fido2Service = { Fido2Service.getInstance() },
    private val sshSignerFactory: () -> SshAgentSigner = { SshAgentSigner() },
    private val platformSupplier: () -> String = MachineIdentity::currentPlatform,
    private val machineIdSupplier: () -> String = MachineIdentity::currentMachineId,
) {

    private fun passwordProvider() = PasswordSlotProvider()
    private fun sshProvider() = SshAgentSlotProvider(signerFactory = sshSignerFactory)
    private fun fido2Provider() = Fido2HmacSlotProvider(
        fido2ServiceProvider = fido2ServiceProvider,
        platformSupplier = platformSupplier,
        machineIdSupplier = machineIdSupplier,
    )

    // ---- 启动期解析与保管库加载 / 迁移 ----

    /**
     * 启动阶段单一快照解析数据库根密钥：
     *
     * 1. 若存在任何加密保管库（[K_SLOTS_V1] 或旧版 [K_PASSWORD_ENC]），优先加载/迁移并调用 [unlockPrompt] 解锁；
     *    只有解锁成功后，才原子清理主密码开关中断残留的明文键，防止缺失 salt 时误生成新 salt。
     * 2. 若无加密保管库且存在明文 [K_PLAIN_PASSWORD]，恢复明文并在确实缺少 [K_PLAIN_SALT]（真正的旧版无盐库）时补写。
     * 3. 首次启动则单事务原子写入新的明文 password 与 salt。
     */
    fun resolveStartupSecret(unlockPrompt: (MasterPasswordVault) -> DbSecret?): DbSecret? {
        val (snapshot, vault) = synchronized(vaultLock) {
            val all = repo.getAll()
            val loaded = loadOrMigrateVaultFromSnapshot(all) ?: return resolvePlainSecret(all)
            all to loaded
        }
        // 不持锁等待解锁。用户取消时，旧版仍能按原键名读取自己的密文。
        val unlocked = unlockPrompt(vault) ?: return null
        val plain = snapshot.filterKeys { it == K_PLAIN_PASSWORD || it == K_PLAIN_SALT }
        val legacy = if (K_SLOTS_V1 in snapshot) snapshot.filterKeys { it in LEGACY_KEYS } else emptyMap()
        if (plain.isNotEmpty() || legacy.isNotEmpty()) {
            synchronized(vaultLock) {
                val current = repo.getAll()
                val keys = LEGACY_KEYS + K_PLAIN_PASSWORD + K_PLAIN_SALT
                // 解锁期间若密钥已变化，不能按旧快照删除或备份新值。
                if (current[K_SLOTS_V1] != null && keys.all { current[it] == (legacy[it] ?: plain[it]) }) {
                    val matches = (plain[K_PLAIN_PASSWORD] ?: unlocked.password) == unlocked.password &&
                            (plain[K_PLAIN_SALT] ?: unlocked.salt) == unlocked.salt
                    val backup = if (matches) legacy else legacy + plain
                    archiveSecrets(backup, legacy.keys + plain.keys)
                }
            }
        }
        return unlocked
    }

    private fun resolvePlainSecret(snapshot: Map<String, String>): DbSecret {
        val plainPassword = snapshot[K_PLAIN_PASSWORD]
        val plainSalt = snapshot[K_PLAIN_SALT]
        if (plainPassword != null) {
            if (!plainSalt.isNullOrEmpty()) {
                return DbSecret(plainPassword, plainSalt)
            }
            val generatedSalt = generatePlainSalt()
            repo.updateAtomically(puts = mapOf(K_PLAIN_SALT to generatedSalt))
            return DbSecret(plainPassword, generatedSalt)
        }

        val generatedPassword = generatePlainPassword()
        val generatedSalt = generatePlainSalt()
        repo.updateAtomically(
            puts = mapOf(
                K_PLAIN_PASSWORD to generatedPassword,
                K_PLAIN_SALT to generatedSalt,
            ),
        )
        return DbSecret(generatedPassword, generatedSalt)
    }

    /** 主密码是否已启用：存在 V1 多槽位保管库或旧版密码密文即视为启用。 */
    fun isEnabled(): Boolean {
        val all = repo.getAll()
        return all.containsKey(K_SLOTS_V1) || all.containsKey(K_PASSWORD_ENC)
    }

    /**
     * 读取多槽位保管库；若命中旧版 v0 键值（[K_PASSWORD_ENC] 等）则在单事务内原子迁移到 [K_SLOTS_V1]
     * 并清理旧键。未启用主密码时返回 null。
     */
    fun loadOrMigrateVault(): MasterPasswordVault? = synchronized(vaultLock) {
        loadOrMigrateVaultFromSnapshot(repo.getAll())
    }

    private fun loadOrMigrateVaultFromSnapshot(all: Map<String, String>): MasterPasswordVault? {
        val rawV1 = all[K_SLOTS_V1]
        if (rawV1 != null) {
            return VaultJson.decodeFromString(MasterPasswordVault.serializer(), rawV1)
        }

        val legacyEnc = all[K_PASSWORD_ENC] ?: return null
        val legacyKdfSalt = all[K_KDF_SALT]
        if (legacyKdfSalt == null) {
            // 异常半残状态仍返回空槽位保管库，防止意外跳过启动解锁
            return MasterPasswordVault(version = MasterPasswordVault.CURRENT_VERSION, slots = emptyList())
        }

        val pwdSlot = passwordProvider().fromLegacy(legacyKdfSalt, legacyEnc)
        val slots = mutableListOf(pwdSlot)
        var defaultSlotId: String? = null

        val legacySshEnc = all[K_SSH_AES_ENC]
        val legacySshPub = all[K_SSH_PUBLICKEY]
        val legacySshChallenge = all[K_SSH_CHALLENGE]
        if (!legacySshEnc.isNullOrBlank() && !legacySshPub.isNullOrBlank() && !legacySshChallenge.isNullOrBlank()) {
            val sshSlot = sshProvider().fromLegacy(legacySshPub, legacySshChallenge, legacySshEnc)
            slots.add(sshSlot)
            defaultSlotId = sshSlot.id
        }

        val migrated = MasterPasswordVault(
            version = MasterPasswordVault.CURRENT_VERSION,
            defaultUnlockSlotId = defaultSlotId,
            slots = slots,
        )
        val encoded = VaultJson.encodeToString(MasterPasswordVault.serializer(), migrated)
        repo.updateAtomically(
            puts = mapOf(K_SLOTS_V1 to encoded),
            removes = LEGACY_KEYS,
        )
        return migrated
    }

    // ---- 主密码生命周期 ----

    /**
     * 开启主密码：用 [mainPassword] 封装当前内存中的 [DbSecret]，创建 V1 保管库并原子删除明文键。
     */
    fun enable(mainPassword: CharArray) {
        val secret = secretProvider()
        val pwdSlot = passwordProvider().wrap(secret, PasswordSlotProvider.CreateInput(mainPassword))
        val vault = MasterPasswordVault(
            version = MasterPasswordVault.CURRENT_VERSION,
            defaultUnlockSlotId = null,
            slots = listOf(pwdSlot),
        )
        synchronized(vaultLock) {
            check(!isEnabled()) { "Master password is already enabled" }
            saveVault(vault, extraRemoves = listOf(K_PLAIN_PASSWORD, K_PLAIN_SALT) + LEGACY_KEYS)
        }
    }

    /**
     * 修改主密码：验证 [currentPassword] 后仅重加密密码槽位，已绑定的硬件密钥 / SSH 槽位与默认项保持不变。
     */
    fun changeMainPassword(currentPassword: CharArray, newPassword: CharArray): Boolean = synchronized(vaultLock) {
        val vault = loadOrMigrateVault() ?: return false
        val secret = unlockWithPassword(vault, currentPassword) ?: return false
        val newPwdSlot = passwordProvider().wrap(secret, PasswordSlotProvider.CreateInput(newPassword))
        val updatedSlots = listOf(newPwdSlot) + vault.slots.filter { it.type != KeySlotTypes.PASSWORD }
        saveVault(vault.copy(slots = updatedSlots))
        return true
    }

    /**
     * 关闭主密码：校验 [mainPassword]，成功则单事务写回明文 password/salt 并清空全部保管库与旧版密文键。
     */
    fun disable(mainPassword: CharArray): Boolean = synchronized(vaultLock) {
        val vault = loadOrMigrateVault() ?: return false
        val secret = unlockWithPassword(vault, mainPassword) ?: return false
        repo.updateAtomically(
            puts = mapOf(
                K_PLAIN_PASSWORD to secret.password,
                K_PLAIN_SALT to secret.salt,
            ),
            removes = listOf(K_SLOTS_V1) + LEGACY_KEYS,
        )
        return true
    }

    /** 校验 [mainPassword] 是否正确；正确则返回解密出的 [DbSecret]，否则 null。 */
    fun verify(mainPassword: CharArray): DbSecret? = loadMainPasswordEncryptedSecret(mainPassword)

    // ---- 多槽位管理 ----

    fun listSlots(): List<KeySlotRecord> = loadOrMigrateVault()?.slots.orEmpty()

    fun getDefaultUnlockSlotId(): String? = loadOrMigrateVault()?.defaultUnlockSlotId

    fun setDefaultUnlockSlot(slotId: String?) = synchronized(vaultLock) {
        val vault = loadOrMigrateVault() ?: throw IllegalStateException("Master password is not enabled")
        if (slotId != null) {
            require(vault.slots.any { it.id == slotId && it.type != KeySlotTypes.PASSWORD }) {
                "Default unlock slot must be an existing non-password slot: $slotId"
            }
        }
        saveVault(vault.copy(defaultUnlockSlotId = slotId))
    }

    fun addSshAgentSlot(
        publicKeyText: String,
        label: String = "",
        setAsDefault: Boolean = false,
        onCancelReady: ((() -> Unit) -> Unit)? = null,
        isCancelled: () -> Boolean = { false },
        commitGate: SlotOperationGate? = null,
    ): KeySlotRecord {
        loadOrMigrateVault() ?: throw IllegalStateException("ssh-agent requires main-password enabled")
        val secret = secretProvider()
        val cancelScope = CancellationScope(isCancelled, onCancelReady)
        if (cancelScope.isCancelled()) {
            throw SshAgentCancelledException()
        }
        val slot = sshProvider().wrap(
            secret,
            SshAgentSlotProvider.CreateInput(
                publicKeyText = publicKeyText,
                label = label,
                onCancelReady = cancelScope.stepOnCancelReady,
                isCancelled = cancelScope.isCancelled,
            ),
        )
        if (cancelScope.isCancelled() || commitGate?.tryBeginCommit() == false) {
            throw SshAgentCancelledException()
        }
        appendSlot(slot, setAsDefault)
        return slot
    }

    fun addFido2HmacSlot(
        source: Fido2Source,
        label: String = "",
        requireUserVerification: Boolean = false,
        setAsDefault: Boolean = false,
        owner: Window? = null,
        onStatus: ((String) -> Unit)? = null,
        onCancelReady: ((() -> Unit) -> Unit)? = null,
        isCancelled: () -> Boolean = { false },
        commitGate: SlotOperationGate? = null,
    ): KeySlotRecord {
        loadOrMigrateVault() ?: throw IllegalStateException("FIDO2 requires main-password enabled")
        val secret = secretProvider()
        val cancelScope = CancellationScope(isCancelled, onCancelReady)
        if (cancelScope.isCancelled()) {
            throw Fido2Exception.Cancelled()
        }
        val slot = fido2Provider().wrap(
            secret,
            Fido2HmacSlotProvider.CreateInput(
                source = source,
                label = label,
                requireUserVerification = requireUserVerification,
                owner = owner,
                onStatus = onStatus,
                onCancelReady = cancelScope.stepOnCancelReady,
                isCancelled = cancelScope.isCancelled,
            ),
        )
        if (cancelScope.isCancelled() || commitGate?.tryBeginCommit() == false) {
            throw Fido2Exception.Cancelled()
        }
        appendSlot(slot, setAsDefault)
        return slot
    }

    /**
     * 写库前重新读取最新保管库再追加：硬件/Agent 交互可能耗时数分钟，
     * 不得用交互开始前的旧快照整体写回而覆盖期间的其他变更。
     */
    private fun appendSlot(slot: KeySlotRecord, setAsDefault: Boolean) = synchronized(vaultLock) {
        val latest = loadOrMigrateVault() ?: throw IllegalStateException("Master password is not enabled")
        val nextDefault = if (setAsDefault) slot.id else latest.defaultUnlockSlotId
        saveVault(latest.copy(defaultUnlockSlotId = nextDefault, slots = latest.slots + slot))
    }

    fun removeSlot(slotId: String): Boolean = synchronized(vaultLock) {
        val vault = loadOrMigrateVault() ?: return false
        val target = vault.slots.firstOrNull { it.id == slotId } ?: return false
        if (target.type == KeySlotTypes.PASSWORD) {
            return false
        }
        val remaining = vault.slots.filterNot { it.id == slotId }
        val nextDefault = if (vault.defaultUnlockSlotId == slotId) null else vault.defaultUnlockSlotId
        saveVault(vault.copy(defaultUnlockSlotId = nextDefault, slots = remaining))
        return true
    }

    fun availabilityFor(slot: KeySlotRecord): SlotAvailability {
        return when (slot.type) {
            KeySlotTypes.PASSWORD -> passwordProvider().availability(slot)
            KeySlotTypes.SSH_AGENT -> sshProvider().availability(slot)
            KeySlotTypes.FIDO2_HMAC -> fido2Provider().availability(slot)
            else -> SlotAvailability(
                available = false,
                autoAttemptAllowed = false,
                reason = I18n.getString("termora.masterpassword.slot.unknown-type", slot.type),
            )
        }
    }

    fun testSlot(
        slotId: String,
        owner: Window? = null,
        onStatus: ((String) -> Unit)? = null,
        onCancelReady: ((() -> Unit) -> Unit)? = null,
        isCancelled: () -> Boolean = { false },
    ): Boolean = testSlotDetailed(slotId, owner, onStatus, onCancelReady, isCancelled) is SlotUnlockResult.Success

    fun testSlotDetailed(
        slotId: String,
        owner: Window? = null,
        onStatus: ((String) -> Unit)? = null,
        onCancelReady: ((() -> Unit) -> Unit)? = null,
        isCancelled: () -> Boolean = { false },
    ): SlotUnlockResult {
        val vault = loadOrMigrateVault()
            ?: return SlotUnlockResult.Failed("Master password is not enabled")
        val slot = vault.slots.firstOrNull { it.id == slotId }
            ?: return SlotUnlockResult.Failed("Slot not found")
        val result = unlockWithSlotDetailed(slot, owner, onStatus, onCancelReady, isCancelled)
        if (result is SlotUnlockResult.Success) {
            val expected = runCatching { secretProvider() }.getOrNull()
            if (expected != null && result.secret != expected) {
                return SlotUnlockResult.Failed(I18n.getString("termora.masterpassword.unlock.slot-failed"))
            }
        }
        return result
    }

    // ---- 解锁入口（零 DB 重入，供启动解锁弹窗使用）----

    fun unlockWithPassword(vault: MasterPasswordVault, mainPassword: CharArray): DbSecret? {
        val provider = passwordProvider()
        for (slot in vault.slots) {
            if (slot.type == KeySlotTypes.PASSWORD) {
                val secret = provider.unwrap(slot, PasswordSlotProvider.UnlockContext(mainPassword))
                if (secret != null) return secret
            }
        }
        return null
    }

    fun unlockWithSlot(
        slot: KeySlotRecord,
        owner: Window? = null,
        onStatus: ((String) -> Unit)? = null,
        onCancelReady: ((() -> Unit) -> Unit)? = null,
        isCancelled: () -> Boolean = { false },
    ): DbSecret? {
        return (unlockWithSlotDetailed(slot, owner, onStatus, onCancelReady, isCancelled) as? SlotUnlockResult.Success)?.secret
    }

    fun unlockWithSlotDetailed(
        slot: KeySlotRecord,
        owner: Window? = null,
        onStatus: ((String) -> Unit)? = null,
        onCancelReady: ((() -> Unit) -> Unit)? = null,
        isCancelled: () -> Boolean = { false },
    ): SlotUnlockResult {
        val avail = availabilityFor(slot)
        if (!avail.available) {
            return SlotUnlockResult.Failed(avail.reason ?: I18n.getString("termora.masterpassword.unlock.slot-failed"))
        }
        val cancelScope = CancellationScope(isCancelled, onCancelReady)
        return when (slot.type) {
            KeySlotTypes.SSH_AGENT -> sshProvider().unwrapDetailed(
                slot,
                SshAgentSlotProvider.UnlockContext(
                    onCancelReady = cancelScope.stepOnCancelReady,
                    isCancelled = cancelScope.isCancelled,
                ),
            )
            KeySlotTypes.FIDO2_HMAC -> fido2Provider().unwrapDetailed(
                slot,
                Fido2HmacSlotProvider.UnlockContext(
                    owner = owner,
                    onStatus = onStatus,
                    onCancelReady = cancelScope.stepOnCancelReady,
                    isCancelled = cancelScope.isCancelled,
                ),
            )
            else -> SlotUnlockResult.Failed(I18n.getString("termora.masterpassword.slot.unknown-type", slot.type))
        }
    }

    /**
     * 跨多步交互操作（如 FIDO2 注册 + 计算、SSH 两次确定性签名）的共享取消协调器：
     * 任一步骤触发取消回调，均会锁定 [opCancelled] 标志，阻止后续步骤与写库落地。
     */
    private class CancellationScope(
        private val externalIsCancelled: () -> Boolean,
        private val upstreamOnCancelReady: ((() -> Unit) -> Unit)?,
    ) {
        private val opCancelled = AtomicBoolean(false)

        val isCancelled: () -> Boolean = { opCancelled.get() || externalIsCancelled() }

        val stepOnCancelReady: ((() -> Unit) -> Unit) = { stepCancel ->
            val wrapped: () -> Unit = {
                opCancelled.set(true)
                runCatching { stepCancel() }
            }
            if (isCancelled()) {
                wrapped()
            } else {
                upstreamOnCancelReady?.invoke(wrapped)
                if (isCancelled()) {
                    wrapped()
                }
            }
        }
    }

    // ---- 便捷方法 ----

    fun isSshKeyEnabled(): Boolean =
        loadOrMigrateVault()?.slots?.any { it.type == KeySlotTypes.SSH_AGENT } == true

    fun enableSshKey(publicKeyText: String): Boolean {
        require(loadOrMigrateVault() != null) { "ssh-key requires main-password enabled" }
        return try {
            val secret = secretProvider()
            val slot = sshProvider().wrap(secret, SshAgentSlotProvider.CreateInput(publicKeyText))
            synchronized(vaultLock) {
                val vault = loadOrMigrateVault() ?: return false
                val nonSsh = vault.slots.filterNot { it.type == KeySlotTypes.SSH_AGENT }
                saveVault(vault.copy(defaultUnlockSlotId = slot.id, slots = nonSsh + slot))
            }
            true
        } catch (e: Exception) {
            if (log.isWarnEnabled) log.warn("enableSshKey failed (key=${publicKeyText.take(50)}...)", e)
            false
        }
    }

    fun disableSshKey() = synchronized(vaultLock) {
        val vault = loadOrMigrateVault() ?: return@synchronized
        val remaining = vault.slots.filterNot { it.type == KeySlotTypes.SSH_AGENT }
        val nextDefault = if (remaining.any { it.id == vault.defaultUnlockSlotId }) vault.defaultUnlockSlotId else null
        saveVault(vault.copy(defaultUnlockSlotId = nextDefault, slots = remaining))
    }

    fun loadMainPasswordEncryptedSecret(mainPassword: CharArray): DbSecret? {
        val vault = loadOrMigrateVault() ?: return null
        return unlockWithPassword(vault, mainPassword)
    }

    fun loadSshEncryptedSecret(): DbSecret? {
        val vault = loadOrMigrateVault() ?: return null
        val sshSlots = vault.slots.filter { it.type == KeySlotTypes.SSH_AGENT }
        val ordered = if (vault.defaultUnlockSlotId != null) {
            sshSlots.sortedByDescending { it.id == vault.defaultUnlockSlotId }
        } else {
            sshSlots
        }
        for (slot in ordered) {
            val secret = unlockWithSlot(slot)
            if (secret != null) return secret
        }
        return null
    }

    /** 将与当前保管库不一致的根密钥相关键原子搬到 `__DB_ORPHANED_<时间戳>_<原键名>` 备份键，供人工恢复 */
    private fun archiveSecrets(entries: Map<String, String>, removes: Collection<String>) {
        val stamp = System.currentTimeMillis()
        repo.updateAtomically(
            puts = entries.mapKeys { (key, _) -> "$K_ORPHANED_PREFIX${stamp}_$key" },
            removes = removes,
        )
        if (entries.isNotEmpty() && log.isWarnEnabled) {
            log.warn(
                "Database secret entries {} do not belong to the current vault; moved to {}{}_* for manual recovery",
                entries.keys, K_ORPHANED_PREFIX, stamp,
            )
        }
    }

    private fun saveVault(vault: MasterPasswordVault, extraRemoves: Collection<String> = emptyList()) {
        val encoded = VaultJson.encodeToString(MasterPasswordVault.serializer(), vault)
        repo.updateAtomically(
            puts = mapOf(K_SLOTS_V1 to encoded),
            removes = extraRemoves,
        )
    }

    companion object {
        private val log = LoggerFactory.getLogger(MasterPasswordService::class.java)
        // 启动与各设置页会创建不同的 service / repo 实例，共享同一个应用保管库。
        // 锁覆盖读取、修改和原子写回，不覆盖硬件交互或解锁弹窗。
        private val vaultLock = Any()

        // ---- storage key 常量（集中定义）----
        const val K_PLAIN_PASSWORD = "__DB_PASSWORD"
        const val K_PLAIN_SALT = "__DB_SALT"
        const val K_KDF_SALT = "__DB_KDF_SALT"
        const val K_PASSWORD_ENC = "__DB_PASSWORD_ENC"
        const val K_ORPHANED_PREFIX = "__DB_ORPHANED_"
        const val K_SSH_AES_ENC = "__DB_SSH_AES_ENC"
        const val K_SSH_PUBLICKEY = "__DB_SSH_PUBLICKEY"
        const val K_SSH_CHALLENGE = "__DB_SSH_CHALLENGE"
        const val K_SLOTS_V1 = "__DB_MASTER_SLOTS_V1"

        private val LEGACY_KEYS = listOf(
            K_KDF_SALT,
            K_PASSWORD_ENC,
            K_SSH_AES_ENC,
            K_SSH_PUBLICKEY,
            K_SSH_CHALLENGE,
        )

        /** 启动解锁专用工厂：只注入 [Database]，绝不访问 `DatabaseManager.getInstance()`。 */
        fun forDatabase(database: Database): MasterPasswordService =
            MasterPasswordService(repo = UnsafeSettingRepository(database))

        /** 主界面 / 设置页工厂：绑定生产数据库与内存中的当前 [DatabaseSecret]。 */
        fun forApp(): MasterPasswordService = MasterPasswordService(
            repo = UnsafeSettingRepository(DatabaseManager.getInstance().database),
            secretProvider = {
                val ds = DatabaseSecret.getInstance()
                DbSecret(ds.password, ds.salt)
            },
        )

        private fun generatePlainPassword(): String =
            StringUtils.substring(DigestUtils.sha256Hex(RandomUtils.secureStrong().randomBytes(128)), 0, 16)

        private fun generatePlainSalt(): String =
            StringUtils.substring(DigestUtils.sha256Hex(RandomUtils.secureStrong().randomBytes(128)), 0, 12)
    }
}
