# 主密码（Master Password）机制

为 Termora 本地 SQLite 数据库（`database.termora`）的根加密密钥 `aes-secret` 增加启动解锁保护，避免拿到数据库文件即直接解密全部敏感配置。特性不引入新外部依赖。

## 入口与解锁方式

在「设置 → 安全」（`SecurityOption`）配置，提供两条互不依赖的平行解锁路径：

| 解锁方式 | 凭据来源 | 启用前提 | 适用场景 |
| --- | --- | --- | --- |
| **主密码** | 用户口令 | 无 | 通用兜底，任何环境可用 |
| **ssh-key** | 本地 `ssh-agent` 中私钥对固定 challenge 的签名 | 已启用主密码 | 免输入密码，agent 在场即自动解锁 |

| 设置页控件 | 行为与联动规则 |
| --- | --- |
| 主密码开关 | 开启时弹出输入框设置新口令；关闭时校验当前口令并将 `DbSecret` 写回明文，密码错误还原开关 |
| ssh-key 开关 | 要求主密码已启用且公钥非空；开启前需通过真实 `ssh-agent` 签名验证，关闭仅清除 ssh 密文 |
| 公钥输入与「测试」 | 触发一次 `enableSshKey(pub)` 真实签名验证并弹窗提示结果，失败保留带日志诊断的提示 |

主密码关闭时会自动强制禁用并清除 ssh-key 相关密文。

## 启动解锁流程

应用启动在 `DatabaseSecret.loadOrUnlockSecret` 处按以下四分支处理：

1. **旧库明文兼容**：若 `__DB_PASSWORD` 存在，直接从明文恢复 `DbSecret`。
2. **首次启动**：无明文且无 `__DB_PASSWORD_ENC` 时，随机生成 `password + salt` 并明文落盘。
3. **主密码 / ssh-key 解锁**：若 `__DB_PASSWORD_ENC` 存在，在 EDT 弹出模态 `MasterPasswordUnlockDialog`：
   - 已配置 ssh-key 时先由后台线程通过 `ssh-agent` 尝试签名解锁，成功即自动关闭弹窗；失败自动切回密码输入卡片。
   - 用户最多尝试 3 次密码（`MAX_ATTEMPTS = 3`）；取消或超过次数直接调用 `exitProcess(1)`，绝不带空密钥继续启动。

## 加密设计与存储模型

### 原子载体与算法选型

`DbSecret(password, salt)` 使用 `ohMyJson` 打包为一个 JSON 整体加解密，杜绝仅加密 `password` 时攻击者篡改明文 `salt` 造成数据库不可恢复损坏。

| 环节 | 主密码路径 | ssh-key 路径 |
| --- | --- | --- |
| 密钥派生 | `PBKDF2WithHmacSHA512`（`210_000` 次迭代，16B 随机 `K_KDF_SALT`） | 对 16B 固定 `K_SSH_CHALLENGE` 签名后取 `SHA-256(signature)`（RSA 强制 `SSH_AGENT_RSA_SHA2_256`） |
| 对称加密 | 统一使用 AES-256-GCM（12B 随机 IV + 128-bit tag），封装为 `base64(iv \|\| ciphertext)` | 同左 |

`ssh-agent` 交互基于 JGit 公开 API `ConnectorFactory` 自实现 RFC 9987 编解码（`SshAgentWire` / `SshAgentSigner`），私钥永不离开 agent；签名请求直接使用 OpenSSH 公钥文本的 base64 解码作为 key blob，确保与 agent 内部逐字节匹配（保证确定性签名）。

### 存储键清单（`tb_unsafe_setting`）

状态判定完全以密文是否存在为准（`isEnabled` ⟺ `K_PASSWORD_ENC != null`；`isSshKeyEnabled` ⟺ `K_SSH_AES_ENC != null`），不维护易失同步的额外布尔位：

| 常量 | 键名 | 含义 | 存在时机 |
| --- | --- | --- | --- |
| `K_PLAIN_PASSWORD` / `K_PLAIN_SALT` | `__DB_PASSWORD` / `__DB_SALT` | 明文 `aes-secret` | 首次启动 / 旧库 / 关闭主密码后 |
| `K_KDF_SALT` / `K_PASSWORD_ENC` | `__DB_KDF_SALT` / `__DB_PASSWORD_ENC` | PBKDF2 盐值与主密码密文 | 启用主密码后 |
| `K_SSH_AES_ENC` / `K_SSH_PUBLICKEY` / `K_SSH_CHALLENGE` | `__DB_SSH_AES_ENC` / `__DB_SSH_PUBLICKEY` / `__DB_SSH_CHALLENGE` | ssh-key 密文、公钥文本与固定 challenge | 启用 ssh-key 后 |

## 关键设计约束与安全边界

- **启动死锁规避**：`DatabaseManager.init` 在 `ApplicationScope.getOrCreate` 锁内运行且去掉了 `DatabaseSecret.getInstance(database)` 的外层 `transaction{}`；解锁路径全部直接接收 `database` 参数构造 `UnsafeSettingRepository(database)`，禁止通过 `DatabaseManager.getInstance()` 重入触发死锁或占用 SQLite 事务锁。
- **启动外观与 macOS 渲染释放**：`ApplicationRunner` 在打开数据库前先应用 `FlatLightLaf.setup()` 为解锁框提供默认亮色外观；`MasterPasswordUnlockDialog.unlock()` 在 `finally` 中调用 `dispose()` 释放原生 peer，配合 macOS 默认的 `-Dsun.java2d.metal=false`（规避 JBR-9171）避免主窗口首帧假死。
- **威胁边界**：解锁口令 `CharArray` 在 `MasterPasswordUnlockDialog.tryUnlock` 的 `finally` 中清零（设置页 `askPassword` 仍使用 `JOptionPane.showInputDialog`）；本机制**不防御**运行期进程内存取证、弱口令离线爆破或本地 `ssh-agent` 已被攻陷的场景。

## 实现与测试

| 文件 | 职责 |
| --- | --- |
| `src/main/kotlin/app/termora/masterpassword/` | `DbSecret`、`MasterPasswordCrypto`、`MasterPasswordService`、`MasterPasswordUnlockDialog`、`SecurityOption`、`SshAgentSigner`、`SshAgentWire`、`UnsafeSettingRepository` |
| `DatabaseSecret.kt` / `DatabaseManager.kt` / `ApplicationRunner.kt` / `SettingsOptionsPane.kt` | 启动四分支接入、事务边界与「安全」设置页注册 |

单元测试覆盖 6 个类（`MasterPasswordCryptoTest`、`MasterPasswordServiceTest`、`SshAgentWireTest`、`SshAgentSignerTest`、`UnsafeSettingRepositoryTest`、`DbSecretTest`）：

```powershell
.\gradlew.bat :test --tests "app.termora.masterpassword.*"
```

> 改动解锁链路后需在有桌面和真实 `ssh-agent` 的环境手动回归：开启主密码重启不死锁、两阶段解锁（ssh-key 失败回退密码）以及 ed25519 / RSA 私钥跨次重启确定性解锁。
