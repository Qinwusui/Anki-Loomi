# Jetpack Compose UI 开发规约

本规约定义 Compose 组件设计、性能优化、状态派发、预览分级及全屏尺寸取值要求。

## 1. 基础规范与组件替代

- **统一封装组件**：项目已封装统一交互组件（如自定义开关、输入框、图片加载器等）时， **必须** 使用项目统一组件替代原生裸组件， **禁止** 在业务页面私自混用未受控原生组件。
- **图片加载与列表缓存**：
  - **总是** 使用项目统一图片加载封装构建图片请求。
  - **必须** 为带有用户标识的头像加载提供 `placeholder`，防止因网络异常或空数据导致空白闪烁。
  - 在长列表（`LazyColumn` / `LazyRow`）中 **必须** 使用 `remember(key)` 缓存图片请求对象，防止快速滑动时频繁创建对象触发 GC 与重组。
- **全局基础主题**： **必须** 采用项目统一基础主题（如 Material 3 主题封装）， **不允许** 单独实现脱离主题的无主题组件或硬编码颜色值。

## 2. 状态传递与重组优化

- **不可变性约束**：
  - **绝不** 将 ViewModel 传入 Compose 树， **必须** 拆解为只读不可变 UI State 与事件回调。
  - **总是** 使用 `kotlinx.collections.immutable` 集合（`ImmutableList`、`ImmutableSet`、`ImmutableMap`）传递列表与字典数据，或在数据结构上显式标注 `@Immutable` / `@Stable`。
- **内存与分配优化**：
  - **必须** 对重组作用域内分配的对象使用 `remember(key)`。
  - **总是** 使用 `derivedStateOf` 读取高频变化状态（如滚动偏移、列表首项索引）以计算派生值，避免高频触发全树重组。
  - **绝不** 在 `@Composable` 函数作用域内直接执行业务计算、持久化或 I/O 操作。

## 3. UI 自动化测试索引 (Test Tag)

- **查找索引**： **必须** 使用 Compose 测试语义体系，统一通过 `Modifier.testTag("xxx")` 或 `Modifier.semantics { testTag = "xxx" }` 显式声明唯一测试索引， **严禁** 使用原生 View 术语 `resourceId`。
- 关键交互节点（如输入框、发送按钮、返回键、列表项） **必须** 声明规范的 `testTag`，以便单元测试与 UI 自动化测试工具进行稳定定位。

## 4. 预览 (`@Preview`) 与参数默认值分级

- **必须添加 `@Preview` 注解**：所有可独立展示的 Compose 组件 **必须** 配置 `@Preview` 注解。
- **分级参数默认值**：
  - **展示型叶子组件**： **必须** 为展示数据提供合理默认值，或使用 `@PreviewParameter` 提供预览数据源。
  - **容器与页面级组件**： **绝不** 为核心业务回调（如 `onItemClick: (String) -> Unit`）或必填业务模型填充无意义空实现默认值，避免掩盖外部调用时遗漏必填参数的编译期检查；可通过提供专门的 Stateless Preview Wrapper 进行组合预览。

## 5. 生命周期与协程收集

- **必须** 使用 `collectAsStateWithLifecycle()` 收集 ViewModel 暴露的状态流。
- **总是** 在 `DisposableEffect(key)` 的 `onDispose` 块内释放非托管资源（如监听器、播放器、动画控制器等）。

## 6. Edge-to-Edge 全屏布局尺寸取值

- **全屏/转场几何**：全屏布局与页面转场动画的宽高 **必须** 以**容器实测尺寸**为准（使用 `Modifier.onSizeChanged` 写回状态，或使用 `LocalWindowInfo.current.containerSize` 作为首帧兜底）。
- **禁止使用 `LocalConfiguration.current.screenWidthDp / screenHeightDp` 作为全屏尺寸**：当宿主 Activity 启用 edge-to-edge（`enableEdgeToEdge()` + `setDecorFitsSystemWindows(false)`）时，该配置值对应的是已挖掉状态栏与导航条的 `mAppBounds`，会比实际窗口更矮，导致转场中的新页面底部或侧边露出下层页面，并在动画结束时产生尺寸跳变。
