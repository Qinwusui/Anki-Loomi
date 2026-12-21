package com.anki.loomi.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** 共享邀请须由另一人接受，所有记录和投入只针对当前登录人。 */
@Serializable
enum class HabitAction { Invite, Join, Decline, Cancel, Mark, Pause, Resume, Give, Coupon, Cottage }

/** 固定时区下的三种互斥频率。分值只在接受邀请后生效。 */
@Serializable @Immutable
@OptIn(ExperimentalSerializationApi::class)
data class HabitRule(
    val title: String, val zone: String, val reward: String = "", val points: Int = 0,
    val weekly: Int = 0, val dates: List<String> = emptyList(),
    @EncodeDefault val weekdays: List<Int> = if (weekly == 0 && dates.isEmpty()) (1..7).toList() else emptyList(),
) {
    /** 按日历日期校验，不能同时选择周目标和固定日。 */
    fun valid(today: LocalDate): Boolean {
        if (title.isBlank() || title.length > 80 || reward.length > 120 || points !in 0..100 || weekly !in 0..7) return false
        if (weekly > 0) return weekdays.isEmpty() && dates.isEmpty()
        if (dates.isEmpty()) return weekdays.isNotEmpty() && weekdays.all { it in 1..7 } && weekdays.distinct() == weekdays
        if (weekdays.isNotEmpty() || dates.size > 366 || dates.distinct() != dates) return false
        return try {
            dates.all { it.length == 10 && LocalDate.parse(it).toString() == it } && dates.max() >= today.toString()
        } catch (_: DateTimeException) { false }
    }

    /** 每周目标不限制具体打卡日。 */
    fun due(day: LocalDate): Boolean = weekly > 0 || day.dayOfWeek.value in weekdays || day.toString() in dates
}

/** 暂停自当天生效，恢复当天可打卡。 */
@Serializable @Immutable
data class HabitPause(val actor: String, val from: String, val until: String = "")

/** date 是计划日，at 是实际记录时间。 */
@Serializable @Immutable
data class HabitMark(val actor: String, val date: String, val at: Long = 0, val delta: Int = 0)

/** 个人扣减与共同池入账共用一条记录。 */
@Serializable @Immutable
data class HabitGift(val id: String, val actor: String, val at: Long, val amount: Long)

/** 天数依有效计划日，周目标另算连续达标周。 */
@Immutable
data class HabitProgress(val streak: Int, val together: Int, val weekCount: Int, val weeks: Int, val total: Int)

/** 私人目标始终留在本机，接受邀请后另开独立的共享记录。 */
@Serializable @Immutable
data class Habit(
    val id: String, val owner: String, val rule: HabitRule, val start: String, val revision: Long = 0,
    val pauses: List<HabitPause> = emptyList(), val marks: List<HabitMark> = emptyList(),
) {
    val local: Boolean get() = revision == 0L

    /** 时区库落后时只读，不改用设备时区。 */
    fun day(now: Instant): LocalDate? = try { now.atZone(ZoneId.of(rule.zone)).toLocalDate() }
        catch (_: DateTimeException) { null }

    /** 只有本人且无积分的快照可写入本机。 */
    fun privateFor(uid: String): Boolean = local && owner == uid && start.isNotEmpty() && rule.points == 0 &&
        pauses.all { it.actor == uid } && marks.all { it.actor == uid && it.delta == 0 }

    /** 本人是否仍在暂停期间。 */
    fun paused(uid: String): Boolean = pauses.any { it.actor == uid && it.until.isEmpty() }

    private fun resting(uid: String, date: String): Boolean =
        pauses.any { it.actor == uid && date >= it.from && (it.until.isEmpty() || date < it.until) }

    /** 补签按原日期校验，不能重复或提前完成。 */
    fun canMark(uid: String, date: LocalDate, today: LocalDate): Boolean =
        start.isNotEmpty() && date.toString() >= start && date <= today && rule.due(date) &&
            !resting(uid, date.toString()) && marks.none { it.actor == uid && it.date == date.toString() }

    /** 私人目标没有邀请、投入或发分能力。 */
    fun localChange(action: HabitAction, date: LocalDate, today: LocalDate, at: Long = 0): Habit {
        require(local && today.toString() >= start)
        return when (action) {
            HabitAction.Mark -> {
                require(canMark(owner, date, today))
                copy(marks = marks + HabitMark(owner, date.toString(), at))
            }
            HabitAction.Pause -> {
                require(!paused(owner))
                copy(pauses = pauses + HabitPause(owner, today.toString()))
            }
            HabitAction.Resume -> {
                require(paused(owner) && pauses.last().from <= today.toString())
                copy(pauses = pauses.dropLast(1) + pauses.last().copy(until = today.toString()))
            }
            HabitAction.Join, HabitAction.Invite, HabitAction.Decline, HabitAction.Cancel, HabitAction.Give, HabitAction.Coupon, HabitAction.Cottage ->
                throw IllegalArgumentException()
        }
    }

    /** 今日和本周尚未结束，缺签先保留既往连续。任一人暂停时共同连续冻结，已签仍计入。 */
    fun progress(uid: String, today: LocalDate): HabitProgress {
        val first = LocalDate.parse(start)
        val monday = today.minusDays(today.dayOfWeek.value - 1L)
        val mine = marks.filter { it.actor == uid }.map { it.date }.toSet()
        val partner = marks.filter { it.actor != uid }.map { it.date }.toSet()
        val weekCount = mine.count { it >= monday.toString() && it <= today.toString() }
        var streak = 0
        var together = 0
        var weeks = 0
        var ownOpen = true
        var bothOpen = !local && partner.isNotEmpty()
        var weeklyOpen = rule.weekly > 0
        var count = 0
        var eligible = 0
        var day = today
        while (day >= first && (ownOpen || bothOpen || weeklyOpen)) {
            val key = day.toString()
            if (rule.due(day)) {
                val done = key in mine
                val active = done || !resting(uid, key)
                if (active) {
                    eligible++
                    if (done) count++
                    if (ownOpen && done) streak++ else if (!done && day < today) ownOpen = false
                    val shared = key in partner
                    val otherPaused = pauses.any { it.actor != uid && key >= it.from && (it.until.isEmpty() || key < it.until) }
                    if (bothOpen && done && shared) together++
                    else if (day < today && (shared || !otherPaused)) bothOpen = false
                }
            }
            if (weeklyOpen && (day.dayOfWeek.value == 1 || day == first)) {
                if (count >= rule.weekly) weeks++ else if (day < monday && eligible >= rule.weekly) weeklyOpen = false
                eligible = 0
                count = 0
            }
            day = day.minusDays(1)
        }
        return HabitProgress(streak, together, weekCount, weeks, mine.size)
    }
}

/** 只从当前登录会话读取共享积分。 */
@Serializable @Immutable
data class HabitBook(
    val couple: String, val revision: Long, val items: List<Habit>, val available: Long,
    val pool: Long, val chorePoints: Long, val habitPoints: Long, val gifts: List<HabitGift> = emptyList(),
    val coupons: CouponWallet? = null, val cottage: Cottage? = null,
)

/** 无操作者、历史或余额字段，服务端按配对事务核算。 */
@Serializable
data class HabitChange(
    val couple: String, val id: String, val revision: Long, val action: HabitAction, val date: String = "",
    val amount: Long = 0, val rule: HabitRule? = null,
    val coupon: CouponOrder? = null, val cottage: CottageOrder? = null,
)
