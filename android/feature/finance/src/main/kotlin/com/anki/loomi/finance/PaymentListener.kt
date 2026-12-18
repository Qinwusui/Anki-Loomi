package com.anki.loomi.finance

import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent as SystemIntent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.provider.Settings
import android.provider.Telephony
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.anki.loomi.network.Api
import com.anki.loomi.sync.Sync
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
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

/** 只查询选中的包。默认处理器会变化，已停用的短信接收器也不能成为绕过入口。 */
internal fun Context.bankAllowed(rules: PaymentRules): Boolean {
    if (PaymentSource.Custom !in rules.enabled) return true
    val pkg = rules.customPackage
    if (rules.sourceFor(pkg) != PaymentSource.Custom) return false
    return try {
        if (pkg == Telephony.Sms.getDefaultSmsPackage(this)) return false
        val delivery = SystemIntent(Telephony.Sms.Intents.SMS_DELIVER_ACTION).setPackage(pkg)
        val flags = PackageManager.MATCH_DISABLED_COMPONENTS or PackageManager.MATCH_DISABLED_UNTIL_USED_COMPONENTS or
            PackageManager.MATCH_DIRECT_BOOT_AWARE or PackageManager.MATCH_DIRECT_BOOT_UNAWARE
        packageManager.queryBroadcastReceivers(delivery, flags).isEmpty()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: RuntimeException) {
        // 系统拒绝查询或包管理服务异常时，不允许将此包作为银行处理。
        false
    }
}

/** 先核验支付标题再访问正文，不拼接分组、折叠内容或带有其他字段的通知。 */
internal fun Notification.paymentText(source: PaymentSource): PaymentText? {
    if (flags and (Notification.FLAG_GROUP_SUMMARY or Notification.FLAG_ONGOING_EVENT) != 0) return null
    val data = extras ?: return null
    val title = data.getCharSequence(Notification.EXTRA_TITLE) ?: return null
    if (title.length !in 1..32 || !source.accepts(title.toString())) return null
    if (data.containsKey(Notification.EXTRA_MESSAGES) || data.containsKey(Notification.EXTRA_TEXT_LINES) ||
        data.getCharSequence(Notification.EXTRA_SUB_TEXT) != null || data.getCharSequence(Notification.EXTRA_INFO_TEXT) != null) return null
    if (data.getCharSequence(Notification.EXTRA_TITLE_BIG) != null ||
        data.getCharSequence(Notification.EXTRA_SUMMARY_TEXT) != null) return null
    val text = data.getCharSequence(Notification.EXTRA_TEXT) ?: return null
    val expanded = data.getCharSequence(Notification.EXTRA_BIG_TEXT)
    if (text.length !in 1..PAYMENT_LIMIT ||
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
                    allowed = if (session != null && box.activeSession == paymentConsent.proof(session.sessionId)) {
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
                val proof = paymentConsent.proof(auth.sessionId)
                val bill = inbox.recognize(sbn.packageName, paymentGranted(), proof,
                    sbn.key, sbn.postTime, ZoneId.systemDefault()) { source ->
                    if (source == PaymentSource.Custom && !bankAllowed(inbox.rules)) null
                    else sbn.notification.paymentText(source)
                } ?: return@updateInbox inbox
                ensureActive()
                if (auth.sessionId == api.sessions.first()?.sessionId && paymentGranted() &&
                    paymentConsent.proof(auth.sessionId) == proof) inbox.add(bill) else inbox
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
        if (host != null) paymentConsent.disconnect()
        host?.cancel()
        host = null
        allowed = null
    }
}
