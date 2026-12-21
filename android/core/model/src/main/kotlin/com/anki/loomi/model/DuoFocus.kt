package com.anki.loomi.model

import androidx.compose.runtime.Immutable
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** 只有对方接受邀请后才会有共同计时，退出只影响本人。 */
@Serializable enum class DuoAction { Read, Start, Invite, Accept, Decline, Cancel, Continue, Stop, Local, Mark }
@Serializable enum class DuoMode { @SerialName("") Idle, Together, Choice, Solo }

/** key 对创建指令是配对版本，对退出和打卡则是本人的计时编号。 */
@Serializable @Immutable
data class DuoRequest(
    val couple: String, val action: DuoAction, val key: String = "",
    val minutes: Int = 0, val title: String = "", val target: String = "", val revision: Long = 0,
)

/** 邀请到期时不延后发送。 */
@Serializable @Immutable
data class FocusOffer(val sender: String, val minutes: Int, val title: String, val expires: Long)

/** 完成事实只由本人联网读取。local 只用于识别本机已确认的目标。 */
@Serializable @Immutable
data class FocusFinish(val id: String, val end: Long, val local: String = "", val marked: Boolean = false) {
    /** 以习惯的固定时区解释完成日，不用补记当天或手机时区。 */
    fun target(uid: String, habit: Habit, now: Long): FocusTarget? {
        if (habit.start.isBlank() || end > now || (habit.local && !habit.privateFor(uid))) return null
        val binding = if (habit.local) UUID.nameUUIDFromBytes("$id/${habit.id}".toByteArray()).toString() else ""
        if (local.isNotEmpty() && binding != local) return null
        val date = habit.day(Instant.ofEpochSecond(end)) ?: return null
        val today = habit.day(Instant.ofEpochSecond(now)) ?: return null
        val done = habit.marks.any { it.actor == uid && it.date == date.toString() }
        return FocusTarget(id, habit, date.toString(), binding, done, !marked && habit.canMark(uid, date, today))
    }
}

/** 服务端唯一的时间基准。对端推送的 chat.focus 不能构造完成记录。 */
@Serializable @Immutable
data class DuoState(
    val couple: String, val now: Long, val key: String, val active: List<Entry>, val mode: DuoMode,
    val mine: String, val invite: FocusOffer? = null, val finished: FocusFinish? = null,
)

/** 展示与提交绑定同一份预览。私人目标只提交与单次计时绑定的匿名编号。 */
@Immutable
data class FocusTarget(
    val timer: String, val habit: Habit, val date: String, val binding: String, val done: Boolean, val enabled: Boolean,
) {
    /** 共享习惯提交所见版本，日期、积分和参加人都由服务器决定。 */
    fun command(couple: String): DuoRequest {
        require(enabled)
        return if (habit.local) DuoRequest(couple, DuoAction.Local, timer, target = binding)
        else DuoRequest(couple, DuoAction.Mark, timer, target = habit.id, revision = habit.revision)
    }

    /** 加密归档锁内重查。即使本人从生活页补签，同日同一目标也只记一次。 */
    fun markLocal(rows: List<Habit>, uid: String, now: Long): List<Habit> {
        require(enabled && habit.privateFor(uid))
        val row = rows.single { it.id == habit.id }
        require(row.privateFor(uid) && row.rule == habit.rule)
        if (row.marks.any { it.date == date }) return rows
        val today = requireNotNull(row.day(Instant.ofEpochSecond(now)))
        val updated = row.localChange(HabitAction.Mark, LocalDate.parse(date), today, now)
        return rows.map { if (it == row) updated else it }
    }
}
