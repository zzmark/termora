# 自动 JDK 25 AOT Cache 启动加速

利用 JDK 25 的 Ahead-of-Time Cache（AOT Cache）在本地自动完成一次训练并将类元数据写入缓存文件，以缩短便携发行版的冷启动时间。

## 适用范围

`AotCacheManager.prepare()` 在日志初始化完成后执行，仅对安装目录允许安全替换主 `.cfg` 的便携发行版生效：

| 发行布局 | 是否启用 | `$APPDIR` 位置 |
| --- | --- | --- |
| Windows ZIP（`AppLayout.Zip`） | 是 | 启动器同级 `app/` 目录 |
| Linux tar.gz（`AppLayout.TarGz`） | 是 | 启动器上级 `lib/app/` 目录 |
| AppX / DEB / AppImage / macOS `.app` | 否（跳过） | 不读取也不改写配置或生成任何文件 |

## 自动训练生命周期

`AotCacheManager` 按 `$APPDIR/aot/` 下的磁盘状态机推进，任何目录权限、探测或文件操作异常均会回退至普通启动：

1. **首次普通启动（`normal`）**：先演练主 `.cfg` 所在目录是否允许原子替换临时文件（`AotFileOperations.canReplace`），再调用随包 `jlink` 运行时的 `java` / `java.exe` 以 `-XX:AOTMode=off` 做无副作用能力探测（`AotRuntimeProbe.isSupported`）。
2. **切换并重启进入 `record`**：探测通过后备份生成 `Termora.normal.cfg`（只替换 Termora 托管的 AOT 参数行，保留用户堆大小等自定义配置），将主 `.cfg` 临时写为 `record` 参数并调用 `TermoraRestarter` 重启。
3. **恢复配置并承载会话**：`record` 进程进入后立刻把磁盘上的主 `.cfg` 恢复为指向 `app_<version>.aot` 的 `normal` 配置（避免训练期异常崩溃导致下次卡死在训练态），同时注册 shutdown hook 写入 `.pending` 标记。
4. **退出生成缓存并重进加速态**：`record` 进程退出时由 JVM 创建 `app_<version>.aot`，随后 `TermoraRestarter` 自动拉起下一次已启用 AOT Cache 的 `normal` 进程。
5. **失败熔断与自动清理**：下次启动若发现 `.pending` 存在但缓存未生成，则将其移动为 `.failed` 并从主 `.cfg` 清除全部托管 AOT 参数，停止后续自动重试（原因见 `aot-create.log`）；缓存正常生效后自动删除 `.pending`、`.failed` 与 `.aotconfig`。

## 磁盘产物与手动干预

### `$APPDIR/aot/` 产物说明

| 文件 | 说明 |
| --- | --- |
| `app_<version>.aot` | 生成的 JDK 25 AOT 缓存文件 |
| `app_<version>.aotconfig` | `record` 阶段产生的中间配置，缓存可用后自动清理 |
| `Termora.normal.cfg` | 含 `normal` AOT 参数的主配置模板 |
| `app_<version>.aot.pending` / `.failed` | 训练待完成标记 / 失败熔断标记 |
| `aot-create.log` | JVM 创建缓存时的 `-Xlog:aot=info` 日志 |

### 跳过与重新训练

- **跳过 AOT 准备**：设置环境变量 `TERMORA_STARTUP_SKIP_AOT=true` 可直接跳过 `AotCacheManager.prepare()`（用于 [Windows ZIP 冷启动基线](../development/startup-baseline.md) 采样，防止训练重启污染启动样本）。
- **手动触发重训**：退出 Termora 后删除 `$APPDIR/aot/` 目录，并清除主 `.cfg` 中以 `java-options=-Dtermora.aot.`、`-XX:AOT`、`-Xlog:aot=` 开头的行，下次启动即重新训练。

## 实现与测试

| 文件 | 职责 |
| --- | --- |
| `src/main/kotlin/app/termora/aot/AotCacheManager.kt` | 启动状态机调度、配置切换与退出重启衔接 |
| `src/main/kotlin/app/termora/aot/AotCacheConfig.kt` | `AotStartupAction` 决策、`.cfg` 托管参数替换/清理与布局判断 |
| `src/main/kotlin/app/termora/aot/AotCacheSupport.kt` | 运行时 `-XX:AOTMode=off` 探测与原子文件操作 |
| `build.gradle.kts` / `ApplicationInitializr.kt` | Windows（非 AppX）与 Linux（非 DEB）`jlink` 复制 `java(.exe)`；启动接入 |

```powershell
.\gradlew.bat :test --tests app.termora.aot.AotCacheManagerTest
```
