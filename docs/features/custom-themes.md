# 自定义终端主题

在「设置 → 主题颜色」中可创建、重命名、删除并细粒度编辑终端配色方案，并在「设置 → 外观」的主题列表中直接选用。

## 入口与主题管理

- **管理与配色入口**：「设置 → 主题颜色」（`ThemeColorOption`，位于「外观」设置页之后）。
- **使用入口**：「设置 → 外观」主题下拉列表（`ThemeManager.themes` 将所有自定义主题列于标准主题之前，并支持配合「跟随系统」分别选作浅色或深色主题）。

系统内置 `Custom Light`（浅色）和 `Custom Dark`（深色）两套可编辑基底主题，支持以下管理操作：

| 操作 | 行为与约束 |
| --- | --- |
| 复制主题 | 基于当前选中主题复制出新主题；名称不能为空且不能与标准主题或已有自定义主题重名（忽略大小写） |
| 重命名主题 | 支持重命名自定义主题（含内置基底），自动同步更新外观设置中的 `theme`、`lightTheme` 与 `darkTheme` |
| 删除主题 | 仅非内置主题可删除；若删除当前激活主题，会自动切换回同明暗属性的内置基底并立即重载界面 |
| 恢复默认 | 二次确认后将当前选中主题的 24 项颜色恢复为对应的浅色或深色默认值 |

## 可编辑颜色与实时热重载

每个自定义主题包含以下 24 项配色（在设置页以两列网格展示并给出十六进制色值与色块预览）：

| 分组 | 包含颜色项 |
| --- | --- |
| 基础与交互（8 项） | 背景色、前景色、选中背景色、选中前景色、超链接、光标、查找背景色、查找前景色 |
| ANSI 普通色（8 项） | 普通黑色、普通红色、普通绿色、普通黄色、普通蓝色、普通洋红色、普通青色、普通白色 |
| ANSI 高亮色（8 项） | 高亮黑色、高亮红色、高亮绿色、高亮黄色、高亮蓝色、高亮洋红色、高亮青色、高亮白色 |

- **外观联动**：背景色与前景色同时映射为应用基础窗口外观属性（`DatabaseLightLaf` 的 `@background`/`@windowText` 基于 `light`，`DatabaseDarkLaf` 基于 `dark`）。
- **热重载生效**：当修改或重置当前正在使用的主题时，通过 `ThemeManager.reload()` 重新安装 Look & Feel、刷新 Swing 组件树并通知 `ThemeChangeExtension` 监听方即时生效。

## 实现与测试

| 文件 | 职责 |
| --- | --- |
| `src/main/kotlin/app/termora/terminal/color/DatabaseColorTheme.kt` | `CustomTheme` 模型、24 项颜色键映射与明暗默认色表 |
| `src/main/kotlin/app/termora/database/DatabaseManager.kt` | `DatabaseManager.Theme`（`Setting.Theme` 持久化、复制/重命名/删除/重置） |
| `src/main/kotlin/app/termora/Laf.kt` / `ThemeManager.kt` | `DatabaseLightLaf`、`DatabaseDarkLaf` 与动态主题注册/热重载 |
| `src/main/kotlin/app/termora/SettingsOptionsPane.kt` | `ThemeColorOption` 配色面板及与 `AppearanceOption` 联动刷新 |

```powershell
.\gradlew.bat :test --tests app.termora.terminal.color.DatabaseColorThemeTest
```
