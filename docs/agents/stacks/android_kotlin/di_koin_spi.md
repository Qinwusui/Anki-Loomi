# Koin 依赖注入与 SPI 规约

本规约定义 Koin 依赖注入框架的使用标准、SPI 动态加载纪律及 ViewModel 工厂防崩溃规则。

## 1. 核心框架与 SPI 机制

- **统一框架**： **总是** 使用 Koin 作为项目的依赖注入框架。
- **SPI 动态加载**：
  - 模块级注入 **必须** 通过 SPI 机制解耦，各业务或组件模块中 **必须** 实现继承自项目统一 DI SPI 接口的装配类。
  - **必须** 在对应模块的 `resources/META-INF/services/<SPI接口全限定名>` 文件中显式注册 SPI 实现类全限定名。

## 2. 注入声明与限定符规范

- **多实例限定符**：
  - 同一接口或类型的多实例注入， **总是** 在项目统一的限定符定义文件（如 `DIQualifier.kt`）中集中声明。
  - **必须** 使用 `named("XXX")` 命名限定符，命名规范 **必须** 为“全大写下划线”或“语义清晰的统一业务标识”（例如 `named("USER_REMOTE_SERVICE")`）。
- **注入方式**：
  - **必须** 优先使用构造器注入（Constructor Injection）与 `class` 注入。
  - 注入的属性在类内部 **必须** 声明为 `private`，避免依赖泄露。
- **ViewModel 获取方式必须与构造器匹配**：
  - 由 Koin 注册的 ViewModel 一律使用 `by viewModel()`（`org.koin.androidx.viewmodel.ext.android.viewModel`）或 Compose `koinViewModel()` 获取；只要构造器带依赖参数，就 **禁止** 使用 Jetpack 默认的 `by viewModels()`（默认工厂只认无参构造器，运行期会直接抛出 `NoSuchMethodException` 崩溃）。
  - 给已有 ViewModel 的构造器新增任何依赖参数时， **必须** 同步审计所有获取处（Activity `by viewModels()` / `by viewModel()`、Fragment、Compose `koinViewModel()`、Java `ViewModelProvider`），漏改一处即启动崩溃。

## 3. 依赖环破除与解耦纪律

- **循环依赖防范**：
  - 优先从架构分层层面消除循环依赖；确实无法直接消除时，允许使用 `by inject<T>(qualifier = ...)` 懒加载委托破环。
  - 变更依赖注入声明后， **必须** 审计受影响模块的整体依赖图，杜绝产生隐式环状初始化。
- **全局访问限制**：
  - **绝不** 使用 `getKoin()` 或 `GlobalContext.get()` 在任意位置裸取依赖，保持代码可测试性与容器受控。
  - **必须** 在组件生命周期内通过规范的 `KoinComponent`、ViewModel 注入或上下文扩展注入依赖。
