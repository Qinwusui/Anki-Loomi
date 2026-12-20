package com.anki.loomi

import android.app.Application
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.os.SystemClock
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import com.anki.loomi.model.LockArea
import com.anki.loomi.model.LockOptions
import com.anki.loomi.model.LockSession
import com.anki.loomi.sync.PrivateNotices
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** 主进程主线程持有，不引用 Activity。进程重建仅恢复开关，先锁定再启动后台工作。 */
internal object DeviceLock {
    private val mutable = MutableStateFlow(LockSession())
    val state: StateFlow<LockSession> = mutable.asStateFlow()
    private lateinit var app: Application
    private lateinit var prefs: SharedPreferences
    private lateinit var scope: CoroutineScope
    private var timeout: Job? = null
    private var owner: Pair<String, String>? = null
    @Volatile var identity: Long = 0
        private set

    /** 进程级监听覆盖系统选择器、认证界面以及退到后台时的锁屏。 */
    fun install(application: Application, process: CoroutineScope): Unit {
        app = application
        scope = process
        prefs = app.getSharedPreferences("device_lock", Context.MODE_PRIVATE)
        val options = LockOptions(prefs.getBoolean("app", false), prefs.getBoolean("ledger", false),
            prefs.getBoolean("album", false), prefs.getLong("delay", 0), prefs.getBoolean("previews", true))
        publish(LockSession(options), initial = true)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent): Unit = screenOff()
        }
        ContextCompat.registerReceiver(app, receiver, IntentFilter(Intent.ACTION_SCREEN_OFF),
            ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    /** 首次恢复登录与配对不重复要求验证。随后同一账号重新登录也作废旧授权。 */
    fun bind(session: String, member: String): Unit {
        val next = session to member
        if (next == owner) return
        PrivateNotices.bindDates(app, session, member)
        val old = owner
        // 登录先恢复、配对后恢复时只算同一次进入。已知身份转为未知时仍须立即失效。
        if (old != null && (old.first != session || old.second.isNotBlank())) {
            identity++
            publish(state.value.invalidate())
        }
        owner = next
    }

    /** 仅经系统认证成功后修改保护设置。 */
    fun configure(next: LockOptions): Unit {
        prefs.edit {
            putBoolean("app", next.app)
            putBoolean("ledger", next.ledger)
            putBoolean("album", next.album)
            putBoolean("previews", next.previews)
            putLong("delay", next.delayMs)
        }
        publish(state.value.configure(next))
    }

    /** 调用方提供发起系统验证时捕获的代次。 */
    fun grant(area: LockArea, epoch: Long): Unit = publish(state.value.grant(area, epoch))

    /** 全屏系统验证也可能停止宿主。立即收起内容，保持屏幕和身份失效的代次检查。 */
    fun suspendForPrompt(): Unit {
        timeout?.cancel()
        publish(state.value.copy(grants = emptySet(), deadline = null))
    }

    /** 仅在同一系统验证成功且宿主已返回时恢复原来拥有的范围。 */
    fun restoreAfterPrompt(before: LockSession): Unit {
        val current = state.value
        if (current.epoch == before.epoch && current.options == before.options) {
            publish(current.copy(grants = before.grants))
        }
    }

    /** 后台超时独立于 Activity 生命周期，即使未再进入应用也要隐藏正文。 */
    fun leave(): Unit {
        timeout?.cancel()
        publish(state.value.leave(SystemClock.elapsedRealtime()))
        val deadline = state.value.deadline ?: return
        timeout = scope.launch {
            delay(deadline - SystemClock.elapsedRealtime())
            publish(state.value.expire(SystemClock.elapsedRealtime()))
        }
    }

    /** 返回时再次比较单调时钟，不依赖后台定时器是否得到调度。 */
    fun resume(): Unit {
        timeout?.cancel()
        publish(state.value.resume(SystemClock.elapsedRealtime()))
    }

    /** 锁屏立即终止宽限期。 */
    fun screenOff(): Unit {
        timeout?.cancel()
        publish(state.value.invalidate())
    }

    private fun publish(next: LockSession, initial: Boolean = false): Unit {
        val old = state.value
        mutable.value = next
        if (initial || old.notifications != next.notifications) PrivateNotices.visibility(app, next.notifications)
        // Glance 休眠时 updateAll 可能延迟，先同步清空系统桌面宿主的缓存。
        if (!next.widgets && (initial || old.widgets)) {
            val manager = app.getSystemService(AppWidgetManager::class.java)
            val tap = PendingIntent.getActivity(app, 0, Intent(app, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            val view = RemoteViews(app.packageName, android.R.layout.simple_list_item_1).apply {
                setTextViewText(android.R.id.text1, "解锁恋屿")
                setOnClickPendingIntent(android.R.id.text1, tap)
            }
            for (receiver in listOf(SmallReceiver::class.java, WideReceiver::class.java, DeskReceiver::class.java)) {
                manager.updateAppWidget(ComponentName(app, receiver), view)
            }
        }
    }
}
