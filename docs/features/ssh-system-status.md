# SSH 终端系统状态栏

在每个 SSH 终端底部展示紧凑单行的实时系统状态栏，并与原「系统信息」浮窗共享同一采集器。首版支持 Linux SSH 主机。

## 入口与布局

- **全局开关**：位于「设置 → 常规 → 显示 SSH 系统状态栏」（持久化键 `terminal.systemStatusBar`，默认开启），修改后立即生效于所有已打开和新建的 SSH 终端，无需重启。
- **采集联动**：关闭状态栏后会隐藏底栏、保留各模块显隐偏好并暂停采集；若「系统信息」浮窗仍处于打开状态，采集会继续运行直到浮窗也关闭。
- **横向溢出与滚动**：底栏隐藏原生横向滚动条（固定 29px 高度，不遮挡模块文字），支持鼠标滚轮横向滑动；窗口宽度不足时在右侧自动显示紧凑的 `<` / `>` 滚动按钮提示可滚动并辅助翻页，拉宽后自动隐藏。

## 状态模块一览

状态栏从左到右固定依次展示以下 8 个模块（无数据时显示 `-`）：

| 模块 | 展示格式 | 计算与数据来源 | 悬停提示内容 |
| --- | --- | --- | --- |
| 主机 | 远端主机名（回退配置名，超长截断省略） | 远端 `hostname` | 完整主机名、`host:port`、`uname -srmo` 与连接状态 |
| CPU | 整数百分比（如 `23%`） | `/proc/stat` 差值，空闲计入 `idle + iowait` | 模块标题或不可用原因 |
| CPU 历史 | 32 条纵向柱状图 | 最近 32 次有效 CPU 采样（由旧到新从左向右） | 模块标题或不可用原因 |
| 内存 | `已用 / 总量` | 优先 `MemTotal - MemAvailable`，否则用 `MemFree + Buffers + Cached + SReclaimable - Shmem` | 模块标题或不可用原因 |
| 网络上传 | `速率/s` | `/proc/net/dev` 非 `lo` 接口发送差值 ÷ `/proc/uptime` 间隔汇总 | 各非回环接口独立 `↑ 上传 / ↓ 下载` 速率 |
| 网络下载 | `速率/s` | `/proc/net/dev` 非 `lo` 接口接收差值 ÷ `/proc/uptime` 间隔汇总 | 同上（桥接或虚拟网卡可能重复统计） |
| 当前用户 | 用户名 | 当前 SSH 会话用户名（不跟随交互 Shell 中的 `su`/`sudo`） | 最近一次完整 `who` 输出 |
| 存储 | `<挂载点> <百分比>%` | `df -PT -B1` 结果；`/` 优先，其余按总容量降序再按路径排序；**≥ 90% 警告色高亮** | 等宽字体展示完整 `df -hP` 输出（含被过滤项目） |

## 数值格式与右键操作

### 固定宽度与数值进位

- **格式规则**（`formatStatusBytes`）：内存与网络速率最多显示 4 位数字；小于 `100` 时保留两位小数（如 `99.99MB`），达到 `100` 时显示整数（如 `100MB`、`1023MB`），四舍五入达到 `1024` 时进位到下一单位。
- **防抖动布局**：CPU、内存、网络上传和网络下载模块均按当前字体下 `99.99` 与四位整数的较宽尺寸预留固定宽度，数字或单位变化不会挤动后续模块。

### 右键菜单

- **复制与详情**：右键任意模块可「复制」当前文本（CPU 历史复制为由旧到新的逗号分隔百分比列表）；有详情的模块可选择「复制详情」，内容与悬停提示一致（直接读取缓存快照，不触发新请求）。
- **模块显隐**：菜单分隔线下直接平铺全部 8 个模块的复选框（不使用子菜单），「存储」选项统一控制所有挂载点。偏好持久化至 `terminal.hiddenSystemStatusModules`，修改后立即同步所有 SSH 终端；全部隐藏后仍保留底栏空白区域用于右键恢复。

## 采集机制与限制

- **远端要求**：Linux SSH 主机需允许打开 Exec 通道，并提供 `/proc`、`uname`、`hostname`、`who` 及支持 `-PT -B1` 与 `-hP` 的 `df`。
- **批量采样**：复用已认证 `ClientSession`，每轮打开一个短期 `ChannelExec`（打开与等待关闭各 5 秒超时）执行内置脚本 `/scripts/system-status.sh`（按 `__TERMORA_*__` 分段标记解析），不向交互终端注入命令。
- **采样周期**：高频指标（CPU/内存/网络）目标间隔 1 秒且串行不重叠；低频详情（主机/系统/`who`/磁盘，设置 `TERMORA_DETAILS=1`）每 10 秒采集一次，详情超过 20 秒未成功刷新则标记为过期。
- **文件系统过滤**：状态栏挂载点列表排除 `overlay`、`tmpfs`、`devtmpfs`、`shm`、`ramfs`、`proc`、`sysfs`、`devpts`、`cgroup`/`cgroup2`、`squashfs` 等 24 类临时、伪或只读文件系统。
- **生命周期与异常**：断连或关闭标签页立即停止采集并关闭通道，重连时清空差值基线与历史；非 Linux 主机在收到 `unsupported` 状态后自动停止轮询。

## 实现与测试

| 文件 | 职责 |
| --- | --- |
| `src/main/kotlin/app/termora/plugin/internal/ssh/SshSystemMonitor.kt` | 采集调度、`SystemSampler` 解析与共享快照发布 |
| `src/main/kotlin/app/termora/plugin/internal/ssh/SshSystemStatusBar.kt` | 底栏 UI、固定宽度度量、CPU 柱图与右键菜单 |
| `src/main/resources/scripts/system-status.sh` | 远端批量采集脚本 |
| `src/main/kotlin/app/termora/terminal/panel/vw/SystemInformationVisualWindow.kt` | 原「系统信息」浮窗，改为订阅共享采集器 |
| `src/main/kotlin/app/termora/plugin/internal/ssh/SSHTerminalTab.kt` | 状态栏挂载、开关监听与重连/关闭联动 |

相关测试：`SshSystemMonitorIntegrationTest`、`SshSystemStatusBarTest`、`SystemSamplerTest`。

```powershell
.\gradlew.bat :test --tests "app.termora.plugin.internal.ssh.*System*"
```
