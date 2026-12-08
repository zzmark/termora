# 自定义插件目录

本分支已移除上游 `plugins/LICENSE`（仅限公开查看、禁止修改与再分发）及其约束的 14 个内置插件源码，保留 [`common.gradle.kts`](common.gradle.kts) 与空白 [`THIRDPARTY`](THIRDPARTY) 供后续自研插件复用。

## 接入方式

1. 在 `plugins/<name>/` 下新建自研插件的 Gradle 子模块（包名建议采用 `app.termora.plugins.<name>`），在插件 `build.gradle.kts` 中引入 `apply(from = "../common.gradle.kts")` 即可自动将 JAR 与依赖输出到根项目 `build/plugins/<name>/`。
2. 如插件引入了额外第三方依赖，将许可声明登记到 [`plugins/THIRDPARTY`](THIRDPARTY)（构建时会自动打入插件 JAR 的 `META-INF/THIRDPARTY`）。
3. 在根目录 [`settings.gradle.kts`](../settings.gradle.kts) 中加入 `include("plugins:<name>")`：
   - 本地开发运行 `./gradlew :run` 时，主程序会通过 `-DTERMORA_PLUGIN_DIRECTORY` 自动从 `build/plugins` 加载。
   - 执行 `:jpackage` 打包时，当 `build/plugins` 目录存在且非空时，会自动通过 `--app-content` 一并打入发行包。
