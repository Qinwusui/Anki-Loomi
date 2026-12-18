package com.anki.loomi.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** 邀请、改分和换班共用带版本的同意或拒绝。 */
@Serializable
enum class ChoreAction { Invite, Propose, Swap, Accept, Decline, Cancel, Done, Undo, Skip, End }

/** 当前待确认的具体条件，换班同时展示两个日期。 */
@Immutable @Serializable
data class ChoreProposal(
    val action: ChoreAction, val actor: String, val points: Int = 0, val date: String = "", val next: String = "",
)

/** 记录归属以 date 为准，at 是实际操作秒数。撤销保留原规则并追加反向流水。 */
@Immutable @Serializable
data class ChoreEntry(
    val revision: Long, val date: String, val actor: String, val action: ChoreAction, val at: Long,
    val rule: Long = 0, val points: Int = 0, val delta: Int = 0,
)

/** 本机计划 revision 为零，始终由本人负责。共享计划按首次接受日和计划时区固定轮换。 */
@Immutable @Serializable
data class Chore(
    val id: String, val owner: String, val title: String, val zone: String, val interval: Int, val start: String,
    val revision: Long = 0, val end: String = "", val points: Int = 0, val rule: Long = 0,
    val pending: ChoreProposal? = null, val swaps: List<String> = emptyList(), val entries: List<ChoreEntry> = emptyList(),
) {
    val local: Boolean get() = revision == 0L

    /** 周界由计划时区决定。 */
    fun day(now: Instant): LocalDate = now.atZone(ZoneId.of(zone)).toLocalDate()

    /** 不使用毫秒间距，夏令时或跨年也只按日历日计数。 */
    fun due(date: LocalDate): Boolean = start.isNotEmpty() && date.toString() >= start &&
        (end.isEmpty() || date.toString() <= end) && (date.toEpochDay() - LocalDate.parse(start).toEpochDay()) % interval == 0L

    /** 仅在双方同意的相邻两个日期翻转归属。 */
    fun mine(date: LocalDate, uid: String): Boolean {
        if (!due(date)) return false
        if (local) return owner == uid
        val index = (date.toEpochDay() - LocalDate.parse(start).toEpochDay()) / interval
        val ownerTurn = (index % 2 == 0L) != (date.toString() in swaps)
        return (owner == uid) == ownerTurn
    }

    /** 只展开需要查看的一周。 */
    fun week(day: LocalDate): List<LocalDate> {
        val monday = day.minusDays(day.dayOfWeek.value - 1L)
        return (0L..6L).map { monday.plusDays(it) }.filter(::due)
    }

    /** 撤销也是历史的一部分。 */
    fun last(day: LocalDate): ChoreEntry? = entries.lastOrNull { it.date == day.toString() }

    /** 仅本机状态机不具备计分、改变规则或替对方接受的能力。 */
    fun record(action: ChoreAction, date: LocalDate, today: LocalDate, at: Long = Instant.now().epochSecond): Chore {
        require(local && end.isEmpty() && date <= today)
        if (action == ChoreAction.End) return copy(end = today.toString())
        require(due(date))
        val before = last(date)?.action
        require(when (action) {
            ChoreAction.Skip -> before == null
            ChoreAction.Done -> before != ChoreAction.Done
            ChoreAction.Undo -> before == ChoreAction.Done
            ChoreAction.Invite, ChoreAction.Propose, ChoreAction.Swap, ChoreAction.Accept,
            ChoreAction.Decline, ChoreAction.Cancel, ChoreAction.End -> false
        })
        return copy(entries = entries + ChoreEntry(entries.size + 1L, date.toString(), owner, action, at))
    }

    /** 本机保存门禁，任何共享授权及积分不得写入快照。 */
    fun privateFor(uid: String): Boolean = local && owner == uid && points == 0 && rule == 0L &&
        pending == null && swaps.isEmpty() && interval in setOf(1, 7) && Todo(title).valid() && start.isNotEmpty() &&
        entries.all { it.actor == uid && it.delta == 0 && it.rule == 0L && it.points == 0 }
}

/** 同配对前台快照，离线即清除。 */
@Immutable @Serializable
data class ChoreBook(val couple: String, val items: List<Chore>)

/** 只允许提交具体意图，不上传本机记录和个人积分。 */
@Immutable @Serializable
data class ChoreChange(
    val couple: String, val id: String, val revision: Long, val action: ChoreAction, val date: String = "",
    val points: Int = 0, val title: String = "", val zone: String = "", val interval: Int = 0,
)
