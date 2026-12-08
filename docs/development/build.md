# 本地构建与打包

## 环境要求

- **JDK**：JDK/JBR 25（`build.gradle.kts` 配置了 Java 25 toolchain，开发建议优先使用 JetBrains Runtime；支持通过根目录 `local.properties` 指定本地 `java.home` / `JAVA_HOME`，该文件默认被 `.gitignore` 忽略）。
- **版本号**：维护于根目录 [`VERSION`](../../VERSION)，采用 `2.0.YYMMDD` 格式（`2.0` 大版本加封版日期，如 `2.0.261201`）。
- **打包工具**：`zip` 与 `unzip`（用于 `:dist` 生成最终压缩产物）。
- **Windows**：本机 .NET Framework 4.0 `csc.exe`（默认路径为 `%WINDIR%\Microsoft.NET\Framework64\v4.0.30319\csc.exe`），用于在 `processResources` 阶段编译嵌入式 RDP 宿主 `src/main/csharp/RdpActiveXHost.cs`。
- **macOS**：Xcode Command Line Tools，以及 `create-dmg`、FreeRDP 构建所需的 Homebrew 依赖，详见 [macOS 内置 FreeRDP 构建说明](freerdp-macos.md)。

## Windows 构建（`./build.ps1`）

在仓库根目录执行 `.\build.ps1`（使用 `.\gradlew.bat`，该脚本默认启用 `CHCP 65001` 与 `--enable-native-access=ALL-UNNAMED`）。脚本先执行 `clean`，依次检查许可证（`:check-license`）、编译主程序（`classes -x test`）、准备依赖与运行时（`:jar :copy-dependencies :jlink`），最后执行 `jpackage` 与 `dist`。

- 本分支已移除上游 `plugins/LICENSE` 约束的 14 个内置插件源码，打包脚本当前仅构建主程序；`plugins/` 目录保留用于后续自研插件（见 [`plugins/README.md`](../../plugins/README.md)），产物输出到 `build/plugins/` 且非空时 `jpackage` 会自动纳入打包。
- 主程序 JAR 输出到 `build/main-jar/`，`copy-dependencies` 通过 `from(tasks.jar)` 将其与运行依赖复制到打包输入目录 `build/libs/`，避免任务输出目录混用引发隐式依赖冲突。
- `build.gradle.kts` 的 `packOnWindows` 已注释掉 Inno Setup（`iscc`）EXE 安装包生成步骤，当前本地打包只产出便携版 ZIP。

仅验证主程序和运行时，可执行：

```powershell
.\gradlew.bat clean
.\gradlew.bat :jar :copy-dependencies :jlink
```

`jlink` 的输出目录必须不存在；重复生成运行时前需先清理。上述检查不等同于完整安装包和发行产物验证。

## macOS / Linux 构建（`./build.sh`）

在仓库根目录执行 `./build.sh`。脚本依次执行 `:check-license`、`classes -x test`、`:jar :copy-dependencies :jlink`、`:jpackage` 与 `:dist`。

- **macOS**：`run` 与 `copy-dependencies` 会自动触发 `:buildFreeRdpMacos`，将 `sdl-freerdp` 及其非系统依赖打入 `build/libs/dylib/freerdp`，并在签名阶段仅对 Mach-O 二进制文件执行签名。开发运行与 `jpackage` 均默认传入 `-Dsun.java2d.metal=false`（规避 JBR-9171 导致的窗口画面假死）。
- **macOS / Linux AOT 支持**：Windows（非 AppX）与 Linux（非 DEB）在 `jlink` 阶段会额外复制 `java(.exe)` 到 `build/jlink/bin/`，供 [自动 AOT Cache](../features/aot-cache.md) 进行运行时探测。

## 本地运行与测试

```sh
./gradlew :run
./gradlew test
./gradlew :check-license
```

- Windows 上将 `./gradlew` 替换为 `.\gradlew.bat`。
- `SSHDTest` 已改为由 Testcontainers 基于 `src/test/resources/sshd` 自动构建 Dockerfile 镜像，运行测试前无需提前手工构建本地 `sshd` 镜像（仍需可用的容器运行时）。
