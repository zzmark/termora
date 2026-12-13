# FIDO2 硬件安全密钥与 SSH-SK 认证

支持使用 FIDO2 / WebAuthn 硬件安全密钥及平台安全芯片（Windows Hello、macOS Secure Enclave）进行 OpenSSH 安全密钥公钥认证，并兼容通过本地 SSH Agent 托管的 `sk-*` 硬件密钥。

## 概述

Termora 按照 OpenSSH `PROTOCOL.u2f` 规范原生支持以下两种硬件安全密钥算法：

| OpenSSH 算法名 | 密钥管理器类型 | COSE 算法 | 说明 |
| --- | --- | --- | --- |
| `sk-ssh-ed25519@openssh.com` | `ED25519-SK` | `-8`（`EdDSA`） | 优先推荐，适用于外置 USB / NFC 安全密钥（如 YubiKey 5 系列） |
| `sk-ecdsa-sha2-nistp256@openssh.com` | `ECDSA-SK` | `-7`（`ES256`） | 通用曲线，适用于外置安全密钥、Windows Hello 与 macOS Secure Enclave |

- **私钥不出硬件**：硬件密钥本体始终留在安全密钥芯片或本机 TPM / Secure Enclave 内；Termora 密钥管理器在本地 `OhKeyPair` 中以确定性 `TERMORA-SK-V1` 格式持久化凭据句柄元数据（含 `key_handle`、`application`、`flags`、`Fido2Source` 与公钥，不含原始私钥），导入导出时使用标准 OpenSSH `openssh-key-v1` 格式，每次 SSH 登录均由硬件现场签名。
- **SSH Agent 完整支持**：除直连硬件外，Termora 自实现的 `TermoraSshAgentClient` 修复了 JGit 默认 `SshAgentClient` 对 `SSH_AGENT_SIGN_RESPONSE` 中 `sk-*` 签名的截断缺陷，完整保留尾部 `uint8 flags` 与 `uint32 counter`，使加载在本地 `ssh-agent` 中的 `sk-*` 密钥可直接用于 `SSH Agent` 认证。
- **跨平台进度**：Windows 11 22H2+ 已完整落地（零管理员权限）；macOS 26+ 与 Linux 已预留清晰可编译的 Provider 桩实现，详细补全手册见 [macOS 与 Linux FIDO2 实现指南](../development/fido2-macos-linux-guide.md)。

## 入口与配置

### 密钥管理器（`KeyManagerPanel`）

| 操作入口 | 行为与配置说明 |
| --- | --- |
| **生成密钥** | 选择 `ED25519-SK` 或 `ECDSA-SK` 后，可指定 **密钥来源**（外置 USB / NFC、Windows Hello、macOS Secure Enclave）、**Application（RP ID）**（默认 `ssh:`，支持自定义 `ssh:<label>`）、**要求用户验证（UV / `verify-required`）** 以及 **常驻密钥（Resident Key）**；当前平台或来源不支持的算法与选项会自动禁用并提示原因 |
| **导入密钥** | 支持通过文件或粘贴私钥文本导入 OpenSSH `id_ed25519_sk` / `id_ecdsa_sk`（兼容明文与 bcrypt 口令加密的 `openssh-key-v1`），完整保留 `application`、`flags` 与 `key_handle` 并校验公私钥一致性；由于标准 OpenSSH 私钥格式不保存 Termora 来源标识，导入 `ECDSA-SK` 时支持在弹窗内选择**安全密钥来源**（默认外置 USB，Windows 可选 Windows Hello、macOS 可选 Touch ID） |
| **读取常驻密钥（`-K`）** | 调用 `Fido2Service.listResident()` 从安全密钥或 Secure Enclave 发现并导入常驻凭据，仅在 macOS / Linux 可用；Windows 平台因不启用 Raw HID 明确不开放此入口 |
| **导出与 `ssh-copy-id`** | 支持导出标准 OpenSSH `sk-*` 密钥文件（含句柄私钥与 `.pub` 公钥），并通过 `ssh-copy-id` 将 `sk-ssh-ed25519@openssh.com` / `sk-ecdsa-sha2-nistp256@openssh.com` 公钥写入远端 `~/.ssh/authorized_keys`；导出 Windows Hello / Secure Enclave 密钥前会弹出风险提示（绑定本机硬件且标准导出不保留来源） |

### 主机设置（`SSHHostOptionsPane`）

- **复用「Public Key（公钥认证）」**：不新增独立的认证类型枚举。在主机认证方式选择「Public Key」并指定密钥管理器中的 `ED25519-SK` / `ECDSA-SK` 密钥即可；若密钥由本地 `ssh-agent` 托管，继续选择既有的「SSH Agent」认证方式。

### 终端连接状态日志

在等待硬件交互或 Agent 签名期间，终端连接输出会打印带本地毫秒时间戳与跳板前缀的状态行，避免误判连接卡死：

- **直连硬件密钥签名**：通过 `SshSkSignatures.SK_SIGNING_REPORTER`（由 `Fido2Service.sign()` 的 `onStatus` 回调触发）上报 `ConnectionStage.SecurityKeySigning`，输出 `[SSH] 正在等待安全密钥验证…`（国际化键 `termora.ssh.connection.sk-signing`）。
- **SSH Agent 签名**：发送 `SSH_AGENTC_SIGN_REQUEST` 前触发 `ConnectionStage.AgentSigning`，输出 `[SSH] 正在等待 SSH Agent 签名`（国际化键 `termora.ssh.connection.agent-signing`）。

### FIDO2 能力状态与自检面板（「设置 → SSH」）

「设置 → SSH」（`SshSettingsOption`）提供 FIDO2 硬件安全密钥能力状态与自检区域：

- 逐项展示当前平台各认证来源（外置安全密钥、Windows Hello / macOS Secure Enclave）的可用性、系统版本门禁结果、底层 API 详情（`apiDetail`）、支持算法列表及操作能力（生成 / 签名 / 读取常驻密钥）。
- 不可用时明确展示诊断原因（`Fido2UnavailableReason`）与修复指引（如升级系统版本、安装 `libfido2`、配置输入监控或 `udev` 规则）。
- 支持点击刷新执行 `Fido2Service.probeAll(forceRefresh = true)` 重新探测运行环境。

## 系统支持与门禁

所有平台 Provider 均通过 `AbstractFido2Provider` 执行双层门禁：**先校验操作系统版本门禁**（`checkOsVersionGate()`），通过后再执行 **运行时能力探测**（`probeRuntimeCapabilities()`）。不满足条件时仅将对应来源标为不可用，不影响普通 SSH 认证与应用启动。

| 平台 | 认证来源（`Fido2Source`） | 系统与 API 门禁 | 底层实现与权限要求 | 支持算法 | 能力与已知限制 | 当前状态 |
| --- | --- | --- | --- | --- | --- | --- |
| **Windows** | `EXTERNAL_USB`（外置 USB / NFC） | **Windows 11 22H2+（Build >= 22621）**（经 `ntdll.RtlGetVersion` 精确读取）且 `WEBAUTHN_API_VERSION >= 4` | 系统自带 `webauthn.dll`（`CROSS_PLATFORM`）；**零管理员权限**，弹出 Windows 原生安全对话框 | `ED25519-SK`、`ECDSA-SK` | 支持注册与签名；**明确不走 Raw HID**，因此**不支持**读取外置常驻密钥（`-K` / `LIST_RESIDENT` 标为 `UNSUPPORTED_BY_PLATFORM`）、**不支持** `no-touch-required` 与设备 PIN 管理 | 已实现 |
| **Windows** | `WINDOWS_HELLO`（平台认证器） | 同上，且 `WebAuthNIsUserVerifyingPlatformAuthenticatorAvailable()` 返回可用 | 系统自带 `webauthn.dll`（`PLATFORM`）；**零管理员权限**，触发 Windows Hello PIN / 指纹 / 人脸弹窗 | 仅 `ECDSA-SK` | 支持注册与签名；不支持 `LIST_RESIDENT`；密钥绑定本机 TPM，不可跨设备使用 | 已实现 |
| **macOS** | `MAC_SECURE_ENCLAVE`（Touch ID） | **macOS >= 26（Tahoe）**，动态探测 `/usr/lib/ssh-keychain.dylib` 与 `sc_auth` | `/usr/lib/ssh-keychain.dylib`（OpenSSH `sk-api`）+ `sc_auth create-ctk-identity`；**零额外 Entitlement**，触发系统原生 Touch ID 弹窗 | 仅 `ECDSA-SK` | 支持注册、签名与读取常驻密钥；密钥绑定本机芯片，不可跨设备使用 | TODO 桩（待 macOS 实机补全） |
| **macOS** | `EXTERNAL_USB`（外置 USB / NFC） | **macOS >= 26（Tahoe）**，加载随包 `libfido2.dylib` | `libfido2.dylib` 直接访问 HID；打包需声明 `com.apple.security.device.usb` Entitlement，运行期受 macOS **输入监控（Input Monitoring）** TCC 管控 | `ED25519-SK`、`ECDSA-SK` | 完整支持注册、签名、读取常驻密钥（`-K`）、PIN 重试与 `no-touch-required` | TODO 桩（待 macOS 实机补全） |
| **Linux** | `EXTERNAL_USB`（外置 USB / NFC） | Linux 内核 >= 4.19 且可用 `libfido2.so.1`（`libfido2 >= 1.8`）；无内置平台认证器 | `libfido2.so.1` 访问 `/dev/hidraw*`；需配置 `udev` 规则（`TAG+="uaccess"`）以授予当前桌面用户访问权限 | `ED25519-SK`、`ECDSA-SK` | 完整支持注册、签名、读取常驻密钥（`-K`）、PIN 重试与 `no-touch-required` | TODO 桩（待 Linux 实机补全） |

> 远端 SSH 服务端需为 **OpenSSH >= 8.2**（原生支持 `sk-ssh-ed25519@openssh.com` 与 `sk-ecdsa-sha2-nistp256@openssh.com`）。若服务端自定义了 `PubkeyAcceptedAlgorithms`，需确认包含 `sk-*` 算法。

## 行为与细节

### 签名契约与 SSH 协议适配

- **单次哈希约束（禁止调用方预哈希）**：`Fido2SignRequest.message` 始终接收 OpenSSH `PROTOCOL.u2f` 对应的**原始未哈希待签载荷**。Windows `webauthn.dll` 使用 `pwszHashAlgId = "SHA-256"` 对 `pbClientDataJSON` 执行单次哈希；`libfido2` 路径使用 `fido_assert_set_clientdata`（而非 `_hash`）；避免双重 SHA-256 导致远端验签失败。
- **公钥与签名格式统一**：
  - `Fido2Credential.publicKeyRaw` 统一约定为：Ed25519 占 32 字节；ECDSA P-256 为 65 字节未压缩 SEC1 点（`0x04 || x[32] || y[32]`）。
  - 签名响应中，Ed25519 直接输出 64 字节原始签名；ECDSA P-256 将认证器返回的 ASN.1 DER 签名解析为无符号整数 `r`、`s` 后，由 `app.termora.ssh.sk` 按 SSH `string (mpint r || mpint s)` 编码，并在外层附带 `uint8 flags` 与 `uint32 counter`。
- **SSH Agent `sk-*` 签名修复**：`SshAgentFactory` 通过 `TermoraSshAgentClient` 经 JGit 公开 `ConnectorFactory` / `Connector.rpc` 与本机代理通信。当公钥属于 `SecurityKeyPublicKey` 时，解析 `SSH_AGENT_SIGN_RESPONSE` 读取算法名后原样保留剩余全部字节（`string raw_sig || uint8 flags || uint32 counter`）交由 MINA SSHD `UserAuthPublicKey.appendSignature()` 写入；非 SK 密钥维持原有 `raw_sig` 解包及 RSA SHA-2 标志位行为。

### 交互弹窗、取消与跨设备保护

- **系统原生弹窗免重复提示**：对 `usesSystemDialog == true` 的来源（Windows `webauthn.dll`、macOS Secure Enclave），`SwingFido2Interaction` 仅向终端与状态回调输出文字提示，不额外弹出冗余 Swing 模态框；Windows 端通过 `WebAuthNGetCancellationId` + `WebAuthNCancelCurrentOperation` 绑定取消操作，并在进入阻塞的 `WebAuthNAuthenticator*` 调用前再检查一次取消（`webauthn.dll` 不会排队早于操作开始的取消请求）。对 `libfido2` 来源（`usesSystemDialog == false`），由 Swing 展示可取消等待对话框、PIN 输入框（含剩余重试次数）及多设备选择器，并绑定 `fido_dev_cancel`；PIN 读取后立即覆写清空密码框文档，不可取消的等待框忽略关闭窗口与 `Ctrl+W`。
- **跨设备平台密钥拦截**：若同步配置将 `WINDOWS_HELLO` 密钥带到 macOS / Linux，或将 `MAC_SECURE_ENCLAVE` 密钥带到 Windows / Linux，`Fido2Service.sign()` 会在调用底层前直接拦截并抛出 `Fido2Exception.CapabilityUnavailable`，提示该密钥绑定原设备硬件、无法跨平台签名。

### 明确不支持的边界

| 场景 / 特性 | 支持状态 | 原因与说明 |
| --- | --- | --- |
| 云同步浏览器 Passkey（iCloud Keychain / Google Password Manager / Apple `ASAuthorization`） | 不支持 | 依赖 HTTPS 关联域与浏览器 WebAuthn 上下文，与 OpenSSH `application = "ssh:"` 及离线桌面 SSH 语义不兼容 |
| `webauthn-sk-*` 客户端签名 | 不支持 | 仅支持标准 OpenSSH `sk-ssh-ed25519@openssh.com` 与 `sk-ecdsa-sha2-nistp256@openssh.com` |
| Termora 主密码（Master Password）数据库解锁 | 支持（`hmac-secret`） | `sk-*` 签名含递增 `counter` 不用于加密，改为通过专用 `hmac-secret` 凭据对随机 32B `salt` 派生确定性密钥封装 `DbSecret`（Windows 11 22H2+ 已支持外置钥匙与兼容版本 Windows Hello；macOS / Linux 待 `libfido2` 补全）（见 [主密码机制](master-password.md)） |
| SSH 服务端主机密钥（`HostKey`） | 不修改 | `sk-*` 客户端硬件签名工厂仅注入客户端 `publickey` 用户认证（`SshAlgorithms.pubKeyAuthFactories()`），不改变服务端主机密钥协商策略 |
| 安全密钥证书（`sk-*-cert-v01@openssh.com`） | 暂不支持 | 留待后续阶段与证书体系统一扩展 |
| 远端 OpenSSH < 8.2 服务端 | 不支持 | 服务端未实现 `PROTOCOL.u2f` `sk-*` 公钥解析与验签 |

## 实现与测试

### 分层架构与包边界

架构上严格拆分 **纯 FIDO2 领域层** 与 **SSH 协议适配层**：

- `app.termora.fido2.*` **零引入 `org.apache.sshd.*`**；对外公开 API 仅暴露 `Fido2Service` 与 `Fido2Models`，其余 Provider、原生绑定与 UI 交互实现均为 `internal`。
- `app.termora.ssh.sk.*` 负责 OpenSSH `sk-*` 密钥编解码、签名工厂与 `Fido2Service` 桥接，经由 `app.termora.ssh.SshExtensions.register()` 在启动期统一注册（仅限 `ApplicationInitializr` 与测试 setup 调用）。

| 包 / 文件 | 可见性与职责 |
| --- | --- |
| `app.termora.fido2/Fido2Service.kt` | `public`；无 `ApplicationScope` 锁竞争的全局单例门面与测试构造入口，按 OS 装配 Provider、封装 `SwingFido2Interaction`、校验跨平台绑定密钥，提供 `probeAll` / `capabilitiesFor` / `enroll` / `sign` / `listResident` / `enrollHmacSecret` / `evaluateHmacSecret` |
| `app.termora.fido2/Fido2Models.kt` | `public`；算法、来源、操作、不可用原因、能力矩阵、`Fido2Flags`、请求/凭据/断言模型与 `Fido2Exception` 密封异常 |
| `app.termora.fido2/Fido2Provider.kt` | `internal`；`Fido2Provider` 与 `Fido2Interaction` 内部契约 |
| `app.termora.fido2.provider/AbstractFido2Provider.kt` | `internal`；双层门禁模板（OS 门禁 → 运行时探测缓存）、统一前置参数校验与等待生命周期 |
| `app.termora.fido2.provider.windows/*` | `internal`；`WinWebAuthnBindings.kt`（`ntdll.RtlGetVersion` 与 `webauthn.dll` JNA 绑定）、`CborCoseParser.kt`（CBOR / `authData` / COSE 公钥提取与 DER ECDSA 解析）、`WinWebAuthnProvider.kt`（`EXTERNAL_USB` 与 `WINDOWS_HELLO` 实现） |
| `app.termora.fido2.provider.macos/*` | `internal`（TODO 桩）；`MacSshKeychainBindings.kt`、`MacSecureEnclaveProvider.kt`、`MacLibFido2Provider.kt` |
| `app.termora.fido2.provider.linux/*` | `internal`（TODO 桩）；`LinuxLibFido2Provider.kt` |
| `app.termora.fido2.provider.libfido2/*` | `internal`（TODO 桩）；`AbstractLibFido2Provider.kt`、`LibFido2Bindings.kt` |
| `app.termora.fido2.ui/SwingFido2Interaction.kt` | `internal`；基于 Swing 的等待提示、取消、PIN 输入与多设备选择实现 |
| `app.termora.ssh.sk/*` | `SshSkKeys.kt`、`SshSkSignatures.kt`、`SshSkRegistration.kt`、`SshSkDisplay.kt`；`sk-*` 公私钥编解码、客户端签名适配、本地化文案辅助与 `SshExtensions` 注册 |
| `app.termora.plugin.internal.ssh/*` | `SshAgentFactory.kt` / `TermoraSshAgentClient.kt`（修复 Agent `sk-*` 签名截断）、`SshAlgorithms.kt`（客户端公钥认证注入 `sk-*` 签名工厂）、`SshClients.kt` / `SSHTerminalTab.kt` / `SshConnectionTestReport.kt`（等待签名连接阶段与日志）、`SshSettingsOption.kt`（FIDO2 能力状态与自检面板） |
| `app.termora.keymgr/*` | `OhKeyPair.kt`、`OhKeyPairKeyPairProvider.kt`、`KeyPairImport.kt`、`KeyManagerPanel.kt`；`ED25519-SK` / `ECDSA-SK` 生成、导入、读取常驻密钥、导出与 `ssh-copy-id` |

### 测试验证

```powershell
.\gradlew.bat :test --tests "app.termora.fido2.*" --tests "app.termora.ssh.sk.*" --tests "app.termora.keymgr.*" --tests "app.termora.plugin.internal.ssh.*" --tests app.termora.I18nTest
```

- 单元测试覆盖 Windows Build / WebAuthn API 版本门禁、CBOR / COSE 公钥提取、DER ECDSA 签名解析、JNA 结构体布局、macOS / Linux 桩降级行为、`sk-*` OpenSSH 编解码、SSH Agent `sk-*` 完整响应解包以及连接阶段状态日志。
- 真实硬件回归需在 Windows 11 22H2+（USB 安全密钥与 Windows Hello）及 macOS 26+ / Linux 实机上连接 OpenSSH 9.6 / 10.6 服务端验收（详见 [macOS 与 Linux FIDO2 实现指南](../development/fido2-macos-linux-guide.md#d-真机硬件验收清单)）。
