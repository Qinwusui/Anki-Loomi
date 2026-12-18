package com.anki.loomi.sync

import android.content.Context
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.anki.loomi.model.*
import kotlinx.serialization.Serializable
import java.time.Instant
import java.util.concurrent.TimeUnit

/** 本机独立提醒，不随任务同步。 */
@Serializable
data class TodoAlarm(val minutes: Int, val sent: String = "")

/** 仅保留未发布的私有草稿和本人提醒，协作内容每次联网重取。 */
@Serializable
data class TodoStore(val drafts: List<TodoItem> = emptyList(), val alarms: Map<String, TodoAlarm> = emptyMap()) {
    /** 在配对锁内按实际截止瞬间去重。通知权限关闭时不写已提醒。 */
    internal fun remind(rows: List<TodoItem>, now: Instant, notify: (Int) -> Boolean): TodoStore {
        val due = rows.filter {
            val alarm = alarms[it.id] ?: return@filter false
            val end = it.task.deadline() ?: return@filter false
            !it.task.done && end.toString() != alarm.sent && now < end && now >= end.minusSeconds(alarm.minutes * 60L)
        }
        if (due.isEmpty() || !notify(due.size)) return this
        return copy(alarms = alarms + due.associate { it.id to alarms.getValue(it.id).copy(sent = it.task.deadline().toString()) })
    }

    /** 分开预约，生活日历与待办提醒互不覆盖。 */
    internal fun schedule(context: Context, rows: List<TodoItem>, now: Instant): Unit {
        val target = rows.mapNotNull {
            val alarm = alarms[it.id] ?: return@mapNotNull null
            val deadline = it.task.deadline() ?: return@mapNotNull null
            if (it.task.done || deadline.toString() == alarm.sent) return@mapNotNull null
            deadline.minusSeconds(alarm.minutes * 60L).takeIf { time -> time > now }
        }.minOrNull() ?: return
        val work = OneTimeWorkRequestBuilder<CalendarWorker>()
            .setInitialDelay(target.toEpochMilli() - now.toEpochMilli(), TimeUnit.MILLISECONDS).build()
        WorkManager.getInstance(context).enqueueUniqueWork("loomi.todos.next", ExistingWorkPolicy.REPLACE, work)
    }
}
