# 与原分支的完整差异清单

本文完整记录当前分支 `2.x-zzmark` 相对上游基线 [`TermoraDev/termora@a3c2831`](https://github.com/TermoraDev/termora/tree/a3c283150951bedc094e57651beba6bd0bc6bb55)（`2.x`，2026-07-07）的所有新增功能、增强修复、删减变更及构建工程调整。

## 1. 新功能

| 类别 | 说明 | 详细文档 |
| --- | --- | --- |
| 主密码与多槽位解锁（口令 / FIDO2 `hmac-secret` / SSH Agent） | 基于统一 `KeySlotProvider` 多槽位保管库（`__DB_MASTER_SLOTS_V1`）独立包裹 `DbSecret`，支持主密码（PBKDF2-HMAC-SHA512 210k）、FIDO2 `hmac-secret`（Windows 11 22H2+ `webauthn.dll` 已实现外置安全密钥与 Windows Hello，支持多把备用钥匙及域分离 HKDF 派生）与本地 `ssh-agent` 并存，支持修改主密码不失效硬件槽位、并发更新槽位、旧版 v0 原子迁移、两版密文并存时解锁成功后备份旧键与启动默认/手动槽位解锁 | [主密码机制](features/master-password.md) |
| 分栏工作区 | 新增临时分栏容器（支持多种分屏预设、窗格最大化与切换、容器内输入广播、多会话关闭二次确认、跨容器和跨窗口标签拖拽，以及非分栏多会话时拖至窗口边缘自动与下一会话建容器分栏） | - |
| Windows 内嵌 RDP 客户端 | 基于 .NET Framework WinForms 集成原生 MSTSC ActiveX 宿主（`mstscax`），支持内嵌/外部切换、显示与重定向设置、右键连接信息浮窗与独立全屏窗口 | [RDP 主机设置](features/rdp.md) |
| macOS 内置 FreeRDP 客户端 | 随包编译打包打补丁的 FreeRDP 3.34.1（`sdl-freerdp`）及非系统动态库，独立窗口运行并支持 VideoToolbox H.264、动态显示、MacAudio 与管道传密 | [RDP 主机设置](features/rdp.md)、[macOS FreeRDP 构建](development/freerdp-macos.md) |
| RDP 代理与 SSH 跳板机 | Windows（内嵌与外部）及 macOS FreeRDP 均支持 HTTP `CONNECT`、SOCKS5 代理以及单跳/多跳 SSH 跳板机本地 TCP 转发 | [RDP 主机设置](features/rdp.md) |
| SSH 终端系统状态栏 | 底部单行状态栏展示主机、CPU 及 32 次采样历史、内存、网络上传/下载、当前用户与存储挂载点，共享短期 Exec 采集，支持右键复制、模块显隐与开关 | [SSH 系统状态栏](features/ssh-system-status.md) |
| SSH 算法策略与连接诊断 | 新增「设置 → SSH」全局默认页，实现 `SSH 连接 > 设置-SSH > MINA 默认` 三层算法继承与弱算法确认；按主机配置五类算法三段策略（正常/警告/禁用），并将客户端公钥认证签名策略与主机密钥解耦（禁用 `ssh-dss`，对 `ssh-rsa` 在私钥签名前弹窗确认）；连接日志带毫秒时间戳、跳板前缀区分（`[SSH][跳板]` / `[SSH][跳板 i/N]`）及每跳代理状态输出，浮动工具栏提供「连接信息」浮窗查看协商算法、会话/通道数、代理与跳板明细，普通模式输出明确 KEX 失败原因，统一 Debug 开关查看完整握手提议 | [SSH 算法策略与诊断](features/ssh-algorithms.md) |
| 后量子 SSH 密钥 `ssh-mldsa44-ed25519` | 基于内嵌 Bouncy Castle（`app.termora.ssh.mldsa` 与 `app.termora.ssh.SshExtensions`）实现兼容 OpenSSH 10.6（`draft-ietf-sshm-composite-sigs`）的 ML-DSA-44 + Ed25519 后量子混合签名，支持密钥管理器生成/导入（明文及 bcrypt 口令加密 `openssh-key-v1` 并校验公私钥匹配）/导出/`ssh-copy-id`、主机密钥协商（默认优先于 `ssh-ed25519`）、`known_hosts` 读写校验、公钥认证及本机 `ssh-agent` 公钥解析（暂不支持证书变体） | [SSH 算法策略与诊断](features/ssh-algorithms.md) |
| FIDO2 硬件安全密钥与 SSH-SK 认证 | 新增纯 FIDO2 服务层（`app.termora.fido2`）与 OpenSSH `PROTOCOL.u2f` 适配层（`app.termora.ssh.sk`），支持 `sk-ssh-ed25519@openssh.com`（`ED25519-SK`）与 `sk-ecdsa-sha2-nistp256@openssh.com`（`ECDSA-SK`）密钥生成、OpenSSH 明文/加密导入导出、`ssh-copy-id`、读取常驻密钥入口及「设置 → SSH」能力状态自检面板；Windows 11 22H2+ 通过 `webauthn.dll` 零管理员权限接入外置安全密钥与 Windows Hello，macOS 26+ 与 Linux 预留可编译 Provider 桩 | [FIDO2 安全密钥](features/fido2.md)、[macOS/Linux 实现指南](development/fido2-macos-linux-guide.md) |
| 终端录制与 zstd 压缩 | 支持 asciicast v3 录制与可选键盘输入录制、日志浏览器回放 v2/v3（倍速/暂停/进度跳转与控制序列隔离）、后台 zstd 压缩与重启恢复补压 | [终端录制与回放](features/terminal-recording.md) |
| 自定义终端主题 | 「设置 → 主题颜色」基于 `Custom Light`/`Custom Dark` 基底复制、重命名、删除、重置与编辑 24 项颜色，修改后热重载生效并联动外观设置 | [自定义终端主题](features/custom-themes.md) |
| 主机标签页颜色 | 为主机配置预设色与自定义颜色（适配明暗主题叠加），在主机树与标签页右键提供统一入口并实时刷新同主机已打开标签页 | - |
| 自动 AOT Cache 加速 | 为 Windows ZIP 与 Linux tar.gz 自动探测并维护 JDK 25 AOT Cache 生命周期，异常或创建失败自动熔断回退 | [自动 AOT Cache](features/aot-cache.md) |
| 启动基线探针与静态启动图 | 提供默认关闭的启动阶段探针（`StartupProbe` / `StartupUiProbe`）、`Measure-TermoraStartup.ps1` 冷启动脚本与 Windows ZIP `-splash` 静态启动画面 | [Windows ZIP 启动基线](development/startup-baseline.md) |

## 2. 增强与修复

- **SSH Agent 跨平台端点隔离与默认回退**：「设置 → SSH」按平台独立保存默认 SSH Agent（不跨平台同步），主机下拉首项支持选择「默认值」并按 `SSH 连接 > 设置-SSH > 系统默认` 解析；`SshAgentConfiguration` 全平台支持自定义 Unix Socket / Named Pipe 并在遇到跨平台不兼容端点时回落到默认值，仅修改主机其他字段保存时保留原配置。
- **SSH Agent `sk-*` 签名截断修复与等待签名状态日志**：新增基于 JGit 公开 `Connector` 接口的 `TermoraSshAgentClient`，解析 `SSH2_AGENT_SIGN_RESPONSE` 时为 `SecurityKeyPublicKey` 完整保留 `string raw_sig || uint8 flags || uint32 counter`，修复 JGit 默认客户端截断安全密钥签名的问题；同时在等待 SSH Agent 签名（`ConnectionStage.AgentSigning`）与硬件安全密钥验证（`ConnectionStage.SecurityKeySigning`）时在终端输出带时间戳与跳板前缀的等待提示。详见 [FIDO2 安全密钥](features/fido2.md)。
- **SSH SOCKS5 代理握手修复**：新增符合 RFC 1928 / RFC 1929 的 `SshSocks5ClientConnector` 替换 JGit 7.8.1 存在 JGit #317 缺陷的 `Socks5ClientConnector`，完整消费服务端 CONNECT 响应（IPv4/IPv6/FQDN）并支持代理端域名解析与 TCP 分片交付，避免多余响应字节污染后续 SSH 握手流；同时遵循代理认证开关决定是否发送凭据。
- **SSH 未保存主机代理生效修复**：在 `MyJGitSshClient` 按会话注册当前连接的 `Host`，`MyIoConnector.connect` 优先读取会话注册主机再回退数据库记录，并在经跳板机本地转发（`Middleware`）阶段跳过代理，修复主机配置页「测试连接」等未入库场景跳过代理的问题。
- **SSH 测试连接分级报告**：将 SSH 主机设置页「测试连接」结果升级为按连接顺序自上而下展示每跳与各阶段状态及耗时的报告弹窗（代理连接仅在配置时展示，跳板机默认折叠且失败自动展开并包含端口转发，支持展开五类协商算法）；测试期禁用认证失败重输弹窗，并在服务端返回允许方式时提示服务端支持的认证方式。
- **鼠标中键关闭标签页**：在终端标签页栏支持点击鼠标中键关闭可关闭标签页。
- **退出确认条件优化**：关闭最后一个主窗口且当前没有已打开的连接标签页（含远端文件传输页与独立连接窗口）时跳过退出确认。详见 [退出确认](features/exit-confirmation.md)。
- **主机属性保存更新修改时间**：在 `NewHostDialogV2` 保存已有主机属性时递增 `updateDate`，便于外部同步机制识别属性变更。
- **Windows 外部 RDP 密码加密改造**：外部 `mstsc.exe` 模式改用 Windows DPAPI（`Crypt32Util.cryptProtectData`）加密 `.rdp` 密码，移除 PowerShell 转换与剪贴板中转明文密码。
- **macOS FreeRDP 容错与错误日志**：补充子进程标准错误尾部日志与失败诊断提示，防止启动或异常退出静默丢失信息。
- **macOS 渲染与弹窗释放修复**：开发运行与打包参数禁用 Metal 渲染（`-Dsun.java2d.metal=false`，规避 JBR-9171 窗口假死），并在 `MasterPasswordUnlockDialog.unlock()` 结束后调用 `dispose()` 释放原生 peer。详见 [主密码机制](features/master-password.md)。
- **终端渲染与 PTY 输出管线性能优化**：为 `TerminalLine` 引入脏标记与字素缓存，`TerminalDisplay` 启用按裁剪区渲染、纯 ASCII 合批绘制、背景/装饰合并与三级字体缓存（同步修复闪烁隐藏文本坐标偏移）；超链接与关键词高亮改为按行版本号增量缓存；`PtyConnectorReader` 接入空闲即时投递、按显示器刷新率（30Hz~144Hz，默认 60Hz）动态合批与背压控制（背压等待 100ms 内 EDT 既未开始排空也不在排空中才判定停摆并转入溢出模式，EDT 仅是慢时背压保持有效；溢出模式设硬上限（默认 32 倍背压阈值）；EOF 或读取异常时分批交付完毕再结束录制；排程代号防止过期定时器句柄覆盖新句柄导致输出停滞）；每个连接通过有界队列在后台按顺序写入 PTY，大粘贴（≥64K 字符）单独保留一份原文、不落地临时文件，在后台分块编码发送（阻塞写入即按远端读取速度节流），期间锁定该标签页的用户输入（键盘、粘贴、代码片段、宏回放均拒收并提示），仅 `Ctrl+C`（按按键事件识别，兼容 Kitty/modifyOtherKeys 编码）可中止：中止后补发 `ESC[201~` 结束 bracketed paste 再按顺序发送 `Ctrl+C`；ZModem 传输开始时立即中止剩余粘贴并提示，终端协议应答不受锁定影响；bracketed paste 模式下剔除除 TAB/CR/LF 外的 C0、ESC 与 C1 控制字符，防止内嵌 `ESC[201~` 提前结束粘贴而注入命令；宏改为在终端写入层按输入来源录制（键盘、粘贴、代码片段与命令历史），不再录入协议应答及 SFTP 密码、登录脚本等连接层自动输入；队列满时提示重试；收敛全局光标闪烁调度并优化 `TerminalReader`、`TerminalLineBuffer` 及 ZModem 热路径数据结构。
- **终端宽字符覆写对齐、xterm 鼠标追踪、OSC 颜色应答与 CSI 兼容修复**：修复 `TerminalLine` 局部覆写/擦除/增删宽字符后残留孤立 `SoftHyphen` 及行尾换行劈字导致的 TUI 布局错位；修复互斥鼠标模式误关、SGR `1006` 编码优先级、`urxvt`/`X10` 报文格式、滚轮事件（64/65 与 `?1007` 备用滚动）、拖拽/移动上报、`Shift` 强制选区与视口网格坐标；新增 OSC `10`/`11`/`12` 主题前景/背景/光标颜色查询应答（沿用请求终止符写回 PTY），并为本地终端与 SSH 会话默认注入可被覆盖的 `COLORTERM=truecolor`；兼容 `CSI` 省略参数、`CUP` 滚动区边界、`?2026h/l` 同步输出与截断 SGR 序列。
- **xterm 渲染属性、能力查询、Unicode 宽度与现代键盘协议增强**：通过 `TextStyle` 显式 RGB 标志位与位属性支持 `RGB(0,0,0..16)` 及 `38;5;16` 真彩/索引区分、冒号子参数（`38:2`、`48:5`、`4:1..5`）、SGR `58`/`59` 下划线配色、SGR `8`/`28` 隐藏、SGR `53`/`55` 上划线及 5 种下划线样式（单线/双线/波浪/点线/虚线）渲染；新增 `REP`/`HPA`/`HPR`/`VPR`/`SCOSC`/`SCORC`/`DECSTR` 与 `DECRQM`/`DECRQSS`/`XTVERSION`/`XTGETTCAP`/`XTWINOPS` 查询应答（`XTGETTCAP` 仅接受 ASCII 十六进位名称、对非法名称不回显原文，防止经应答注入 shell 输入）；更新现代 Emoji/ZWJ/VS16/旗帜/组合字符宽度表与延迟换行（`xenl`）及 `?45h` 反向换行，修复 `?1049h/l` 光标保存恢复顺序、`RIS` 默认开启自动换行与 `CSI 3 J` 仅清空回滚历史；支持 `OSC 8` 超链接渲染点击（仅放行 `http`/`https`/`mailto`，拒绝 `file:` 等本地/UNC 目标，被拒链接不显示手形光标）、`?2026` 同步输出合批重绘、`?1004` 焦点事件上报（`ESC [I`/`O`）、`Alt+方向键/Home/End`、`Ctrl+Backspace/Space/Enter`、`modifyOtherKeys` 与 Kitty Keyboard Protocol。
- **xterm 8-bit 控制、动态色彩、左右边距与 Sixel 内嵌图像协议**：支持 C1 8-bit 控制字符（`0x84..0x9F`）与 `APC`/`PM`/`SOS` 静默吞并；支持 `OSC 4`/`104` 动态调色板与 `OSC 10..12` 设色及 `110..112`/`RIS` 重置；完善 `OSC 52` 空载荷清空与默认关闭、经 `AllowClipboardRead` 门控的只读查询；新增 `OSC 133` Shell 语义提示符追踪、顶部 `OSC 9;4` 任务进度条渲染及 `DECLRMM (?69)` / `DECSLRM (CSI Pl;Pr s)` 左右边距区域编辑与滚动；新增纯 JVM Sixel 内嵌图像协议解码与渲染（`DA1 ?62;4c`、`XTSMGRAPHICS`、`XTWINOPS 14;2t`、`?80`/`?8452` 模式、像素级 HLS/RGB 与 RLE 解码及回滚/覆盖清理）。
- **终端解析器健壮性与 xterm 语义修正**：OSC/DCS 处理抛出异常时仍复位序列状态，避免远端一条非法序列（如畸形 `OSC 1337`）使标签页永久吞掉后续输出；`ESC #`/`ESC SP`/`ESC %` 两字符序列跨读取边界仍正确解析；`OSC 52` 查询逐字符校验 selection；`DECANM (?2)` 极性改为 `?2h`=ANSI、`?2l`=VT52；主/备用屏幕分别保存 `DECSC` 光标且恢复时复制字符集；光标位于滚动区外时 `LF`/`IND` 只下移不滚动区域；`IL`/`RI`/`SD` 在屏幕行尚未增长时不再抛异常丢行；`ED 0/1`、`EL 2` 清除换行标记；重排时保留 Sixel 图像切片并改写 `OSC 133` 提示标记行号；字素渲染缓存全局限量（默认 2048 行）；终端协议应答（DA/DSR/OSC/DCS 应答、焦点与鼠标报告）在广播模式下只写回发起标签页；`?1001` 高亮跟踪按未跟踪处理，`Shift`+滚轮可在鼠标跟踪时滚动回滚历史；本地 PTY 输出按主机配置编码解码，输入写线程改用平台线程避免阻塞原生写入钉住虚拟线程承载线程。
- **终端协议兼容性检查与回归测试**：新增 295 项检查清单及 Termora 逐项结果，已发现缺陷另见 [终端已发现问题](development/terminal-compatibility-issues.md)；`src/test/kotlin/app/termora/terminal/checklist/` 新增 4 个无界面测试类（131 个用例，仅断言已确认的行为）。详见 [终端协议兼容性检查](features/terminal-compatibility.md)。

## 3. 删减与行为变更

- **Windows 安装包与官方分发渠道**：`build.gradle.kts` 的 `packOnWindows` 注释停用了 Inno Setup（`iscc`）`.exe` 安装包构建，Windows 本地打包只产出便携版 ZIP；上游 Homebrew、WinGet、Microsoft Store 与官方 GitHub Releases 渠道均对应原仓库版本，不适用于本 fork。
- **macOS RDP 旧方式移除与设备重定向边界**：移除 macOS 上调用系统 `open *.rdp` 启动外部客户端与剪贴板写入密码的旧流程，统一改用内置 FreeRDP 独立窗口；当前 macOS 版本不启用麦克风、打印机、驱动器与智能卡重定向（保留跨平台同步字段）。
- **仓库多语言 README 与演示截图清理**：删除原仓库多语言 README 副本（`README.zh_CN.md`、`README.de_DE.md`、`README.pt_BR.md`）及 `docs/` 下 12 张原仓库截图，精简重写为简体中文 [README.md](../README.md) 并重组整理 `docs/`。
- **「关于」页按 AGPL-3.0 合规改造并补充根目录 `LICENSE`**（[`SettingsOptionsPane.kt`](../src/main/kotlin/app/termora/SettingsOptionsPane.kt)、[`LicenseNoticeDialog.kt`](../src/main/kotlin/app/termora/LicenseNoticeDialog.kt)）：顶部补充衍生版与 AGPL-3.0 声明，保留原作者署名并新增维护者、上游仓库与开源协议入口，将源代码与问题反馈链接改指向本仓库 `2.x-zzmark` 分支并移除上游「交流群」链接；「开源协议」与「第三方依赖」支持在程序内直接弹窗查看随包内置的 [`LICENSE`](../LICENSE) 与 [`THIRDPARTY`](../THIRDPARTY) 原文。
- **移除 Mixpanel 遥测与上游云端账号/同步**：删除 `MixpanelService.kt` 及启动/插件遥测上报并移除 `mixpanel-java` 依赖；删除 `account/` 下 12 个云端登录、订阅升级与后台同步文件，移除 `AccountPlugin`（「设置 → 账号」不再显示），将 `AccountManager` 精简为纯本地单机模式以兼容现有数据库。
- **自动更新去上游化**：`UpdaterManager` 与 `UpdaterDialog` 改从 `zzmark/termora` 获取 Releases，移除 `dl.termora.cn` 官方镜像替换逻辑。
- **打包元数据与协议附带**：`build.gradle.kts` 在 `copy-dependencies` 中自动将 `LICENSE` 与 `THIRDPARTY` 复制进发行包；`jpackage`、POM、`AppxManifest.xml` 与 `termora.iss` 中的 `--vendor`、`--copyright`、包标识与项目 URL 改指 `zzmark`。
- **移除上游受限许可插件**：删除上游 `plugins/LICENSE`（仅限公开查看、禁止修改与再分发）及其覆盖的 14 个内置插件源码，清空 [`plugins/THIRDPARTY`](../plugins/THIRDPARTY) 并移除 [`plugins/common.gradle.kts`](../plugins/common.gradle.kts) 对 `plugins/LICENSE` 的打包引用；从 `settings.gradle.kts`、`build.ps1`、`build.sh` 及 GitHub Actions 中摘除旧插件构建任务，保留 [`plugins/`](../plugins/README.md) 目录供后续自研插件使用，并将 `jpackage` 改为仅在 `build/plugins/` 非空时自动挂载 `--app-content`。

## 4. 构建、依赖与测试调整

- **本地一键构建脚本与仓库规范**：新增 [`build.ps1`](../build.ps1)（Windows）和 [`build.sh`](../build.sh)（macOS/Linux），当前均仅构建主程序；版本号统一采用 `yy.M.d-rHHmm` 格式（如 `26.12.9-r0311`，见 [`VERSION`](../VERSION)）；新增 [`AGENTS.md`](../AGENTS.md)。详见 [本地构建与打包](development/build.md)。
- **Gradle 与依赖升级**：`build.gradle.kts` 将主程序 JAR 输出目录分离至 `build/main-jar/`，由 `copy-dependencies` 统一复制进 `build/libs/`，新增 `compileRdpActiveXHost` 编译 `RdpActiveXHost.cs` 与 `buildFreeRdpMacos` 任务；macOS 签名阶段通过 `isMachO` 过滤非 Mach-O 文件并优先签名 `.dylib`；GitHub Actions 收敛为 `.github/workflows/release.yml`（监听 `*.*.*-r*` 标签，当前仅构建 Windows x64 ZIP 并通过 `scripts/generate-release-notes.py` 按 Conventional Commits 1.0.0 规范自动生成附带 commit 链接的中文分类版本说明与 GitHub Release（暂移除排队超时的 macOS CI 任务，本地保留 macOS、Windows ARM 与 Linux 多平台打包能力））；仓库新增 `.githooks/commit-msg` 与 `scripts/validate-commit-msg.py` 校验本地提交格式并配置 `.github/dependabot.yml` 产出 `chore(deps)`；Windows（非 AppX）与 Linux（非 DEB）在 `jlink` 阶段额外复制 `java(.exe)` 供 AOT 探测；升级主工程依赖（Kotlin 2.4.21、Apache SSHD 2.20.1、JGit 7.8.1、Exposed 1.6.1、FlatLaf 3.8、Pty4J 0.14.0、jbr-api 1.12.0 等）与 CI/deb JBR 版本（`25.0.5.1-b635.117`），新增 `io.airlift:aircompressor` 与 Bouncy Castle 1.87（`bcprov`/`bcpkix`，支持后量子 KEX 与 `ssh-mldsa44-ed25519`），移除 `mixpanel` 并同步更新 `THIRDPARTY`；支持通过 `.gitignore` 忽略的 `local.properties` 指定本地 `JAVA_HOME`。
- **`sshd-common` 最小扩展补丁与 JAR 剥离**：`src/main/java/org/apache/sshd/` 下保留 `Buffer`（`putRawPublicKeyBytes` 未知算法编码兜底）、`BufferPublicKeyParser`（`registerParser` 外部解析器注册）与 `KeyUtils`（`getKeyType(Key)` 精确类匹配兜底及 `registerKeySizeResolver`/`getKeySize(Key)`）3 个 `sshd-common:2.20.1` 最小扩展补丁类以支持 `ssh-mldsa44-ed25519`；`copy-dependencies` 按 `sshd-common-*.jar` 匹配依赖 JAR 并自动剔除对应原始类及内部类并校验存在性，避免与主程序 JAR 发生类冲突。
- **Windows Wrapper 调整**：`gradlew.bat` 默认启用 `CHCP 65001` 与 `--enable-native-access=ALL-UNNAMED`。
- **SSH 集成测试镜像自构建**：将 `src/test/resources/sshd/Dockerfile`（旧 `linuxserver/openssh-server:9.3`）拆分为各自独立的 `src/test/resources/sshd/{name}/Dockerfile` 目录结构（当前包含 `alpine-openssh-9.6` 与 `alpine-openssh-10.6`，各版本目录自带独立 `Dockerfile` 与 `entrypoint.sh`），并拆出独立测试基础设施 `SSHDFactory` 自动扫描各目录通过 `@TestFactory` 驱动 `SFTPIntegrationTest`、`SshSystemMonitorIntegrationTest` 与 `OpenSshCompatibilityIntegrationTest`，方便扩展更多发行版或特殊配置容器。
