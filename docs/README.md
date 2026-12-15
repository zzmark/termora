# 文档中心

本目录记录 `2.x-zzmark` 分支的新增功能、行为变更与本地构建维护说明。

- **[与原分支的完整差异清单](fork-diff.md)**（相对上游基线 `a3c2831` 的完整改造、修复、删减与构建调整列表）
- **[项目首页](../README.md)**（上游精准 commit 链接、主要差异概览与快速入口）

## 功能文档（`features/`）

| 文档 | 内容说明 |
| --- | --- |
| [主密码与多槽位解锁](features/master-password.md) | 本地数据库 `DbSecret` 保护、多槽位密钥包装（主密码 / FIDO2 `hmac-secret` / `ssh-agent`）、槽位并发更新、解锁后备份、旧库迁移与启动无死锁时序 |
| [RDP 主机设置与客户端](features/rdp.md) | Windows `mstscax`/`mstsc.exe` 与 macOS 内置 FreeRDP 客户端、显示设置、连接浮窗、全屏、代理及跳板机 |
| [SSH 算法策略与连接诊断](features/ssh-algorithms.md) | 「设置 → SSH」全局默认与 SSH Agent 跨平台回退、三段算法优先级策略、弱算法认证前警告、连接阶段事件与 Debug 握手诊断 |
| [FIDO2 硬件安全密钥与 SSH-SK 认证](features/fido2.md) | `sk-ssh-ed25519@openssh.com` / `sk-ecdsa-sha2-nistp256@openssh.com` 客户端认证、Windows `webauthn.dll` 零管理员权限接入、SSH Agent `sk-*` 修复与「设置 → SSH」自检面板 |
| [SSH 终端系统状态栏](features/ssh-system-status.md) | 底部紧凑状态栏、CPU/内存/网络/用户/存储采样、右键操作与开关控制 |
| [终端录制与回放](features/terminal-recording.md) | PTY 输入队列上限、大粘贴分块发送与录制收尾、Asciinema 录制与键盘事件选项、日志浏览器回放（v2/v3）及后台 zstd 压缩与恢复 |
| [终端协议兼容性检查](features/terminal-compatibility.md) | 现代终端协议兼容性矩阵（对照 Ghostty / WezTerm 基准）及 Termora 逐项结果 |
| [自定义终端主题](features/custom-themes.md) | 主题管理、24 项颜色编辑、内置明暗基底与热重载机制 |
| [自动 AOT Cache 启动加速](features/aot-cache.md) | 便携发行版 JDK 25 AOT Cache 自动探测、训练生命周期与失败回退 |
| [退出确认条件调整](features/exit-confirmation.md) | 根据连接标签页状态决定关闭主窗口时是否弹出退出确认 |

## 开发与构建（`development/`）

| 文档 | 内容说明 |
| --- | --- |
| [本地构建与打包](development/build.md) | Windows/macOS/Linux 构建脚本、Gradle 任务、运行测试要求及 Actions 发版说明生成 |
| [macOS 内置 FreeRDP 客户端构建](development/freerdp-macos.md) | FreeRDP 3.34.1 补丁、Homebrew 依赖打包、Mach-O 重写与许可收集 |
| [macOS 与 Linux FIDO2 实现指南](development/fido2-macos-linux-guide.md) | macOS 26+ Secure Enclave（`ssh-keychain.dylib` / `sc_auth`）与 `libfido2` C API、打包签名、Entitlements、`udev` 权限及真机验收清单 |
| [Windows ZIP 冷启动基线](development/startup-baseline.md) | 启动阶段探针、`Measure-TermoraStartup.ps1` 冷启动采集脚本与静态启动画面 |

## 其他记录

- 仓库协作规范：[`AGENTS.md`](../AGENTS.md)
