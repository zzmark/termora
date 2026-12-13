package app.termora.masterpassword

import app.termora.AES.decodeBase64
import app.termora.AES.encodeBase64String
import app.termora.I18n
import app.termora.fido2.Fido2Exception
import app.termora.fido2.Fido2HmacCredential
import app.termora.fido2.Fido2HmacEnrollRequest
import app.termora.fido2.Fido2HmacSecretRequest
import app.termora.fido2.Fido2Operation
import app.termora.fido2.Fido2Service
import app.termora.fido2.Fido2Source
import app.termora.randomUUID
import app.termora.ssh.sk.SshSkDisplay
import org.slf4j.LoggerFactory
import java.awt.Window
import java.util.Arrays

class NonDeterministicSshSignatureException(message: String) : IllegalStateException(message)

/**
 * 统一的多槽位密钥包装 SPI：各解锁方式只需实现 [wrap] 与 [unwrap] 将同一份 [DbSecret] 封装成 [KeySlotRecord]。
 */
interface KeySlotProvider<CreateInput, UnlockContext> {
    val type: String
    val requiresUserInteraction: Boolean
    fun availability(slot: KeySlotRecord): SlotAvailability
    fun wrap(secret: DbSecret, input: CreateInput): KeySlotRecord
    fun unwrap(slot: KeySlotRecord, context: UnlockContext): DbSecret?
}

/**
 * 口令主密码槽位（PBKDF2WithHmacSHA512 + AES-256-GCM）。
 */
internal class PasswordSlotProvider(
    private val nowProvider: () -> Long = { System.currentTimeMillis() },
    private val idGenerator: () -> String = { randomUUID() },
) : KeySlotProvider<PasswordSlotProvider.CreateInput, PasswordSlotProvider.UnlockContext> {

    data class CreateInput(
        val password: CharArray,
        val label: String = "Master Password",
        val iterations: Int = MasterPasswordCrypto.DEFAULT_PBKDF2_ITERATIONS,
    )

    data class UnlockContext(
        val password: CharArray,
    )

    override val type: String = KeySlotTypes.PASSWORD
    override val requiresUserInteraction: Boolean = true

    override fun availability(slot: KeySlotRecord): SlotAvailability {
        val hasSalt = !slot.params[PARAM_KDF_SALT].isNullOrBlank()
        return if (hasSalt) {
            SlotAvailability(available = true, autoAttemptAllowed = false)
        } else {
            SlotAvailability(available = false, autoAttemptAllowed = false, reason = "Missing KDF salt")
        }
    }

    override fun wrap(secret: DbSecret, input: CreateInput): KeySlotRecord {
        val kdfSalt = MasterPasswordCrypto.newKdfSalt()
        val enc = MasterPasswordCrypto.encryptWithMainPassword(
            mainPassword = input.password,
            kdfSalt = kdfSalt,
            secret = secret,
            iterations = input.iterations,
        )
        return KeySlotRecord(
            id = idGenerator(),
            type = type,
            label = input.label,
            createdAt = nowProvider(),
            wrappedSecret = enc,
            params = mapOf(
                PARAM_KDF to KDF_PBKDF2_SHA512,
                PARAM_ITERATIONS to input.iterations.toString(),
                PARAM_KDF_SALT to kdfSalt,
            ),
        )
    }

    override fun unwrap(slot: KeySlotRecord, context: UnlockContext): DbSecret? {
        val kdf = slot.params[PARAM_KDF]
        if (kdf != null && kdf != KDF_PBKDF2_SHA512) return null
        val kdfSalt = slot.params[PARAM_KDF_SALT]?.takeIf { it.isNotBlank() } ?: return null
        val iterations = slot.params[PARAM_ITERATIONS]?.toIntOrNull()
            ?: MasterPasswordCrypto.DEFAULT_PBKDF2_ITERATIONS
        if (iterations <= 0) return null
        return MasterPasswordCrypto.decryptWithMainPassword(
            mainPassword = context.password,
            kdfSalt = kdfSalt,
            enc = slot.wrappedSecret,
            iterations = iterations,
        )
    }

    fun fromLegacy(kdfSalt: String, wrappedSecret: String): KeySlotRecord {
        return KeySlotRecord(
            id = idGenerator(),
            type = type,
            label = "Master Password",
            createdAt = nowProvider(),
            wrappedSecret = wrappedSecret,
            params = mapOf(
                PARAM_KDF to KDF_PBKDF2_SHA512,
                PARAM_ITERATIONS to MasterPasswordCrypto.DEFAULT_PBKDF2_ITERATIONS.toString(),
                PARAM_KDF_SALT to kdfSalt,
            ),
        )
    }

    companion object {
        const val PARAM_KDF = "kdf"
        const val PARAM_ITERATIONS = "iterations"
        const val PARAM_KDF_SALT = "kdfSalt"
        const val KDF_PBKDF2_SHA512 = "PBKDF2WithHmacSHA512"
    }
}

/**
 * 本地 SSH Agent 签名派生槽位（对随机 challenge 签名并取 SHA-256 包裹 [DbSecret]）。
 */
internal class SshAgentSlotProvider(
    private val signerFactory: () -> SshAgentSigner = { SshAgentSigner() },
    private val nowProvider: () -> Long = { System.currentTimeMillis() },
    private val idGenerator: () -> String = { randomUUID() },
) : KeySlotProvider<SshAgentSlotProvider.CreateInput, SshAgentSlotProvider.UnlockContext> {

    private val log = LoggerFactory.getLogger(SshAgentSlotProvider::class.java)

    data class CreateInput(
        val publicKeyText: String,
        val label: String = "",
        val onCancelReady: ((() -> Unit) -> Unit)? = null,
        val isCancelled: () -> Boolean = { false },
    )

    data class UnlockContext(
        val onCancelReady: ((() -> Unit) -> Unit)? = null,
        val isCancelled: () -> Boolean = { false },
    )

    override val type: String = KeySlotTypes.SSH_AGENT
    override val requiresUserInteraction: Boolean = false

    override fun availability(slot: KeySlotRecord): SlotAvailability {
        val pub = slot.params[PARAM_PUBLIC_KEY]
        val challenge = slot.params[PARAM_CHALLENGE]
        return if (!pub.isNullOrBlank() && !challenge.isNullOrBlank()) {
            SlotAvailability(available = true, autoAttemptAllowed = true)
        } else {
            SlotAvailability(available = false, autoAttemptAllowed = false, reason = "Invalid SSH slot parameters")
        }
    }

    private fun bindCancelHandler(
        isCancelled: () -> Boolean,
        onCancelReady: ((() -> Unit) -> Unit)?,
    ): ((() -> Unit) -> Unit) {
        return { fn ->
            if (isCancelled()) {
                runCatching { fn() }
            } else {
                onCancelReady?.invoke(fn)
                if (isCancelled()) {
                    runCatching { fn() }
                }
            }
        }
    }

    override fun wrap(secret: DbSecret, input: CreateInput): KeySlotRecord {
        val pub = input.publicKeyText.trim()
        require(pub.isNotBlank()) { "Public key must not be blank" }
        // 先校验文本格式合法，避免写入无法解析的槽位
        SshAgentSigner.extractKeyBlob(pub)

        if (input.isCancelled()) {
            throw SshAgentCancelledException()
        }

        val challenge = MasterPasswordCrypto.newKdfSalt()
        val challengeBytes = challenge.decodeBase64()
        val signer = signerFactory()
        val cancelBinder = bindCancelHandler(input.isCancelled, input.onCancelReady)
        val sig1 = signer.sign(pub, challengeBytes, cancelBinder)
        if (input.isCancelled()) {
            throw SshAgentCancelledException()
        }
        val sig2 = signer.sign(pub, challengeBytes, cancelBinder)
        if (input.isCancelled()) {
            throw SshAgentCancelledException()
        }
        if (!sig1.contentEquals(sig2)) {
            throw NonDeterministicSshSignatureException(
                I18n.getString("termora.masterpassword.ssh.non-deterministic"),
            )
        }

        val key1 = MasterPasswordCrypto.deriveSshKey(sig1)
        val key2 = MasterPasswordCrypto.deriveSshKey(sig2)
        val enc = try {
            val cipher = MasterPasswordCrypto.encryptWithKey(key1, secret)
            val roundTrip = MasterPasswordCrypto.decryptWithKey(key2, cipher)
            if (roundTrip != secret) {
                throw NonDeterministicSshSignatureException(
                    I18n.getString("termora.masterpassword.ssh.non-deterministic"),
                )
            }
            cipher
        } finally {
            Arrays.fill(key1, 0.toByte())
            Arrays.fill(key2, 0.toByte())
        }
        val effectiveLabel = input.label.trim().ifBlank { deriveDefaultLabel(pub) }
        return KeySlotRecord(
            id = idGenerator(),
            type = type,
            label = effectiveLabel,
            createdAt = nowProvider(),
            wrappedSecret = enc,
            params = mapOf(
                PARAM_PUBLIC_KEY to pub,
                PARAM_CHALLENGE to challenge,
            ),
        )
    }

    override fun unwrap(slot: KeySlotRecord, context: UnlockContext): DbSecret? {
        return when (val res = unwrapDetailed(slot, context)) {
            is SlotUnlockResult.Success -> res.secret
            is SlotUnlockResult.Failed -> null
        }
    }

    fun unwrapDetailed(slot: KeySlotRecord, context: UnlockContext = UnlockContext()): SlotUnlockResult {
        val challenge = slot.params[PARAM_CHALLENGE]?.takeIf { it.isNotBlank() }
            ?: return SlotUnlockResult.Failed("Missing SSH challenge")
        val publicKeyText = slot.params[PARAM_PUBLIC_KEY]?.takeIf { it.isNotBlank() }
            ?: return SlotUnlockResult.Failed("Missing SSH public key")
        if (context.isCancelled()) {
            return SlotUnlockResult.Failed(
                reason = I18n.getString("termora.masterpassword.unlock.cancelled"),
                cancelled = true,
            )
        }
        return try {
            val cancelBinder = bindCancelHandler(context.isCancelled, context.onCancelReady)
            val sig = signerFactory().sign(publicKeyText, challenge.decodeBase64(), cancelBinder)
            if (context.isCancelled()) {
                return SlotUnlockResult.Failed(
                    reason = I18n.getString("termora.masterpassword.unlock.cancelled"),
                    cancelled = true,
                )
            }
            val key = MasterPasswordCrypto.deriveSshKey(sig)
            try {
                val secret = MasterPasswordCrypto.decryptWithKey(key, slot.wrappedSecret)
                if (secret != null) {
                    SlotUnlockResult.Success(secret)
                } else {
                    SlotUnlockResult.Failed(I18n.getString("termora.masterpassword.unlock.slot-failed"))
                }
            } finally {
                Arrays.fill(key, 0.toByte())
            }
        } catch (_: SshAgentCancelledException) {
            SlotUnlockResult.Failed(
                reason = I18n.getString("termora.masterpassword.unlock.cancelled"),
                cancelled = true,
            )
        } catch (e: Exception) {
            if (log.isWarnEnabled) log.warn("SshAgentSlotProvider unwrap failed (slot=${slot.id})", e)
            SlotUnlockResult.Failed(e.message ?: I18n.getString("termora.masterpassword.test-failed"))
        }
    }

    fun fromLegacy(publicKeyText: String, challenge: String, wrappedSecret: String): KeySlotRecord {
        return KeySlotRecord(
            id = idGenerator(),
            type = type,
            label = deriveDefaultLabel(publicKeyText),
            createdAt = nowProvider(),
            wrappedSecret = wrappedSecret,
            params = mapOf(
                PARAM_PUBLIC_KEY to publicKeyText.trim(),
                PARAM_CHALLENGE to challenge,
            ),
        )
    }

    companion object {
        const val PARAM_PUBLIC_KEY = "publicKey"
        const val PARAM_CHALLENGE = "challenge"

        fun deriveDefaultLabel(publicKeyText: String): String {
            val parts = publicKeyText.trim().split(Regex("\\s+"))
            return parts.getOrNull(2)?.takeIf { it.isNotBlank() }
                ?: parts.getOrNull(0)?.takeIf { it.isNotBlank() }
                ?: "SSH Key"
        }
    }
}

/**
 * FIDO2 `hmac-secret`（CTAP2 PRF）硬件安全密钥 / 平台认证器槽位。
 */
internal class Fido2HmacSlotProvider(
    private val fido2ServiceProvider: () -> Fido2Service = { Fido2Service.getInstance() },
    private val platformSupplier: () -> String = MachineIdentity::currentPlatform,
    private val machineIdSupplier: () -> String = MachineIdentity::currentMachineId,
    private val nowProvider: () -> Long = { System.currentTimeMillis() },
    private val idGenerator: () -> String = { randomUUID() },
) : KeySlotProvider<Fido2HmacSlotProvider.CreateInput, Fido2HmacSlotProvider.UnlockContext> {

    private val log = LoggerFactory.getLogger(Fido2HmacSlotProvider::class.java)

    data class CreateInput(
        val source: Fido2Source,
        val label: String = "",
        val requireUserVerification: Boolean = false,
        val application: String = DEFAULT_APPLICATION,
        val owner: Window? = null,
        val onStatus: ((String) -> Unit)? = null,
        val onCancelReady: ((() -> Unit) -> Unit)? = null,
        val isCancelled: () -> Boolean = { false },
    )

    data class UnlockContext(
        val owner: Window? = null,
        val onStatus: ((String) -> Unit)? = null,
        val onCancelReady: ((() -> Unit) -> Unit)? = null,
        val isCancelled: () -> Boolean = { false },
    )

    private fun bindCancelHandler(
        isCancelled: () -> Boolean,
        onCancelReady: ((() -> Unit) -> Unit)?,
    ): ((() -> Unit) -> Unit) {
        return { fn ->
            if (isCancelled()) {
                runCatching { fn() }
            } else {
                onCancelReady?.invoke(fn)
                if (isCancelled()) {
                    runCatching { fn() }
                }
            }
        }
    }

    override val type: String = KeySlotTypes.FIDO2_HMAC
    override val requiresUserInteraction: Boolean = true

    override fun availability(slot: KeySlotRecord): SlotAvailability {
        val currentPlatform = platformSupplier()
        if (slot.platform != null && slot.platform != currentPlatform) {
            return SlotAvailability(
                available = false,
                autoAttemptAllowed = false,
                reason = I18n.getString("termora.masterpassword.slot.unavailable.platform", slot.platform),
            )
        }
        val source = parseSource(slot)
            ?: return SlotAvailability(available = false, autoAttemptAllowed = false, reason = "Unknown FIDO2 source")

        val caps = fido2ServiceProvider().capabilitiesFor(source)
        if (!caps.available || !caps.supports(Fido2Operation.HMAC_SECRET)) {
            val status = if (!caps.available) caps.status else caps.operationStatus(Fido2Operation.HMAC_SECRET)
            return SlotAvailability(
                available = false,
                autoAttemptAllowed = false,
                reason = SshSkDisplay.statusDetail(status),
            )
        }

        val currentMachine = machineIdSupplier()
        if (slot.machineId != null && slot.machineId != currentMachine) {
            return SlotAvailability(
                available = true,
                autoAttemptAllowed = false,
                reason = I18n.getString("termora.masterpassword.slot.other-device"),
            )
        }

        return SlotAvailability(available = true, autoAttemptAllowed = true)
    }

    override fun wrap(secret: DbSecret, input: CreateInput): KeySlotRecord {
        val service = fido2ServiceProvider()
        val effectiveUv = input.requireUserVerification || input.source == Fido2Source.WINDOWS_HELLO
        val effectiveLabel = input.label.trim().ifBlank { SshSkDisplay.sourceLabel(input.source) }
        val cancelBinder = bindCancelHandler(input.isCancelled, input.onCancelReady)

        if (input.isCancelled()) {
            throw Fido2Exception.Cancelled()
        }

        input.onStatus?.invoke(I18n.getString("termora.masterpassword.fido2.step1"))
        val credential = service.enrollHmacSecret(
            request = Fido2HmacEnrollRequest(
                source = input.source,
                application = input.application,
                userName = effectiveLabel,
                requireUserVerification = effectiveUv,
                residentKey = false,
            ),
            owner = input.owner,
            onStatus = null,
            onCancelReady = cancelBinder,
        )

        if (input.isCancelled()) {
            throw Fido2Exception.Cancelled()
        }

        val salt = MasterPasswordCrypto.newHmacSalt()
        input.onStatus?.invoke(I18n.getString("termora.masterpassword.fido2.step2"))
        val hmacResult = service.evaluateHmacSecret(
            request = Fido2HmacSecretRequest(
                credential = credential,
                salt = salt,
            ),
            owner = input.owner,
            onStatus = null,
            onCancelReady = cancelBinder,
        )

        if (input.isCancelled()) {
            Arrays.fill(hmacResult.secret, 0.toByte())
            throw Fido2Exception.Cancelled()
        }
        if (effectiveUv && !hmacResult.userVerified) {
            Arrays.fill(hmacResult.secret, 0.toByte())
            throw Fido2Exception.OperationFailed(
                message = "User verification was required for hmac-secret enrollment, " +
                    "but authenticator did not verify the user",
            )
        }

        val kek = MasterPasswordCrypto.deriveFido2HmacKey(hmacResult.secret)
        val wrapped = try {
            MasterPasswordCrypto.encryptWithKey(kek, secret)
        } finally {
            Arrays.fill(hmacResult.secret, 0.toByte())
            Arrays.fill(kek, 0.toByte())
        }

        val isPlatformBound = input.source == Fido2Source.WINDOWS_HELLO || input.source == Fido2Source.MAC_SECURE_ENCLAVE
        val platform = if (isPlatformBound) platformSupplier() else null
        val machineId = if (isPlatformBound) machineIdSupplier() else null

        return KeySlotRecord(
            id = idGenerator(),
            type = type,
            label = effectiveLabel,
            createdAt = nowProvider(),
            platform = platform,
            machineId = machineId,
            wrappedSecret = wrapped,
            params = mapOf(
                PARAM_SOURCE to credential.source.name,
                PARAM_RP_ID to credential.application,
                PARAM_CREDENTIAL_ID to credential.credentialId.encodeBase64String(),
                PARAM_SALT to salt.encodeBase64String(),
                PARAM_UV to credential.requireUserVerification.toString(),
            ),
        )
    }

    override fun unwrap(slot: KeySlotRecord, context: UnlockContext): DbSecret? {
        return when (val res = unwrapDetailed(slot, context)) {
            is SlotUnlockResult.Success -> res.secret
            is SlotUnlockResult.Failed -> null
        }
    }

    fun unwrapDetailed(slot: KeySlotRecord, context: UnlockContext): SlotUnlockResult {
        val source = parseSource(slot)
            ?: return SlotUnlockResult.Failed("Invalid FIDO2 source")
        val rpId = slot.params[PARAM_RP_ID]?.takeIf { it.isNotBlank() }
            ?: return SlotUnlockResult.Failed("Missing FIDO2 RP ID")
        val credentialId = slot.params[PARAM_CREDENTIAL_ID]?.takeIf { it.isNotBlank() }?.decodeBase64()
            ?.takeIf { it.isNotEmpty() }
            ?: return SlotUnlockResult.Failed("Missing FIDO2 credential ID")
        val salt = slot.params[PARAM_SALT]?.takeIf { it.isNotBlank() }?.decodeBase64()
            ?.takeIf { it.size == 32 }
            ?: return SlotUnlockResult.Failed("Invalid FIDO2 hmac-secret salt")
        val requireUv = slot.params[PARAM_UV]?.toBooleanStrictOrNull()
            ?: (source == Fido2Source.WINDOWS_HELLO)
        val effectiveUv = requireUv || source == Fido2Source.WINDOWS_HELLO
        if (context.isCancelled()) {
            return SlotUnlockResult.Failed(
                reason = I18n.getString("termora.masterpassword.unlock.cancelled"),
                cancelled = true,
            )
        }

        val credential = Fido2HmacCredential(
            source = source,
            application = rpId,
            credentialId = credentialId,
            requireUserVerification = effectiveUv,
            label = slot.label,
        )

        return try {
            val cancelBinder = bindCancelHandler(context.isCancelled, context.onCancelReady)
            val hmacResult = fido2ServiceProvider().evaluateHmacSecret(
                request = Fido2HmacSecretRequest(credential = credential, salt = salt),
                owner = context.owner,
                onStatus = context.onStatus,
                onCancelReady = cancelBinder,
            )
            if (context.isCancelled()) {
                Arrays.fill(hmacResult.secret, 0.toByte())
                return SlotUnlockResult.Failed(
                    reason = I18n.getString("termora.masterpassword.unlock.cancelled"),
                    cancelled = true,
                )
            }
            if (effectiveUv && !hmacResult.userVerified) {
                Arrays.fill(hmacResult.secret, 0.toByte())
                return SlotUnlockResult.Failed(
                    "User verification was required for this security key, but authenticator did not verify the user",
                )
            }
            val kek = MasterPasswordCrypto.deriveFido2HmacKey(hmacResult.secret)
            try {
                val secret = MasterPasswordCrypto.decryptWithKey(kek, slot.wrappedSecret)
                if (secret != null) {
                    SlotUnlockResult.Success(secret)
                } else {
                    SlotUnlockResult.Failed(I18n.getString("termora.masterpassword.unlock.slot-failed"))
                }
            } finally {
                Arrays.fill(hmacResult.secret, 0.toByte())
                Arrays.fill(kek, 0.toByte())
            }
        } catch (e: Fido2Exception.Cancelled) {
            SlotUnlockResult.Failed(
                reason = I18n.getString("termora.masterpassword.unlock.cancelled"),
                cancelled = true,
            )
        } catch (e: Exception) {
            if (log.isWarnEnabled) log.warn("Fido2HmacSlotProvider unwrap failed (slot=${slot.id})", e)
            SlotUnlockResult.Failed(SshSkDisplay.formatException(e))
        }
    }

    fun parseSource(slot: KeySlotRecord): Fido2Source? {
        val raw = slot.params[PARAM_SOURCE] ?: return null
        return runCatching { Fido2Source.valueOf(raw) }.getOrNull()
    }

    companion object {
        const val DEFAULT_APPLICATION = "termora:master-password"
        const val PARAM_SOURCE = "source"
        const val PARAM_RP_ID = "rpId"
        const val PARAM_CREDENTIAL_ID = "credentialId"
        const val PARAM_SALT = "salt"
        const val PARAM_UV = "uv"
    }
}
