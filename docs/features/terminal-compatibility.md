# 终端协议兼容性检查

对照 Ghostty Desktop 1.4.0 与 WezTerm Stable 20240203-110809-5046fc22，列出 Termora 内置终端的协议兼容性矩阵。

## 检查清单

Termora 列取值见文末状态定义；`待人工` 表示需真实应用或真机验证；`基准备注` 为 Ghostty / WezTerm 的说明。

### 基准列标记

| 标记 | 含义 |
|---|---|
| 1.4.0 | 从该版本开始支持 |
| <=1.0.0 | 最迟在该版本已经支持 |
| 支持 | 基准版本已实现该功能 |
| 部分支持 | 已实现部分功能，具体限制见备注 |
| 不支持 | 基准版本未实现该功能 |
| 不适用 | 不适用于该产品或不属于独立协议功能 |


### 功能分类

| 分类 | 含义 |
|---|---|
| 基础 | 传统终端及常用 TUI 应用依赖的能力 |
| 增强 | 现代终端常用的扩展能力 |
| 冷门 | 使用场景较少的特殊协议 |
| 历史兼容 | 兼容旧终端及旧应用 |
| 前沿 | 较新的现代终端协议 |
| 系列扩展 | 特定终端系列定义的扩展协议 |
| 平台特性 | 特定操作系统或运行环境相关能力 |
| 渲染特性 | 字体、文本布局、图形渲染相关能力 |
| 安全要求 | 权限、资源限制及隔离要求 |
| 应用验收 | 实际应用及综合兼容性测试 |

## 01. PARSE — 控制序列解析

| ID | 检查项 | 协议 / 控制序列 | 分类 | Ghostty | WezTerm | 验收标准 | Termora | Termora 说明 | 基准备注 |
|---|---|---|---|---|---|---|---|---|---|
| PARSE-001 | 流式解析 | ESC / CSI / OSC / DCS / APC | 基础 | <=1.0.0 | 支持 | 分片与完整输入的处理结果一致 | 支持 |  |  |
| PARSE-002 | OSC 字符串终止 | BEL / ST | 基础 | <=1.0.0 | 支持 | 正确终止 OSC 字符串 | 支持 |  |  |
| PARSE-003 | C0 控制字符 | CR / LF / BS / HT / BEL | 基础 | <=1.0.0 | 支持 | 正确处理基础控制字符 | 实现错误 | HT 在光标右侧已有文本时跳位错误；SO/SI 等 C0 紧跟文本被当字符写入 |  |
| PARSE-004 | 控制字符串取消 | CAN / SUB | 基础 | 1.4.0 | 部分支持 | 取消当前序列并恢复解析 | 部分支持 | OSC/DCS/APC 可被取消；CSI 中 CAN/SUB 不取消且吞掉终结符；基态被写入单元格 | Ghostty 1.4 修正 OSC/APC 取消后仍被执行的问题；WezTerm 文档列出的独立 CAN/SUB 动作为忽略 |
| PARSE-005 | 控制序列资源限制 | CSI / OSC / DCS / APC | 安全要求 | 不适用 | 不适用 | 超长序列及非法负载不得造成 OOM | 待人工 | 综合安全验收；OSC/DCS 有 16MiB 上限，CSI 参数缓冲无上限 | 综合安全验收 |
| PARSE-006 | C1 转义形式 | ESC D/E/H/M/P/[/反斜杠 | 基础 | 支持 | 支持 | 正确执行 7-bit C1 转义序列 | 支持 |  |  |
| PARSE-007 | CSI 子参数 | Colon-separated parameters | 增强 | <=1.0.0 | 支持 | 正确解析冒号、分号及空子参数 | 支持 |  |  |
| PARSE-008 | 未知控制序列 | Unknown sequence | 基础 | 支持 | 支持 | 安全忽略未知序列并继续解析 | 支持 | 未知序列均被忽略；但无参数 CSI n 抛异常，解析器卡在 CSI 吞后续字符 |  |

---

## 02. VT — DEC VT 系列

### 02.01 基础控制

| ID | 检查项 | 协议 / 控制序列 | 分类 | Ghostty | WezTerm | 验收标准 | Termora | Termora 说明 | 基准备注 |
|---|---|---|---|---|---|---|---|---|---|
| VT-001 | VT100 / VT220 仿真 | DEC VT | 基础 | 部分支持 | 部分支持 | 通过目标 VT 级别测试 | 部分支持 | DA1 报 VT220 级；缺 DECCRA/DECFRA/DECERA、DECSCA、DECDWL/DHL、DECRQCRA | 两者均为现代终端仿真器，完整 DEC 硬件行为需按以下子项测试 |
| VT-002 | 光标保存恢复 | DECSC / DECRC | 基础 | <=1.0.0 | 支持 | 保存及恢复光标位置和属性 | 支持 | 未保存待换行标志 |  |
| VT-003 | 垂直滚动区域 | DECSTBM | 基础 | <=1.0.0 | 支持 | 区域内滚动不影响区域外内容 | 支持 |  |  |
| VT-004 | Origin Mode | DECOM / Mode 6 | 基础 | <=1.0.0 | 支持 | 相对于滚动区域定位 | 支持 |  |  |
| VT-005 | Auto Wrap Mode | DECAWM / Mode 7 | 基础 | <=1.0.0 | 支持 | 正确处理末列及延迟换行 | 支持 |  |  |
| VT-006 | Cursor Visibility | DECTCEM / Mode 25 | 基础 | <=1.0.0 | 支持 | 光标显示及隐藏正确 | 支持 |  |  |
| VT-007 | Cursor Style | DECSCUSR | 增强 | <=1.0.0 | 支持 | 块状、竖线、下划线及闪烁光标 | 部分支持 | 三种形状正确；闪烁/稳定码仅存状态，渲染不随 DECSCUSR 切换闪烁 |  |
| VT-008 | DEC Special Graphics | ESC ( 0 / ESC ( B | 基础 | <=1.0.0 | 支持 | DEC 线框字符正确显示 | 支持 |  |  |
| VT-009 | Application Cursor Keys | DECCKM / Mode 1 | 基础 | <=1.0.0 | 支持 | 正确切换方向键编码 | 支持 |  |  |
| VT-010 | Application Keypad | DECKPAM / DECKPNM | 基础 | <=1.0.0 | 支持 | 数字键盘应用模式正确 | 实现错误 | DECKPAM 仅改 KP 方向键/Home/End 编码，数字键盘未发 SS3 序列 |  |
| VT-011 | Full Reset | RIS / ESC c | 基础 | <=1.0.0 | 支持 | 完整恢复终端初始状态 | 部分支持 | 清屏并复位状态/属性/字符集，但制表位未复位 |  |
| VT-012 | Soft Reset | DECSTR / CSI ! p | 基础 | 1.4.0 | 支持 | 重置模式、属性及边界，不清屏 | 支持 |  |  |
| VT-013 | 水平滚动区域 | DECLRMM / DECSLRM | 冷门 | <=1.0.0 | 支持 | 左右边界及区域内编辑正确 | 支持 |  |  |
| VT-017 | Selective Erase | DECSED / DECSEL / DECSCA | 冷门 | 支持 | 部分支持 | 选择性擦除时保留受保护字符 | 不支持 | 无 DECSCA；CSI ? J 当普通 ED，CSI ? 2 K 被误当 EL 0 | WezTerm 的擦除行为需区分普通擦除和字符保护 |
| VT-018 | Backarrow Key Mode | DECBKM / Mode 67 | 历史兼容 | 1.4.0 | 不支持 | Backspace 在 BS、DEL 间切换 | 不支持 | Mode 67 未识别，Backspace 恒发 DEL |  |
| VT-019 | Keyboard Action Mode | KAM / ANSI Mode 2 | 冷门 | 不支持 | 不支持 | 正确锁定及恢复键盘输入 | 不支持 | ANSI Mode 2 未识别，DECRQM 回复 0 | 单纯维护模式状态不计入功能实现 |
| VT-020 | Reverse Screen | DECSCNM / Mode 5 | 历史兼容 | <=1.0.0 | 支持 | 整个屏幕反色 | 支持 |  |  |
| VT-021 | Cursor Blink Mode | Mode 12 | 增强 | <=1.0.0 | 不支持 | 应用程序可控制光标闪烁模式 | 不支持 | ?12 仅存状态，渲染未使用 | WezTerm 处理器忽略该模式的设置及清除；DECSCUSR 另计 |
| VT-022 | 132 Column Mode | DECCOLM / Mode 3 | 历史兼容 | 部分支持 | 部分支持 | 正确切换 80/132 列 | 部分支持 | ?3h/l 清屏、归位、重置边距；不切换 80/132 列 | 两者具有相关终端状态处理；WezTerm 明确不执行实际列数切换 |
| VT-023 | Character Set G0/G1 | SCS / SI / SO | 历史兼容 | 支持 | 支持 | 字符集指定及调用正确 | 实现错误 | SO/SI 紧跟文本时被当字符写入而不切换；UK 集映射码点 3 而非 # |  |
| VT-024 | Screen Alignment Test | DECALN / ESC # 8 | 冷门 | 支持 | 支持 | 使用 E 填充整个屏幕 | 部分支持 | 有滚动区域时仅填至区域底行；光标未归位、边距未重置 |  |
| VT-025 | Index / Reverse Index | IND / RI | 基础 | <=1.0.0 | 支持 | 在滚动边界执行正确滚动 | 支持 |  |  |

### 02.02 设备属性与状态查询

| ID | 检查项 | 协议 / 控制序列 | 分类 | Ghostty | WezTerm | 验收标准 | Termora | Termora 说明 | 基准备注 |
|---|---|---|---|---|---|---|---|---|---|
| VT-101 | Primary Device Attributes | DA1 / CSI c | 基础 | <=1.0.0 | 支持 | 正确回复设备属性 | 支持 |  |  |
| VT-102 | Secondary Device Attributes | DA2 / CSI > c | 增强 | 支持 | 支持 | 回复终端类型及版本 | 支持 |  |  |
| VT-103 | Tertiary Device Attributes | DA3 / CSI = c | 冷门 | 支持 | 支持 | 回复终端设备标识 | 实现错误 | CSI = c 回复 DA1，应回复 DCS ! ｜ hex ST |  |
| VT-104 | Device Status Report | DSR / CSI 5 n | 基础 | <=1.0.0 | 支持 | 正确报告设备状态 | 支持 |  |  |
| VT-105 | Cursor Position Report | CPR / CSI 6 n | 基础 | <=1.0.0 | 支持 | 回复正确光标行列 | 实现错误 | DECOM 下 CPR 回复绝对坐标，应为相对滚动区域 |  |
| VT-106 | Extended Cursor Position | DECXCPR / CSI ? 6 n | 冷门 | 1.4.0 | 不支持 | 回复扩展光标位置 | 不支持 | CSI ? 6 n 被丢弃，无回复 |  |
| VT-107 | DEC Mode Query | DECRQM / DECRPM | 增强 | 支持 | 支持 | 回复模式开启、关闭或不识别状态 | 支持 |  |  |
| VT-108 | ANSI Mode Query | CSI Ps $ p | 冷门 | 1.4.0 | 支持 | 正确查询 ANSI 模式 | 支持 | 仅 IRM/LNM 有状态，其余模式回复 0 |  |
| VT-109 | Request Status String | DECRQSS / DCS $ q | 增强 | 支持 | 部分支持 | 查询 SGR、滚动区域及其他状态 | 支持 | 覆盖 m/r/s/SP q；无 DECSCL/DECSCA | WezTerm 支持查询兼容级别及上下左右边界 |
| VT-110 | Screen Checksum | DECRQCRA | 冷门 | 1.4.0 | 支持 | 返回矩形区域校验和 | 不支持 | DECRQCRA 无回复 | Ghostty 默认禁止，需要显式授权 |

---

## 03. ANSI — ANSI / ECMA-48

| ID | 检查项 | 协议 / 控制序列 | 分类 | Ghostty | WezTerm | 验收标准 | Termora | Termora 说明 | 基准备注 |
|---|---|---|---|---|---|---|---|---|---|
| ANSI-001 | 光标移动 | CUP / HVP / CUU / CUD / CUF / CUB | 基础 | <=1.0.0 | 支持 | 行列定位正确且无越界 | 支持 |  |  |
| ANSI-002 | 绝对行列定位 | CHA / HPA / VPA | 基础 | <=1.0.0 | 支持 | 正确设置绝对行列位置 | 支持 |  |  |
| ANSI-003 | 屏幕擦除 | ED 0/1/2 | 基础 | <=1.0.0 | 支持 | 正确擦除指定屏幕范围 | 支持 |  |  |
| ANSI-004 | 行及字符擦除 | EL / ECH | 基础 | <=1.0.0 | 支持 | 擦除区域及属性正确 | 支持 |  |  |
| ANSI-005 | 字符插入删除 | ICH / DCH | 基础 | <=1.0.0 | 支持 | 字符及属性移动正确 | 支持 |  |  |
| ANSI-006 | 行插入删除 | IL / DL | 基础 | <=1.0.0 | 支持 | 行移动及滚动区域正确 | 实现错误 | 光标在滚动区域外时 IL/DL 仍移动行，应忽略；区域内正确 |  |
| ANSI-007 | 屏幕滚动 | SU / SD | 基础 | <=1.0.0 | 支持 | 上下滚动正确 | 支持 | SU 计数未限幅，超大值会长时间卡住 |  |
| ANSI-008 | Insert Mode | IRM / CSI 4 h/l | 基础 | <=1.0.0 | 支持 | 正确切换插入及覆盖模式 | 支持 |  |  |
| ANSI-009 | Tab Stop | HTS / TBC / CHT / CBT | 基础 | 支持 | 支持 | 制表位设置、清除及移动正确 | 部分支持 | HTS/TBC/CBT 正确；CHT(CSI I) 未实现；HT 在右侧有文本时错位 |  |
| ANSI-010 | Repeat Character | REP / CSI Ps b | 增强 | 支持 | 支持 | 重复前一个字符 | 支持 |  |  |
| ANSI-011 | Relative Row/Column | HPR / VPR | 基础 | 支持 | 支持 | 相对行列移动正确 | 支持 |  |  |
| ANSI-012 | Next/Previous Line | CNL / CPL | 基础 | 支持 | 支持 | 移动到目标行的起始位置 | 支持 |  |  |

---

## 04. SGR — 色彩及文本样式

### 04.01 基础样式

| ID | 检查项 | 协议 / 控制序列 | 分类 | Ghostty | WezTerm | 验收标准 | Termora | Termora 说明 | 基准备注 |
|---|---|---|---|---|---|---|---|---|---|
| SGR-001 | ANSI 8 Colors | SGR 30-37 / 40-47 | 基础 | <=1.0.0 | 支持 | 基础前景及背景色正确 | 支持 |  |  |
| SGR-002 | Bright Colors | SGR 90-97 / 100-107 | 基础 | <=1.0.0 | 支持 | 亮色正确显示 | 支持 |  |  |
| SGR-003 | 256 Colors | SGR 38;5 / 48;5 | 基础 | <=1.0.0 | 支持 | 256 色完整显示 | 支持 |  |  |
| SGR-004 | TrueColor | SGR 38;2 / 48;2 | 基础 | <=1.0.0 | 支持 | 24-bit RGB 正确显示 | 支持 |  |  |
| SGR-005 | Colon Color Parameters | SGR 38:2::r:g:b | 增强 | <=1.0.0 | 支持 | 冒号形式颜色参数正确 | 支持 |  |  |
| SGR-006 | Bold | SGR 1 / 22 | 基础 | <=1.0.0 | 支持 | 粗体设置及复位正确 | 支持 |  |  |
| SGR-007 | Faint | SGR 2 / 22 | 基础 | <=1.0.0 | 支持 | 淡色设置及复位正确 | 支持 |  |  |
| SGR-008 | Italic | SGR 3 / 23 | 基础 | <=1.0.0 | 支持 | 斜体设置及复位正确 | 支持 |  |  |
| SGR-009 | Underline | SGR 4 / 24 | 基础 | <=1.0.0 | 支持 | 下划线设置及复位正确 | 支持 |  |  |
| SGR-010 | Blink | SGR 5 / 6 / 25 | 历史兼容 | 部分支持 | 支持 | 文本按指定模式闪烁 | 部分支持 | SGR 5/25 正常；SGR 6 快闪未处理被忽略 | Ghostty 将普通及快速闪烁映射为统一闪烁属性 |
| SGR-011 | Reverse Video | SGR 7 / 27 | 基础 | <=1.0.0 | 支持 | 前景背景反转正确 | 支持 |  |  |
| SGR-012 | Invisible Text | SGR 8 / 28 | 基础 | <=1.0.0 | 支持 | 隐藏及恢复文本 | 支持 |  |  |
| SGR-013 | Strikethrough | SGR 9 / 29 | 基础 | <=1.0.0 | 支持 | 删除线设置及复位 | 支持 |  |  |
| SGR-014 | Overline | SGR 53 / 55 | 增强 | <=1.0.0 | 支持 | 上划线设置及复位 | 支持 |  |  |
| SGR-015 | Reset Attributes | SGR 0 / 39 / 49 | 基础 | <=1.0.0 | 支持 | 属性及颜色复位正确 | 支持 |  |  |

### 04.02 扩展样式

| ID | 检查项 | 协议 / 控制序列 | 分类 | Ghostty | WezTerm | 验收标准 | Termora | Termora 说明 | 基准备注 |
|---|---|---|---|---|---|---|---|---|---|
| SGR-101 | Double Underline | SGR 4:2 | 增强 | <=1.0.0 | 支持 | 双下划线正确显示 | 支持 |  |  |
| SGR-102 | Curly Underline | SGR 4:3 | 增强 | <=1.0.0 | <=20210314 | 波浪下划线正确显示 | 支持 |  |  |
| SGR-103 | Dotted Underline | SGR 4:4 | 增强 | <=1.0.0 | 支持 | 点状下划线正确显示 | 支持 |  |  |
| SGR-104 | Dashed Underline | SGR 4:5 | 增强 | <=1.0.0 | 支持 | 虚线下划线正确显示 | 支持 |  |  |
| SGR-105 | Underline Color | SGR 58 / 59 | 增强 | <=1.0.0 | <=20210314 | 下划线颜色独立设置及复位 | 支持 |  |  |
| SGR-106 | Superscript | SGR 73 / 75 | 冷门 | 不支持 | 20221119 | 上标正确显示 | 不支持 | SGR 73/75 未实现，仅记录 Unknown SGR 日志 |  |
| SGR-107 | Subscript | SGR 74 / 75 | 冷门 | 不支持 | 20221119 | 下标正确显示 | 不支持 | SGR 74/75 未实现，仅记录 Unknown SGR 日志 |  |
| SGR-108 | Extended SGR Query | DECRQSS m | 增强 | 支持 | 不支持 | 查询实际 SGR 属性 | 支持 |  | Ghostty 1.4.0 完善回复；WezTerm 的 DECRQSS 主要实现边界及兼容级别查询 |
| SGR-109 | RGBA Foreground | SGR 38:6 | WezTerm 扩展 | 不支持 | 20220807 | 前景颜色支持 Alpha | 不支持 | 38:6 被解析器忽略，无 Alpha 支持 | WezTerm 私有颜色模式 |
| SGR-110 | RGBA Background | SGR 48:6 | WezTerm 扩展 | 不支持 | 20220807 | 背景颜色支持 Alpha | 不支持 | 48:6 被解析器忽略，无 Alpha 支持 |  |
| SGR-111 | RGBA Underline | SGR 58:6 | WezTerm 扩展 | 不支持 | 20220807 | 下划线颜色支持 Alpha | 不支持 | 58:6 被解析器忽略，无 Alpha 支持 |  |

---

## 05. XTERM — xterm 扩展协议

### 05.01 屏幕及窗口

| ID | 检查项 | 协议 / 控制序列 | 分类 | Ghostty | WezTerm | 验收标准 | Termora | Termora 说明 | 基准备注 |
|---|---|---|---|---|---|---|---|---|---|
| XTERM-001 | Legacy Alternate Screen | Mode 47 | 历史兼容 | 支持 | 支持 | 正确切换备用屏幕 | 支持 |  |  |
| XTERM-002 | Alternate Screen | Mode 1047 | 基础 | <=1.0.0 | 支持 | 正确切换及清理备用屏幕 | 支持 |  |  |
| XTERM-003 | Save Cursor Mode | Mode 1048 | 历史兼容 | 支持 | 支持 | 保存及恢复光标 | 不支持 | Mode 1048 未实现，DECRQM 回 0，光标不保存恢复 |  |
| XTERM-004 | Alternate Screen with Cursor | Mode 1049 | 基础 | <=1.0.0 | 支持 | 退出后恢复原始屏幕及光标 | 支持 |  |  |
| XTERM-005 | Erase Scrollback | ED 3 | 基础 | 支持 | 支持 | 清除历史缓冲区 | 支持 |  |  |
| XTERM-006 | Window Resize Request | CSI 8;rows;cols t | 冷门 | 1.4.0 | 不支持 | 按授权调整窗口尺寸 | 不支持 | CSI 8 t 被忽略，无调整窗口逻辑，也无策略开关 | Ghostty 默认禁止，分屏等场景也禁止调整 |
| XTERM-007 | Text Area Pixel Size | CSI 14 t | 增强 | 支持 | 支持 | 回复文本区域像素尺寸 | 支持 |  |  |
| XTERM-008 | Cell Pixel Size | CSI 16 t | 增强 | 支持 | 支持 | 回复字符单元格像素尺寸 | 支持 |  |  |
| XTERM-009 | Text Area Character Size | CSI 18 t | 增强 | 支持 | 支持 | 回复终端实际行列数 | 支持 |  |  |
| XTERM-010 | Screen Character Size | CSI 19 t | 冷门 | 1.4.0 | 不支持 | 回复屏幕字符尺寸 | 不支持 | CSI 19 t 被忽略无回复 |  |
| XTERM-011 | Window Title Stack | CSI 22 t / CSI 23 t | 增强 | 支持 | 不支持 | 保存及恢复窗口标题 | 不支持 | CSI 22/23 t 被忽略，无标题栈 | WezTerm 20240203 的对应处理器为空 |
| XTERM-012 | Save/Restore DEC Modes | XTSAVE / XTRESTORE | 冷门 | <=1.0.0 | 不支持 | 保存及恢复指定 DEC 私有模式 | 不支持 | XTSAVE/XTRESTORE 未实现；CSI ? Pm s/r 提前返回未清 args，吞掉下条CSI(Bug) |  |
| XTERM-013 | Checksum Extension | XTCHECKSUM | 冷门 | 1.4.0 | 不支持 | 支持校验和扩展模式 | 不支持 | XTCHECKSUM 未实现，DECRQCRA 也未实现 | 基础 DECRQCRA 单独检查 |
| XTERM-015 | Window Title Query | CSI 21 t | 冷门 | 1.0.1 | 支持 | 按权限回复窗口标题 | 不支持 | CSI 21 t 被忽略无回复，也无权限开关 | Ghostty 默认禁止；WezTerm 受 enable_title_reporting 控制 |

### 05.02 键盘协议

| ID | 检查项 | 协议 / 控制序列 | 分类 | Ghostty | WezTerm | 验收标准 | Termora | Termora 说明 | 基准备注 |
|---|---|---|---|---|---|---|---|---|---|
| XTERM-101 | Legacy Function Keys | SS3 / CSI | 基础 | <=1.0.0 | 支持 | F1-F12、方向键及导航键正确 | 部分支持 | DECCKM 下 Home/End 仍发 CSI H/F（应 SS3），仅 DECKPAM 影响 |  |
| XTERM-102 | Modifier Keys | xterm modifier encoding | 基础 | <=1.0.0 | 支持 | 修饰键组合编码正确 | 支持 |  |  |
| XTERM-103 | Alt/Meta Encoding | ESC Prefix | 基础 | <=1.0.0 | 支持 | Alt 组合键编码正确 | 部分支持 | Alt+字母 ESC 前缀依赖主机选项，默认 EightBit 不加 ESC |  |
| XTERM-104 | modifyOtherKeys | CSI > 4;Ps m | 增强 | 部分支持 | 支持 | Mode 0/1/2 行为正确 | 支持 |  | Ghostty 默认采用 Mode 1 行为，支持 Mode 2；1.4.0 完善 Mode 2 |
| XTERM-105 | Reverse Wraparound | Mode 45 | 历史兼容 | <=1.0.0 | 支持 | 退格时执行反向换行 | 支持 |  |  |
| XTERM-106 | Extended Reverse Wraparound | Mode 1045 | 冷门 | <=1.0.0 | 不支持 | 扩展反向换行行为正确 | 不支持 | Mode 1045 未实现，DECRQM 回 0 |  |

### 05.03 鼠标协议

| ID | 检查项 | 协议 / 控制序列 | 分类 | Ghostty | WezTerm | 验收标准 | Termora | Termora 说明 | 基准备注 |
|---|---|---|---|---|---|---|---|---|---|
| XTERM-201 | X10 Mouse | Mode 9 | 历史兼容 | 支持 | 不支持 | 仅报告鼠标按下事件 | 不支持 | Mode 9 未实现，DECRQM 回 0 | WezTerm 支持 X10 坐标编码，但没有对应 Mode 9 模式处理 |
| XTERM-202 | Normal Mouse Tracking | Mode 1000 | 基础 | <=1.0.0 | 支持 | 按下、释放及滚轮正确 | 支持 |  |  |
| XTERM-203 | Button Event Tracking | Mode 1002 | 基础 | <=1.0.0 | 支持 | 按钮及拖拽事件正确 | 支持 |  |  |
| XTERM-204 | Any Event Tracking | Mode 1003 | 增强 | <=1.0.0 | 支持 | 无按钮按下时报告移动 | 支持 |  |  |
| XTERM-205 | UTF-8 Mouse | Mode 1005 | 历史兼容 | <=1.0.0 | 支持 | UTF-8 扩展坐标编码正确 | 支持 |  |  |
| XTERM-206 | SGR Mouse | Mode 1006 | 基础 | <=1.0.0 | 支持 | 扩展坐标、释放及修饰键正确 | 支持 |  |  |
| XTERM-207 | Alternate Scroll | Mode 1007 | 增强 | <=1.0.0 | 部分支持 | 按协议切换备用屏幕滚轮行为 | 支持 |  | WezTerm 具有备用屏幕滚轮转方向键能力，但不通过此模式进行完整协商 |
| XTERM-208 | URXVT Mouse | Mode 1015 | 历史兼容 | <=1.0.0 | 不支持 | rxvt 十进制鼠标编码正确 | 支持 |  |  |
| XTERM-209 | SGR Pixel Mouse | Mode 1016 | 增强 | <=1.0.0 | 支持 | 像素级坐标及 HiDPI 正确 | 不支持 | Mode 1016 未实现，无像素坐标上报 |  |
| XTERM-210 | Highlight Mouse Tracking | Mode 1001 | 冷门 | 不支持 | 不支持 | 鼠标高亮跟踪协议正确 | 不支持 | Mode 1001 仅记录状态，不上报，等同未跟踪 | WezTerm 对该模式的处理为空 |
| XTERM-211 | Shift Escape | XTSHIFTESCAPE / CSI > Ps s | 冷门 | 支持 | 不支持 | 控制 Shift 鼠标事件转发 | 不支持 | CSI > Ps s 未实现，Shift 固定绕过鼠标上报 |  |

### 05.04 焦点及粘贴

| ID | 检查项 | 协议 / 控制序列 | 分类 | Ghostty | WezTerm | 验收标准 | Termora | Termora 说明 | 基准备注 |
|---|---|---|---|---|---|---|---|---|---|
| XTERM-301 | Focus Reporting | Mode 1004 / CSI I / CSI O | 增强 | <=1.0.0 | 支持 | 正确报告焦点变化 | 支持 |  |  |
| XTERM-302 | Bracketed Paste | Mode 2004 / CSI 200~ / CSI 201~ | 基础 | <=1.0.0 | 支持 | 粘贴内容及边界编码正确 | 支持 |  |  |

### 05.05 能力查询

| ID | 检查项 | 协议 / 控制序列 | 分类 | Ghostty | WezTerm | 验收标准 | Termora | Termora 说明 | 基准备注 |
|---|---|---|---|---|---|---|---|---|---|
| XTERM-401 | Termcap Query | XTGETTCAP / DCS + q | 增强 | 支持 | 支持 | 回复实际支持的 Termcap 能力 | 部分支持 | 仅 TN/colors/RGB/Tc/Smulx/Setulc 六项，缺 Co 及键位等 |  |
| XTERM-402 | Terminal Version | XTVERSION / CSI > 0 q | 增强 | 支持 | 支持 | 回复终端名称及版本 | 支持 |  |  |

---

## 06. OSC — 通用 OSC 扩展协议

### 06.01 窗口及工作目录

| ID | 检查项 | 协议 / 控制序列 | 分类 | Ghostty | WezTerm | 验收标准 | Termora | Termora 说明 | 基准备注 |
|---|---|---|---|---|---|---|---|---|---|
| OSC-001 | Window and Icon Title | OSC 0 | 基础 | 部分支持 | 支持 | 设置窗口及图标标题 | 不支持 | OSC 0 仅存入 DataKey.WindowTitle，无标签/窗口标题使用 | Ghostty 仅实际使用窗口标题 |
| OSC-002 | Icon Title | OSC 1 | 历史兼容 | 不支持 | 支持 | 独立设置图标或标签标题 | 不支持 | OSC 1 仅存入 DataKey.IconTitle，无任何使用 | WezTerm 将图标标题用于 Tab 标题 |
| OSC-003 | Window Title | OSC 2 | 基础 | <=1.0.0 | 支持 | 设置窗口标题 | 不支持 | OSC 2 仅存入 DataKey.WindowTitle，无标签/窗口标题使用 |  |
| OSC-004 | Current Working Directory | OSC 7 | 增强 | <=1.0.0 | 支持 | 正确解析工作目录 URI | 不支持 | OSC 7 仅原样存入 Workdir，未解析 URI 且无使用 | SSH 场景需要区分远程主机 |
| OSC-005 | Mouse Pointer Shape | OSC 22 | 增强 | 支持 | 不支持 | 设置及恢复鼠标指针样式 | 不支持 | OSC 22 未处理，落入未知 OSC |  |
| OSC-006 | X11 Window Property | OSC 3 | 历史兼容 | 不支持 | 不支持 | 设置 X11 窗口属性 | 不支持 | OSC 3 未处理 |  |

### 06.02 动态色彩

| ID | 检查项 | 协议 / 控制序列 | 分类 | Ghostty | WezTerm | 验收标准 | Termora | Termora 说明 | 基准备注 |
|---|---|---|---|---|---|---|---|---|---|
| OSC-101 | Dynamic Palette | OSC 4 | 增强 | 支持 | 支持 | 动态修改调色板 | 支持 |  |  |
| OSC-102 | Reset Palette | OSC 104 | 增强 | 支持 | 支持 | 恢复指定或全部颜色 | 支持 |  |  |
| OSC-103 | Special Color Operations | OSC 5 / 105 | 冷门 | 支持 | 不支持 | 设置及恢复特殊颜色 | 不支持 | OSC 5 / 105 未处理 | WezTerm 忽略 OSC 5 |
| OSC-104 | Dynamic Foreground | OSC 10 / 110 | 增强 | 支持 | 支持 | 设置及恢复默认前景色 | 支持 |  |  |
| OSC-105 | Dynamic Background | OSC 11 / 111 | 增强 | 支持 | 支持 | 设置及恢复默认背景色 | 支持 |  |  |
| OSC-106 | Dynamic Cursor Color | OSC 12 / 112 | 增强 | 支持 | 支持 | 设置及恢复光标颜色 | 支持 |  |  |
| OSC-107 | Highlight Colors | OSC 17/19/117/119 | 冷门 | 支持 | 支持 | 设置及恢复选区颜色 | 不支持 | OSC 17/19/117/119 未处理 |  |
| OSC-108 | Color Query | OSC 4/10/11/12 ; ? | 增强 | 支持 | 支持 | 回复当前颜色值 | 支持 | 回复沿用请求的 BEL/ST 终止符 |  |
| OSC-109 | Multiple Palette Entries | OSC 4 / 104 | 增强 | 支持 | 支持 | 单条序列修改多个颜色 | 支持 |  |  |

### 06.03 超链接

| ID | 检查项 | 协议 / 控制序列 | 分类 | Ghostty | WezTerm | 验收标准 | Termora | Termora 说明 | 基准备注 |
|---|---|---|---|---|---|---|---|---|---|
| OSC-201 | Hyperlinks | OSC 8 | 增强 | <=1.0.0 | 支持 | 创建及结束可点击链接 | 支持 | 点击需 Ctrl/Cmd |  |
| OSC-202 | Hyperlink ID | OSC 8 id | 增强 | 支持 | 支持 | 跨行及相同 ID 的链接正确 | 部分支持 | id 参数被忽略，仅按 URI 关联；同 URI 不同 id 会合并 |  |
| OSC-203 | Hyperlink Security | OSC 8 | 安全要求 | 不适用 | 不适用 | 显示真实目标并禁止危险 URI 自动执行 | 部分支持 | 仅放行 http/https/mailto，拦截 file/UNC；无真实目标提示 | 综合安全验收 |

### 06.04 剪贴板

| ID | 检查项 | 协议 / 控制序列 | 分类 | Ghostty | WezTerm | 验收标准 | Termora | Termora 说明 | 基准备注 |
|---|---|---|---|---|---|---|---|---|---|
| OSC-301 | Clipboard Write | OSC 52;c;base64 | 增强 | <=1.0.0 | 支持 | 远程应用写入本地剪贴板 | 支持 |  |  |
| OSC-302 | Clipboard Read | OSC 52;c;? | 增强 | 支持 | 不支持 | 按用户授权返回剪贴板内容 | 已禁用 | 读取默认关闭(AllowClipboardRead)，界面无开关可启用 | WezTerm 明确忽略读取请求 |
| OSC-303 | Clipboard Clear | OSC 52;c;空数据 | 增强 | 支持 | 支持 | 清除目标剪贴板 | 支持 |  |  |
| OSC-304 | Clipboard Encoding | OSC 52 | 增强 | 支持 | 支持 | UTF-8 及 Base64 正确 | 支持 |  |  |
| OSC-305 | Clipboard Permission | OSC 52 | 安全要求 | 支持 | 部分支持 | 独立控制读写权限 | 部分支持 | 读写独立门控但无用户设置/询问；写默认开、读固定关 | Ghostty 支持 ask/allow/deny；WezTerm 禁止读取、支持写入 |

### 06.05 桌面通知

| ID | 检查项 | 协议 / 控制序列 | 分类 | Ghostty | WezTerm | 验收标准 | Termora | Termora 说明 | 基准备注 |
|---|---|---|---|---|---|---|---|---|---|
| OSC-401 | Desktop Notification | OSC 9 | iTerm2 扩展 | 支持 | 支持 | 显示桌面通知 | 不支持 | OSC 9 仅处理 9;4 进度，通知被忽略 |  |
| OSC-402 | Desktop Notification | OSC 777;notify | rxvt 扩展 | 支持 | 支持 | 显示通知标题及正文 | 不支持 | OSC 777 未处理 |  |

---

## 07. EXT — 独立现代终端扩展协议

| ID | 检查项 | 协议 / 控制序列 | 分类 | Ghostty | WezTerm | 验收标准 | Termora | Termora 说明 | 基准备注 |
|---|---|---|---|---|---|---|---|---|---|
| EXT-001 | CSI u Keyboard | Fixterms / CSI codepoint;mods u | 增强 | 支持 | 支持 | 修饰键组合消歧 | 支持 | Kitty flag1 下修饰键用 CSI u；另有 modifyOtherKeys | Ghostty 通过现代键盘编码机制实现；WezTerm 提供独立 CSI u 配置 |
| EXT-002 | Synchronized Output | Mode 2026 | 增强 | <=1.0.0 | 20210814 | 同步期间不显示中间状态 | 支持 | Mode 2026 延后重绘，DECRQM 可查询 |  |
| EXT-003 | Synchronized Output Recovery | Mode 2026 | 安全要求 | 不适用 | 不适用 | 超时及异常断线后恢复渲染 | 部分支持 | 有 100ms 重绘安全超时及 RIS/DECSTR 复位；断线复位未验证 | 综合异常恢复测试 |
| EXT-004 | Color Scheme Reporting | Mode 2031 | 前沿 | 支持 | 不支持 | 主动报告深浅主题变化 | 不支持 | Mode 2031 未处理 | WezTerm 正式版基准 |
| EXT-005 | Color Scheme Query | CSI ? 996 n / CSI ? 997;Ps n | 前沿 | 支持 | 不支持 | 回复当前深浅主题 | 不支持 | CSI ? 996 n 未处理，无回复 | WezTerm 正式版基准 |
| EXT-006 | Terminal Visibility Reporting | Mode 2033 / CSI ? 998 n | 前沿 | 1.4.0 | 不支持 | 报告终端是否可见 | 不支持 | Mode 2033 / CSI ? 998 n 未处理 |  |
| EXT-007 | In-band Resize Reporting | Mode 2048 | 前沿 | 支持 | 不支持 | 主动报告行列及像素尺寸 | 不支持 | Mode 2048 未处理 | WezTerm 正式版基准 |
| EXT-008 | Program Status Protocol | OSC 7501 | Ghostty 扩展 | 不支持 | 不支持 | 显示 idle/working/done/blocked/failed 状态 | 不支持 | OSC 7501 未处理 | Ghostty 1.4.0 的 libghostty 可以解析；桌面 GUI 尚未实现 |

---

## 08. SIXEL — DEC Sixel Graphics

| ID | 检查项 | 协议 / 控制序列 | 分类 | Ghostty | WezTerm | 验收标准 | Termora | Termora 说明 | 基准备注 |
|---|---|---|---|---|---|---|---|---|---|
| SIXEL-001 | Basic Sixel Graphics | DCS q | 图形扩展 | 不支持 | 20200620 | Sixel 位图正确显示 | 支持 |  | WezTerm 自该版本提供实验性实现 |
| SIXEL-002 | Sixel Color Palette | RGB / HLS | 图形扩展 | 不支持 | 支持 | 调色板及颜色空间正确 | 支持 | RGB 与 HLS 均正确 |  |
| SIXEL-003 | Sixel Raster Attributes | Raster Attributes | 图形扩展 | 不支持 | 支持 | 光栅宽高及像素比例正确 | 部分支持 | Ph/Pv 尺寸生效；Pan/Pad 及 P1 纵横比被忽略 |  |
| SIXEL-004 | Sixel Scrolling | DECSDM / Mode 80 | 图形扩展 | 不支持 | 支持 | 滚动行为及光标位置正确 | 支持 | Mode 80 置位时左上绘制且不滚动，可 DECRQM |  |
| SIXEL-005 | Sixel Clipping | DCS q | 图形扩展 | 不支持 | 部分支持 | 图像裁剪、滚动及清屏正确 | 部分支持 | 按单元格切片随滚动/擦除处理；超宽图不按列数裁剪 | WezTerm 使用基于终端单元格的图像放置模型 |
| SIXEL-006 | Sixel Transparency | Background Mode | 图形扩展 | 不支持 | 支持 | 透明背景正确显示 | 支持 | P2=1 透明背景 |  |
| SIXEL-007 | Private Color Registers | Mode 1070 | 图形扩展 | 不支持 | 支持 | 为各图像独立管理颜色寄存器 | 部分支持 | 每图独立寄存器但 Mode 1070 未实现(DECRQM 返回 0) |  |
| SIXEL-008 | Graphics Capability Query | XTSMGRAPHICS | 图形扩展 | 不支持 | 支持 | 查询图形颜色寄存器及尺寸限制 | 支持 | 颜色寄存器与图形尺寸查询回复正确 |  |

---

## 09. KITTY — Kitty 协议族

### 09.01 Kitty Keyboard Protocol

| ID | 检查项 | 协议 / 控制序列 | 分类 | Ghostty | WezTerm | 验收标准 | Termora | Termora 说明 | 基准备注 |
|---|---|---|---|---|---|---|---|---|---|
| KITTY-001 | Keyboard Mode Management | CSI ? u / CSI = flags u | Kitty 扩展 | <=1.0.0 | 20220624 | 设置及查询键盘模式 | 支持 | CSI ? u / = / > / < 均可用 | WezTerm 需要 enable_kitty_keyboard=true |
| KITTY-002 | Keyboard Mode Stack | CSI > flags u / CSI < u | Kitty 扩展 | 支持 | 支持 | 正确压栈、出栈及恢复模式 | 支持 | 主/备用屏各自独立栈，RIS 清空 |  |
| KITTY-003 | Disambiguate Escape Codes | Flag 1 | Kitty 扩展 | 支持 | 支持 | 区分 Ctrl+I/Tab、Ctrl+M/Enter 等 | 支持 | 仅 Flag 1 实现；Esc 与修饰组合键用 CSI u |  |
| KITTY-004 | Report Event Types | Flag 2 | Kitty 扩展 | 支持 | 部分支持 | Press、Repeat、Release 事件正确 | 不支持 | Flag 2 被掩码丢弃，无 Repeat/Release 事件 | WezTerm 的普通输入路径不能完整提供所有事件类型 |
| KITTY-005 | Report Alternate Keys | Flag 4 | Kitty 扩展 | 支持 | 部分支持 | Shift 键值及基础布局键值正确 | 不支持 | Flag 4 被掩码丢弃 | WezTerm 普通编码路径缺少完整布局相关信息 |
| KITTY-006 | Report All Keys | Flag 8 | Kitty 扩展 | 支持 | 支持 | 普通及特殊按键统一编码 | 不支持 | Flag 8 被掩码丢弃 |  |
| KITTY-007 | Report Associated Text | Flag 16 | Kitty 扩展 | 支持 | 部分支持 | 关联文本完整且不重复 | 不支持 | Flag 16 被掩码丢弃 | WezTerm 对关联文本的处理受输入事件模型限制 |
| KITTY-008 | Extended Modifiers | Super / Hyper / Meta / Locks | Kitty 扩展 | 支持 | 部分支持 | 正确报告扩展修饰键及锁定状态 | 部分支持 | 仅 Shift/Alt/Ctrl/Meta(映射位8)；无 Hyper/Lock 位 | 需要区分可用的系统修饰键和协议定义的全部修饰键 |
| KITTY-009 | Functional Key Codes | Kitty Functional Key Table | Kitty 扩展 | 支持 | 部分支持 | 功能键及特殊键编码正确 | 部分支持 | 仅 Esc/Enter/Tab/Bksp/方向/F1-12/导航；无 F13+/小键盘/媒体键 | WezTerm 支持常见功能键，完整特殊键范围需按键逐项检查 |

### 09.02 Kitty Graphics Protocol

| ID | 检查项 | 协议 / 控制序列 | 分类 | Ghostty | WezTerm | 验收标准 | Termora | Termora 说明 | 基准备注 |
|---|---|---|---|---|---|---|---|---|---|
| KITTY-101 | Graphics Capability Query | APC G / a=q | Kitty 扩展 | 支持 | 支持 | 回复图形能力查询 | 不支持 | APC G 被静默吞并，查询无回复 | Ghostty 1.4.0 完善错误响应 |
| KITTY-102 | Image Transmission | APC G / a=t / a=T | Kitty 扩展 | <=1.0.0 | <=20220101 | 传输及显示图像 | 不支持 | APC G 被静默吞并，无图形功能 |  |
| KITTY-103 | PNG Image Format | f=100 | Kitty 扩展 | 支持 | 支持 | 正确解码 PNG 图像 | 不支持 | APC G 被静默吞并，无图形功能 |  |
| KITTY-104 | RGB/RGBA Format | f=24 / f=32 | Kitty 扩展 | 支持 | 支持 | 原始像素及 Alpha 正确 | 不支持 | APC G 被静默吞并，无图形功能 |  |
| KITTY-105 | Chunked Transmission | m=1 / m=0 | Kitty 扩展 | 支持 | 支持 | 正确处理分片及异常中断 | 不支持 | APC G 被静默吞并，无图形功能 |  |
| KITTY-106 | Compressed Transmission | o=z | Kitty 扩展 | 支持 | <=20220101 | 正确解压 zlib 数据 | 不支持 | APC G 被静默吞并，无图形功能 |  |
| KITTY-107 | Image Placement | a=p | Kitty 扩展 | 支持 | 支持 | 正确放置图像及设置尺寸 | 不支持 | APC G 被静默吞并，无图形功能 |  |
| KITTY-108 | Image Deletion | a=d | Kitty 扩展 | 支持 | 部分支持 | 删除图像及指定放置 | 不支持 | APC G 被静默吞并，无图形功能 | WezTerm 支持基础删除，但没有覆盖协议中的全部删除方式 |
| KITTY-109 | Range Deletion | d=r / d=R | Kitty 扩展 | 支持 | 不支持 | 按范围删除图像 | 不支持 | APC G 被静默吞并，无图形功能 |  |
| KITTY-110 | Image ID Reuse | i / I | Kitty 扩展 | 支持 | 支持 | 正确处理图像 ID 替换及复用 | 不支持 | APC G 被静默吞并，无图形功能 | Ghostty 1.4.0 修正 ID 替换行为 |
| KITTY-111 | Image Z-index | z | Kitty 扩展 | 支持 | 支持 | 正确处理文字及图像分层 | 不支持 | APC G 被静默吞并，无图形功能 |  |
| KITTY-112 | Unicode Placeholders | U=1 / Virtual Placement | Kitty 扩展 | 支持 | 不支持 | Unicode 占位符正确显示及滚动 | 不支持 | APC G 被静默吞并，无图形功能 | WezTerm 正式版未实现；开发分支单独记录 |
| KITTY-113 | Animation Frame | a=f | Kitty 扩展 | 1.4.0 | 部分支持 | 上传及更新动画帧 | 不支持 | APC G 被静默吞并，无图形功能 | WezTerm 存在帧处理实现，但完整动画控制另计 |
| KITTY-114 | Animation Control | a=a | Kitty 扩展 | 1.4.0 | 不支持 | 控制动画播放及暂停 | 不支持 | APC G 被静默吞并，无图形功能 |  |
| KITTY-115 | Animation Composition | a=c | Kitty 扩展 | 1.4.0 | 部分支持 | 正确合成动画帧 | 不支持 | APC G 被静默吞并，无图形功能 | WezTerm 有帧合成处理，完整动画协议未实现 |
| KITTY-116 | Local File Transmission | t=f | Kitty 扩展 | 支持 | 支持 | 安全读取本地图像文件 | 不支持 | APC G 被吞并，不读本地文件 | 远程 SSH 场景应实施额外权限控制 |
| KITTY-117 | Temporary File Transmission | t=t | Kitty 扩展 | 支持 | 支持 | 正确读取及清理临时文件 | 不支持 | APC G 被吞并，不读临时文件 |  |
| KITTY-118 | Shared Memory Transmission | t=s | Kitty 扩展 | 支持 | 部分支持 | 从共享内存读取图像数据 | 不支持 | APC G 被吞并，不读共享内存 | WezTerm 支持 Unix 共享内存路径 |
| KITTY-119 | Relative Image Placement | P / Q / H / V | 前沿 | 1.4.0 | 不支持 | 图像相对其他图像定位 | 不支持 | APC G 被静默吞并，无图形功能 |  |
| KITTY-120 | Transient Image Hint | Transient Usage Hint | 前沿 | 1.4.0 | 不支持 | 优先释放临时图像 | 不支持 | APC G 被静默吞并，无图形功能 |  |
| KITTY-121 | Error Response | APC G Response | Kitty 扩展 | 支持 | 部分支持 | 错误代码及静默模式正确 | 不支持 | 无任何 APC G 回复 | WezTerm 支持基础成功及错误回复 |
| KITTY-122 | Graphics Scrolling | Placement / Scroll Region | Kitty 扩展 | 支持 | 部分支持 | 图像随文字及滚动区域移动 | 不支持 | APC G 被静默吞并，无图形功能 | WezTerm 的单元格图像模型与 Kitty 独立放置模型存在差异 |

### 09.03 Kitty Text Sizing Protocol

| ID | 检查项 | 协议 / 控制序列 | 分类 | Ghostty | WezTerm | 验收标准 | Termora | Termora 说明 | 基准备注 |
|---|---|---|---|---|---|---|---|---|---|
| KITTY-201 | Explicit Text Width | OSC 66 / w | 前沿 | 不支持 | 不支持 | 正确指定文本占用单元格数 | 不支持 | OSC 66 未处理 | Ghostty 1.3.0 已提供解析器，桌面渲染未完整实现 |
| KITTY-202 | Text Sizing | OSC 66 / s | 前沿 | 不支持 | 不支持 | 多尺寸文本布局及渲染正确 | 不支持 | OSC 66 未处理 | Ghostty 1.3.0 已支持解析 |
| KITTY-203 | Fractional Text Scaling | OSC 66 Scaling | 前沿 | 不支持 | 不支持 | 分数比例缩放及网格定位正确 | 不支持 | OSC 66 未处理 |  |

### 09.04 Kitty Clipboard Protocol

| ID | 检查项 | 协议 / 控制序列 | 分类 | Ghostty | WezTerm | 验收标准 | Termora | Termora 说明 | 基准备注 |
|---|---|---|---|---|---|---|---|---|---|
| KITTY-301 | Rich Clipboard | OSC 5522 | 前沿 | 1.4.0 | 不支持 | 富剪贴板数据正确传输 | 不支持 | OSC 5522 未处理 |  |
| KITTY-302 | MIME Negotiation | OSC 5522 | 前沿 | 1.4.0 | 不支持 | MIME 类型查询及协商正确 | 不支持 | OSC 5522 未处理 |  |
| KITTY-303 | Binary Clipboard Data | OSC 5522 | 前沿 | 1.4.0 | 不支持 | 支持图像及二进制数据 | 不支持 | OSC 5522 未处理 |  |
| KITTY-304 | Paste Events | Mode 5522 | 前沿 | 1.4.0 | 不支持 | 主动报告用户粘贴事件 | 不支持 | Mode 5522 未处理 |  |

### 09.05 Kitty 其他协议

| ID | 检查项 | 协议 / 控制序列 | 分类 | Ghostty | WezTerm | 验收标准 | Termora | Termora 说明 | 基准备注 |
|---|---|---|---|---|---|---|---|---|---|
| KITTY-401 | Color Protocol | OSC 21 | 前沿 | 支持 | 不支持 | 批量查询、修改及恢复颜色 | 不支持 | OSC 21 未处理 |  |
| KITTY-402 | Desktop Notification | OSC 99 | Kitty 扩展 | 不支持 | 不支持 | 通知 ID、更新及关闭正确 | 不支持 | OSC 99 未处理 | Ghostty 1.4.0 实现解析但不执行通知 |
| KITTY-403 | File Transfer | OSC 5113 | Kitty 扩展 | 不支持 | 不支持 | 双向文件传输及取消正确 | 不支持 | OSC 5113 未处理 |  |

---

## 10. ITERM — iTerm2 协议族

| ID | 检查项 | 协议 / 控制序列 | 分类 | Ghostty | WezTerm | 验收标准 | Termora | Termora 说明 | 基准备注 |
|---|---|---|---|---|---|---|---|---|---|
| ITERM-001 | Inline Images | OSC 1337;File | iTerm2 扩展 | 不支持 | 支持 | 显示 PNG、JPEG 等图片 | 不支持 | OSC 1337;File 未实现，仅处理 CurrentDir | Ghostty 1.3.0 支持解析，无显示实现 |
| ITERM-002 | Animated Inline Images | OSC 1337;File | iTerm2 扩展 | 不支持 | 20210314 | 播放 GIF、APNG 动画 | 不支持 | OSC 1337;File 未实现 |  |
| ITERM-003 | Multipart Images | MultipartFile / FilePart / FileEnd | iTerm2 扩展 | 不支持 | 不支持 | 分片传输及显示图片 | 不支持 | MultipartFile 未实现 |  |
| ITERM-004 | File Download | OSC 1337;File / inline=0 | iTerm2 扩展 | 不支持 | 支持 | 按客户端策略下载文件 | 不支持 | OSC 1337;File 未实现 | WezTerm 提供 DownloadHandler |
| ITERM-005 | SetMark | OSC 1337;SetMark | iTerm2 扩展 | 不支持 | 不支持 | 设置终端导航标记 | 不支持 | SetMark 未实现 | OSC 133 的标记能力另计 |
| ITERM-007 | User Variables | OSC 1337;SetUserVar | iTerm2 扩展 | 不支持 | 支持 | 设置会话变量及触发更新 | 不支持 | SetUserVar 未实现 |  |
| ITERM-008 | Request Cell Size | OSC 1337;ReportCellSize | iTerm2 扩展 | 不支持 | 支持 | 回复字符单元格像素尺寸 | 不支持 | ReportCellSize 未实现，无回复 |  |
| ITERM-009 | Unicode Version | OSC 1337;UnicodeVersion | iTerm2 扩展 | 不支持 | 支持 | 动态切换 Unicode 字符宽度版本 | 不支持 | UnicodeVersion 未实现 |  |
| ITERM-010 | Tab Color | OSC 6 | iTerm2 扩展 | 不支持 | 不支持 | 修改 Tab 颜色 | 不支持 | OSC 6 未处理 | WezTerm 文档明确忽略 |

---

## 11. MS — Microsoft / Windows Terminal / VS Code

| ID | 检查项 | 协议 / 控制序列 | 分类 | Ghostty | WezTerm | 验收标准 | Termora | Termora 说明 | 基准备注 |
|---|---|---|---|---|---|---|---|---|---|
| MS-001 | Win32 Input Mode | Mode 9001 | Microsoft 扩展 | 不适用 | 支持 | Windows 键盘事件完整编码 | 不支持 | Mode 9001 仅记日志，不发送 Win32 键盘编码 | Ghostty Desktop 无官方 Windows 版；libghostty-vt 单独评估 |
| MS-002 | VS Code Prompt Start | OSC 633;A | VS Code 扩展 | 不支持 | 不支持 | 识别 Prompt 开始 | 不支持 | OSC 633 未处理 |  |
| MS-003 | VS Code Prompt End | OSC 633;B | VS Code 扩展 | 不支持 | 不支持 | 识别 Prompt 结束 | 不支持 | OSC 633 未处理 |  |
| MS-004 | VS Code Command Output | OSC 633;C | VS Code 扩展 | 不支持 | 不支持 | 识别命令输出开始 | 不支持 | OSC 633 未处理 |  |
| MS-005 | VS Code Command Finished | OSC 633;D | VS Code 扩展 | 不支持 | 不支持 | 获取命令退出状态 | 不支持 | OSC 633 未处理 |  |
| MS-006 | VS Code Command Line | OSC 633;E | VS Code 扩展 | 不支持 | 不支持 | 获取命令文本及验证信息 | 不支持 | OSC 633 未处理 |  |
| MS-007 | VS Code Properties | OSC 633;P | VS Code 扩展 | 不支持 | 不支持 | 获取会话属性 | 不支持 | OSC 633 未处理 |  |

---

## 12. CONEMU — ConEmu 扩展

| ID | 检查项 | 协议 / 控制序列 | 分类 | Ghostty | WezTerm | 验收标准 | Termora | Termora 说明 | 基准备注 |
|---|---|---|---|---|---|---|---|---|---|
| CONEMU-001 | Progress Reporting | OSC 9;4 | ConEmu 扩展 | 支持 | 不支持 | 显示正常、错误、暂停及不确定进度 | 支持 | 四种状态+百分比限幅，顶部进度条渲染 | WezTerm 20240203 正式版未实现该进度处理 |

---

## 13. SHELL — FinalTerm / Semantic Prompt

| ID | 检查项 | 协议 / 控制序列 | 分类 | Ghostty | WezTerm | 验收标准 | Termora | Termora 说明 | 基准备注 |
|---|---|---|---|---|---|---|---|---|---|
| SHELL-001 | Prompt Start | OSC 133;A | 增强 | <=1.0.0 | 支持 | 正确标记 Prompt 开始 | 支持 | 仅记录标记并随滚动/重排维护，无提示符跳转 UI |  |
| SHELL-002 | Prompt End | OSC 133;B | 增强 | <=1.0.0 | 支持 | 正确标记命令输入开始 | 支持 | 仅记录标记，无界面使用 |  |
| SHELL-003 | Command Output Start | OSC 133;C | 增强 | <=1.0.0 | 支持 | 正确标记命令输出开始 | 支持 | 仅记录标记，无界面使用 |  |
| SHELL-004 | Command Finished | OSC 133;D | 增强 | 支持 | 部分支持 | 正确识别命令结束及退出状态 | 支持 | 记录退出码；无界面使用 | WezTerm 正式版解析 CommandStatus，但对应状态处理器为空 |
| SHELL-005 | Semantic Prompt Click | OSC 133;A;click_events=1 | 前沿 | 支持 | 不支持 | 点击 Prompt 时报告光标操作 | 不支持 | click_events 被忽略，不报告点击 |  |
| SHELL-006 | Relative Prompt Click | OSC 133;A;click_events=2 | 前沿 | 1.4.0 | 不支持 | 相对于 Prompt 报告点击坐标 | 不支持 | click_events=2 被忽略 |  |
| SHELL-007 | Semantic Prompt Security | OSC 133 / 633 / 7 | 安全要求 | 不适用 | 不适用 | 伪造标记不得触发特权操作 | 待人工 | 综合安全验收；133 仅记录标记无特权动作，7 未使用 | 综合安全验收 |

---

## 14. UNI — Unicode 兼容性

### 14.01 编码及字符宽度

| ID | 检查项 | 协议 / 控制序列 | 分类 | Ghostty | WezTerm | 验收标准 | Termora | Termora 说明 | 基准备注 |
|---|---|---|---|---|---|---|---|---|---|
| UNI-001 | UTF-8 | UTF-8 | 基础 | <=1.0.0 | 支持 | 多字节字符及分片解码正确 | 支持 |  |  |
| UNI-002 | CJK Wide Characters | UAX #11 | 基础 | 支持 | 支持 | 中日韩宽字符占两格 | 支持 | 4DC0-4DFF(易经卦象)误判宽2,应为1 |  |
| UNI-003 | Combining Characters | Combining Marks | 基础 | 支持 | 支持 | 组合字符附着正确 | 支持 |  |  |
| UNI-004 | Zero Width Characters | ZWJ / ZWNJ | 基础 | 支持 | 支持 | 不产生错误的额外字符宽度 | 实现错误 | ZWJ接非Emoji字符(如a+ZWJ)被判2列多占1格;ZWNJ/ZWSP/WJ正常 |  |
| UNI-005 | Grapheme Clusters | UAX #29 | 增强 | 支持 | 支持 | 字素簇布局及光标定位正确 | 支持 | JDK BreakIterator分簇;输入被NFC规范化 |  |
| UNI-006 | East Asian Ambiguous Width Configuration | UAX #11 / EAW A | 增强 | 不支持 | 20220624 | 用户可切换歧义字符宽度 | 不支持 | 无EAW歧义宽度开关,Ambiguous固定按1列 | Ghostty 的字符宽度算法选择与独立 EAW 宽度开关是不同功能 |
| UNI-007 | Unicode Version Selection | Unicode Width Version | 增强 | 不支持 | 支持 | 用户可切换 Unicode 宽度版本 | 不支持 | 无Unicode宽度版本切换,取JDK内置数据 | Ghostty 使用其内置 Unicode 数据版本 |
| UNI-008 | Grapheme Clustering Mode | Mode 2027 | 前沿 | 支持 | 部分支持 | 正确启停及查询字素簇模式 | 部分支持 | 永久启用,DECRQM回3,DECRST被忽略(同WezTerm) | WezTerm 永久启用字素簇处理，忽略关闭请求 |

### 14.02 Emoji

| ID | 检查项 | 协议 / 控制序列 | 分类 | Ghostty | WezTerm | 验收标准 | Termora | Termora 说明 | 基准备注 |
|---|---|---|---|---|---|---|---|---|---|
| UNI-101 | Emoji | UTS #51 | 基础 | 支持 | 支持 | Emoji 显示及宽度正确 | 支持 |  |  |
| UNI-102 | Color Emoji | Color Fonts | 渲染特性 | 支持 | 支持 | 彩色 Emoji 正确显示 | 待人工 | 彩色渲染取决于JBR与系统彩色字体,需目视 |  |
| UNI-103 | Emoji ZWJ Sequence | U+200D | 增强 | 支持 | 支持 | 家庭、职业等组合字符正确 | 支持 |  |  |
| UNI-104 | Variation Selector | VS15 / VS16 | 增强 | 支持 | 支持 | 文本及 Emoji 表现形式正确 | 支持 |  |  |
| UNI-105 | Emoji Skin Tone | Emoji Modifier | 增强 | 支持 | 支持 | 肤色修饰符正确组合 | 支持 |  |  |
| UNI-106 | Regional Indicator | UTS #51 | 增强 | 支持 | 支持 | 国旗组合字符正确 | 支持 |  |  |
| UNI-107 | Keycap Sequence | UTS #51 | 增强 | 支持 | 支持 | 键帽组合字符正确 | 支持 |  |  |

### 14.03 字体及文本渲染

| ID | 检查项 | 协议 / 控制序列 | 分类 | Ghostty | WezTerm | 验收标准 | Termora | Termora 说明 | 基准备注 |
|---|---|---|---|---|---|---|---|---|---|
| UNI-201 | Font Fallback | Font Fallback | 渲染特性 | 支持 | 支持 | CJK、Emoji 及特殊字符缺字时回退 | 支持 | 主字体>回退字体>Monospaced三级回退 |  |
| UNI-202 | Font Ligatures | OpenType | 渲染特性 | 支持 | 支持 | 连字不破坏终端网格 | 不支持 | 逐格绘制,无OpenType连字整形 |  |
| UNI-203 | Custom Box Drawing | Unicode Box Drawing | 渲染特性 | 支持 | 支持 | 线框字符无明显间隙 | 不支持 | 无内置线框绘制,依赖字体字形 |  |
| UNI-204 | Complex Text Shaping | HarfBuzz / OpenType | 渲染特性 | 支持 | 支持 | 复杂字形正确组合 | 部分支持 | 单格内字素簇由drawString整形;跨格连写(阿拉伯文)不支持 |  |
| UNI-205 | Bidirectional Text | UAX #9 | 渲染特性 | 部分支持 | 支持 | 双向文本排列正确 | 不支持 | 无UAX#9双向重排,RTL文字按LTR逐格排列 | Ghostty 支持部分 RTL 文字字素渲染，但整体文本按 LTR 排列 |

---

## 15. UI — 客户端交互及渲染

| ID | 检查项 | 协议 / 控制序列 | 分类 | Ghostty | WezTerm | 验收标准 | Termora | Termora 说明 | 基准备注 |
|---|---|---|---|---|---|---|---|---|---|
| UI-001 | Input Method Editor | IME | 平台特性 | 支持 | 支持 | 中文输入法预编辑及提交正确 | 待人工 | 源码已实现预编辑/提交,需真机输入法验证 |  |
| UI-002 | Local Selection Override | Mouse Selection | 基础 | 支持 | 支持 | 鼠标报告开启时仍能本地选择文本 | 支持 | 鼠标上报开启时按住Shift可本地选择 |  |
| UI-003 | GPU Rendering | GPU Renderer | 渲染特性 | <=1.0.0 | 支持 | GPU 加速渲染正常工作 | 不支持 | 无自有GPU渲染器,仅Java2D;macOS关闭Metal |  |
| UI-004 | HiDPI Rendering | DPI Scaling | 渲染特性 | 支持 | 支持 | 不同 DPI 下网格及坐标正确 | 待人工 | Swing/FlatLaf缩放,需多DPI真机验证网格与坐标 |  |
| UI-005 | Scrollback Reflow | Text Reflow | 渲染特性 | 支持 | 支持 | 窗口宽度变化后正确重排文本 | 支持 |  |  |
| UI-006 | Wide Character Selection | Unicode Selection | 渲染特性 | 支持 | 支持 | 宽字符及组合字符选区正确 | 支持 |  |  |
| UI-007 | Scrollback Search | Search | 增强 | 1.3.0 | 支持 | 搜索历史输出 | 支持 | 覆盖历史与屏幕,支持忽略大小写 |  |

---

## 16. SEC — 安全性及会话隔离

本系列为当前客户端的独立安全验收项目。
Ghostty 和 WezTerm 的支持版本不作为验收依据。

| ID | 检查项 | 协议 / 控制序列 | 分类 | Ghostty | WezTerm | 验收标准 | Termora | Termora 说明 | 基准备注 |
|---|---|---|---|---|---|---|---|---|---|
| SEC-001 | Remote Window Control | CSI t | 安全要求 | 不适用 | 不适用 | 远程窗口操作遵循权限策略 | 支持 | XTWINOPS仅应答14/16/18尺寸查询,移动/缩放/标题栈一律忽略 |  |
| SEC-002 | Local File Access | Graphics / URI / File Transfer | 安全要求 | 不适用 | 不适用 | 远程程序不能任意读取本地文件 | 支持 | 无读取本地文件的协议;OSC 8仅放行http/https/mailto |  |
| SEC-003 | Response Channel Isolation | DA / CPR / OSC / DCS | 安全要求 | 不适用 | 不适用 | 回复仅发送至来源会话 | 支持 | 应答带reply标记仅写来源PTY,广播不转发 |  |
| SEC-004 | Session State Isolation | PTY / SSH Channel | 安全要求 | 不适用 | 不适用 | 不同会话之间状态隔离 | 支持 | 每会话独立终端模型,无全局协议状态 |  |
| SEC-005 | Disconnect/Reconnect | SSH Lifecycle | 安全要求 | 不适用 | 不适用 | 重连后不残留错误状态 | 支持 | 重连新建Tab与终端实例,不沿用旧状态(源码) |  |
| SEC-006 | Graphics Resource Limit | SIXEL / KITTY / ITERM | 安全要求 | 不适用 | 不适用 | 限制图像数量、尺寸及总内存 | 部分支持 | 仅限Sixel单图4096x4096/1024色,无数量与总内存上限 |  |
| SEC-007 | Compressed Data Limit | zlib / Image Decoder | 安全要求 | 不适用 | 不适用 | 防止解压炸弹及超大内存分配 | 不适用 | 无zlib/图片解码协议;Sixel RLE受4096上限 |  |
| SEC-008 | Notification Rate Limit | OSC 9 / 99 / 777 | 安全要求 | 不适用 | 不适用 | 限制远程通知频率 | 不适用 | OSC 9文本/99/777未实现不产生通知;仅OSC 9;4进度条 |  |
| SEC-009 | Dangerous URI Handling | OSC 8 / OSC 7 | 安全要求 | 不适用 | 不适用 | 禁止危险 URI 自动执行 | 支持 |  |  |
| SEC-010 | Bracketed Paste Injection | Mode 2004 | 安全要求 | 不适用 | 不适用 | 防止粘贴内容伪造结束边界 | 支持 | bracketed粘贴剔除ESC/C0/C1(依赖工作区未提交改动) |  |
| SEC-011 | Terminal Query Privacy | DECRQCRA / OSC 52 | 安全要求 | 不适用 | 不适用 | 禁止未授权读取屏幕及剪贴板 | 支持 | OSC 52读取默认拒绝,DECRQCRA未实现;写入默认允许 |  |
| SEC-012 | Parser Fuzzing | All Control Sequences | 安全要求 | 不适用 | 不适用 | 随机及非法输入不导致崩溃 | 部分支持 | 随机输入可恢复;CSI巨大计数致OOM/卡死(ICH/IL/DL/SU/SD/CBT) |  |
| SEC-013 | Untrusted Shell Metadata | OSC 133 / 633 / 1337 | 安全要求 | 不适用 | 不适用 | 伪造元数据不能触发特权操作 | 支持 | 仅更新状态;CurrentDir只驱动远端SFTP目录导航 |  |
| SEC-014 | Synchronization Timeout | Mode 2026 | 安全要求 | 不适用 | 不适用 | 异常同步请求不能永久阻塞渲染 | 支持 | 同步输出延迟重绘100ms超时强制恢复(源码,未无头验证) |  |
| SEC-015 | Clipboard Size Limit | OSC 52 / OSC 5522 | 安全要求 | 不适用 | 不适用 | 限制单次剪贴板传输大小 | 部分支持 | 仅OSC总长16MiB上限,无剪贴板专用限额;读默认拒绝 |  |
| SEC-016 | Title Query Privacy | CSI 21 t | 安全要求 | 不适用 | 不适用 | 未授权时不返回敏感标题 | 支持 | CSI 21t/20t不回复标题 |  |
| SEC-017 | File Download Path | OSC 1337 / OSC 5113 | 安全要求 | 不适用 | 不适用 | 防止路径穿越及未授权覆盖文件 | 实现错误 | OSC 1337/5113未实现;ZMODEM收文件名未净化可穿越目录/覆盖 |  |

---

## 17. APP — 实际应用兼容性

| ID | 检查项 | 测试工具 / 协议 | 分类 | Ghostty | WezTerm | 验收标准 | Termora | Termora 说明 | 基准备注 |
|---|---|---|---|---|---|---|---|---|---|
| APP-001 | Terminfo Compatibility | TERM / infocmp / tput | 应用验收 | 不适用 | 不适用 | 声明的能力与实际实现一致 | 待人工 | 声明xterm-256color但无自带terminfo,需infocmp/tput比对 |  |
| APP-002 | VT Compatibility | vttest | 应用验收 | 不适用 | 不适用 | 通过目标 VT 级别测试 | 待人工 | 需实际运行vttest |  |
| APP-003 | xterm Compatibility | esctest | 应用验收 | 不适用 | 不适用 | 通过目标 xterm 一致性测试 | 待人工 | 需实际运行esctest |  |
| APP-004 | Traditional TUI | Vim / less / htop / mc | 应用验收 | 不适用 | 不适用 | 显示、键盘及鼠标正常 | 待人工 | 需真实Vim/less/htop/mc交互验证 |  |
| APP-005 | Modern TUI | Neovim / Helix / Yazi / btop | 应用验收 | 不适用 | 不适用 | 现代色彩、输入及图形正常 | 待人工 | 需真实Neovim/Helix/Yazi/btop验证 |  |
| APP-006 | Agent CLI | Codex CLI / OpenCode | 应用验收 | 不适用 | 不适用 | 高频刷新、输入及流式输出正常 | 待人工 | 需真实Codex CLI/OpenCode;同步输出2026已支持 |  |
| APP-007 | Terminal Multiplexer | tmux / GNU screen | 应用验收 | 不适用 | 不适用 | 分别测试直连及多路复用器环境 | 待人工 | 需分别在直连与tmux/screen下实测 |  |
| APP-008 | SSH PTY Negotiation | SSH pty-req / window-change | 应用验收 | 不适用 | 不适用 | TERM、行列及尺寸变化正确传递 | 部分支持 | TERM、行列、window-change已传;像素宽高为0 |  |
| APP-009 | Kitty Graphics | kitten icat | 应用验收 | 不适用 | 不适用 | 图形显示、删除及滚动正常 | 不支持 | Kitty图形APC被静默丢弃,无应答 |  |
| APP-010 | Sixel Graphics | img2sixel | 应用验收 | 不适用 | 不适用 | Sixel 图片显示正常 | 支持 | Sixel解码/滚动/覆写/渲染有测试,DA1声明sixel |  |
| APP-011 | iTerm2 Graphics | imgcat | 应用验收 | 不适用 | 不适用 | iTerm2 图片显示正常 | 不支持 | OSC 1337 File=被忽略,仅处理CurrentDir |  |
| APP-012 | Unicode Compatibility | ucs-detect | 应用验收 | 不适用 | 不适用 | 通过字符宽度及字素簇测试 | 部分支持 | 宽度表为手写区间(4DC0误宽2,ZWJ误判);未跑ucs-detect |  |
| APP-013 | High-frequency Output | 输出压力测试 | 应用验收 | 不适用 | 不适用 | 高频输出无持续花屏及阻塞 | 支持 | 输出调度合并/背压/溢出上限有测试 |  |
| APP-014 | Window Resize | PTY Resize / SIGWINCH | 应用验收 | 不适用 | 不适用 | 连续缩放后布局及光标正确 | 支持 | 重排/宽字符整字折行/备用屏缩放有测试;SSH发window-change |  |
| APP-015 | Multiple Sessions | 多 SSH Session | 应用验收 | 不适用 | 不适用 | 多会话状态及协议响应隔离 | 支持 |  |  |
| APP-016 | Keyboard Byte Capture | Raw Mode / showkey | 应用验收 | 不适用 | 不适用 | 按键实际发送字节符合协议 | 部分支持 | xterm/modifyOtherKeys已实现;Kitty键盘仅disambiguate位 |  |
| APP-017 | Mouse Byte Capture | Raw Mode | 应用验收 | 不适用 | 不适用 | 鼠标事件字节符合协议 | 支持 | X10/1000/1002/1003/1005/1006/1015与滚轮有测试 |  |
| APP-018 | Terminal Query Response | Raw Mode / PTY | 应用验收 | 不适用 | 不适用 | 查询响应格式及数值正确 | 部分支持 | DA3误回DA1;DEC私有DSR(?6n等)无应答;其余格式正确 |  |
| APP-019 | Fragmented Input | 自定义 PTY 测试 | 应用验收 | 不适用 | 不适用 | 随机分片后终端状态一致 | 支持 |  |  |

---

## 18. 补充协议检查项

以下检查项保留在完整检查范围内。
本轮没有取得足够的版本实现证据来填写双方兼容性结论，
因此单独保留检查任务，不在上面的兼容性矩阵中填写猜测值。

| ID | 检查项 | 协议 / 控制序列 | 分类 | Ghostty | WezTerm | 验收标准 | Termora | Termora 说明 | 基准备注 |
|---|---|---|---|---|---|---|---|---|---|
| PARSE-009 | Raw 8-bit C1 | 0x80-0x9F | 历史兼容 | - | - | 检查原始 C1 与 UTF-8 C1 的区别 | 支持 | 解码后 U+0080-9F 按 C1 执行；UTF-8 下裸字节为 U+FFFD，非 UTF-8 编码才成 C1 |  |
| PARSE-010 | PM / SOS | ESC ^ / ESC X | 冷门 | - | - | 正确结束或忽略控制字符串 | 支持 |  |  |
| VT-014 | Rectangular Copy | DECCRA | 冷门 | - | - | 矩形复制正确 | 不支持 | CSI $ v 未处理，屏幕无变化 |  |
| VT-015 | Rectangular Fill | DECFRA | 冷门 | - | - | 矩形填充正确 | 不支持 | CSI $ x 未处理，屏幕无变化 |  |
| VT-016 | Rectangular Erase | DECERA | 冷门 | - | - | 矩形擦除正确 | 不支持 | CSI $ z 未处理，屏幕无变化 |  |
| VT-026 | Double Width Line | DECDWL | 历史兼容 | - | - | 双宽字符行正确渲染 | 不支持 | ESC # 6 被忽略，无双宽行 |  |
| VT-027 | Double Height Line | DECDHL | 历史兼容 | - | - | 双高字符行正确渲染 | 不支持 | ESC # 3/4 被忽略，无双高行 |  |
| VT-028 | Character Set G2/G3 | SCS / SS2 / SS3 | 历史兼容 | - | - | G2/G3 字符集调用正确 | 支持 |  |  |
| XTERM-014 | Graphics Capability Query | XTSMGRAPHICS | 冷门 | - | - | 非 Sixel 图形能力查询正确 | 支持 |  |  |
| KITTY-404 | Drag and Drop | OSC 72 | 前沿 | - | - | 文件拖放协商及事件正确 | 不支持 | OSC 72 未处理 |  |
| ITERM-006 | CurrentDir | OSC 1337;CurrentDir | iTerm2 扩展 | - | - | 正确更新当前工作目录 | 支持 | 经 Properties 解析；含反斜杠的 Windows 路径可能被转义 |  |
| CONEMU-002 | Other ConEmu Extensions | OSC 9;1-12 | ConEmu 扩展 | - | - | 分别检查非进度扩展功能 | 不支持 | 仅实现 9;4，OSC 9;1-3/5-12 被忽略 |  |
| UNI-009 | Full Grapheme Conformance | UAX #29 | 增强 | - | - | 通过指定 Unicode 版本完整分段测试 | 待人工 | 需官方GraphemeBreakTest全量;抽样规则用例已通过 |  |

---


## 19. 当前客户端检查结果定义

| 状态 | 含义 |
|---|---|
| 支持 | 功能实现并通过测试 |
| 部分支持 | 已实现部分功能，必须记录具体限制 |
| 不支持 | 尚未实现 |
| 实现错误 | 已实现但行为不符合规范 |
| 已禁用 | 已实现，但因配置或安全策略禁用 |
| 不适用 | 当前客户端无此运行环境或功能需求 |
| 空白 | 尚未执行检查 |

---

## 20. 兼容性检查规则

1. 通过源码检查和实际运行测试确定当前客户端的支持情况。
2. 解析器识别序列但不执行对应功能，记录为不支持。
3. 部分支持必须注明已实现及缺失的子功能。
4. 输入协议必须检查客户端发送的实际字节。
5. 输出协议必须检查终端网格、属性及实际渲染。
6. 查询协议必须检查回复格式、字段和值。
7. 模式协议必须检查启用、禁用、查询、重置及异常恢复。
8. 图形协议必须检查显示、滚动、覆盖、删除及资源释放。
9. Unicode 协议必须检查字素簇、光标、选区及字符宽度。
10. SSH Client 必须检查经过 SSH Channel 后的实际行为。
11. tmux 等中间层的测试结果与直连测试分别记录。
12. 安全策略主动禁止危险功能时，记录为已禁用。
13. Ghostty Desktop 和 libghostty-vt 分别评估。
14. WezTerm Stable 和 Nightly 分别评估。
15. 版本修复记录不能直接填写为首次支持版本。
16. 基础功能允许使用已确认的历史版本上界。
17. 功能已确认支持时允许直接填写支持。
18. 不根据文档缺少某项描述直接判断该功能不支持。

