# Termora

本仓库是 [Termora](https://github.com/TermoraDev/termora) 的个人 fork。

## 上游原仓库与原始文档

> - [原 README（English）](https://github.com/TermoraDev/termora/blob/f0acbb40845c4ab2ddeb588951204ee9a9f727a9/README.md)
> - [原 README（简体中文）](https://github.com/TermoraDev/termora/blob/f0acbb40845c4ab2ddeb588951204ee9a9f727a9/README.zh_CN.md)
> - **上游基线**：[a3c28315](https://github.com/TermoraDev/termora/tree/a3c283150951bedc094e57651beba6bd0bc6bb55)（`2.x`，2026-07-07）

## 与原分支的差异

完整清单见 [与原分支的完整差异清单](docs/fork-diff.md)。

### 新特性

- **支持主密码**：可绑定主密码、FIDO2 硬件安全密钥 / Windows Hello 及本地 `ssh-agent` 解锁，[详见文档](docs/features/master-password.md)。
- **终端性能大幅提升**：优化终端渲染与输出处理，大段粘贴不再卡界面。
- **分栏工作区**：多布局分屏、窗格最大化、容器内广播输入，支持跨容器 / 跨窗口拖拽。
- **内置 RDP 客户端**：Windows 集成原生 MSTSC，macOS 随包集成 FreeRDP，支持显示设置、连接信息浮窗与全屏，[详见文档](docs/features/rdp.md)。
- **RDP 代理与 SSH 跳板机**：Windows 与 macOS 均支持 HTTP、SOCKS5 代理和 SSH 跳板机，[详见文档](docs/features/rdp.md)。
- **SSH 安全增强**：支持后量子密钥交换与 `ssh-mldsa44-ed25519`，新增「设置 → SSH」统一管理算法策略，[详见文档](docs/features/ssh-algorithms.md)。
- **SSH 终端增强**：底部系统状态栏，以及按链路展示的连接诊断报告，[详见文档](docs/features/ssh-system-status.md)。
- **终端 Asciinema 录制**：支持 asciicast v3 录制、v2/v3 回放与 zstd 压缩，[详见文档](docs/features/terminal-recording.md)。
- **xterm 兼容性增强**：完善 `xterm-256color` 兼容，支持 TrueColor 与 Sixel 内嵌图像，[兼容性检查](docs/features/terminal-compatibility.md)。
- **支持 FIDO2**：支持硬件安全密钥与 Windows Hello，可用于 SSH 公钥认证，[详见文档](docs/features/fido2.md)。
- **自定义终端主题**：支持自由编辑配色，[详见文档](docs/features/custom-themes.md)。
- **主机标签页颜色**：主机树与标签页右键可设预设色或自定义颜色。
- **自动 AOT Cache 加速**：Windows ZIP 与 Linux tar.gz 自动缩短冷启动，[详见文档](docs/features/aot-cache.md)。
- **Windows 静态启动图**：便携版启动瞬间展示静态画面，[详见文档](docs/development/startup-baseline.md)。

### 修复与删减

- **Windows 仅发布便携版 ZIP**：停用 `.exe` 安装包，当前 Actions 也只构建 Windows x64 ZIP；上游 Homebrew / WinGet / Microsoft Store 渠道不适用。
- **移除上游受限许可插件**：删除 14 个内置插件，保留 `plugins/` 目录用于自研插件。
- **去上游遥测、云账号与更新改指**：移除 Mixpanel 与云端账号同步，自动更新改指向本仓库。

## Roadmap

- [ ] 重构插件系统
- [ ] 全新的内嵌 sync（gist / WebDAV / S3）
- [ ] 同时支持 ZModem / trzsz
- [ ] 更全面的 xterm、VT、OSC、SGR 兼容
- [ ] 增强启动速度
- [ ] 降低内存占用
- [ ] 优化大内容粘贴
- [ ] 支持 ACP agent 接入
- [ ] 支持 MCP
- [ ] 提供 ssh-agent 服务（Pageant / OpenSSH）

## 本地开发与构建

推荐使用 [JetBrainsRuntime](https://github.com/JetBrains/JetBrainsRuntime) JDK 25：

- 本地运行：`./gradlew :run`
- 运行测试：`./gradlew test`

完整构建与打包说明见 [本地构建与打包](docs/development/build.md)，全部文档索引见 [文档中心](docs/README.md)。

## 授权协议

本分支基于上游 AGPL-3.0 代码构建，仅以 **[AGPL-3.0](LICENSE)** 协议对外分发。如需针对上游原版的闭源或商业授权，请直接联系上游原作者。
