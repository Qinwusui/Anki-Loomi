package com.anki.loomi

import android.Manifest
import com.anki.loomi.sync.PrivateNotices
import com.anki.loomi.sync.MARKER_CHAT_TARGET
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.os.Build
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import androidx.core.content.ContextCompat
import com.anki.loomi.chat.NUDGE_SENTINEL
import com.anki.loomi.chat.summarizeQuote
import com.anki.loomi.model.Membership
import com.anki.loomi.model.Message
import com.anki.loomi.model.chatCard
import com.anki.loomi.model.BotIdentity
import androidx.core.content.edit
import kotlinx.coroutines.awaitCancellation
import com.anki.loomi.sync.ChatNotice

internal const val CHAT_TARGET = MARKER_CHAT_TARGET
internal const val CHAT_SEQ = "com.anki.loomi.CHAT_SEQ"
private const val PRIVATE_CHAT = "private-chat"
private const val NUDGE = "partner-nudge"
private const val REPORTS = "weekly-reports"
private const val REPORT_ID = 9203
private const val BOT_ID = 9204
private const val DECISION_ID = 9205
private const val CHAT_ID = 9201
private const val NUDGE_ID = 9202
private const val PULSE_MS = 220L

/** 由应用主线程统一接收消息和聊天可见性变化，跨页面、退后台后仍可工作。 */
internal class ChatAlerts(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val keyguard = context.getSystemService(KeyguardManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private data class Preview(val id: String, val seq: Long, val notification: Notification)
    private val previews = mutableMapOf<Int, Preview>()
    private var visible = false

    init {
        val chat = NotificationChannel(PRIVATE_CHAT, "私语消息", NotificationManager.IMPORTANCE_HIGH)
        val nudge = NotificationChannel(NUDGE, "想念", NotificationManager.IMPORTANCE_HIGH).apply {
            vibrationPattern = longArrayOf(0, PULSE_MS)
            enableVibration(true)
        }
        val reports = NotificationChannel(REPORTS, "恋爱周报", NotificationManager.IMPORTANCE_HIGH).apply {
            enableVibration(true)
        }
        manager.createNotificationChannels(listOf(chat, nudge, reports))
    }

    /** 页面可见不等于读到通知对应的消息，只有累计进度或撤回可以清除。 */
    fun chatVisible(active: Boolean): Unit {
        visible = active
    }

    /** 切换账号或配对时撤销先前的消息预览。 */
    fun clear(): Unit {
        previews.clear()
        manager.cancel(CHAT_ID)
        manager.cancel(NUDGE_ID)
        manager.cancel(REPORT_ID)
        manager.cancel(BOT_ID)
        manager.cancel(DECISION_ID)
    }

    /** 配对结束时停止监听。在系统允许显示敏感内容的设备上也主动隐藏已发摘要。 */
    suspend fun observeLockScreen(): Unit {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent): Unit {
                if (previews.isEmpty() || !PrivateNotices.visible) return
                val locked = intent.action == Intent.ACTION_SCREEN_OFF || keyguard.isKeyguardLocked
                updatePreviews(locked)
            }
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        try {
            awaitCancellation()
        } finally {
            context.unregisterReceiver(receiver)
        }
    }

    /** 只静默更新仍在通知栏中的提醒，避免重新弹出已被用户划掉的通知。 */
    private fun updatePreviews(locked: Boolean): Unit {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val active = manager.activeNotifications.associateBy { it.id }
        previews.keys.retainAll(active.keys)
        for ((id, preview) in previews) {
            val notice = preview.notification
            val version = if (locked) notice.publicVersion else notice
            val alreadyRedacted = active[id]?.notification?.publicVersion == null
            if (locked == alreadyRedacted) continue
            val silent = version.clone()
            silent.flags = silent.flags or Notification.FLAG_ONLY_ALERT_ONCE
            PrivateNotices.post(context, id, silent)
        }
    }

    /** 仅移除匹配当前配对与消息的通知，旧回执不能清掉后到的消息。 */
    fun receive(member: Membership, event: ChatNotice): Unit {
        if (event is ChatNotice.Incoming) return receive(member, event.message)
        previews.entries.removeAll { (slot, preview) ->
            val expired = when (event) {
                is ChatNotice.Incoming -> false
                is ChatNotice.Recall -> event.pair == member.pair.id && event.id == preview.id
                is ChatNotice.Read -> event.pair == member.pair.id && preview.seq <= event.through
            }
            if (expired) manager.cancel(slot)
            expired
        }
    }

    /** 想念已包含在聊天消息中，避免再消费同一次操作的 ldr.nudge 事件。 */
    fun receive(member: Membership, message: Message): Unit {
        if (!member.paired || message.coupleId != member.pair.id || message.senderId.isBlank() ||
            message.senderId != member.pair.partnerId || message.senderId == member.uid ||
            message.recalledAt != null || message.readAt != null) return
        val card = message.chatCard()?.takeUnless { it.kind == "reference" && it.bot != BotIdentity.Zhang }
        val weekly = card?.kind == "weekly"
        val nudge = message.contentMd == NUDGE_SENTINEL
        val locked = keyguard.isKeyguardLocked || !power.isInteractive || DeviceLock.state.value.locked
        if ((visible && !locked && !weekly) || !manager.areNotificationsEnabled() ||
            (Build.VERSION.SDK_INT >= 33 &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)) {
            if (nudge) vibrate()
            return
        }

        val id = when {
            weekly -> REPORT_ID
            card?.kind == "decision" -> DECISION_ID
            card != null -> BOT_ID
            nudge -> NUDGE_ID
            else -> CHAT_ID
        }
        val channel = when (id) {
            REPORT_ID -> REPORTS
            NUDGE_ID -> NUDGE
            else -> PRIVATE_CHAT
        }
        // 普通自动卡只合并响铃，最新未读仍会刷新通知目标。
        val prefs = context.getSharedPreferences("bot_notice", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val quiet = id == BOT_ID && now - prefs.getLong(member.key, 0L) in 0L until 600_000L
        if (id == BOT_ID && !quiet) prefs.edit { putLong(member.key, now) }
        val open = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(CHAT_TARGET, member.key)
            .putExtra(CHAT_SEQ, message.seq)
        val tap = PendingIntent.getActivity(context, id, open,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val generic = when (id) {
            REPORT_ID -> "本周恋爱周报已送达"
            DECISION_ID -> "你们有一条新的共同决定"
            BOT_ID -> "你们有一张新卡片"
            else -> "收到一条私语"
        }
        val preview = if (card != null) generic else if (nudge) "对方想你了" else summarizeQuote(message).first
        // 公开版与解锁版必须使用独立实例，避免系统复制通知时递归引用自身。
        fun builder(): Notification.Builder = Notification.Builder(context, channel)
            .setSmallIcon(FestivalRuntime.notificationIcon())
            .setOnlyAlertOnce(quiet)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setContentIntent(tap)
            .setAutoCancel(false)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(generic)
        val redacted = builder().build()
        val notice = builder().setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(redacted)
            .setContentTitle(if (id == DECISION_ID) "一起决定" else card?.bot?.display ?: member.partnerName)
            .setContentText(preview)
            .build()
        previews[id] = Preview(message.id, message.seq, notice)
        if (!quiet || manager.activeNotifications.any { it.id == id }) {
            PrivateNotices.post(context, id, if (locked) redacted else notice)
        }
    }

    /** 聊天内没有系统通知，单独触发一次遵循系统提醒策略的短振动。 */
    @Suppress("DEPRECATION")
    private fun vibrate(): Unit {
        val vibrator = context.getSystemService(Vibrator::class.java)
        if (!vibrator.hasVibrator()) return
        val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION).build()
        vibrator.vibrate(VibrationEffect.createOneShot(PULSE_MS, VibrationEffect.DEFAULT_AMPLITUDE), attributes)
    }
}
