# Android 分层、MVI、KMP 与 Kotlin 编码细则

本细则补充 [通用架构规约](../../architecture.md) 与 [通用编码纪律](../../coding_git.md) 在 Android / Kotlin 工程中的具体落地规则。

## 1. Android 工程分层映射

新特性开发与核心业务 **必须** 严格遵循以下垂直与水平分层：

- `app/`：主入口，包含 `AndroidManifest.xml`、`Application` 初始化及多 Flavor 打包装配配置。
- `feature/`：按业务域垂直拆分功能，严格区隔 `api`（接口与契约）与 `ui`（页面与组件实现）层。
- `shared/`：跨业务基础能力，包含通用 UI 组件、UI Tokens、离线数据源与导航路由。
- `core/`：无业务强相关的基础类库、扩展函数与通用工具。
- `di/`：统一管理依赖注入与 SPI 装配。
- `router/`：跨模块路由协议、编译器及插件。

## 2. MVI 状态管理模式

新业务与重构模块 **总是** 遵循 MVI 架构：

- **基类继承**：ViewModel **必须** 继承项目统一的 MVI 基类（如 `BaseMviViewModel<S, I, E>`）。
- **状态三要素**：
  - `MviState`（状态）： **必须** 使用不可变 `data class` 或密封层级（`sealed interface` / `sealed class`）。
  - `MviIntent`（意图）：用户操作与系统事件输入， **必须** 使用 `sealed interface` / `sealed class`。
  - `MviEffect`（副作用）：一次性消费事件（如页面跳转、Toast 弹窗），通过 `Channel` / `SharedFlow` 发送。
- **UI 与 ViewModel 边界**：
  - **绝不** 将完整 ViewModel 实例传入 Compose 树。
  - **必须** 仅向下传递不可变 UI State 数据类与事件回调函数（如 `(MviIntent) -> Unit` 或具体语义动作 lambda）。
  - **必须** 抽离无状态（Stateless）UI 组件。

## 3. KMP / CMP 边界约束

针对正在进行或已采用 Kotlin Multiplatform / Compose Multiplatform 改造的跨平台模块：

- **绝不** 在 `commonMain` 中引入 `android.*` 或 `java.*` 类库。
- **必须** 保证 `commonMain` 的纯 Kotlin 跨平台兼容性，平台相关逻辑 **必须** 通过 `expect/actual` 机制或平台接口注入实现。

## 4. 序列化规范

- 新业务与重构模块 **必须** 使用 `kotlinx.serialization` 进行序列化与反序列化。
- 存量历史模块允许保留既有的 Gson/Fastjson 等序列化方式，但在跨越防腐层接口时 **必须** 转换为纯净领域模型，严禁存量序列化模型外溢到新模块。

## 5. WebView / 原生桥作用域与取消规约

H5 通过 JS Bridge 调原生后派生的一切异步工作， **必须** 挂在**桥宿主作用域**上， **禁止** 再出现「页面已销毁、协程还在跑」：

- **作用域唯一来源**：由统一的桥作用域持有器（如 `WebBridgeScopeHolder`）提供唯一 `bridgeScope`：
  - 绑定现代页面作用域时，以页面的 `lifecycleScope` 为父：页面出栈达到 `DESTROYED` 时自动取消；
  - 无现代页面作用域的宿主（池化主 Tab、legacy Activity）由 `releaseBridge()` / `destroy()` 显式取消；
  - 取消后不自动重建；池化 WebView 重新注入时再换新。
- **执行器纪律**：桥接执行器子类一律通过基类注入的 `scope` 发起协程；基类 **禁止** 自带 `MainScope`，也不允许回退到 Activity/GlobalScope。需要跨页面完成的工作（如历史预取写本地缓存） **必须** 显式使用受控全局 scope 并在注释里说明理由。
- **入口闸门**：桥接入口派发器在宿主已释放（`isReleased`）或桥作用域已取消时 **必须** 直接拒绝调用，不再派生任何请求；`releaseBridge()` **必须** 同步移除注册的 JS 接口。
- **回调式网络联动取消**：取消协程不等于中断底层 HTTP。底层请求 **必须** 携带请求 Tag（`RequestTagProvider` + `requestService.cancel(tag)`），页面作用域取消时真正中止底层请求。
- **取消的对外表现**：页面销毁导致的取消对 H5 **静默不回调**（避免向已分离的 WebView 跨代际回写）；桥方法统一使用密封结果模型（`Success` / `Failure` / `Cancelled`）表达结果，取消继续以 `CancellationException` 向上传递。

## 6. Kotlin 编码补充细则

- **作用域函数禁链式叠加**： **绝不** 在同一对象上链式调用多个作用域函数（`let` / `run` / `apply` / `also` / `with`），每条表达式限用一个，保持调用链扁平清晰。
- **可关闭资源**： **必须** 使用 `.use { ... }` 块确保所有 `Closeable` / `AutoCloseable` 资源的确定性及时释放。
- **可取消挂起函数**：`suspendCancellableCoroutine` 若包装的是可取消的原生或网络调用， **必须** 实现 `invokeOnCancellation` 真正释放底层资源，仅丢弃回调不算取消。
- **注释规范**：单行注释使用 `//`，多行文档注释使用 `/** ... */` 遵循 KDoc 规范，注明参数类型、返回类型及对应用途。
