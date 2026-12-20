package com.anki.loomi.sync

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.security.MessageDigest
import java.util.Base64

/**
 * 发送与覆盖共用一个临界区，避免工作线程在锁定之后又写入锁定前准备的正文。
 * 重建白名单字段，不复制 extras、样式、头像或大图。保留点击目标和通话挂断。
 */
object PrivateNotices {
    @Volatile
    var visible: Boolean = true
        private set

    /** 与应用锁共用登录和配对变化事件。旧任务不能跨过这里重新投递。 */
    private var dateOwner: Pair<String, String>? = null

    /** 系统通知标签只留不透明标识，冷启动仍可识别同一登录和配对。 */
    private fun dateTag(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray())
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }

    /** 只撤下本应用的纪念日，通话等前台服务和其他提醒不变。 */
    @Synchronized
    fun bindDates(context: Context, session: String, member: String): Unit {
        val next = session to member
        if (dateOwner == next) return
        val restoring = dateOwner == null && session.isNotEmpty() && member.isEmpty()
        dateOwner = next
        val prefix = "dates/" + dateTag(session) + "/"
        val tag = prefix + dateTag(member)
        val manager = context.getSystemService(NotificationManager::class.java)
        for (entry in manager.activeNotifications) {
            val notice = entry.notification
            if (entry.tag == tag || restoring && entry.tag?.startsWith(prefix) == true) continue
            if (notice.channelId == "dates" && notice.flags and Notification.FLAG_FOREGROUND_SERVICE == 0) {
                manager.cancel(entry.tag, entry.id)
            }
        }
    }

    /** 绑定检查、预览策略和投递不可与切号清理交错，拒绝时不写当日去重标记。 */
    @Synchronized
    fun postDate(context: Context, session: String, member: String, id: Int, notice: Notification): Boolean {
        if (session.isBlank() || member.isBlank() || dateOwner != (session to member)) return false
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED) return false
        val tag = "dates/" + dateTag(session) + "/" + dateTag(member)
        context.getSystemService(NotificationManager::class.java).notify(tag, id, project(context, notice))
        return true
    }

    /** 仅复制交互和生命周期字段。 */
    private fun project(context: Context, notice: Notification): Notification {
        if (visible) return notice
        val builder = Notification.Builder(context, notice.channelId)
            .setSmallIcon(notice.smallIcon)
            .setContentTitle("恋屿")
            .setContentIntent(notice.contentIntent)
            .setAutoCancel(notice.flags and Notification.FLAG_AUTO_CANCEL != 0)
            .setOnlyAlertOnce(true)
            .setOngoing(notice.flags and Notification.FLAG_ONGOING_EVENT != 0)
            .setTimeoutAfter(notice.timeoutAfter)
            .setVisibility(Notification.VISIBILITY_SECRET)
        return builder.build()
    }

    /** 在应用初始化、开关变化和每次重新上锁时同步覆盖已发通知。 */
    @Synchronized
    fun visibility(context: Context, show: Boolean): Unit {
        visible = show
        if (show) return
        val manager = context.getSystemService(NotificationManager::class.java)
        for (entry in manager.activeNotifications) {
            // 常驻服务自己构造安全版本，确保保留系统通话样式与挂断入口。
            val notice = entry.notification
            val ongoing = notice.flags and Notification.FLAG_FOREGROUND_SERVICE != 0
            val safe = if (ongoing) notice.publicVersion ?: continue else project(context, notice)
            safe.flags = safe.flags or Notification.FLAG_ONLY_ALERT_ONCE
            if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED) {
                if (!ongoing) manager.cancel(entry.tag, entry.id)
            } else {
                manager.notify(entry.tag, entry.id, safe)
            }
        }
    }

    /** 最后一步再检查当前策略，后台提醒也不能绕开。 */
    @Synchronized
    fun post(context: Context, id: Int, notice: Notification): Unit {
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED) return
        context.getSystemService(NotificationManager::class.java).notify(id, project(context, notice))
    }
}
