# 主密码（Master Password）机制

为 Termora 本地 SQLite 数据库（`termora.db`）的根加密密钥 `DbSecret(password, salt)` 增加启动解锁保护，避免拿到数据库文件即直接解密全部敏感配置。特性不引入新外部依赖。

## 概述与多槽位模型

主密码采用**信封加密 + 多槽位（Key Slot）**结构：数据库正文的 AES 加密键 `DbSecret(password, salt)` 保持不变，外部通过 `MasterPasswordVault`（存储键 `K_SLOTS_V1 = "__DB_MASTER_SLOTS_V1"`）并列挂接多个解锁槽位，每个槽位独立包裹同一份 `DbSecret`：

| 槽位类型（`KeySlotTypes`） | 凭据来源 | 启用前提 | 适用场景 |
| --- | --- | --- | --- |
| **主密码（`password`）** | 用户口令 | 无（必选保底槽位，不可单独删除） | 通用兜底，修改口令仅重加密本槽位，不影响硬件槽位 |
| **FIDO2 `hmac-secret`（`fido2-hmac`）** | FIDO2 外置安全密钥 / Windows Hello 对 32B 随机 `salt` 的确定性 HMAC 输出 | 已启用主密码，硬件/平台支持 CTAP2 `hmac-secret` | 硬件触摸 / PIN / 生物识别解锁，支持挂接多把备用钥匙 |
| **SSH Agent（`ssh-agent`）** | 本地 `ssh-agent` 私钥对 16B 随机 challenge 的签名 | 已启用主密码，本地 `ssh-agent` 可用 | 兼容确定性签名的软件私钥自动解锁 |

> **安全边界提醒**：多槽位之间是 **OR（任一通过即可解锁）** 关系。若同时保留不需要交互确认的 `ssh-agent` 槽位与硬件密钥槽位，本机进程仍可尝试通过 `ssh-agent` 解锁；建议按需清理不使用的旧槽位。

## 入口与配置

在「设置 → 安全」（`SecurityOption`）配置主密码与多槽位列表：

| 设置页控件 | 行为与联动规则 |
| --- | --- |
| **启动主密码开关** | 开启时通过掩码输入框（带确认密码）设置新口令；关闭时校验当前口令并将 `DbSecret` 写回明文，同时清空保管库与旧版键 |
| **修改主密码** | 校验当前口令并确认新口令后，仅重加密 `password` 槽位，`defaultUnlockSlotId` 及所有硬件 / SSH 槽位保持有效 |
| **添加 FIDO2 密钥** | 选择来源（外置安全密钥 / Windows Hello）、名称、是否要求用户验证（`WINDOWS_HELLO` 自动强制）及是否设为启动默认；经两步硬件交互（创建凭据 → 计算并封装解锁密钥）写入新槽位 |
| **添加 SSH 密钥** | 输入名称、OpenSSH 公钥文本及是否设为启动默认，在后台连续两次签名校验签名完全确定性后写入槽位；支持通过取消按钮中止等待中的签名；对非确定性密钥（ECDSA、FIDO2 SK、随机化签名等）拒绝启用 |
| **测试 / 设为默认 / 删除** | 选中槽位后可现场验证解锁（FIDO2 与 SSH Agent 槽位均支持中途取消）、切换 `defaultUnlockSlotId` 或移除附加槽位（主密码保底槽位禁止删除） |

## 启动解锁与旧库迁移流程

应用启动在 `DatabaseSecret.loadOrUnlockSecret` 处执行：

1. **单一快照启动解析（`MasterPasswordService.resolveStartupSecret`）**：
   - **加密态优先**。存在 V1 保管库时直接加载，仅有旧版 v0 密文时先原子迁移。解锁弹窗只使用内存中的保管库，等待用户期间不持锁、不占用数据库事务。
   - **两版密文并存**。取消或口令错误时，旧版仍可使用原键。V1 解锁成功后，将并存的 v0 密文和相关参数原子搬到备份键，供人工恢复降级期间写入的数据。
   - **残留明文**。解锁成功后，清理与当前根密钥一致的明文键。若值不一致，则连同对应的盐一起备份。开关主密码不会覆盖备份。
   - **明文旧库与首次启动**：确认不存在任何加密键时，若有 `__DB_PASSWORD` 则恢复明文（仅真正的无盐旧库补写 `__DB_SALT`）；首次启动则单事务原子写入新的 `password + salt`。
   - **解锁窗口交互**：若 `defaultUnlockSlotId` 指向的非口令槽位满足当前平台可用且允许自动尝试（`autoAttemptAllowed == true`，非本机的绑定型平台密钥不自动触发），先在后台线程尝试解锁并显示进度卡片，用户可随时点击「使用主密码」取消当前硬件操作并切回主卡片；主卡片支持从下拉框手动选择其他可用槽位重新触发解锁，或直接输入主密码解锁（仅口令输入连续错误 `MAX_ATTEMPTS = 3` 次或用户退出时调用 `exitProcess(1)`；硬件取消或失败可重试或改用口令）。

## 加密设计与存储模型

### `KeySlotProvider` 抽象与算法选型

通过 `KeySlotProvider<CreateInput, UnlockContext>` 统一各解锁方式的 `wrap(secret, input)` 与 `unwrap(slot, context)` 契约，底层 `DbSecret` 统一通过 `VaultJson` / `ohMyJson` 序列化后使用 AES-256-GCM（12B 随机 IV + 128-bit tag）封装：

| 环节 | `password` 槽位 | `fido2-hmac` 槽位 | `ssh-agent` 槽位 |
| --- | --- | --- | --- |
| 密钥派生 | `PBKDF2WithHmacSHA512`（默认 `210_000` 次迭代，16B 随机 `kdfSalt`） | 32B 随机 `salt` 经 CTAP2 `hmac-secret` 算出 32B 秘密，再经带域分离标签 `"termora-master-password-fido2-hmac-v1"` 的 HKDF-SHA256-Expand 单块派生 32B KEK | 对 16B 随机 `challenge` 签名后取 `SHA-256(signature)`（RSA 强制 `SSH_AGENT_RSA_SHA2_256`） |
| 平台 / 跨机字段 | `platform = null`，`machineId = null` | 外置密钥不绑机；`WINDOWS_HELLO` / `MAC_SECURE_ENCLAVE` 记录 `platform` 与本机指纹 `machineId` | `platform = null`，`machineId = null` |

- **向后兼容与未知字段无损保留**：`MasterPasswordVaultSerializer` 与 `KeySlotRecordSerializer` 在读写保管库时完整保留未来版本新增的顶层字段、槽位扩展字段以及非字符串 `params` 条目，修改主密码或增删槽位时不会丢失未知数据；`availabilityFor` 对未知 `type` 标为不可用，不影响已有口令或已知硬件槽位解锁。
- **FIDO2 `hmac-secret` Windows 原生对接与 UV 强校验**：Windows 11 22H2+ 通过 `webauthn.dll` 创建凭据时请求 `WEBAUTHN_EXTENSIONS_IDENTIFIER_HMAC_SECRET`（`"hmac-secret"`），并在验证阶段升级使用 `WEBAUTHN_AUTHENTICATOR_GET_ASSERTION_OPTIONS_VERSION_6` 配合 `WEBAUTHN_AUTHENTICATOR_HMAC_SECRET_VALUES_FLAG`（`0x00100000`）直传 32B 原始 salt（不走浏览器 WebAuthn PRF 二次哈希），使跨平台字节流与 `libfido2` 保持一致；同时持久保存 `uv`，在注册与解锁两阶段均要求认证器响应 `authenticatorData` 中的 `UV`（User Verified）标志满足要求，并在 Provider 层与槽位层双重拦截未完成验证的结果、清零返回秘密。
- **跨阶段取消安全性**：`AbstractFido2Provider` 在原生调用返回后仍复核取消状态；`MasterPasswordService` 通过操作级 `CancellationScope` 将取消标志贯穿 FIDO2 两步添加、SSH Agent 两次确定性签名、测试与解锁全流程以及最终写库前，确保取消后绝不写入新槽位或篡改 `defaultUnlockSlotId`；「设置 -> 安全」通过 `SlotOperationGate` 令取消与写库互斥（写库一旦开始取消即失效，弹窗等待真实结果，杜绝「显示已取消、实际已落盘」），且写库前重新读取最新保管库再追加槽位，不以交互开始前的旧快照整体覆盖；`SshAgentSigner.sign` 支持取消回调（尽力关闭底层 `Connector` 并中断等待，同时清理线程池线程中断位）。

应用内各设置页共享保管库写入锁。硬件或 Agent 交互结束后，在锁内重读最新保管库、修改槽位并原子写回。修改口令、删除槽位、设置默认项和开关主密码也使用同一把锁。

### 存储键清单（`tb_unsafe_setting`）

| 常量 | 键名 | 含义 | 存在时机 |
| --- | --- | --- | --- |
| `K_PLAIN_PASSWORD` / `K_PLAIN_SALT` | `__DB_PASSWORD` / `__DB_SALT` | 明文 `DbSecret` | 首次启动 / 旧库 / 关闭主密码后 |
| `K_SLOTS_V1` | `__DB_MASTER_SLOTS_V1` | JSON 格式的 `MasterPasswordVault`（含 `version`、`defaultUnlockSlotId`、`slots`） | 启用主密码后 |
| `K_KDF_SALT`、`K_PASSWORD_ENC`、`K_SSH_*` | `__DB_KDF_SALT`、`__DB_PASSWORD_ENC`、`__DB_SSH_*` | 旧版 v0 键值 | 旧库迁移前，或与 V1 并存且尚未成功解锁 |
| `K_ORPHANED_PREFIX` | `__DB_ORPHANED_<时间戳>_<原键名>` | 保留原始值，明文备份仍是明文 | 成功解锁后发现不一致的明文键或并存的 v0 键 |

## 关键设计约束与安全边界

- **依赖注入与启动死锁规避**：
  - `MasterPasswordService` 采用显式构造函数注入（`forDatabase(database)` 供启动流程、`forApp()` 供设置页，测试直接实例化），不依赖全局可变测试钩子，也不存在重复的双套业务方法；`UnsafeSettingRepository.get(name)` 仅按索引键查询单行。
  - `DatabaseManager.init` 在 `ApplicationScope.getOrCreate` 锁内运行且不用外层 `transaction{}` 包裹 `DatabaseSecret.getInstance(database)`；主线程预加载 `vault` 后连同 `forDatabase` 实例传入 `MasterPasswordUnlockDialog`，弹窗与后台线程禁止调用 `DatabaseManager.getInstance()`。
  - `Fido2Service.getInstance()` 使用自身 `by lazy` 单例初始化，**不经过** `ApplicationScope.forApplicationScope()`，避免启动解锁框期间与 `DatabaseManager.init` 持有的 `ApplicationScope` 监视器发生锁竞争死锁。
- **macOS 渲染与窗口释放**：`MasterPasswordUnlockDialog.unlock()` 在 `finally` 中中止残留异步动作并调用 `dispose()` 释放原生 peer，配合 macOS 默认的 `-Dsun.java2d.metal=false`（规避 JBR-9171）。
- **敏感内存清理与事务原子性**：所有口令 `CharArray` 与中间派生 AES 密钥 / `hmac-secret` 字节数组在 `finally` 中使用 `Arrays.fill` 清零；保管库保存、禁用与 v0→v1 迁移均通过 `UnsafeSettingRepository.updateAtomically` 在单 SQLite 事务内执行；`SecurityOption` 口令输入改用掩码 `JPasswordField`。
- **威胁边界**：本机制**不防御**运行期进程内存取证、弱口令离线爆破或本地 `ssh-agent` 已被攻陷的场景；此外 Windows Hello 平台认证器的 `hmac-secret` 能力取决于本机 Windows 11 系统更新版本与 TPM 支持。

## 实现与测试

| 文件 | 职责 |
| --- | --- |
| `src/main/kotlin/app/termora/masterpassword/` | `DbSecret`、`MasterPasswordCrypto`、`KeySlotModels`、`KeySlotProviders`、`MasterPasswordService`、`MasterPasswordUnlockDialog`、`SecurityOption`、`SshAgentSigner`、`SshAgentWire`、`UnsafeSettingRepository` |
| `src/main/kotlin/app/termora/fido2/` | `Fido2Models`（`HMAC_SECRET` 操作与凭据/结果模型）、`Fido2Service`、`WinWebAuthnBindings` / `WinWebAuthnProvider`（Windows `hmac-secret` 实现）与 macOS / Linux 桩 |
| `DatabaseSecret.kt` / `DatabaseManager.kt` / `ApplicationRunner.kt` / `SettingsOptionsPane.kt` | 启动多槽位加载迁移接入、事务边界与「安全」设置页注册 |

```powershell
.\gradlew.bat :test --tests "app.termora.masterpassword.*" --tests "app.termora.fido2.*" --tests "app.termora.ssh.sk.*" --tests app.termora.I18nTest
```
