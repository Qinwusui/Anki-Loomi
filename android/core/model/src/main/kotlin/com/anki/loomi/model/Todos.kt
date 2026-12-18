package com.anki.loomi.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/** 子任务状态随同一版本保存。 */
@Immutable @Serializable
data class TodoStep(val title: String, val done: Boolean = false)

/** 空日期代表无期限。每月按原日号 [anchor] 计算，避免二月后逐月偏移。 */
@Immutable @Serializable
data class Todo(
    val title: String, val steps: List<TodoStep> = emptyList(),
    val date: String = "", val time: String = "", val zone: String = "",
    val repeat: Rhythm = Rhythm.Once, val anchor: Int = 0, val done: Boolean = false,
    val shopping: Product? = null,
) {
    /** 与自建日程复用相同的日期、时区与标题边界。 */
    fun valid(): Boolean {
        fun label(s: String): Boolean = s.isNotBlank() && s == s.trim() && s.length <= 80 && s.none(Char::isISOControl)
        if (!label(title) || steps.size > 50 || steps.any { !label(it.title) }) return false
        if (shopping != null && (!shopping.valid() || date.isNotEmpty() || steps.isNotEmpty())) return false
        if (date.isEmpty()) return time.isEmpty() && zone.isEmpty() && repeat == Rhythm.Once && anchor == 0
        return repeat != Rhythm.Rotation && (anchor == 0 || (repeat == Rhythm.Monthly && anchor in 1..31)) &&
            Plan(title, date, time, time, zone).valid()
    }

    /** 截止以来源时区的本地时刻为准。 */
    fun deadline(): Instant? = if (date.isEmpty()) null else
        LocalDate.parse(date).atTime(LocalTime.parse(time)).atZone(ZoneId.of(zone)).toInstant()

    /** 完成重复事项只推进一期，最后一个可表示日期结束系列。 */
    fun complete(): Todo {
        if (done || repeat == Rhythm.Once) return copy(done = !done)
        val day = LocalDate.parse(date)
        val base = if (repeat == Rhythm.Monthly) anchor.takeIf { it > 0 } ?: day.dayOfMonth else 0
        val next = when (repeat) {
            Rhythm.Weekly -> day.plusWeeks(1)
            Rhythm.Weekdays -> generateSequence(day.plusDays(1)) { it.plusDays(1) }.first { it.dayOfWeek.value <= 5 }
            Rhythm.Monthly -> day.plusMonths(1).let { it.withDayOfMonth(minOf(base, it.lengthOfMonth())) }
            Rhythm.Once, Rhythm.Rotation -> error("无效重复规则")
        }
        if (next.year > 9999) return copy(done = true)
        return copy(date = next.toString(), anchor = base, steps = steps.map { it.copy(done = false) })
    }
}

/** 零版本为仅本机草稿。请求人和认领人只能由服务端写入。 */
@Immutable @Serializable
data class TodoItem(
    val id: String, val owner: String, val revision: Long, val task: Todo,
    val requestedBy: String = "", val assignee: String = "",
    val order: String = "", val transactions: List<String> = emptyList(),
) {
    /** 未接受的指派和对方负责的事项不进入我的安排。 */
    fun personal(uid: String): Boolean = assignee == uid || (assignee.isEmpty() &&
        (requestedBy == uid || (requestedBy.isEmpty() && owner == uid)))
}

/** 同一配对的完整可见清单。 */
@Immutable @Serializable
data class TodoBook(val couple: String, val items: List<TodoItem>,
    val shopping: Boolean = false, val posted: List<Transaction> = emptyList(),
    val recoverable: Boolean = false, val resolved: String = "", val committed: Boolean = false,
    val receipt: List<String> = emptyList())

/** 取回指派与放弃认领分别授权。 */
@Serializable enum class TodoAction { Save, Claim, Release, Assign, Cancel, Accept, Decline, Delete, ResolveCheckout }

/** 写入必须携带用户预览的版本。 */
@Immutable @Serializable
data class TodoChange(val couple: String, val id: String, val revision: Long, val action: TodoAction, val task: Todo? = null)
