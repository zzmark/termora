# Termora

本仓库是 [Termora](https://github.com/TermoraDev/termora) 的个人 fork。

## 上游原仓库与原始文档

> - [原 README（English）](https://github.com/TermoraDev/termora/blob/f0acbb40845c4ab2ddeb588951204ee9a9f727a9/README.md)
> - [原 README（简体中文）](https://github.com/TermoraDev/termora/blob/f0acbb40845c4ab2ddeb588951204ee9a9f727a9/README.zh_CN.md)
> - **上游基线**：[a3c28315](https://github.com/TermoraDev/termora/tree/a3c283150951bedc094e57651beba6bd0bc6bb55)（`2.x`，2026-07-07）

## 与原分支的差异

完整清单见 [与原分支的完整差异清单](docs/fork-diff.md)。

### 新功能

- **支持主密码**：支持多槽位解锁，可同时绑定主密码、FIDO2 `hmac-secret` 硬件安全密钥 / Windows Hello 及本地 `ssh-agent`，[详见文档](docs/features/master-password.md)。
- **分栏工作区**：支持临时分栏容器（多布局分屏、窗格最大化/切换、容器内广播输入及跨容器/跨窗口拖拽）。
- **Windows 内嵌 RDP 客户端**：集成原生 MSTSC ActiveX 宿主，支持显示设置、连接信息浮窗与独立全屏窗口，[详见文档](docs/features/rdp.md)。
- **macOS 内置 FreeRDP 客户端**：随包集成 FreeRDP SDL3 客户端，独立窗口打开远程桌面，无需另装 Windows App，[详见文档](docs/features/rdp.md)。
- **RDP 代理与 SSH 跳板机**：Windows 与 macOS 均支持 HTTP、SOCKS5 代理和 SSH 跳板机转发 RDP 连接，[详见文档](docs/features/rdp.md)。
- **SSH 终端系统状态栏**：参考 MobaXterm，底部单行展示 CPU 历史、内存、网络、用户与存储使用率，支持模块显隐、详情复制和常规开关，[详见文档](docs/features/ssh-system-status.md)。
- **终端 Asciinema 录制**：支持 asciicast v3 录制、v2/v3 回放、可选键盘输入录制，且支持 zstd 压缩录像，[详见文档](docs/features/terminal-recording.md)。
- **支持前沿 SSH 后量子与现代算法**：支持 `mlkem768x25519-sha256` / `sntrup761x25519-sha512@openssh.com` 后量子密钥交换与 OpenSSH 10.6 `ssh-mldsa44-ed25519` 后量子混合主机/用户密钥，[详见文档](docs/features/ssh-algorithms.md)。
- **支持 FIDO2 硬件安全密钥（SSH-SK）**：支持 `sk-ssh-ed25519@openssh.com` 与 `sk-ecdsa-sha2-nistp256@openssh.com` 客户端公钥认证（含 Windows 11 `webauthn.dll` / Windows Hello 零管理员权限接入及 SSH Agent `sk-*` 签名修复），[详见文档](docs/features/fido2.md)。
- **自定义终端主题**：支持复制、重命名、删除、重置与编辑 24 项配色，[详见文档](docs/features/custom-themes.md)。
- **主机标签页颜色**：主机树与标签页右键可设预设色或自定义颜色。
- **自动 AOT Cache 加速**：Windows ZIP 与 Linux tar.gz 自动探测并训练 JDK 25 AOT Cache 缩短冷启动，失败自动回退，[详见文档](docs/features/aot-cache.md)。
- **Windows 静态启动图**：为 Windows 便携版配置启动瞬间展示的 `-splash` 静态启动画面，[详见文档](docs/development/startup-baseline.md)。

### 修复与删减

- **macOS 渲染与弹窗修复**：禁用 Metal 渲染规避窗口假死，主密码解锁弹窗关闭后及时释放原生资源。
- **Windows 安装包与官方渠道**：停用 Inno Setup `.exe` 安装包，Windows 仅产出便携版 ZIP；上游 Homebrew / WinGet / Microsoft Store / Releases 渠道不适用于本分支。
- **移除上游受限许可插件**：删除上游 `plugins/LICENSE`（禁止修改与再分发）约束的 14 个内置插件源码与默认打包任务，保留 `plugins/` 目录用于后续自研插件。
- **去上游遥测、云账号与更新改指**：移除 Mixpanel 埋点上报及上游云端账号登录/同步后台，自动更新改指向本仓库。

## 本地开发与构建

推荐使用 [JetBrainsRuntime](https://github.com/JetBrains/JetBrainsRuntime) JDK 25：

- 本地运行：`./gradlew :run`
- 运行测试：`./gradlew test`

完整构建与打包说明见 [本地构建与打包](docs/development/build.md)，全部文档索引见 [文档中心](docs/README.md)。

## 授权协议

本分支基于上游 AGPL-3.0 代码构建，仅以 **[AGPL-3.0](LICENSE)** 协议对外分发。如需针对上游原版的闭源或商业授权，请直接联系上游原作者。
