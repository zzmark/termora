# SSH 算法策略与连接诊断

支持按主机配置 SSH 算法三段优先级策略（正常 / 警告 / 禁用）、协商命中弱算法时在认证前弹窗确认，并在普通模式与 Debug 模式下提供分层的握手诊断输出。

## 入口与配置

- **统一 Debug 开关**：「设置 → 常规 → Debug」（底层键 `database.terminal.debug`），同步控制 SSH 连接详细握手日志与已打开终端的 `TerminalPanel.Debug` 输出。
- **全局 SSH 默认设置**（「设置 → SSH」，`SshSettingsOption` → `DatabaseManager.ssh`）：
  - **默认 SSH Agent**：按当前系统平台分别保存（`defaultSshAgent.windows` / `defaultSshAgent.macos` / `defaultSshAgent.linux`），不跨平台覆盖；全平台均支持选择系统默认或输入自定义端点（Windows 为 Pageant / Named Pipe，macOS/Linux 为 `SSH_AUTH_SOCK` 或 `/...` Unix Socket）。仅作用于 `AuthenticationType.SSHAgent` 认证，不改变 `ForwardAgent` 与主密码解锁。
  - **全局默认 SSH 算法**（`algorithmsCustomized` + 五类 `policyKey`）：与主机设置复用同一套 `SshAlgorithmsEditorPanel` 与自定义开关，即时保存且阻止将最后一可用算法移入 `disabled`；关闭时跟随当前 Apache MINA SSHD 默认策略。
- **主机 SSH 设置**（`SSHHostOptionsPane`）：

| 配置项 | 可选内容与说明 |
| --- | --- |
| SSH Agent 端点 | 首位固定为「默认值（当前上级生效值）」，解析优先级 `主机显式配置 > 设置-SSH 默认值 > macOS config/ssh-agent.sock > 系统默认`；跨平台打开不兼容值时回落到默认值，仅修改其他字段保存时保留原值 |
| 五类算法列表 | 密钥交换（KEX）、主机密钥、加密（Cipher）、MAC、压缩（Compression） |
| 自定义开关 | 三层优先级 `SSH 连接 > 设置-SSH > MINA 默认`；关闭时灰显实时展示上级生效策略并保留本机自定义，开启时支持一键恢复为上级默认策略 |

## 三段算法策略与弱算法确认

开启自定义时，每类算法列表由两个不可相互跨越的分隔标记（`warn` 始终位于 `disabled` 上方）划分为三段，列表顺序即实际发送优先级，且保存时每类至少需保留一个当前 MINA 可用算法：

| 区域 | 是否发送给服务端 | 协商命中后的行为 |
| --- | --- | --- |
| `== warn below ==` 上方（`normal`） | 是 | 正常使用 |
| `warn` 与 `disabled` 之间（`warn`） | 是 | 建立传输加密后、发送密码或私钥前弹出 `SshAlgorithmWarningDialog` 确认 |
| `== disabled below ==` 下方（`disabled`） | 否 | 不加入 MINA 算法工厂列表 |

### 推荐策略与警告确认

- **恢复推荐策略**：运行时根据当前 MINA 能力动态构造：当前 MINA 默认算法（主机密钥默认列表还会将已支持的内置注册扩展如 `ssh-mldsa44-ed25519` 自动置于证书签名之后、普通主机密钥首位）按原始顺序放入 `normal`；旧版本兼容算法（如环境支持的 `diffie-hellman-group1-sha1`、`diffie-hellman-group14-sha1`、`diffie-hellman-group-exchange-sha1`，非默认主机密钥签名，以及 `zlib`/`zlib@openssh.com`）放入 `warn`；其余可用算法放入 `disabled`（`none` Cipher 不进入候选；`group1-sha1` 的 fallback 仅在自定义启用时打开）。
- **认证前拦截**：初始 KEX 完成后、调用 `session.auth()` 前检查协商结果（Cipher、MAC、Compression 同时校验 C2S/S2C 并去重）。命中 `warn` 区即弹出汇总窗口让用户选择「仅本次继续」或「取消连接」（无法获取窗口 owner 时安全失败取消）；确认仅本次有效，不改写保存策略。

### 客户端公钥认证策略（与主机密钥解耦）

客户端发起 `publickey` 用户认证使用的签名算法策略独立于上述主机密钥（`HostKey`）策略，不新增配置分类，也不提供界面或持久化键；`SshAlgorithms.pubKeyAuthFactories()` 直接遍历 `allHostKeyFactories()`，排除禁用的 `ssh-dss` 系列并将 `ssh-rsa` 系列置后，其余已支持算法按优先顺序直接放行：

| 处理方式 | 覆盖算法 | 行为说明 |
| --- | --- | --- |
| 直接放行 | 除 `ssh-dss` 与 `ssh-rsa` 系列外的所有已支持主机/认证签名算法（含 `ssh-mldsa44-ed25519` 等已注册扩展、`ssh-ed25519`、`ecdsa-sha2-nistp*`、`rsa-sha2-512`、`rsa-sha2-256`、`*-cert-v01@openssh.com`、`sk-*`） | 直接签发认证签名 |
| 签名前确认 | `ssh-rsa`、`ssh-rsa-cert-v01@openssh.com` | 仅当服务端实际回复 `PK_OK`、即将调用私钥签名（`appendSignature`）且当前会话尚未确认该算法时，弹出 `SshAlgorithmWarningDialog.confirmPublicKeyAuth`（展示「公钥认证签名: `<algo>`」与独立签名风险提示）；未确认或 `owner == null` 时立即写入中断异常并关闭会话（不回退密码认证）；同一会话同算法确认一次后不重复弹窗 |
| 禁用排除 | `ssh-dss`、`ssh-dss-cert-v01@openssh.com` | 不会加入 `PolicyUserAuthPublicKeyFactory` 的签名工厂列表 |

由于两套策略解耦，即使主机在「主机密钥」策略中禁用了 `ssh-mldsa44-ed25519`，客户端仍可使用 `ssh-mldsa44-ed25519` 用户密钥完成公钥认证。

### 后量子混合密钥（`ssh-mldsa44-ed25519`）

基于内嵌 `bcprov-jdk18on:1.87` 实现兼容 OpenSSH 10.6 / `draft-ietf-sshm-composite-sigs` 的 ML-DSA-44 + Ed25519 混合后量子签名（公钥 1344 字节、私钥保存 64 字节双种子、签名 2484 字节，报告密钥位数为 `512`）：

- **密钥管理与持久化**：密钥管理器（`KeyManagerPanel` 与非 UI 校验逻辑 `KeyPairImport.kt`）支持生成 `MLDSA44-ED25519` 密钥、导入 OpenSSH 10.6 明文与 bcrypt 口令加密私钥（`openssh-key-v1`，导入前经 `validateImportedKeyPair` 统一校验 RSA / Ed25519 / ECDSA / `MLDSA44-ED25519` 公私钥匹配，且按解析结果直接构造 `OhKeyPair`）、查看与编辑、ZIP 导出、`ssh-copy-id` 分发、`OhKeyPair` 持久化以及 `SFTPPtyTerminalTab` 临时私钥写入与默认 `HostKeyAlgorithms` 顺序对齐。
- **SSH 协议与认证集成**：由 `ApplicationInitializr` 在启动期统一调用 `app.termora.ssh.SshExtensions.register()` 注册算法与编解码器，支持主机密钥协商、`known_hosts` 读写与 SHA-256 指纹 / `KeyRandomArt` 校验、客户端公钥认证、`SshAgentSigner` 公钥解析与本机 OpenSSH 10.6 `ssh-agent` 互操作；未自定义主机密钥策略的主机默认启用且优先级高于 `ssh-ed25519`，已启用自定义策略的旧配置在规范化时会把新增的 `ssh-mldsa44-ed25519` 追加到 `disabled` 而不会静默启用。
- **支持边界**：当前支持裸公钥与私钥认证/主机密钥校验，证书变体（`ssh-mldsa44-ed25519-cert-v01@openssh.com`）暂未支持。

## 连接诊断与配置存储

### 连接阶段与分层日志

由 `SshClients.ConnectionProgress` 监听 MINA 会话事件并在自定义 `ClientSession.sendKexInit()` 终态入口捕获实际发送的整包，保证逻辑顺序为 `客户端整包 → 服务端整包 → 协商结果`；C2S 与 S2C 一致时合并输出，并用原子标志去重避免实时回调与关闭兜底重复打印：

- **本地毫秒时间戳**：所有连接状态与握手诊断行统一前置 `[HH:mm:ss.SSS]`（如 `[02:18:09.123] [SSH] ...`），便于定位 DNS、代理建连、KEX 或认证耗时环节。
- **跳板机握手区分**：经由跳板机连接时，跳板每一跳的握手同样经由 `ConnectionProgress` 完整输出，并在前缀中标注 `[SSH][跳板]`（单跳）或 `[SSH][跳板 i/N]`（多跳），建立本地端口转发时输出 `JumpForwarding` 阶段；后续经本地回环转发的跳次仍显示真实目标 `host:port`。
- **代理状态输出**：每一跳紧随 `Connecting` 输出实际代理状态（包括直连、经由跳板无代理、启用 `HTTP`/`SOCKS5` 代理地址及可选用户名，或因跳板转发/`127.0.0.1` 跳过主机代理）；严禁输出代理密码。

| 模式 | 显示内容 | 不允许输出 |
| --- | --- | --- |
| Debug 关闭 | 带时间戳的连接阶段、代理状态、跳板阶段与转发提示；KEX 失败时直接打印具体原因（例如 `Unable to negotiate key exchange...`） | 双方完整算法候选列表 |
| Debug 开启 | 额外输出客户端/服务端完整 `KEXINIT` 提议、最终协商结果、当前配置认证方式及通道/转发细节 | 密码（含代理密码）、私钥内容或 Agent 凭据 |

### 连接信息浮窗与测试连接报告

SSH 终端右上角浮动工具栏在「系统信息」旁提供「连接信息」按钮（`ConnectionInfoVisualWindow`，自动记忆开关与窗口位置）：

- **展示内容**：目标主机、远端 SSH 版本、五类协商算法（密钥交换算法、主机密钥类型、加密算法、MAC 算法、压缩算法；C2S 与 S2C 一致时合并展示，不同步时分别列出）、会话数（`SshSessionPool` 共享引用与当前活跃非探针 SSH 通道数，使用跳板时附带链路会话总数）、代理状态（是否通过代理、协议类型及 `[用户名@]主机:端口`，绝不展示密码）以及跳板机汇总与每跳独立明细（连接状态、服务器版本、每跳代理状态、本地端口转发端点、五类协商算法与活跃通道数）。
- **数据来源与操作**：全部直接读取本地 MINA `ClientSession` 与 `SshSessionPool` 元数据（零远端命令开销），支持事件驱动与每 2 秒自动刷新、手动刷新以及右上角或表格右键菜单「复制值 / 复制全部」。

在主机设置弹窗（`NewHostDialogV2`）点击「测试连接」时，`SSHProtocolProvider.testConnectionReport` 会基于当前弹窗临时配置执行测试并弹出分级连接报告（`SshConnectionTestReportDialog`）：

- **未保存主机代理生效**：`MyJGitSshClient` 与 `MyIoConnector` 优先按当前会话注册的 `Host` 配置走 HTTP/SOCKS5 代理，再回退数据库记录；新建或修改未保存的代理设置在测试连接时同样生效（跳板转发与 `127.0.0.1` 回环目标仍按规则跳过）。
- **逐跳与分步展示**：按连接顺序自上而下展示；配置代理时显示「代理连接」（未配置则省略），存在跳板机时逐条展示每个跳板节点（包含「端口转发」步，默认折叠，失败时自动展开）与目标主机节点，并支持在「SSH 握手与协商」步内联展开五类协商算法明细；测试连接认证失败直接写入报告，不弹出交互重输认证框，并在服务端返回允许方式列表时附带提示服务端支持的认证方式。

### 持久化与 MINA 升级兼容

配置存储在 `Host.options.extras`（`sshAlgorithmsCustomized` 与 `sshKeyExchangePolicy` / `sshHostKeyPolicy` / `sshCipherPolicy` / `sshMacPolicy` / `sshCompressionPolicy` 五个 version-1 JSON 策略键）：

- **实时默认与精简保存**：未启用自定义时，仅在 `sshAlgorithmsCustomized=true` 生效后才读取保存的 JSON 策略，其余情况直接返回当前 MINA 实时默认列表（忽略历史自动保存的默认快照与未带自定义标记的旧版键），保存时也仅持久化与当前默认存在实质差异的类别。
- **MINA 升级规范化**：重复项保留首次位置；已保存但当前不可用的算法保留原位并灰显提示；MINA 新增算法一律追加到 `disabled` 而不会静默启用。

> 当前连接握手诊断与五类 KEX `warn` 确认覆盖初始 KEX（不含会话建立后的 rekey）；客户端公钥认证 `warn`（`ssh-rsa` / `ssh-rsa-cert-v01@openssh.com`）在私钥签名前按「会话 + 算法」触发一次；同一 `SshClient` 的算法策略会应用到通过它建立的跳板机各跳。

## 实现与测试

| 文件 | 职责 |
| --- | --- |
| `SettingsOptionsPane.kt` / `SshSettingsOption.kt` / `SSHHostOptionsPane.kt` | 常规页统一 Debug 开关、「设置 → SSH」全局 SSH Agent 与默认算法、主机 SSH 编辑器与 `SshAlgorithmsEditorPanel` 复用 |
| `SshAlgorithms.kt` / `SshAgentConfiguration.kt` / `SshAlgorithmWarningDialog.kt` | MINA 目录、三层算法/Agent 解析与回退、客户端公钥认证策略（排除 `ssh-dss` 并前置现代算法）、规范化与两类场景各自独立的弱算法确认框 |
| `SshExtensions.kt` / `mldsa/MlDsa44Ed25519.kt` / `src/main/java/org/apache/sshd/` | 启动统一扩展注册入口（`app.termora.ssh.SshExtensions`）、`app.termora.ssh.mldsa` 下的 `ssh-mldsa44-ed25519` 密码原语/OpenSSH 编解码/签名工厂，以及 `sshd-common` 3 个最小扩展补丁（`Buffer`、`BufferPublicKeyParser`、`KeyUtils`） |
| `SshClients.kt` / `SshPublicKeyAuthentication.kt` / `SSHTerminalTab.kt` / `SFTPPtyTerminalTab.kt` | 算法工厂注入、默认主机密钥顺序对齐、`PolicyUserAuthPublicKeyFactory` 公钥认证策略与签名前弱算法拦截、握手事件监听、失败根因捕获与阶段输出 |
| `SshConnectionTestReport.kt` / `SshConnectionTestReportDialog.kt` / `SSHProtocolProvider.kt` / `NewHostDialogV2.kt` | 临时主机代理注册与查找回退、SSH 测试连接阶段记录与分级测试报告弹窗 |
| `KeyPairImport.kt` / `KeyManagerPanel.kt` / `OhKeyPair.kt` | 密钥对导入转换与公私钥一致性校验（含 Bouncy Castle 校验 ECDSA 曲线点）、密钥管理界面与 `OhKeyPair` 类型常量 |
| `OpenSshCompatibilityIntegrationTest.kt` / `SSHDFactory.kt` / `src/test/resources/sshd/{name}/` | 由 `SSHDFactory` 自动发现 `src/test/resources/sshd/{name}/Dockerfile`（当前含 `alpine-openssh-9.6` / `alpine-openssh-10.6`），通过 `@TestFactory` 验证真实握手、`known_hosts`、双向公钥认证与向下兼容 |

```powershell
.\gradlew.bat :test --tests app.termora.plugin.internal.ssh.SshAlgorithmsTest --tests app.termora.plugin.internal.ssh.SshClientsTest --tests app.termora.plugin.internal.ssh.SshAgentConfigurationTest --tests app.termora.plugin.internal.ssh.SshConnectionStatusTest --tests app.termora.plugin.internal.ssh.SshConnectionTestReportTest --tests app.termora.I18nTest
.\gradlew.bat :test --tests app.termora.ssh.mldsa.MlDsa44Ed25519Test --tests app.termora.keymgr.KeyImportValidationTest --tests app.termora.KeyUtilsTest --tests app.termora.masterpassword.SshAgentSignerTest
.\gradlew.bat :test --tests app.termora.transfer.internal.sftp.SFTPIntegrationTest --tests app.termora.plugin.internal.ssh.SshSystemMonitorIntegrationTest --tests app.termora.plugin.internal.ssh.OpenSshCompatibilityIntegrationTest
```
