# RDP 主机设置与客户端

在 Windows 或 macOS 编辑、新建 RDP 主机时，可通过左侧「属性」「RDP」「代理」「跳板机」四页配置连接与显示选项。所有配置按主机保存；编辑并确认保存已有主机时会更新修改时间，便于外部同步机制识别变更。

## 平台客户端对比

| 维度 | Windows 内嵌（默认） | Windows 外部 | macOS 内置 FreeRDP |
| --- | --- | --- | --- |
| 连接方式选项 | 内嵌（`mstscax`） | 外部（`mstsc.exe`） | 内置 FreeRDP（独立窗口） |
| 窗口形态 | Termora 标签页内嵌，支持独立全屏 | Windows 自带独立远程桌面窗口 | 随包分发的 `sdl-freerdp` 独立窗口 |
| 密码传递 | 直接交给 ActiveX 宿主进程 | DPAPI（`Crypt32Util.cryptProtectData`）写入 `.rdp` | 进程管道传递，不落盘、不经命令行或剪贴板 |
| 自适应分辨率 | 随标签页或全屏视口自动调整 | 由 `mstsc.exe` 自行决定 | 请求远端跟随 SDL 窗口变化 |
| 跨平台配置保留 | 完整保存所有显示与重定向选项 | 完整保存所有显示与重定向选项 | 保存时保留来自 Windows 的连接方式与已隐藏重定向选项 |

> macOS 用户无需自装 Windows App 或 Homebrew，详见 [macOS 内置 FreeRDP 构建说明](../development/freerdp-macos.md)。

## 显示与资源设置

「RDP」配置页支持以下选项（具体生效与否仍受远端系统与策略约束）：

| 配置项 | 可选值 / 范围 | 平台说明 |
| --- | --- | --- |
| 分辨率 | 「自适应」或「固定」（宽高各 `200..8192` 像素） | 旧主机保存过有效宽高时自动识别为固定；macOS 仅在固定模式下可勾选「画面适应窗口」 |
| 颜色深度 | `32` / `24` / `16` / `15` 位色（默认 `32`） | RDP 8.0+ 连接 Windows 会话主机默认使用 32 位色，见 [Microsoft 颜色深度策略](https://learn.microsoft.com/en-us/windows-client-management/mdm/policy-csp-admx-terminalserver#ts_colordepth) |
| 远程桌面缩放 | `跟随本机`（macOS 为 `客户端默认`）或 `100%..500%` | 外部客户端的 `desktopscalefactor` 属性已被微软逐步弃用；macOS 普通窗口下不保证跟随本机缩放 |
| 画面适应窗口 | 勾选开关 | 在本地对画面做缩放以适应窗口；配合固定分辨率可保持远端桌面宽高不变 |
| 远程音频 | 本地播放 / 远程播放 / 不播放 | — |
| 本地资源重定向 | 剪贴板、麦克风、打印机、驱动器、智能卡 | macOS 仅展示剪贴板（不含文件），不启用麦克风、打印机、驱动器与智能卡；Windows 外部连接前会弹安全确认，见 [Microsoft RDP 安全提示](https://learn.microsoft.com/en-us/windows-server/remote/remote-desktop-services/remotepc/understanding-security-warnings) |
| 持久位图缓存 | 勾选开关（默认开启） | — |

内嵌 ActiveX 无每连接刷新率选项，Windows Server 管理员可通过 `DWMFRAMEINTERVAL` 调整帧率上限，详见 [Microsoft 帧率限制说明](https://learn.microsoft.com/en-us/troubleshoot/windows-server/remote/frame-rate-limited-to-30-fps) 与 [RDP 属性参考](https://learn.microsoft.com/en-us/azure/virtual-desktop/rdp-properties)。

## Windows 内嵌专有功能

- **连接信息浮窗**：右键点击内嵌 RDP 标签页标题选择「连接信息」，浮窗展示目标主机、连接路径、ActiveX 上报的远程分辨率、往返延迟、估算带宽、网络质量，以及已提交 DPI 缩放和本地缩放状态（未上报项显示 `-`）。切换标签页时收起，独立窗口随会话窗口显示。
- **独立全屏窗口**：登录后右键标签页选择「全屏」（或在会话中按 `Ctrl+Alt+Break`），会话切入带独立任务栏和 `Alt+Tab` 入口（使用 Windows 远程桌面图标）的原生全屏窗口并沿用同一 ActiveX 连接。全屏期间原标签页保留「切回远程桌面」与「返回标签页」入口；点击原生连接栏还原按钮返回标签页，点击「×」按 `mstsc` 行为断开连接，详见 [Microsoft 容器托管全屏说明](https://learn.microsoft.com/en-us/windows/win32/termserv/imstscadvancedsettings-containerhandledfullscreen)。

## 代理与 SSH 跳板机

- **路线互斥**：每条 RDP 主机可在「代理」（HTTP `CONNECT` 无认证/Basic、SOCKS5 无认证/账密）或「跳板机」（单台或多台已保存 SSH 主机依次转发）中二选一，由 `RDPProxyRelay` 在本机回环地址建立仅转发 TCP 的临时隧道。
- **连接提示与账号**：隧道地址与目标证书不一致时需手动核对确认；使用 IP 连接远程 Windows 本地账号时用户名可填 `电脑名\用户名`。
- **生命周期**：通过外部 `mstsc.exe` 使用转发时需保持 Termora 运行；关闭 macOS FreeRDP 窗口后转发自动释放；退出 Termora 会结束其启动的 FreeRDP 会话（开启 macOS 后台运行时关闭主窗口可继续使用远程窗口）。

## 实现与测试

| 模块 / 测试 | 说明 |
| --- | --- |
| `RDPSettings.kt` / `RDPDisplayOption.kt` / `RDPHostOptionsPane.kt` | RDP 参数序列化、UI 设置与跨平台兼容保留 |
| `RDPProtocolProvider.kt` / `RDPConnection.kt` / `RDPProxyRelay.kt` | 客户端分发、本地代理及 SSH 跳板机 TCP 转发 |
| `RDPActiveXPanel.kt` / `src/main/csharp/RdpActiveXHost.cs` / `RDPTerminalTab.kt` | Windows ActiveX 宿主、连接浮窗与独立全屏 |
| `FreeRDPClient.kt` / `FreeRDPArguments.kt` / `FreeRDPProcess.kt` | macOS FreeRDP 管道参数、子进程管理与错误日志 |

```powershell
.\gradlew.bat :test --tests "app.termora.plugin.internal.rdp.*"
```
