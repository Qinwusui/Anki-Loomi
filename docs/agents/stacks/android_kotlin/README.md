# Android / Kotlin 技术栈扩展规约

本扩展包为 [通用内核规约](../../../../AGENTS.md) 在 **Android / Kotlin / Jetpack Compose / KMP / Koin / Gradle** 项目上的具体落地细则。非 Android/Kotlin 项目接入时，可安全删除整个 `docs/agents/stacks/android_kotlin/` 目录。

> **按需读取硬约束**： **严禁** 一次性预读本目录下全部 4 份子细则；仅按下方「子细则触发路由表」读取当前任务实际触及的 1~2 份文档。

## 1. 启用核对清单

在 Android/Kotlin 项目中启用本扩展包时， **必须** 同步核对 [AGENTS.md](../../../../AGENTS.md)「项目覆写配置区」的以下配置：

- **Worktree 复制的忽略文件**：确认包含 `local.properties`（否则新 Worktree 无法识别 Android SDK Location），以及必要的签名/本地配置（如 `keystore.properties`）。
- **默认构建与 Lint 命令**：例如 `.\gradlew.bat assembleDebug`（Windows）或 `./gradlew assembleDebug`（POSIX），以及对应模块的 `lintDebug` / `testDebugUnitTest`。
- **统一日志与 UI 基础设施**：在项目中明确统一的日志门面类、Material 主题入口、图片加载封装与开关等基础封装组件名称。

## 2. 子细则触发路由表

| 触发条件（何时才读） | 精确读取目标 | 核心内容 |
| :--- | :--- | :--- |
| 新建/调整模块分层、ViewModel/MVI、KMP `commonMain`、序列化或 WebView 桥接 | [architecture_mvi_kmp.md](architecture_mvi_kmp.md) | 分层映射、MVI 三要素、KMP 边界、`kotlinx.serialization`、WebView 桥取消 |
| 编写或修改 Jetpack Compose UI 组件、列表性能、主题、`@Preview`、转场尺寸 | [ui_compose.md](ui_compose.md) | 基础组件封装、图片缓存、`Immutable`、TestTag、`@Preview`、Edge-to-Edge |
| 新增/修改 Koin 依赖注入、SPI 注册、`DIQualifier` 或 ViewModel 构造参数 | [di_koin_spi.md](di_koin_spi.md) | Koin/SPI、限定符、构造器注入、`by viewModel()` 防崩溃、破环 |
| 执行 Gradle 多变体/ABI 编译、发版 `aapt2` 校验、协程/Flow 或第四级性能实测 | [gradle_coroutines.md](gradle_coroutines.md) | 多 Flavor/ABI、发版标签校验、Kotlin 协程/Flow/Mutex、Instruments/Profiler |
