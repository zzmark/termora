# Termora（`2.x-zzmark`）仓库指南

本仓库是基于 `TermoraDev/termora` `2.x` 的 Kotlin/JVM + Swing 桌面端定制分支。改动已有定制特性前，先查阅 [`docs/README.md`](docs/README.md) 与 [`docs/fork-diff.md`](docs/fork-diff.md) 了解现有边界与实现。

## 目录结构

| 路径 | 职责说明 |
| --- | --- |
| `src/main/kotlin/app/termora/`、`src/main/java/app/termora/` | 主程序、终端面板、内置协议与核心定制模块（SSH / RDP / `fido2` / `ssh` 扩展注册与 `mldsa`、`sk` / `masterpassword` / `aot` / `tlog` / `split`） |
| `src/main/java/org/apache/sshd/` | `sshd-common:2.20.1` 的 3 个最小扩展补丁类（`Buffer`、`BufferPublicKeyParser`、`KeyUtils`），提供未知公钥编码、`registerParser`、`getKeyType` 精确匹配及密钥位数解析器扩展 |
| `src/main/csharp/RdpActiveXHost.cs` | Windows 原生 MSTSC ActiveX 宿主源码（构建期由本机 `csc.exe` 编译打包） |
| `src/main/resources/` | 图标资源、`scripts/system-status.sh` 与 `i18n/messages*.properties` |
| `src/test/kotlin/`、`src/test/resources/` | JUnit 5 + Kotlin Test 单测、`SSHDFactory` 测试容器基础设施及 `sshd/{name}/Dockerfile` 目录化镜像定义 |
| `plugins/` | 保留的自定义插件目录（已移除上游受限许可的 14 个内置插件），接入方式见 [`plugins/README.md`](plugins/README.md) |
| `.githooks/` | 本地 Git Hook（`commit-msg` 校验 Conventional Commits 1.0.0 规范） |
| `scripts/` | macOS 内置 FreeRDP 3.34.1 编译与打包脚本、源码补丁、许可文件，以及版本说明生成与提交校验脚本（`conventional_commits.py`、`validate-commit-msg.py`、`generate-release-notes.py`） |
| `tools/startup/` | Windows ZIP 冷启动测量脚本（`Measure-TermoraStartup.ps1`） |
| `docs/` | 文档中心（`README.md`、`fork-diff.md`、`features/`、`development/`） |
| `build.gradle.kts`、`gradle/libs.versions.toml`、`THIRDPARTY`、`VERSION`、`build.ps1`、`build.sh` | Gradle 构建脚本、共享依赖版本、第三方许可清单、构建版本号及各平台打包脚本 |

## 构建与测试

统一使用仓库自带 Gradle Wrapper（Windows 用 `.\gradlew.bat`，macOS/Linux 用 `./gradlew`），需要 JDK/JBR 25（推荐 JetBrains Runtime，支持通过根目录 `.gitignore` 忽略的 `local.properties` 指定本地 `java.home` / `JAVA_HOME`）；完整构建说明见 [`docs/development/build.md`](docs/development/build.md)。

```sh
./gradlew :run
./gradlew test
./gradlew :test --tests "app.termora.masterpassword.*"
./gradlew classes
./gradlew :check-license
```

- **本地打包**：Windows 执行 `.\build.ps1`（仅产便携 ZIP）；macOS / Linux 执行 `./build.sh`。当前已移除上游受限许可插件，默认打包脚本仅构建主程序；若后续在 `plugins/` 添加自研插件并将产物输出至 `build/plugins/`，`:run` 与 `:jpackage` 会自动加载/打包。
- **版本号约定**：根目录 [`VERSION`](VERSION) 采用 `yy.M.d-rHHmm` 格式（月日不补前导零、时间固定 4 位加 `r` 前缀，如 `26.12.9-r0311`）。
- **JAR 输出隔离**：`tasks.jar` 输出到 `build/main-jar/`，再由 `copy-dependencies` 复制进 `build/libs/`；不要改回 `build/libs/`，避免与依赖复制任务的输出目录冲突。
- **`sshd-common` 补丁剥离与升级校验**：`copy-dependencies` 通过 `file.name.startsWith("sshd-common-") && file.name.endsWith(".jar")` 匹配依赖 JAR 并自动剔除 `Buffer`、`BufferPublicKeyParser`、`KeyUtils` 及其 `$*.class` 内部类（缺少任一主类会立即报错），避免与主 JAR 类重复；升级 `sshd` 版本时须同步核对并更新或移除 `src/main/java/org/apache/sshd/` 下这 3 个补丁类。
- **运行时重建**：`jlink` 要求输出目录不存在，重复生成前需先执行 `clean`。
- **平台原生编译**：Windows `processResources` 依赖本机 .NET Framework 4.0 `csc.exe`，`packOnWindows` 已停用 `iscc`；macOS `:run` 与 `:copy-dependencies` 会自动触发 `:buildFreeRdpMacos`（需 Homebrew 依赖），签名流程仅处理 Mach-O 文件。
- **测试前提**：`SFTPIntegrationTest` / `SshSystemMonitorIntegrationTest` / `OpenSshCompatibilityIntegrationTest` 通过 `SSHDFactory` 自动扫描 `src/test/resources/sshd/{name}/Dockerfile`（当前含 `alpine-openssh-9.6` / `alpine-openssh-10.6`），经 Testcontainers 动态生成并执行全目录用例（需可用容器运行时）；`ExitConfirmationTest` 依赖桌面环境，无头环境会自动跳过。
- **依赖治理**：新增依赖须同步更新 `gradle/libs.versions.toml` 与 `THIRDPARTY`，并通过 `:check-license` 检查。

## 关键工程约束

- **启动与数据库无死锁**：`DatabaseManager.init` 在 `ApplicationScope.getOrCreate` 锁内执行；`DatabaseSecret.getInstance(database)` 不可包在外层 `transaction {}` 中，启动解锁路径必须通过 `MasterPasswordService.forDatabase(database)` 在主线程加载/迁移 `MasterPasswordVault` 后再把 `service` 与内存态 `vault` 传入 `MasterPasswordUnlockDialog`，禁止在解锁弹窗与后台解锁线程调用 `DatabaseManager.getInstance()`；`Fido2Service.getInstance()` 使用自身懒加载单例，禁止经 `ApplicationScope.getOrCreate` 初始化以免在启动解锁阶段死锁。
- **macOS 渲染与窗口释放**：开发运行与打包参数保持 `-Dsun.java2d.metal=false`（规避 JBR-9171 窗口假死），不要切回 `true`；启动期临时弹窗（如 `MasterPasswordUnlockDialog`）关闭后必须在 `finally` 调用 `dispose()` 释放原生 peer。
- **跨平台同步与配置保护**：
  - 本机代理端点（Windows 命名管道/Pageant、macOS `SSH_AUTH_SOCK`）不得持久化或同步覆盖（见 `SshAgentConfiguration`）。
  - 在 `NewHostDialogV2` 保存已有主机属性时必须更新 `updateDate`，便于同步机制识别变更。
  - macOS 保存 RDP 主机时须保留来自 Windows 的连接方式与隐藏重定向字段。
- **AOT Cache 安全边界**：仅在可写便携布局（`AppLayout.Zip` / `AppLayout.TarGz`）改写主 `.cfg`；AppX、DEB、AppImage 和签名后的 macOS `.app` 必须跳过。
- **SSH 扩展注册与公钥认证边界**：`app.termora.ssh.SshExtensions.register()` 仅允许在 `ApplicationInitializr` 与测试 setup（`@BeforeEach` / `@BeforeAll`）中调用，生产业务代码禁止隐式调用注册；客户端公钥认证策略独立于 `HostKey` 策略（内置禁用 `ssh-dss` 系列，对 `ssh-rsa` 系列在签名前弹出一次确认警告，`sk-*` 客户端硬件签名工厂仅注入 `SshAlgorithms.pubKeyAuthFactories()`）；`app.termora.fido2.*` 为纯 FIDO2 领域层，禁止引入 `org.apache.sshd.*`。
- **代码风格与国际化**：遵循 `kotlin.code.style=official`（4 空格缩进）及现有 Swing/协程写法，不擅自引入新格式化工具；新增或修改界面文案时至少同步补齐 `messages.properties`、`messages_zh_CN.properties`、`messages_zh_TW.properties`。

## 文档与提交约定

- **自动维护文档**：每次完成代码或构建改动时，主动检查并更新受影响的文档，无需用户单独提醒：
  - **功能、行为、删减与构建变更**：同步新增或更新 `docs/features/`、`docs/development/` 对应文档（沿用「概述 -> 入口与配置 -> 行为与细节 -> 实现与测试」结构，多用表格与短要点），并同步更新 [`docs/fork-diff.md`](docs/fork-diff.md) 与 [`docs/README.md`](docs/README.md)。
  - **主要新功能或面向用户的发行变更**：同步更新 [`README.md`](README.md)（保持一句话摘要与文档链接，不写入构建与内部工程细节）。
  - **目录结构、构建规则或关键约束变更**：同步更新本文件（`AGENTS.md`）。
  - **纯内部重构或测试补充**（不改变功能、配置、行为与工程约束）：无需额外改写文档。
- **提交规范（Conventional Commits 1.0.0 + 原子提交）**：
  - **仓库优先级**：本仓库优先采用 [Conventional Commits 1.0.0](https://www.conventionalcommits.org/zh-hans/v1.0.0/) 规范（覆盖全局旧格式），不再使用 `<type>: <模块> - ...` 与 `update` 类型。
  - **格式要求**：首行必须为 `<type>(<scope>): <说明>`（无模块时可省略括号写为 `<type>: <说明>`），使用英文冒号加单个空格 `: `，长度不超过 108 个字符；有正文或 Footer 时，首行与下文之间必须空一行。
  - **允许类型**：仅允许 12 个小写类型：Angular 11 个标准类型（`feat`、`fix`、`perf`、`refactor`、`docs`、`style`、`test`、`build`、`ci`、`chore`、`revert`）加 `improve`。其中既有功能交互与体验优化使用 `improve`，性能提升使用 `perf`，内部代码整理使用 `refactor`，依赖升级统一使用 `chore(deps): ...` 或 `build(deps): ...`。
  - **Scope 与模块命名**：使用中文与专有名词一级模块名（如 `SSH`、`RDP`、`主密码`、`分栏工作区`、`终端日志`、`主题颜色`、`标签页`、`主机管理`、`国际化`、`启动`、`deps`、`deps-dev`、`release`），避免混用别名或塞入子特性，确保版本说明按模块名排序时同类改动准确聚在一起。
  - **破坏性变更**：使用首行 `!`（如 `feat(SSH)!: ...`）和/或正文末尾空一行后顶格写全大写 `BREAKING CHANGE: <说明>` / `BREAKING-CHANGE: <说明>` Footer（不再使用中文「破坏性变更：」）。
  - **单一职责（原子提交）**：每个 commit 只完成一件独立变更、只对应一个 `type`，不把多项不相关改动用 `; ` 拼在同一条 commit 中；与当次改动直接配套的单测、i18n 词条和文档随本次 commit 一同提交；依赖升级与版本号更新（`chore(release): 更新版本号为 <version>`）各自单独提交。
  - **与版本说明映射**（对应 `scripts/generate-release-notes.py`）：`feat` 对应 `⭐ 新增功能`；`improve` / `perf` 对应 `⚡ 优化与性能`；`fix` 对应 `🐞 问题修复`；`chore(deps)` / `build(deps)` / `chore(deps-dev)` / `build(deps-dev)` 对应 `🔨 依赖升级`；`!` 或 `BREAKING CHANGE:` / `BREAKING-CHANGE:` 对应 `⚠️ 破坏性变更`；其余 8 类（`refactor`、`docs`、`style`、`test`、`ci`、其他 `chore`、其他 `build`、`revert`）不进入用户向版本说明。
  - **本地校验 Hook**：克隆仓库后执行 `git config core.hooksPath .githooks` 启用 [`.githooks/commit-msg`](.githooks/commit-msg) 本地提交格式校验。
