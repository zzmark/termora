# macOS 内置 FreeRDP 客户端构建

macOS 版本将上游 SDL3 客户端随 Termora 分发，连接时在独立窗口显示远程桌面。用户无需安装 Homebrew、Windows App 或 FreeRDP。此构建不涉及 Windows 的 mstscax 客户端。

## 本机构建

安装 Xcode Command Line Tools 和编译依赖，然后在仓库根目录运行：

```sh
brew install cmake ninja pkgconf sdl3 sdl3_ttf openssl@3
./gradlew :buildFreeRdpMacos
build/freerdp/macos/bin/sdl-freerdp /version
```

macOS 的 `run` 与 `copy-dependencies` 已依赖该 Gradle 任务；源码、脚本和补丁未变化且产物完整时会复用结果。需要独立检查原生构建时也可直接执行 `./scripts/build-freerdp-macos.sh`。

脚本按当前进程架构构建 `arm64` 或 `x86_64`。Intel 与 Apple Silicon 应各自在对应架构的 macOS runner 上构建；Homebrew 依赖的架构也必须匹配。项目 macOS CI 已包含这两种 runner。系统最低版本由编译 SDK 和 Homebrew 依赖共同决定，不能仅通过调低 `CMAKE_OSX_DEPLOYMENT_TARGET` 获得对旧 macOS 的支持。

源码固定为 [FreeRDP 3.34.1](https://github.com/FreeRDP/FreeRDP/releases/tag/3.34.1)，从官方发行服务器下载，并以脚本内固定的 SHA-256 验证后解压。校验值来源为[官方 SHA-256 文件](https://pub.freerdp.com/releases/freerdp-3.34.1.tar.gz.sha256)。更新版本时需同时更新版本、校验值并重新检查构建选项。

构建对 SDL3 客户端应用三个小补丁：将正常断开、注销、用户关闭和取消统一返回零，保留启动、协议和事件循环错误；显式声明客户端对 SDL3_ttf 的直接依赖，适配 Homebrew 分开安装的头文件与库；根据 [SDL 官方头文件](https://github.com/libsdl-org/SDL/blob/main/include/SDL3/SDL_events.h)，将四个新事件名称的日志映射限制为 SDL 3.6.0 及以上，避免上游错误的版本判断导致稳定版 SDL 3.4 编译失败。补丁使用零模糊度匹配，随包提供，并将 SHA-256 记录在 manifest，方便检查与上游比较。

## 功能与产物

构建启用 SDL3、剪贴板（不含文件）、动态显示及 MacAudio 音频输出。H.264 使用上游 `WITH_APPLE_VIDEOTOOLBOX`，直接调用 macOS 系统框架。该选项与旧的 `WITH_VIDEOTOOLBOX` 不同，不依赖 FFmpeg。字体编入客户端，以便安装目录移动后仍能显示连接和证书对话框。

首版关闭麦克风、打印机、驱动器、智能卡、USB、摄像头、串并口和 FUSE；没有 FFmpeg 或额外音视频 codec 的运行时依赖。构建同时显式关闭 JSON、Kerberos、uriparser、ICU 等可选探测，确保只链接声明的 Homebrew 依赖。WinPR 的内部 MD4/RC4 实现用于 NTLM，避免依赖 Homebrew OpenSSL 的外部 legacy provider 模块。

客户端的证书链检查通过 OpenSSL 完成。Termora 子进程使用 macOS 的 `/etc/ssl/cert.pem`，不依赖 Homebrew 的 CA 文件路径；这与直接读取用户 Keychain 的信任设置不同。证书和主机名校验保持启用。

```text
build/freerdp/macos/
  bin/sdl-freerdp
  lib/*.dylib
  licenses/
  manifest.json
```

`bundle-freerdp-macos.py` 递归收集客户端的非系统 Mach-O 依赖，检查架构并改写为相对 `@loader_path` 引用，移除构建路径中的 RPATH。发现无法解析的库、库名冲突、意外的第三方 framework 或缺失许可证时构建失败。包内保留 FreeRDP 源码中的许可/声明文件（包括字体），并收集实际打包的 Homebrew 依赖许可与安装记录。`manifest.json` 记录源码校验值、架构、依赖版本与构建时二进制哈希；发布重签名会改变二进制哈希。

FreeType 使用 FTL 许可。若 Homebrew 只安装引用 `docs/FTL.TXT` 的许可摘要，打包器从 `scripts/licenses/freetype` 补齐完整原文和声明；该原文固定取自官方 2.15.0 标签并校验 SHA-256，来源记录随包保留。实际打包的 FreeType 版本以 manifest 为准；上游许可摘要不再引用 FTL 时构建会停止，要求重新检查许可。

打包后先做 ad-hoc 签名，复制到另一临时目录，在没有 Homebrew PATH 和 DYLD 环境变量的环境中运行 `/version`。这验证加载与迁移能力；真实远程连接、声音、Retina、多显示器及动态分辨率仍需在 macOS 上测试。

## 与应用打包衔接

将整个产物目录复制到 `build/libs/dylib/freerdp`，随 `jpackage` 输入打包。正式分发前，应以项目 Developer ID 对 `bin/sdl-freerdp` 和 `lib/*.dylib` 重签名，再执行应用签名与现有公证流程。许可证和 JSON 文件无需签名。调用客户端时保留同级 `lib` 目录，不要把可执行文件单独复制到临时目录。

Homebrew 仅用于构建；分发的 Mach-O 加载命令必须只引用包内相对路径及 `/usr/lib`、`/System/Library` 中的系统库。验证脚本覆盖所有链接依赖，发布验收仍应在没有 Homebrew 的干净 macOS 设备上连接实际 RDP 主机。
