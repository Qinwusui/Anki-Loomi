# 恋屿应用内更新

首个支持更新的完整包是 **1.1.0（构建 2）**。已安装的 1.0 没有加载器或检查入口，须先通过原分发渠道覆盖安装一次正式基准包。后续自有渠道的整包与补丁均从该入口更新。商店渠道不得直接沿用这套动态代码分发方式。

## 本地构建与签名

使用 JDK 21、Android SDK 37.2、Build Tools 36.0.0、Python 3.11 以上及项目 Gradle Wrapper。设置好 JAVA_HOME 和 ANDROID_HOME。默认构建 ARM64，Release 保留 R8 和资源压缩。所有命令在仓库根目录执行。

签名配置沿用仓库根目录或 Android 目录中的 keystore.properties，也可用 LOOMI_KEYSTORE_PROPERTIES 指向仓库外的配置文件。storeFile 的相对路径基于属性文件所在目录。要求单一 RSA 或 EC 签名者。标准调试密钥使用当前用户的 Android 调试密钥库。不要把密钥、口令、会话或令牌提交到 Git。

首次发版只生成本地归档。

```sh
python3 tools/updates/release.py full --local --notes '新增应用内更新和累积补丁'
```

[构建工具](../tools/updates/release.py) 在忽略目录 update-archive/release/2 下保存 app.apk、mapping.txt、ids.txt、metadata.json、cert.der、config.pb 和 withdrawal.pb。元数据包含提交号、随机基准标识、签名证书指纹、文件摘要和 loaderDigest。该摘要覆盖 R8 处理前的启动类、启动保护类及[实际解析到的 Tinker 加载器](../tools/updates/loader.gradle)。补丁打包时先核对这些输入，匹配后允许 R8 生成不同的映射指纹及合成类名。启动加载类始终从补丁中排除。整包、混淆映射、资源 ID 与元数据须作为一组长期保存，另做离线备份。每个正式版只生成一个基准。正式构建建议从已验证的提交执行，存在未提交改动时提交号只代表起点。

新整包先修改[构建版本](../android/app/build.gradle.kts)并更新[变更日志](../CHANGELOG.md)。每个渠道的构建号必须递增。补丁不改版本号，代码必须包含相对于原始基准的所有累积修复。

```sh
python3 tools/updates/release.py patch --base 2 --number 1 --mode silent --notes '修复日历显示'
python3 tools/updates/release.py patch --base 2 --number 2 --mode prompt --notes '包含 P1，修复聊天提醒'
```

每个补丁从原始基准生成，产物保存在对应 P 编号的子目录中。脚本复用 R8 映射和资源 ID，校验签名、版本、渠道和 Tinker ID。补丁模式 silent 等待自然重启，prompt 可稍后重启，force 在合成成功后要求重启。Tinker 不替换正在运行的代码。修改应用清单、原生库、加载器或启动保护代码须发新整包。不可逆数据库迁移也必须走整包，发布人应在审核时核对。遇到补丁不兼容应发布更高构建号的完整包。

调试渠道增加 --channel debug，使用独立包名、安装标识和签名，默认仅在设置中手动检查。调试版无 R8 映射。补丁构建不会跨渠道使用基准。

## 服务器和管理后台

1. 按[部署说明](../deploy/README.md#应用更新与第-14-版数据库)备份、升级数据库并设置两个渠道各自的签名证书 SHA-256 指纹。指纹取自对应归档的 metadata.json 中的 certificate，服务器不接收私钥。
2. 管理员进入「版本管理」，生成只允许上传草稿的令牌。在本机设置 LOOMI_UPLOAD_ORIGIN 为 HTTPS 站点根地址，令牌放在权限为 600 的 .update-token 或由本地密钥管理器注入 LOOMI_UPLOAD_TOKEN。可随时轮换或撤销。
3. 已配置凭据时，构建命令默认上传草稿。加 --local 可以只构建。上传失败可重试下方命令，也可以选择同一目录中的 APK、config.pb、withdrawal.pb 手动上传。正式整包使用 app.apk，补丁使用 patch.apk。
4. 核对渠道、版本、摘要、更新说明、补丁策略。选择账号、安装 ID 或百分比。名单和比例取并集，0% 仅名单，100% 全量。匿名检查仅按安装 ID 和比例匹配。账号匹配需要登录。安装 ID 可以在设置中复制。
5. 确认发布后观察下载、安装、合成、加载与回滚统计。统计来自客户端的尽力上报，断网、未重启和系统取消都可能造成偏差。安装分布按每个随机安装标识最后上报的运行版本统计，不代表当前在线人数。

```sh
python3 tools/updates/release.py upload --base 2
python3 tools/updates/release.py upload --base 2 --number 1
```

暂停只阻止新增分发。已缓存强更仍可下载。撤回下发预先签名的撤回记录，客户端成功检查后解除对应强更。已装整包不降级，需发布更高版本修复。已生效的撤回补丁在重启后恢复基准。撤回最新补丁不会给新设备重发更早的补丁。撤回编号永久占用，清理文件保留签名记录。常规备份包含数据库和未清理的更新包，恢复流程见部署说明。

## 客户端与协议

[Protobuf 定义](update.proto)中 Config 包含若干签名信封。每个信封对 Release 原始字节签名，客户端只信任本机安装证书。整包的 version 表示 versionCode，补丁的 version 表示适用的基准构建号。相同版本还要匹配 patchBaseId。补丁序号独立递增，P2 可以直接升级到 P5。不同构建号之间始终优先强制整包，旧版本无权覆盖较新版本。

- GET /api/config 使用 channel、installId、version、baseId 和可选 runningPatch、stagedPatch。登录凭据可选。返回二进制 application/x-protobuf。空响应不会解除已确认的强更。
- GET /api/updates/files/{sha256} 支持 Range 和 HEAD。下载链接限定同站 HTTPS 地址，禁止跳转。整包还检查包名、版本号和签名证书。
- POST /api/updates/events 只上传随机安装标识、渠道、版本、阶段和枚举原因。上传草稿的接口是 POST /api/v1/admin/updates/upload。
- 冷启动、回到前台间隔至少 30 分钟、登录和手动检查均可触发。通话期间推迟交互。已知强更断网仍拦截，首次检查失败时不新增拦截。系统保留安装确认权，取消后仍可继续。应用不阻止用户返回系统桌面。
- 非计费网络自动下载。计费网络仅小于 5 MiB 的补丁自动下载。应用进程存活时允许后台传输，系统回收进程后下次检查按摘要续传。失败最多重试两次，补丁失败后保留可用版本。
- 启动保护以加载同一补丁后进程持续运行 15 秒为稳定标志。连续两次未达到该窗口，下一次启动隔离补丁。系统过早回收进程也可能触发此保护。恢复不会清除账号或业务数据库。

## 验收验证 Checklist

请在自有测试渠道和可恢复的数据环境中验收。真机交互由使用者执行。

| 页面或接口 | 操作 | 预期与观察项 |
| --- | --- | --- |
| 管理后台 | 上传错配文件、调试签名、被撤销的令牌，再上传合法文件 | 拒绝错配，合法包仅生成草稿。上传令牌不能发布 |
| 灰度与登录 | 0% 指定一台设备，再增加账号与百分比 | 命中设备登录前可见，指定账号登录后可见，其他范围保持稳定 |
| 登录、主页、设置 | 发布更高整包，返回、点遮罩、旋转、断网重启 | 强更毛玻璃弹窗不能跳过。首次离线且无缓存时不新增强更 |
| 下载与系统安装 | 切换计费网络，中断下载、释放空间、拒绝授权、取消安装 | 进度与剩余大小正确，支持续传和重试，授权后继续，完成后保留数据 |
| 通话 | 通话时命中更新，挂断后再操作 | 不打断通话，结束后恢复更新 |
| 设置与补丁 | 基准和 P2 分别检查 P5，验证三种重启模式 | 只下载 P5，合成后根据策略重启，运行版本显示 P5 |
| 撤回与保护 | 分别撤回待安装整包、待加载补丁、已运行补丁，模拟连续两次补丁启动失败 | 只解除对应强更，补丁重启后回到基准，异常补丁停止重装 |
| 后台统计与备份 | 查看下载、合成、加载、失败、回滚和版本分布，恢复一份隔离备份 | 计数与测试事件匹配，已撤回编号不能复用，未清理文件完整 |

## 本地自动化检查

在仓库根目录使用以下命令。浏览器检查需要可解析的 Playwright 及已安装的 Chromium，测试只使用模拟接口。

```sh
python3 -m unittest discover -s tools/updates
python3 -m unittest discover -s deploy/frp -p test_backup.py
node --test server/internal/webadmin/updates.test.cjs
bash android/gradlew -p tools/updates/patcher test
(cd server && go test ./... && go vet ./... && go test -race ./...)
(cd android && bash gradlew testDebugUnitTest :app:lintDebug :feature:settings:lintDebug)
```

Linux ARM64 可通过[测试初始化脚本](../tools/updates/arm64-tests.gradle)使用带有原生 ARM64 运行库的 Robolectric 4.18.1。若 Linux 容器继承的系统国际化目录不包含 ICU 75，可将 [Unicode ICU 75.1 小端数据包](https://github.com/unicode-org/icu/releases/tag/release-75-1)中的 icudt75l.dat 解压到本地临时目录，使用环境变量仅向测试进程提供该文件。无需改动系统文件。

```sh
export LOOMI_TEST_I18N_ROOT="$PWD/temp/i18n"
# 对应文件为 $LOOMI_TEST_I18N_ROOT/etc/icu/icudt75l.dat
(cd android && bash gradlew -I ../tools/updates/arm64-tests.gradle testDebugUnitTest)
```

### 首个基准包的验证记录

2026-12-17 在 Linux ARM64 容器中基于提交 4287b24 及本次工作区改动验证。使用 JDK 21、SDK 37.2、AGP 9.5.3、R8 9.5.29 与 Tinker 1.9.15.5。未访问生产数据，未进行真机交互。

- 1.1.0（2）正式 APK 为 33,158,428 字节，仅含 arm64-v8a。签名证书与 1.0 一致。通过本地临时数据库验证上传、发布、下载和签名撤回。
- 在隔离源代码副本中只修改一条界面文案，使用基准的 R8 映射和资源 ID 生成 P5。全部 4,051 条资源 ID 一致。模拟 P2 客户端直接获取 P5，并核对撤回。对补丁内各项核验基准签名后，使用 Tinker DexPatchApplier 离线还原 9,679,256 字节的 DEX，校验 Tinker 预期摘要、修改后的文案及加载类排除情况。此样例不分发。
- 251 项 Android 单测、7 项补丁生成器测试、4 项发布工具测试、6 项后台浏览器测试、3 项备份脚本测试通过。应用和设置模块 Lint 零错误。Go 全量测试、vet 和增量 lint 通过。Go 竞态检测器要求 48 位虚拟地址，本机提供 39 位，竞态验证尚未完成。
- 本机临时 SQLite 库，GOMAXPROCS=2，每组先预热 20 次再采样 200 次。空发布库查询 P50 为 0.63 ms，P90 为 1.13 ms。同一基准含 100 个全量发布的累积补丁，每个信封 1,700 字节，仅返回最新项，P50 为 2.33 ms，P90 为 4.48 ms。统计范围仅含服务端配置查询和响应组装，未测量网络、真机冷启动或实际重启加载。

## 1.1.2 P1 离线验证

2026-12-19，C03 聊天组合搜索。基准为 1.1.2（4）ARM64 正式包，补丁对应提交 `49eaf27`，采用可稍后重启的提示模式。签名补丁共 4,396,667 字节，SHA-256 为 `332d0f0cf496d48bf50a02bbd7c3d36653c3f6e6b7ef94a949a7db6c6078d4b7`。

- 首次候选有 24 个在基准中被优化掉的调用类重新出现，产生 55 处跨包访问问题，已隔离且未分发。[构建工具](../tools/updates/release.py)按基准映射的 SHA-256 匹配[补充映射](../tools/updates/patch-mappings/63407cf0dbd4dd6c20b60c85b1bd1df918d85c2ab880500c9da57b7bc6979b08.map)，仅追加缺失类名。后续补丁需重新检查实际 DEX，不能假设这 24 条覆盖所有新变更。
- 发布工具 6 项测试通过。9 个有效载荷条目签名与原包证书一致。原始加载器保留，Tinker 测试 DEX 与工具内置文件逐字节一致。还原两份业务 DEX 后，15,050 个类及成员签名与新版完整包一致，224,907 处跨包引用中未检出非公开类型或直接成员的违规访问。
- 清单、原生库、4,118 项资源 ID 一致。1,111 份资源中仅两份运行优化配置变化。本地临时数据库使用真实签名文件验证草稿不可见、渠道与基准匹配、分段下载及撤回。
- 2026-12-19 03:43（台北时间）确认正式渠道发布记录 3 为已发布，比例 100%。公网请求命中匹配的 1.1.2 基准，签名配置与归档一致。错误基准、1.1.1 和调试渠道均未收到 P1。补丁下载逐字节一致，断点续传返回 206，健康检查返回 200。当时线上最新完整包仍为 1.1.1。
- 真机由使用者检查更新，重启确认 P1 生效，再进入「聊天 → 更多 → 搜索消息」，核对组合筛选与原消息定位。真机加载、冷启动和回滚待验收。
