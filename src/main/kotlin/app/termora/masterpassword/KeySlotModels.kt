package app.termora.masterpassword

import com.formdev.flatlaf.util.SystemInfo
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.WinReg
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.net.InetAddress
import java.security.MessageDigest

/**
 * 专用 JSON 编解码器：必须开启 `encodeDefaults = true` 确保 `version = 1` 显式持久化，
 * 且 `ignoreUnknownKeys = true` 保障未来新增字段的向后兼容。
 */
internal val VaultJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

/**
 * 多槽位主密码保管库：同时持有多份独立包裹同一份 [DbSecret] 的解锁槽位。
 *
 * 通过 [MasterPasswordVaultSerializer] 无损保留未来版本在顶层新增的未知字段。
 */
@Serializable(with = MasterPasswordVaultSerializer::class)
data class MasterPasswordVault(
    val version: Int = CURRENT_VERSION,
    val defaultUnlockSlotId: String? = null,
    val slots: List<KeySlotRecord> = emptyList(),
    val extraFields: Map<String, JsonElement> = emptyMap(),
) {
    companion object {
        const val CURRENT_VERSION = 1
    }
}

/**
 * 单个解锁槽位记录（采用扁平结构，遇到未来版本未知 `type` 或新增字段时完整保留原 JSON 并可安全写回）。
 */
@Serializable(with = KeySlotRecordSerializer::class)
data class KeySlotRecord(
    val id: String,
    val type: String,
    val label: String = "",
    val createdAt: Long = 0L,
    val platform: String? = null,
    val machineId: String? = null,
    val wrappedSecret: String,
    val params: Map<String, String> = emptyMap(),
    val extraFields: Map<String, JsonElement> = emptyMap(),
    val extraParams: Map<String, JsonElement> = emptyMap(),
)

/**
 * [MasterPasswordVault] 定制序列化器：往返写回时无损保留未来版本新增的顶层未知字段。
 */
internal object MasterPasswordVaultSerializer : KSerializer<MasterPasswordVault> {
    private val KNOWN_KEYS = setOf("version", "defaultUnlockSlotId", "slots")
    override val descriptor: SerialDescriptor = JsonObject.serializer().descriptor

    override fun deserialize(decoder: Decoder): MasterPasswordVault {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw SerializationException("MasterPasswordVaultSerializer only supports JSON")
        val obj = jsonDecoder.decodeJsonElement().jsonObject
        val version = obj["version"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.int
            ?: MasterPasswordVault.CURRENT_VERSION
        val defaultUnlockSlotId = obj["defaultUnlockSlotId"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.content
        val slots = obj["slots"]?.takeUnless { it is JsonNull }?.jsonArray?.map { elem ->
            jsonDecoder.json.decodeFromJsonElement(KeySlotRecordSerializer, elem)
        } ?: emptyList()
        val extraFields = obj.filterKeys { it !in KNOWN_KEYS }
        return MasterPasswordVault(
            version = version,
            defaultUnlockSlotId = defaultUnlockSlotId,
            slots = slots,
            extraFields = extraFields,
        )
    }

    override fun serialize(encoder: Encoder, value: MasterPasswordVault) {
        val jsonEncoder = encoder as? JsonEncoder
            ?: throw SerializationException("MasterPasswordVaultSerializer only supports JSON")
        val obj = buildJsonObject {
            put("version", JsonPrimitive(value.version))
            put("defaultUnlockSlotId", value.defaultUnlockSlotId?.let(::JsonPrimitive) ?: JsonNull)
            put(
                "slots",
                kotlinx.serialization.json.JsonArray(
                    value.slots.map { slot ->
                        jsonEncoder.json.encodeToJsonElement(KeySlotRecordSerializer, slot)
                    },
                ),
            )
            for ((k, v) in value.extraFields) {
                if (k !in KNOWN_KEYS) {
                    put(k, v)
                }
            }
        }
        jsonEncoder.encodeJsonElement(obj)
    }
}

/**
 * [KeySlotRecord] 定制序列化器：遇到未来版本槽位中的未知字段或非字符串 `params` 值时原样保留。
 */
internal object KeySlotRecordSerializer : KSerializer<KeySlotRecord> {
    private val KNOWN_KEYS = setOf(
        "id",
        "type",
        "label",
        "createdAt",
        "platform",
        "machineId",
        "wrappedSecret",
        "params",
    )
    override val descriptor: SerialDescriptor = JsonObject.serializer().descriptor

    override fun deserialize(decoder: Decoder): KeySlotRecord {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw SerializationException("KeySlotRecordSerializer only supports JSON")
        val obj = jsonDecoder.decodeJsonElement().jsonObject
        val id = obj["id"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.content
            ?: throw SerializationException("Missing 'id' in KeySlotRecord")
        val type = obj["type"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.content
            ?: throw SerializationException("Missing 'type' in KeySlotRecord")
        val label = obj["label"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.content ?: ""
        val createdAt = obj["createdAt"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.long ?: 0L
        val platform = obj["platform"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.content
        val machineId = obj["machineId"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.content

        val extraFields = LinkedHashMap<String, JsonElement>()
        for ((k, v) in obj) {
            if (k !in KNOWN_KEYS) {
                extraFields[k] = v
            }
        }

        val wsElem = obj["wrappedSecret"]
        val wrappedSecret = if (wsElem is JsonPrimitive && wsElem.isString) {
            wsElem.content
        } else {
            if (wsElem != null) {
                extraFields["wrappedSecret"] = wsElem
            }
            ""
        }

        val params = LinkedHashMap<String, String>()
        val extraParams = LinkedHashMap<String, JsonElement>()
        val paramsElem = obj["params"]
        if (paramsElem is JsonObject) {
            for ((k, v) in paramsElem) {
                if (v is JsonPrimitive && v.isString) {
                    params[k] = v.content
                } else {
                    extraParams[k] = v
                }
            }
        } else if (paramsElem != null && paramsElem !is JsonNull) {
            extraFields["params"] = paramsElem
        }

        return KeySlotRecord(
            id = id,
            type = type,
            label = label,
            createdAt = createdAt,
            platform = platform,
            machineId = machineId,
            wrappedSecret = wrappedSecret,
            params = params,
            extraFields = extraFields,
            extraParams = extraParams,
        )
    }

    override fun serialize(encoder: Encoder, value: KeySlotRecord) {
        val jsonEncoder = encoder as? JsonEncoder
            ?: throw SerializationException("KeySlotRecordSerializer only supports JSON")
        val obj = buildJsonObject {
            put("id", JsonPrimitive(value.id))
            put("type", JsonPrimitive(value.type))
            put("label", JsonPrimitive(value.label))
            put("createdAt", JsonPrimitive(value.createdAt))
            put("platform", value.platform?.let(::JsonPrimitive) ?: JsonNull)
            put("machineId", value.machineId?.let(::JsonPrimitive) ?: JsonNull)
            val rawWrapped = value.extraFields["wrappedSecret"]
            if (value.wrappedSecret.isEmpty() && rawWrapped != null) {
                put("wrappedSecret", rawWrapped)
            } else {
                put("wrappedSecret", JsonPrimitive(value.wrappedSecret))
            }
            val rawParams = value.extraFields["params"]
            if (value.params.isEmpty() && value.extraParams.isEmpty() && rawParams != null) {
                put("params", rawParams)
            } else {
                put(
                    "params",
                    buildJsonObject {
                        for ((k, v) in value.params) {
                            put(k, JsonPrimitive(v))
                        }
                        for ((k, v) in value.extraParams) {
                            if (k !in value.params) {
                                put(k, v)
                            }
                        }
                    },
                )
            }
            for ((k, v) in value.extraFields) {
                if (k !in KNOWN_KEYS) {
                    put(k, v)
                }
            }
        }
        jsonEncoder.encodeJsonElement(obj)
    }
}

/**
 * 槽位在当前运行环境下的可用性判定结果。
 */
data class SlotAvailability(
    val available: Boolean,
    val autoAttemptAllowed: Boolean = available,
    val reason: String? = null,
)

/**
 * 槽位解锁详细结果（用于向 UI 反馈失败原因或取消态）。
 */
sealed class SlotUnlockResult {
    data class Success(val secret: DbSecret) : SlotUnlockResult()
    data class Failed(val reason: String, val cancelled: Boolean = false) : SlotUnlockResult()
}

/**
 * 已注册槽位类型常量。
 */
object KeySlotTypes {
    const val PASSWORD = "password"
    const val SSH_AGENT = "ssh-agent"
    const val FIDO2_HMAC = "fido2-hmac"
}

/**
 * 当前平台标识与本机指纹辅助（用于区分如 Windows Hello 等绑机硬件槽位）。
 */
internal object MachineIdentity {
    private val cachedMachineId: String by lazy { computeMachineId() }

    fun currentPlatform(): String = when {
        SystemInfo.isWindows -> "windows"
        SystemInfo.isMacOS -> "macos"
        SystemInfo.isLinux -> "linux"
        else -> "other"
    }

    fun currentMachineId(): String = cachedMachineId

    private fun computeMachineId(): String {
        val raw = buildString {
            append(currentPlatform())
            append('|')
            if (SystemInfo.isWindows) {
                val guid = runCatching {
                    Advapi32Util.registryGetStringValue(
                        WinReg.HKEY_LOCAL_MACHINE,
                        "SOFTWARE\\Microsoft\\Cryptography",
                        "MachineGuid",
                    )
                }.getOrNull()
                if (!guid.isNullOrBlank()) {
                    append(guid.trim())
                    return@buildString
                }
            }
            append(System.getProperty("os.name").orEmpty())
            append('|')
            append(runCatching { InetAddress.getLocalHost().hostName }.getOrDefault(""))
            append('|')
            append(System.getProperty("user.name").orEmpty())
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(32)
    }
}
