# Gradle 构建、Kotlin 协程与性能实测规约

本规约补充 [构建与测试验证规约](../../build_test.md) 在 Android / Gradle / Kotlin 协程场景下的具体执行细则。

## 1. Gradle 多变体编译与构建性能

- **单变体按需激活**：在多 Flavor / 多模块工程中，日常验证默认只激活基准渠道与单 ABI（如 `arm64`），具体参数以 [AGENTS.md](../../../../AGENTS.md)「项目覆写配置区」为准；仅在批量发版或全渠道扫描时显式开启全渠道配置。
- **未知参数快失败**：传入未知 Flavor 或非法 ABI 时 **必须** 在配置期直接失败， **禁止** 静默回退到默认渠道。
- **配置期门禁校验**：需要校验全部渠道配置或签名一致性时，优先使用轻量级配置校验任务（仅解析配置而不创建全量变体）。
- **构建时间确定性**：生成的构建时间元数据 **禁止** 在日常构建中直接取当前系统时间 `LocalDateTime.now()`——正式发版通过构建参数显式注入（如 `-PbuildTime`），日常构建回落到 Git HEAD 提交时间，确保同一提交上无改动不重复触发编译与 R8 重跑。
- **workers 并行度调优**：调整 `org.gradle.workers.max` **必须** 基于本地实测而非盲目拉满（R8 自带线程池通常已占满 CPU 核数，Gradle 侧过高并行度反而会增加线程竞争拖慢全量构建）。

## 2. Android 发版产物校验

- 结合 [构建与测试验证规约](../../build_test.md) 的跨平台 UTF-8 编码防乱码纪律：
  - 正式发版构建 **必须** 显式注入构建时间或发版追踪参数，缺失时应在配置期直接阻断打包；本地验证 Release 可显式跳过发布上传任务（`-x publish...`）。
  - **发版后必须校验包内应用标签**：执行 `aapt2 dump badging <apk>`，核对输出的 `application-label` 与项目配置中的应用名称完全一致，彻底拦截因编码错误导致桌面图标名乱码的发版事故。

## 3. Kotlin 协程与异步规约

- **协程作用域与调度器**：
  - **绝不** 使用 `GlobalScope`， **禁止** 使用 `runBlocking`（测试中请使用 `kotlinx-coroutines-test` 的 `runTest`）。
  - **必须** 注入 `CoroutineScope` 与 `CoroutineDispatcher`， **绝不** 在业务逻辑中硬编码 `Dispatchers.IO` 或 `Dispatchers.Default`。
  - **必须** 使用 `CoroutineExceptionHandler` 处理协程顶层未捕获异常。
- **异常捕获机制**：
  - **总是** 捕获具体异常（如 `IOException`）， **绝不** 捕获通用 `Exception` 却不重新抛出 `CancellationException`。
- **Flow 暴露规约**：
  - 暴露只读状态 Flow 时， **必须** 使用 `stateIn` / `shareIn` 配合 `SharingStarted.WhileSubscribed(5000)`。
  - **绝不** 在 Flow 的 `map` / `filter` 中执行副作用，副作用 **必须** 仅在 `onEach` 中处理。
- **锁与竞态条件**：
  - 如果协程中确实需要并发保护，优先通过单线程调度器或受控队列消除竞争条件，而不是直接引入锁；最后选择才是 `Mutex`，且使用 `Mutex` 时 **必须** 保证加锁顺序全链路一致。

## 4. Android 第四级性能度量实测标准

触发 [构建与测试验证规约](../../build_test.md) 第四级强制度量时，Android 项目 **必须** 使用以下工具采集同口径基线与优化后数据：

1. **冷启动**：使用 `Macrobenchmark` 跑满 10 次冷启动，输出优化前后的 50 分位（P50）与 90 分位（P90）耗时绝对值。
2. **UI 滑动重组**：使用 `LayoutInspector` 统计复杂列表滑动时 Composables 的 `Recomposed` 与 `Skipped` 绝对计数。
3. **内存安全**：使用 `Memory Profiler` 观察一次完整的页面进出，确认 Activity / Fragment 及对应 ViewModel 正常回收，无静态持有与协程泄漏。
4. **主线程流畅度**：使用 `Perfetto` 抓取 5 秒连续交互 Trace，确认不存在超过 `16.6ms` 的主线程长任务。
5. **依赖与构建耗时**：使用 Gradle `--scan` 或 `--profile` 输出构建耗时降低的绝对秒数。
