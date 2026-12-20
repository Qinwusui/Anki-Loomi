package com.anki.loomi.sync

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/**
 * 发送与覆盖共用一个临界区，避免工作线程在锁定之后又写入锁定前准备的正文。
 * 重建白名单字段，不复制 extras、样式、头像或大图。保留点击目标和通话挂断。
 */
object PrivateNotices {
    @Volatile
    var visible: Boolean = true
        private set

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
