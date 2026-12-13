# 终端录制与回放

终端日志支持纯文本、样式文本和 Asciinema（asciicast v3）三种格式，配套内置 Asciinema 回放器与后台 zstd 压缩及崩溃恢复，适用于 SSH、本地终端、WSL 等终端会话。

## 入口与配置

入口位于工具栏「终端日志」菜单，提供「开始记录 / 停止记录」「设置」「打开日志浏览器」「在文件夹中打开」四项操作。

| 格式 | 持久化标识 | 说明 | 扩展名 | 默认查看方式 |
| --- | --- | --- | --- | --- |
| 纯文本 | `PlainText` | 仅记录可见纯文本输出，首尾带 `[BEGIN]`/`[END]` 时间标记 | `.log` | 普通日志查看器 |
| 样式文本 | `StyledText` | 保留 ANSI 转义与样式输出，首尾带 `[BEGIN]`/`[END]` 时间标记 | `.log` | 普通日志查看器 |
| Asciinema | `Asciinema` | asciicast v3 格式，记录原始 PTY 输出（`"o"`）、尺寸变化（`"r"`）与可选输入（`"i"`） | `.cast` | 内置 Asciinema 回放器 |

「终端日志 → 设置」包含以下附加选项：

| 选项 | 持久化键 | 默认值 | 说明 |
| --- | --- | --- | --- |
| 开启 zstd 压缩 | `terminal.logger.compressZstd` | 关闭 | 对 `.log` 与 `.cast` 均生效，会话结束或停止记录后自动压为 `.zst` |
| 录制键盘输入 | `terminal.logger.recordKeyboard` | 关闭 | 仅选中 Asciinema 时可用；记录发送到终端的按键与输入法提交，**可能包含无回显密码** |

正在录制期间格式与开关处于禁用状态，需先「停止记录」再更改设置。

## 输入顺序与录制收尾

- 每个连接使用独立后台队列，按提交顺序发送粘贴、按键、登录脚本及终端应答。界面线程可继续处理回显。关闭连接时取消尚未发送的输入。
- 普通输入最多同时保留 4096 次、合计 16 MiB，包含正在写入的内容。任一上限不足时整次拒收并提示重试。已接收的内容保持原顺序。
- 文本达到 65,536 个 UTF-16 代码单元时按大粘贴处理。每个连接另留一个位置，后台从原文分块编码发送，单次粘贴不设总字节上限。后续按键排在整段粘贴之后。前一次大粘贴仍在排队或发送时，再次提交大粘贴会提示稍后重试。
- 广播时各连接独立接收，提示中列出拒收的标签页。请仅对这些标签页重试，避免在其他标签页重复执行命令。
- 正常读到 EOF 或读取异常时，已读输出仍分批交付。最后一批处理完毕后才结束录制。SSH 远端断开时，断开提示和自动关页也会等到输出交付完成。主动关闭标签页时取消未交付的输出。

## 存储、压缩与崩溃恢复

### 文件路径与命名

日志文件保存在 `<baseDataDir>/terminal/logs/<yyyy-MM-dd>/` 下，文件名格式为：

```text
<HH_mm_ss_SSS>.<清理后的主机名>.<UUID>.<log|cast>[.pending-zstd]
```

录制从开启记录后收到的事件开始；若需完整录下全屏 TUI 程序（如 `vim`、`htop`），应先开启录制再启动该程序。写入线程会暂存跨块拆分的 UTF-16 高代理字符（High Surrogate），避免截断 emoji 或生僻字。

### 文件头与隐私边界

Asciinema 模式写入的 asciicast v3 文件头仅包含：

- `version`（`3`）与 `term`（初始 `cols`、`rows`）
- `timestamp`（录制开始秒级时间戳，可能晚于 SSH 建连时间）
- `title`（会话显示名）

主机地址、用户名、认证方式等连接配置没有对应的标准字段，也不会从连接配置写入文件；但会话显示名与终端输出本身仍可能包含主机或用户信息。

### 后台 zstd 压缩与恢复

1. 勾选「开启 zstd 压缩」后，录制期写入带 `.pending-zstd` 后缀的原始文件。
2. 停止记录或关闭会话时，后台通过 `ZstdOutputStream` 写入 `.part` 临时文件，再原子移动为 `.log.zst` 或 `.cast.zst` 并删除原文件。
3. 应用正常退出时，shutdown hook 最多等待 5 秒完成活跃录制的收尾与压缩。
4. 若进程异常退出遗留 `.pending-zstd` 原件，下次启动时由 `TerminalLogFiles.startRecovery()` 自动补压。

## 回放器与安全隔离

通过「终端日志 → 打开日志浏览器」可多选打开 `.cast`、`.cast.zst`、`.log`、`.log.zst` 及 `.pending-zstd` 文件。Asciinema 回放器同时兼容 asciicast v2（绝对时间戳）和 v3（相对时间增量），并校验终端尺寸在 `1..1000` 范围内。

| 控制项 | 行为说明 |
| --- | --- |
| 暂停 / 继续 | 暂停或恢复时间轴推进 |
| 从头播放 | 清空重建终端并从 `00:00` 重新开始 |
| 倍速选择 | 支持 `0.5×`、`1×`、`1.5×`、`2×`、`4×` 实时切换 |
| 时间与进度条 | 显示 `当前时间 / 总时长`；拖动滑块释放后从头快速重建至目标时间的终端画面 |
| 显示输入 | 有 `"i"` 事件时可用，将方向键、`Enter`、`Tab`、`Backspace`、`Esc`、`Ctrl+A..Z` 等格式化展示（单条最多 64 字符） |

回放使用隔离的只读 `PlaybackTerminal`：`NoInput` 丢弃所有键盘与尺寸写回请求，关闭 `AllowClipboardWrite` 屏蔽 OSC 52 写剪贴板，并禁用终端响铃与悬浮工具栏。

## 实现与测试

| 文件 | 职责 |
| --- | --- |
| `src/main/kotlin/app/termora/terminal/pty/QueuedPtyConnector.kt` | 按连接限制待发送输入并串行写入 |
| `src/main/kotlin/app/termora/terminal/pty/TerminalPaste.kt` | 粘贴换行处理、括号粘贴标记与分块编码 |
| `src/main/kotlin/app/termora/tlog/TerminalLoggerAction.kt` | 工具栏菜单、格式/选项持久化与日志浏览器入口 |
| `src/main/kotlin/app/termora/tlog/TerminalLoggerDataListener.kt` | 监听终端输出、键盘输入与尺寸变更事件并创建录制 |
| `src/main/kotlin/app/termora/tlog/TerminalLogRecording.kt` | 异步事件队列写入、`[BEGIN]`/`[END]` 封装与 UTF-16 代理对拼接 |
| `src/main/kotlin/app/termora/tlog/TerminalLogFiles.kt` | 日志目录、zstd 读写与启动恢复压缩 |
| `src/main/kotlin/app/termora/tlog/Asciicast.kt` | asciicast v2/v3 解析与 v3 编码、尺寸校验 |
| `src/main/kotlin/app/termora/tlog/AsciicastTerminalTab.kt` | 回放标签页、时间轴定位与只读终端隔离 |

录制格式与 PTY 会话测试可一起运行。

```powershell
.\gradlew.bat :test --tests app.termora.tlog.TerminalRecordingTest --tests app.termora.terminal.PtySessionTest
```
