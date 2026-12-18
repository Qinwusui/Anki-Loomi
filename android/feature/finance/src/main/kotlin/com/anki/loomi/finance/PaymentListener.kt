package com.anki.loomi.finance

import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Process
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.anki.loomi.network.Api
import com.anki.loomi.sync.Sync
import java.time.ZoneId
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/** 精确查询本组件授权，Android 8.0 兼容系统授权组件列表。 */
internal fun Context.paymentGranted(): Boolean {
    val component = ComponentName(this, PaymentListener::class.java)
    return try {
        if (Build.VERSION.SDK_INT >= 27) {
            getSystemService(NotificationManager::class.java).isNotificationListenerAccessGranted(component)
        } else Settings.Secure.getString(contentResolver, "enabled_notification_listeners").orEmpty()
            .split(':').any { ComponentName.unflattenFromString(it) == component }
    } catch (_: SecurityException) {
        false
    }
}

/** 不拼接隐藏字段。折叠内容不同、分组、多消息或附带副标题时整条放弃。 */
internal fun Notification.paymentText(): PaymentText? {
    if (flags and (Notification.FLAG_GROUP_SUMMARY or Notification.FLAG_ONGOING_EVENT) != 0) return null
    val data = extras ?: return null
    if (data.containsKey(Notification.EXTRA_MESSAGES) || data.containsKey(Notification.EXTRA_TEXT_LINES) ||
        data.getCharSequence(Notification.EXTRA_SUB_TEXT) != null || data.getCharSequence(Notification.EXTRA_INFO_TEXT) != null) return null
    if (data.getCharSequence(Notification.EXTRA_TITLE_BIG) != null ||
        data.getCharSequence(Notification.EXTRA_SUMMARY_TEXT) != null) return null
    val title = data.getCharSequence(Notification.EXTRA_TITLE) ?: return null
    val text = data.getCharSequence(Notification.EXTRA_TEXT) ?: return null
    val expanded = data.getCharSequence(Notification.EXTRA_BIG_TEXT)
    if (title.length !in 1..32 || text.length !in 1..PAYMENT_LIMIT ||
        (expanded != null && (expanded.length != text.length || !expanded.toString().contentEquals(text)))) return null
    return PaymentText(title.toString(), text.toString())
}

/** 生命周期只覆盖系统连接，不读历史通知，不请求联网，不将异常或原文传递给日志。 */
class PaymentListener : NotificationListenerService(), KoinComponent {
    private val sync: Sync by inject()
    private val api: Api by inject()
    private val io: CoroutineDispatcher by inject()
    private val permits = Semaphore(8)
    private var host: CoroutineScope? = null
    @Volatile private var allowed: Pair<String, PaymentRules>? = null

    override fun onListenerConnected(): Unit {
        stopListening()
        val connection = CoroutineScope(SupervisorJob() + io + CoroutineExceptionHandler { _, _ ->
            // 畸形通知或存储不可用时丢弃事件，异常消息可能包含原文。
        })
        host = connection
        // 仅缓存允许的来源，主线程在触及 Notification 之前即可丢弃无关包。
        connection.launch {
            sync.member.map { if (it.writable) it.key else null }.distinctUntilChanged().collectLatest { key ->
                allowed = null
                if (key == null) return@collectLatest
                sync.archive().observePaymentInbox(key).distinctUntilChanged().collect { payload ->
                    val box = payload.toInbox()
                    val session = api.sessions.first()
                    ensureActive()
                    allowed = if (session != null && box.activeSession == paymentDigest(session.sessionId)) {
                        key to box.rules
                    } else null
                }
            }
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification): Unit {
        val scope = host ?: return
        val owner = sync.member.value
        val (key, rules) = allowed ?: return
        if (!owner.writable || owner.key != key || sbn.user != Process.myUserHandle() ||
            rules.sourceFor(sbn.packageName) == null || !permits.tryAcquire()) return
        scope.launch {
            sync.updateInbox(owner.key) { inbox ->
                if (inbox.activeSession.isBlank() || inbox.rules.sourceFor(sbn.packageName) == null) return@updateInbox inbox
                val auth = api.sessions.first()
                if (sync.member.value.key != owner.key || auth?.user?.id != owner.uid) return@updateInbox inbox
                val bill = inbox.recognize(sbn.packageName, paymentGranted(), paymentDigest(auth.sessionId),
                    sbn.key, sbn.postTime, ZoneId.systemDefault()) { sbn.notification.paymentText() } ?: return@updateInbox inbox
                ensureActive()
                if (auth.sessionId == api.sessions.first()?.sessionId && paymentGranted()) inbox.add(bill) else inbox
            }
        }.invokeOnCompletion { permits.release() }
    }

    override fun onListenerDisconnected(): Unit = stopListening()
    override fun onDestroy(): Unit {
        stopListening()
        super.onDestroy()
    }

    /** 注销后立即阻断新事件并取消排队中的存储任务。 */
    private fun stopListening() {
        host?.cancel()
        host = null
        allowed = null
    }
}
