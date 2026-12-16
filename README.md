# 恋屿 / Loomi

> 专为情侣与异地恋伴侣打造的私密日常交流与陪伴全栈应用，采用微软 Fluent Design（Acrylic / Mica 毛玻璃）视觉体系，支持 Android 8–17 手机与平板。

---

## 核心功能

- **私语聊天与实时媒体**
  - 支持文本与标准 Markdown 图文混排（含全屏 Markdown 编辑与草稿自动保存）、左滑气泡快捷引用、消息撤回、已读回执、对方正在输入状态感知。
  - 支持消息任意 Emoji 毛玻璃表态（含分类精选网格 + 系统输入法自定义任意 Unicode Emoji）与 `想你了 × N` 折叠横幅。
  - 输入框下方提供与「此刻」同图标的「想你」快捷按钮；输入时收到新消息保持焦点与键盘、自动回底不打断输入；双方解锁的每日一问可带标题与双方答案引用到聊天，并可从气泡跳回原问题。
  - 甜蜜广场说说与账本流水同样支持引用到聊天：参考卡片由服务端冻结快照，可带首图/凭证缩略图、自动聚焦输入框；点击已发送的引用卡会跳回原页面定位并短暂高亮，原内容已删除时提示删除。
  - 图片与 GIF 动图发送前预览、魔数无损保留 GIF 原图与 Coil 3 动图放大预览；视频首帧缩略图与 Media3 ExoPlayer 全屏播放；失焦长按输入框弹出底部毛玻璃语音录制。
- **专注模式与实时状态守护**
  - 实时同步双方手机电量、充电状态、勿扰模式、定位与所在天气，支持低电量与安全围栏提醒；定位由服务端按坐标反查城市（和风优先、OSM 兜底）并展示中文化天气与分档距离。
  - 支持单方面开启专注模式并设置事由与时长，对方发送消息时展示专注提示并支持紧急穿透。
- **实时音视频与异地陪伴**
  - 基于 WebRTC 的高清语音与视频通话（含小窗模式）。
  - 支持 **一起听**（共享系统音频 + 可选开麦）与 **一起看**（共享手机投屏）、伴奏白噪音、每日一问（默认折叠解锁）、时间胶囊与见面日的日历选择、足迹打卡与心愿清单。
- **甜蜜广场（双人 QQ 空间）**
  - 自定义空间封面与双人签名、九宫格图文说说（支持 GIF）、月份筛选、相册与双人留言板。
  - 支持树形嵌套回复（可发 Markdown 图文与表情）与任意 Emoji 胶囊表态；说说「动态操作」菜单可「回复到聊天」。
- **双人账本与纪念日**
  - 维护个人资产与共同资产池，整数分精准记账、多币种月度汇总与共同支出均摊结算。
  - 长按任意流水可「引用到聊天」，引用卡展示类型、分类、金额、账户、日期、操作人、备注与凭证缩略图。
  - 支持公历与农历纪念日，配合 WorkManager 定期提醒与桌面小组件（4×2 / 2×2）。
- **账号安全与多设备管理**
  - 邮箱验证码注册与重置密码、双 Token 旋转与重放检测、多设备登录及内嵌 Web 管理后台远程踢出（WebSocket `session.kick`）。

---

## 技术栈与架构

### Android 客户端 (`android/`)
- **语言与 UI**：Kotlin 2.5、Jetpack Compose、Navigation 3、MVI 架构
- **视觉设计**：Microsoft Fluent Acrylic / Mica 毛玻璃体系（API 31+ 使用 `Haze` 原生 `RenderEffect` 高斯模糊；API 26–30 自动降级为高质感磨砂 + 微噪点 + 高光描边）
- **本地存储与异步**：Room 2.8.5 + SQLCipher 加密数据库、DataStore、WorkManager、Coroutines、Glance 桌面小组件
- **网络与媒体**：Ktor 3 + OkHttp 5、Coil 3（`coil-compose` / `coil-network-okhttp` / `coil-gif` / `coil-video`）、Media3 ExoPlayer、Stream WebRTC、MapLibre
- **依赖注入**：Koin 4（通过 `ServiceLoader` SPI 装配各业务模块）

### Go 服务端 (`server/`)
- **运行时与存储**：纯 Go（`CGO_ENABLED=0`）、SQLite WAL（`modernc.org/sqlite`）、进程内 TTL 缓存
- **实时与安全**：WebSocket 实时信令与增量 `last_seq` 补拉、Argon2id 密码哈希、AES-256-GCM 后台配置加密、HMAC-SHA256 签名媒体下载、内嵌 Web 管理后台

---

## 仓库目录结构

```text
.
├── android/          # Android 多模块 Gradle 工程（app + core/* + feature/*）
├── server/           # Go 服务端与内嵌 Web 管理后台
├── deploy/           # Docker Compose、Caddyfile 与热备脚本模板
├── prototype/        # 零构建 HTML 样式原型工作台与设计 Token
├── docs/             # 全栈架构设计规范与团队协作规约
└── README.md
```

---

## 本地开发与构建

### 1. Android 客户端

要求 **JDK 21** 与 **Android SDK 37.2**（最低兼容 API 26 / Android 8.0）。

```powershell
cd android
.\gradlew.bat testDebugUnitTest
.\gradlew.bat lintDebug
.\gradlew.bat assembleDebug
```

若需本地签名构建 Release（R8 混淆）包，请在 `android/` 下自行创建 `keystore.properties` 与 `.jks` 签名文件（均已在 `.gitignore` 中忽略，**切勿提交到仓库**）：

```properties
storeFile=loomi-release.jks
storePassword=<your-store-password>
keyAlias=<your-key-alias>
keyPassword=<your-key-password>
```

```powershell
.\gradlew.bat assembleRelease
```

### 2. Go 服务端

```powershell
cd server
go vet ./...
go test ./...
```

Linux x86_64 静态二进制交叉编译与部署流程请参考 [deploy/README.md](deploy/README.md)，更多架构与接口细节请参考 [docs/DESIGN_SPEC.md](docs/DESIGN_SPEC.md) 与 [android/README.md](android/README.md)。
