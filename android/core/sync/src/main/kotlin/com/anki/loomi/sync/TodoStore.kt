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
data class TodoStore(val drafts: List<TodoItem> = emptyList(), val alarms: Map<String, TodoAlarm> = emptyMap(),
    val publishing: Set<String> = emptySet()) {
    /** 发布前在配对锁内对比完整草稿。意外中止后先重试同步，禁止同时按本机商品付款。 */
    fun publish(row: TodoItem, uid: String): TodoStore {
        require(row.revision == 0L && row in drafts && row.purchasable(uid))
        return copy(publishing = publishing + row.id)
    }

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

/** 在配对锁内核对完整本机快照，重复点击和旧预览均不能生成第二批。 */
internal fun TodoStore.purchase(products: List<TodoItem>, uid: String, order: String): TodoStore {
    val ids = products.map { it.id }.toSet()
    require(order.isNotBlank() && ids.size == products.size && products.size in 1..50 &&
        products.all { it.revision == 0L && it.purchasable(uid) && it in drafts && it.id !in publishing } &&
        products.map { it.task.shopping?.list }.distinct().size == 1)
    return copy(drafts = drafts.map { if (it.id in ids) it.copy(task = it.task.copy(done = true), order = order) else it })
}
