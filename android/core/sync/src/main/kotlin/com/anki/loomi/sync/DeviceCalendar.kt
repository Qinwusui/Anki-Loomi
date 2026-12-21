package com.anki.loomi.sync

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.*
import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/** 两端唯一交换的字段。系统时间戳以毫秒为单位，原时区单独保留。 */
@Immutable @Serializable
data class DeviceSlot(val title: String, val start: Long, val end: Long, val zone: String) {
    /** 差异页同时展示日期、当地时间和时区。 */
    fun summary(): String {
        val source = ZoneId.of(zone)
        val begin = Instant.ofEpochMilli(start).atZone(source).toLocalDateTime()
        val finish = Instant.ofEpochMilli(end).atZone(source).toLocalDateTime()
        return "$title · $begin 至 $finish · $zone"
    }

    /** 拒绝无法精确往返的全天、长事件、夏令时歧义或亚分钟值。 */
    internal fun plan(): Plan {
        val source = ZoneId.of(zone)
        val begin = Instant.ofEpochMilli(start).atZone(source)
        val finish = Instant.ofEpochMilli(end).atZone(source)
        val day = begin.toLocalDate()
        val result = Plan(title, day.toString(), begin.toLocalTime().toString(), finish.toLocalTime().toString(), zone)
        require(result.valid() && result.occurrences(day, day, source).single().slot(title) == this)
        return result
    }
}

/** 不支持的系统事件保留行号，避免误判已删除。 */
@Immutable data class DeviceEvent(val id: Long, val tag: String?, val slot: DeviceSlot?,
    val endZone: String? = null)

/** [unsupported] 统计专用日历中无法双向表达的事件，其中重复项可能跨越任意月份。 */
@Immutable data class DevicePreview(val changes: List<DeviceChange>, val unsupported: Int)

/** 只在当前配对的加密档案保存上一次双方一致的投影。 */
@Immutable @Serializable
data class DeviceLink(val item: String, val anchor: String, val row: Long, val tag: String?, val base: DeviceSlot)

/** 随机账号名不包含用户或配对标识。先记下账号，再创建日历，支持失回执恢复。 */
@Serializable internal data class DeviceBook(
    val account: String = "loomi-" + UUID.randomUUID(),
    val calendar: Long? = null, val links: List<DeviceLink> = emptyList(),
)

/** 只有明确选择方向才执行，恢复关联不写入系统。 */
enum class DeviceDifference(val label: String) {
    Export("恋屿有更新"), Import("系统有更新"), Delete("一侧已删除"), Conflict("双方都有修改"), Recover("恢复关联")
}
enum class DeviceDirection { ToSystem, ToApp }

/** 预览本身也是提交所需的期望值。单次事项使用空锚点，因此整体改期不换身份。 */
@Immutable data class DeviceChange(
    val item: String?, val anchor: String, val token: String, val before: CalendarItem?,
    val app: DeviceSlot?, val event: DeviceEvent?, val link: DeviceLink?, val difference: DeviceDifference,
) {
    /** 对于系列只允许改期或取消一期，绝不把单期改名扩散到整个系列。 */
    internal fun importPlan(current: CalendarItem?): Plan? {
        require(current == before)
        val original = current?.plan
        val target = event?.slot?.plan()
        if (original == null) return requireNotNull(target)
        // 同一 ID 可在编辑后从循环变为单次。原系列的锚点绝不能重写现有单次安排。
        require((original.rhythm == Rhythm.Once) == anchor.isEmpty())
        if (original.rhythm == Rhythm.Once) return target?.copy(kind = original.kind)
        if (target != null) require(target.title == original.title && target.zone == original.zone)
        val day = if (target == null) DayChange(anchor) else DayChange(anchor, target.date, target.start, target.end)
        val result = original.copy(changes = original.changes.filterNot { it.anchor == anchor } + day)
        require(result.valid())
        return result
    }

    /** 系统端不支持的格式保留原状，允许用户先在系统调整。 */
    val importable: Boolean = try {
        importPlan(before)
        true
    } catch (_: IllegalArgumentException) { false }
}

/** 系统使用 UTC 瞬间，系统端的标题中不附带任何备注、提醒或关联信息。 */
private fun Occurrence.slot(title: String): DeviceSlot =
    DeviceSlot(title, start.toInstant().toEpochMilli(), end.toInstant().toEpochMilli(), start.zone.id)

/** 取已关联期次的实际时间，不能把移出所选月份误当成删除。 */
private fun Plan.linkedSlot(anchor: String): DeviceSlot? {
    if ((rhythm == Rhythm.Once) != anchor.isEmpty()) return null
    val original = anchor.ifEmpty { date }
    val day = LocalDate.parse(changes.find { it.anchor == original }?.date?.ifEmpty { return null } ?: original)
    return occurrences(day, day, ZoneId.of(zone)).find { it.anchor.toString() == original }?.slot(title)
}

/** 完整扫描仅限本账号的专用日历。双端相同的时间与标题不作为身份依据。 */
internal fun deviceChanges(
    uid: String, rows: List<PersonalPlan>, events: List<DeviceEvent>, links: List<DeviceLink>,
    date: LocalDate, zone: ZoneId,
): List<DeviceChange> {
    val first = date.withDayOfMonth(1)
    val after = first.plusMonths(1)
    val lower = first.atStartOfDay(zone).toInstant().toEpochMilli()
    val upper = after.atStartOfDay(zone).toInstant().toEpochMilli()
    fun DeviceSlot.visible(): Boolean = start < upper && end > lower
    val items = rows.associate { it.item.id to it.item }
    val slots = mutableMapOf<Pair<String, String>, DeviceSlot>()
    val byRow = events.associateBy { it.id }
    require(events.size == byRow.size)
    val tagged = events.filter { it.tag != null }.groupBy { it.tag }
    val reserved = links.mapTo(hashSetOf()) { it.row }
    val bound = links.associateBy { it.item to it.anchor }
    require(bound.size == links.size && reserved.size == links.size)
    fun CalendarItem.allowed(): Boolean = owner == uid && status in listOf(PlanStatus.Private, PlanStatus.Declined)
    for (item in items.values) {
        if (!item.allowed()) continue
        val plan = item.plan
        for (period in plan.occurrences(first, after.minusDays(1), zone)) {
            val anchor = if (plan.rhythm == Rhythm.Once) "" else period.anchor.toString()
            slots[item.id to anchor] = period.slot(plan.title).copy(zone = plan.zone)
        }
    }
    val result = mutableListOf<DeviceChange>()
    for (key in bound.keys + slots.keys) {
        val (id, anchor) = key
        val current = items[id]
        if (current != null && !current.allowed()) continue
        val link = bound[key]
        val token = UUID.nameUUIDFromBytes("$id/$anchor".toByteArray()).toString()
        // 旧日程从系统恢复成本机副本后会更换 ID。下一次重建写入的是当前 ID 对应的新标识。
        val priorTag = link?.tag
        val candidates = if (priorTag != null && priorTag != token)
            tagged[priorTag].orEmpty() + tagged[token].orEmpty()
        else tagged[token].orEmpty()
        if (candidates.size > 1) continue
        val previous = link?.let { byRow[it.row] }
        if (previous != null && (previous.tag != link.tag || candidates.any { it.id != previous.id })) continue
        // 系统重建已删除事件后可能丢回执。仅允许用本日历唯一、且未被其他关联占用的标识恢复。
        val event = previous ?: candidates.singleOrNull()
        if (previous == null && event?.id in reserved) continue
        if (event != null && event.slot == null) continue
        val app = slots[key] ?: current?.plan?.linkedSlot(anchor)
        val system = event?.slot
        val base = link?.base
        if (listOfNotNull(app, system, base).none { it.visible() }) continue
        val difference = when {
            app == system && (app != base || link == null || event?.id != link.row) -> DeviceDifference.Recover
            app == system -> continue
            app != base && system != base -> DeviceDifference.Conflict
            link != null && (app == null || system == null) -> DeviceDifference.Delete
            system == base -> DeviceDifference.Export
            else -> DeviceDifference.Import
        }
        result += DeviceChange(id, anchor, token, current, app, event, link, difference)
    }
    for (event in events) {
        if (event.id in reserved || event.tag != null || event.slot?.visible() != true) continue
        result += DeviceChange(null, "", "new-${event.id}", null, null, event, null, DeviceDifference.Import)
    }
    return result
}

/** 每次提交仅针对本人刚核对的一条差异。 */
@Immutable data class DeviceChoice(val change: DeviceChange, val direction: DeviceDirection)
