# 本地构建与打包

## 环境要求

- **JDK**：JDK/JBR 25（`build.gradle.kts` 配置了 Java 25 toolchain，开发建议优先使用 JetBrains Runtime；支持通过根目录 `local.properties` 指定本地 `java.home` / `JAVA_HOME`，该文件默认被 `.gitignore` 忽略）。
- **版本号**：维护于根目录 [`VERSION`](../../VERSION)，采用 `yy.M.d-rHHmm` 格式（月日不补前导零、时间固定 4 位加 `r` 前缀，如 `26.12.9-r0311`）。
- **打包工具**：`zip` 与 `unzip`（用于 `:dist` 生成最终压缩产物）。
- **Windows**：本机 .NET Framework 4.0 `csc.exe`（默认路径为 `%WINDIR%\Microsoft.NET\Framework64\v4.0.30319\csc.exe`），用于在 `processResources` 阶段编译嵌入式 RDP 宿主 `src/main/csharp/RdpActiveXHost.cs`。
- **macOS**：Xcode Command Line Tools，以及 `create-dmg`、FreeRDP 构建所需的 Homebrew 依赖，详见 [macOS 内置 FreeRDP 构建说明](freerdp-macos.md)。

## Windows 构建（`./build.ps1`）

在仓库根目录执行 `.\build.ps1`（使用 `.\gradlew.bat`，该脚本默认启用 `CHCP 65001` 与 `--enable-native-access=ALL-UNNAMED`）。脚本先执行 `clean`，依次检查许可证（`:check-license`）、编译主程序（`classes -x test`）、准备依赖与运行时（`:jar :copy-dependencies :jlink`），最后执行 `jpackage` 与 `dist`。

- 本分支已移除上游 `plugins/LICENSE` 约束的 14 个内置插件源码，打包脚本当前仅构建主程序；`plugins/` 目录保留用于后续自研插件（见 [`plugins/README.md`](../../plugins/README.md)），产物输出到 `build/plugins/` 且非空时 `jpackage` 会自动纳入打包。
- 主程序 JAR 输出到 `build/main-jar/`，`copy-dependencies` 通过 `from(tasks.jar)` 将其与运行依赖复制到打包输入目录 `build/libs/`，避免任务输出目录混用引发隐式依赖冲突。
- `copy-dependencies` 按 `sshd-common-*.jar` 前缀/后缀匹配运行时依赖并自动剔除已被 `src/main/java/org/apache/sshd/` 覆盖的 `Buffer`、`BufferPublicKeyParser`、`KeyUtils` 及其 `$*.class` 内部类（缺少任一主类立即构建失败），避免与主程序 JAR 类重复。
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

## GitHub Actions 发版

- 发版流水线位于 [`.github/workflows/release.yml`](../../.github/workflows/release.yml)，监听 `*.*.*-r*` 版本标签（也支持手动 `workflow_dispatch` 仅构建产物）。
- CI 当前仅构建 Windows x64 便携 ZIP（`windows-2022`）；标签触发时会校验标签名与根目录 `VERSION` 一致，构建完成后自动生成中文版本说明并创建或更新 GitHub Release（若同名 Release 已存在且正文非空，补充上传产物时保留原有正文）。
- macOS（arm64/Intel）、Windows ARM 与 Linux 保留本地脚本及 Gradle 打包能力，暂不在 GitHub Actions 中构建。

### 中文版本说明自动生成

`publish-release` 阶段通过 [`scripts/generate-release-notes.py`](../../scripts/generate-release-notes.py) 统计上一 `*.*.*-r*` 版本标签至当前发布标签间的非合并提交，严格按 Conventional Commits 1.0.0 规范生成兼容 GitHub Release 与内置更新弹窗的 Markdown 说明（空分类自动省略，条目按 `- **模块**：说明` 展示并按模块与名称排序），并在存在上一标签时附加完整变更对比链接：

| 分类标题 | 收录规则 |
| --- | --- |
| `⚠️ 破坏性变更` | 提交头含 `!` 标记，或正文含全大写 `BREAKING CHANGE: ` / `BREAKING-CHANGE: ` Footer |
| `⭐ 新增功能` | `feat` |
| `⚡ 优化与性能` | `improve` / `perf` |
| `🐞 问题修复` | `fix` |
| `🔨 依赖升级` | `chore(deps)`、`chore(deps-dev)`、`build(deps)`、`build(deps-dev)`（含 Dependabot `bump ... from ... to ...`） |

- **提交粒度与 Hook 校验**：仓库遵循 Conventional Commits 1.0.0 与单一职责（具体规则、12 个允许类型与模块命名见 [`AGENTS.md`](../../AGENTS.md#文档与提交约定)）；[`.github/dependabot.yml`](../../.github/dependabot.yml) 已配置为输出 `chore(deps)`。本地可通过 `git config core.hooksPath .githooks` 启用提交前格式校验。
- **忽略提交**：`refactor`、`docs`、`test`、`ci`、非依赖 `chore`/`build`、`style`、`revert` 及不符合规范的提交不列入变更列表；若 5 类均无命中提交，输出兜底文案。
- **本地预览与校验**：

```sh
python3 scripts/generate-release-notes.py --tag <tag>
python3 scripts/validate-commit-msg.py <commit-msg-file>
```

省略 `--tag` 时默认以当前 `HEAD` 预览；Windows 环境将 `python3` 替换为 `python`。

## 本地运行与测试

```sh
./gradlew :run
./gradlew test
./gradlew :check-license
```

- Windows 上将 `./gradlew` 替换为 `.\gradlew.bat`。
- `SSHDFactory` 已替代旧 `SSHDTest` 基类，会自动扫描 `src/test/resources/sshd/{name}/Dockerfile`（当前包含 `alpine-openssh-9.6` 与 `alpine-openssh-10.6`，各目录独立包含自己的 `Dockerfile` 与 `entrypoint.sh`），基于 Testcontainers 构建并缓存镜像，供 `SFTPIntegrationTest`、`SshSystemMonitorIntegrationTest` 与 `OpenSshCompatibilityIntegrationTest` 通过 `@TestFactory` 动态覆盖全目录环境；运行测试前无需提前手工构建本地 `sshd` 镜像（仍需可用的容器运行时）。
