package com.anki.loomi

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.glance.appwidget.updateAll
import com.tencent.tinker.entry.DefaultApplicationLike
import com.anki.loomi.update.*
import org.koin.core.component.KoinComponent
import coil3.SingletonImageLoader
import com.anki.loomi.designsystem.createLoomiImageLoader
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.movie.clearOldMovies
import com.anki.loomi.network.sameSocketOwner
import com.anki.loomi.sync.Sync
import com.anki.loomi.sync.DownloadFolder
import com.anki.loomi.sync.clearSessionMedia
import com.anki.loomi.sync.PrivateNotices
import com.anki.loomi.sync.Reporter
import com.anki.loomi.sync.CycleAlerts
import com.anki.loomi.sync.MediaTransfers
import com.anki.loomi.sync.SafeImages
import com.anki.loomi.sync.safely
import com.anki.loomi.webrtc.Calls
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.koin.core.component.inject
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin
import org.koin.dsl.module
import org.koin.core.module.dsl.viewModel
import java.util.ServiceLoader
import java.io.File

/** 进程作用域仅用于跨页面的会话、通话和小组件，登出立即撤销对应任务。 */
class LoomiDelegate(
    app: Application, flags: Int, verify: Boolean, elapsed: Long, millis: Long, result: Intent?,
) : DefaultApplicationLike(app, flags, verify, elapsed, millis, result), KoinComponent {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + LoomiLogger.handler)
    private val sync: Sync by inject()
    private val reporter: Reporter by inject()
    private val alerts: CycleAlerts by inject()
    private val deskWidgets: DeskWidgets by inject()
    private val chatAlerts: ChatAlerts by inject()
    private val transfers: MediaTransfers by inject()
    private val api: Api by inject()
    private val calls: Calls by inject()
    private val prefs: PreferencesStore by inject()
    private val festivals: FestivalCoordinator by inject()

    override fun onCreate(): Unit {
        super.onCreate()
        val tinker = installPatches()
        if (!tinker.isMainProcess) return
        // 进程被系统终止时没有页面销毁回调。新编辑器尚未创建，旧预览可以全部回收。
        File(application.cacheDir, "chat-preview").deleteRecursively()
        DeviceLock.install(application, scope)
        val patches = PatchBridge(application, tinker, scope)
        SingletonImageLoader.setSafe { createLoomiImageLoader(it) }
        val providers = ServiceLoader.load(KoinModuleProvider::class.java, application.classLoader)
        startKoin {
            androidContext(application)
            modules(providers.map { it.bindings } + module {
                single { UpdateClient(application, scope, Dispatchers.IO, patches) { api.sessions.first()?.accessToken } }
                single<CoroutineDispatcher> { Dispatchers.IO }
                single<CoroutineScope> { scope }
                single { ChatAlerts(application) }
                single { createDeskWidgets(application, get(), get()) }
                single { LauncherIconController(application) }
                single { FestivalCoordinator(application, get(), get(), get(), get(), scope, Dispatchers.IO) }
                // 每个登录和配对组合使用独立的助手状态。
                viewModel {
                    val transport = get<Api>()
                    val io = get<CoroutineDispatcher>()
                    LifeModel(transport.online, { id ->
                        withContext(io) {
                            require(id.matches(Regex("[a-zA-Z0-9_-]+")))
                            val file = sync.cache.download(sync.member.value, DownloadFolder.Life, id)
                            MediaUse.pin(file).use { SafeImages.album { file.inputStream() } }
                        }
                    }, transport::lifeAI)
                }
            })
        }
        scope.launch {
            combine(api.sessions, sync.member) { session, member ->
                when {
                    session == null -> "" to ""
                    member.uid == session.user.id -> session.sessionId to "${member.key}/${member.pair.status}"
                    else -> session.sessionId to ""
                }
            }.distinctUntilChanged().collect { (sid, key) -> DeviceLock.bind(sid, key) }
        }
        // 先订阅提醒，再启动同步，避免漏掉刚连上时补回的新消息。
        scope.launch {
            sync.chatNotices.collect { message ->
                safely { chatAlerts.receive(sync.member.value, message) }
            }
        }
        scope.launch {
            sync.member.map { if (it.paired) it.key else null }.distinctUntilChanged().collectLatest { owner ->
                chatAlerts.clear()
                if (owner != null) chatAlerts.observeLockScreen()
            }
        }
        scope.launch { receivePats(application, api) { sync.member.value } }
        festivals.start()
        scope.launch(Dispatchers.IO) { sync.run() }
        scope.launch(Dispatchers.IO) { transfers.run() }
        scope.launch { sync.cache.observe() }
        scope.launch(Dispatchers.IO) { deskWidgets.run() }
        scope.launch { reporter.run() }
        scope.launch(Dispatchers.IO) { alerts.run() }
        scope.launch(Dispatchers.IO) {
            application.clearOldMovies(this)
            // 仅在退出时清理已解密的临时媒体，保留隔离的加密记录。
            var previousSession: String? = null
            api.sessions.collect { session ->
                if (previousSession != null && previousSession != session?.sessionId) {
                    File(application.cacheDir, "chat-preview").deleteRecursively()
                }
                previousSession = session?.sessionId
                val exports = File(application.cacheDir, "chat-exports")
                if (session == null) {
                    application.clearSessionMedia()
                    exports.deleteRecursively()
                } else {
                    val expired = System.currentTimeMillis() - 86_400_000L
                    // 旧版匿名目录和新版分区目录均按单份导出过期，避免删除同一分区的新文件。
                    exports.walkBottomUp().filter { it.isFile && it.lastModified() < expired }.forEach { it.delete() }
                }
            }
        }
        scope.launch {
            // 账号、配对或连接代次变化都结束本次同意；资料变化不复用旧连接。
            val foreground = SleepVoiceHost(application)
            combine(api.voiceLine, sync.member, api.sessions) { line, member, session ->
                line?.takeIf { member.uid == session?.user?.id && it.belongs(member, session.sessionId) }
            }.distinctUntilChanged().collectLatest { line ->
                if (line != null) calls.sleep.listen(line, foreground) {
                    sync.focus.value.any { it.userId == line.member.uid }
                }
            }
        }
        scope.launch {
            sync.member.distinctUntilChanged(::sameSocketOwner).collectLatest { member ->
                if (member.writable) calls.receive { sync.focus.value.any { it.userId == member.uid } }
            }
        }
        scope.launch {
            combine(prefs.privacy, sync.member) { privacy, member -> member.paired && privacy.keepAlive }
                .collect { if (!it) application.stopService(Intent(application, KeepAliveService::class.java)) }
        }
        scope.launch(Dispatchers.IO) {
            combine(sync.member, sync.widgetCity, DeviceLock.state) { member, city, lock ->
                Triple(member, city, lock.widgets)
            }.distinctUntilChanged().collectLatest {
                safely { IslandWidget(false).updateAll(application); IslandWidget(true).updateAll(application) }
            }
        }
    }
}

/** 用户主动启用的跨设备消息同步。 */
class KeepAliveService : Service() {
    override fun onBind(intent: Intent): android.os.IBinder? = null
    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("sync", "消息同步", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val icon = FestivalRuntime.notificationIcon()
        val safe = Notification.Builder(this, "sync").setSmallIcon(icon)
            .setContentTitle("恋屿").setContentIntent(open).setOngoing(true).build()
        val notice = if (PrivateNotices.visible) Notification.Builder(this, "sync").setSmallIcon(icon)
            .setContentTitle("恋屿正在同步消息").setContentIntent(open).setOngoing(true)
            .setPublicVersion(safe).build() else safe
        if (Build.VERSION.SDK_INT >= 34)
            startForeground(7, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING)
        else startForeground(7, notice)
    }
}
