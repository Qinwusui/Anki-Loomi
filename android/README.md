# 恋屿 / Loomi Android

使用 JDK 21、Android SDK 37.2 与 [Gradle Wrapper](gradle/wrapper/gradle-wrapper.properties)。[应用配置](app/build.gradle.kts) 的最低 API 是 26，目标 API 是 37。当前 Compose 和 Coil 的元数据要求编译 SDK 至少为 37.1。依赖版本统一维护在 [版本目录](gradle/libs.versions.toml)。

## 验证

在本目录依次执行以下命令。

```powershell
.\gradlew.bat testDebugUnitTest
.\gradlew.bat assembleDebug
.\gradlew.bat lintDebug
```

[设备测试](app/src/androidTest/kotlin/com/anki/loomi/EncryptedTimelineTest.kt) 在隔离的数据分区验证真实 Android Keystore、SQLCipher 密文、发件箱唯一主键和乱序游标。仅在专用测试设备上运行，避免覆盖已有安装。

## 实现约定

- [应用入口](app/src/main/kotlin/com/anki/loomi/Loomi.kt) 通过 ServiceLoader 装配 Koin。业务模块只依赖核心模块。应用进程负责接收会话事件，配对变化时取消旧连接。用户可开启跨设备消息同步的前台服务，系统仍可限制后台运行。
- [认证](core/network/src/main/kotlin/com/anki/loomi/network/Auth.kt) 在互斥区内同时轮换两个令牌。设备标识只在安装实例内稳定，登出清除本机会话与共享偏好。签名媒体也需要 Bearer，下载由客户端完成，外部播放器不持有令牌。
- [存储](core/database/src/main/kotlin/com/anki/loomi/database/Storage.kt) 采用 Room 2.8.5 的 SupportSQLiteOpenHelper 接口接入 SQLCipher。写入消息、移除待发送项、推进连续序号在同一事务内完成。服务端每次最多返回 100 条。断网时已登录会话可暂存文字消息，冷启动需联网确认配对，发送附件必须先完成上传。
- [提醒](core/sync/src/main/kotlin/com/anki/loomi/sync/Dates.kt) 采用设备本地日期。公历 2 月 29 日只在闰年提醒，农历按普通月匹配。WorkManager 定期检查，系统省电策略可能延迟通知。安全区采用周期位置采样，位置权限或最新定位不可用时不判断到达。
- [服务端接口](../server/internal/httpapi/shared.go) 没有配对变更事件、更新已有心愿或修改恋爱开始日的路由。配对状态定期拉取，恋爱开始日随首次邀请提交。心愿按同名最新记录合并。专注状态依赖实时事件，离线期间可能错过。每日问答的双方解锁由客户端控制，服务端原始响应仍含单方答案。
- [账本](feature/finance/src/main/kotlin/com/anki/loomi/finance/FinanceModel.kt) 以整数分计算。共同支出按操作人代付、双方各半估算，应收为正，应付为负，奇数分留给付款方。按币种分组，转账不计入收入和支出。

## 验收验证 Checklist

| 页面或接口 | 操作 | 预期与观测点 |
| --- | --- | --- |
| 认证及设备 | 两个测试账号注册、重置、配对，另一设备踢下线 | 验证码有冷却时间，重置后旧会话失效，收到强退事件即退出 |
| 首页及设置 | 分别授权或撤销位置、电量、勿扰，切换围栏内外 | 检查最后更新时间，权限丢失或定位模糊时不误报安全到达 |
| 私语与通话 | 断网重连、引用、撤回、录音、同看、专注后紧急呼叫 | 按客户端编号和连续序号核对去重，确认声音、画面、暂停进度与挂断释放 |
| 广场和异地 | 连续回复五层、双方答题、封存与解锁 | 层级三以后缩进封顶，仍保留父节点，未解锁内容不展示 |
| 账本 | 两端分别建账、转账、记录共同支出 | 对方个人账户只读，核对操作人、分币种月汇总和均摊估算 |
| 纪念日及小组件 | 检查春节、跨年、通知授权、4×2 与 2×2 | 对照本地日期核实提前 7、3、1 天和当天提醒，同日不重复 |
| 外观及导航 | 切预设、调滑块、重启、旋转平板、预测返回 | 外观保留，恢复默认回到樱花柔雾粉，宽屏显示主从布局 |
| 解除配对 | 发起解除、期间尝试写入、撤销或等待归档 | 24 小时内只读，撤销恢复写入，归档后不再显示原配对记录 |

排查时只记录脱敏后的异常类型、HTTP 状态、同步序号和发生时间。不要复制令牌、验证码、媒体链接或聊天正文。
