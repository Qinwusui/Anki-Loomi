# 恋屿 / Loomi

> 专为情侣与异地恋伴侣打造的私密日常交流与陪伴全栈应用，采用微软 Fluent Design（Acrylic / Mica 毛玻璃）视觉体系，支持 Android 8–17 手机与平板。

---

## 核心功能

- **我的与个人日历**
  - 注册和旧账号首次补选都须明确选择男生或女生，再确认保存。选择后锁定，找回密码不改变性别。未配对也能从配对页打开「我的」。原个人头像和设置入口移至手机与平板主导航末项「我的」。
  - 女生在「我的」首屏可以一键记录今天开始或结束。补录时先在月历选择开始日，再在编辑面板选择结束日。日常记录优先展示经量、疼痛和点滴出血，展开后可选填症状、心情、生活影响和备注。保存按钮固定在底部。点击下划线术语查看解释。
  - 个人日历按本人账号在服务端加密保存。「日历共享」默认关闭。可分别选择实际经期、下次月经预测、排卵期估算、易孕期估算和上述七项每日记录。共享按当前配对生效，伴侣只能查看。首次分享备注或扩大其可见范围需单独确认，包含该范围内的历史及后续备注。
  - 「从今天起」固定为授权当天。「最近 3 个月」「最近 6 个月」按授权时的时区偏移逐日滚动，遇到短月取月末。也可选择全部历史或自选起始日。跨界记录仅展示范围内日期。推算参考本人完整记录，只提供勾选的结果。每日记录会带上对应日期，实际日期也可能让伴侣自行推测周期。
  - 保存前可预览伴侣视角。停止共享或进入解绑冷静期后服务端不再提供内容，取消解绑也不会恢复授权。已被对方看到或自行保存的信息无法收回。删除记录后，早期备份中可能仍有加密副本。
  - 提醒默认关闭，可在本机选择提前 1～3 天。系统按联网后台任务定期检查，省电策略、断网和通知权限可能导致延迟或错过提醒。

### 日期推算的依据与局限

月经周期按相邻两次来潮首日相差的天数计算，经期时长包括首尾两天。记录至少 4 次连续首日后，使用最近 3～6 个间隔的最小值和最大值推算下次开始范围。日期记录无法识别漏记。超出预计日期、间隔波动超过 7 天或有间隔在 21～35 天以外时，不再显示排卵和易孕估算。上述样本数和阈值是应用的保守规则，不是临床诊断标准。

预计排卵范围从下次最早开始前 16 天到最晚开始前 10 天，可能易孕范围在此基础上向前扩 5 天、向后扩 1 天。这个范围覆盖多种可能日期，不代表会连续排卵或每天受孕概率相同。可随时暂停推算。**仅凭日期无法确认排卵，不能用于避孕或疾病诊断。**

参考 [美国女性健康办公室的月经周期说明](https://womenshealth.gov/menstrual-cycle/your-menstrual-cycle)、[NHS 的周期与生育力说明](https://www.nhs.uk/conditions/periods/fertility-in-the-menstrual-cycle/)、[ASRM 的易孕窗口说明](https://www.asrm.org/practice-guidance/practice-committee-documents/optimizing-natural-fertility-a-committee-opinion-2021/) 和 [ACOG 的生育力认知说明](https://www.acog.org/womens-health/faqs/fertility-awareness-based-methods-of-family-planning)。

### 共同生活

- **私语聊天与实时媒体**
  - 支持文本与标准 Markdown 图文混排（含全屏 Markdown 编辑与草稿自动保存）、左滑气泡快捷引用、消息撤回、已读回执、对方正在输入状态感知。
  - 支持消息任意 Emoji 毛玻璃表态（含分类精选网格 + 系统输入法自定义任意 Unicode Emoji）与 `想你了 × N` 折叠横幅。
  - 输入框下方提供与「此刻」同图标的「想你」快捷按钮；输入时收到新消息保持焦点与键盘、自动回底不打断输入；双方解锁的每日一问可带标题与双方答案引用到聊天，并可从气泡跳回原问题。
  - 甜蜜广场说说与账本流水同样支持引用到聊天：参考卡片由服务端冻结快照，可带首图/凭证缩略图、自动聚焦输入框；点击已发送的引用卡会跳回原页面定位并短暂高亮，原内容已删除时提示删除。
  - 图片与 GIF 动图发送前预览、魔数无损保留 GIF 原图与 Coil 3 动图放大预览；视频首帧缩略图与 Media3 ExoPlayer 全屏播放；失焦长按输入框弹出底部毛玻璃语音录制。
- **专注模式与实时状态守护**
  - 「此刻」里的「两人位置」支持全屏地图、双方头像、精度圈、距离、采样时间和手动刷新。共同足迹独立保存手动打卡点。
  - 在「设置 → 隐私权限 → 位置共享」选择关闭、仅城市或精确位置。升级后需重新授权。仅城市在手机端将经纬度取到一位小数，用于反查城市，伴侣收不到坐标。精确位置会将坐标发给伴侣。天气另行开启。
  - 双方都在前台且有人查看地图时，精确共享按移动约 15 秒、静止约 60 秒的节奏尝试更新。先使用近期位置和网络，精度不足时短时尝试 GPS。省电模式或电量不超过 20% 时暂停自动 GPS，手动定位仍可用。退到后台停止主动定位，普通状态和撤回重试不受影响。
  - 样本满 2 分钟标为过时，满 15 分钟隐藏。关闭后本机停发，服务端确认后全设备撤回，断网时提示待同步。解除冷静期后须重新授权。围栏按前台采样和精度判断，离线或后台期间可能漏掉进出事件。
  - 电量、充电状态和勿扰模式单独同步，低电量提醒沿用原设置。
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
