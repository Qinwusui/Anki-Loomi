package com.anki.loomi

import androidx.compose.runtime.Immutable
import com.anki.loomi.database.TimelineDao
import com.anki.loomi.model.*
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** 与服务端相同，始终以北京时间的月日比较，不对闰日做年份平移。 */
internal val dayZone: ZoneOffset = ZoneOffset.ofHours(8)

internal enum class DayKind(val key: String, val label: String) {
    All("", "全部"), Photo("photo", "相册"), Place("footprint", "共同足迹"), Chat("message", "聊天")
}

/** 未知来源、无效日期、当年及以后均不参与回看。 */
private fun LifeSource.priorYear(day: LocalDate): Int? {
    if (id.isBlank() || at !in 1..253402300799L || kind.isBlank() || DayKind.entries.none { it.key == kind }) return null
    val date = Instant.ofEpochSecond(at).atOffset(dayZone).toLocalDate()
    return date.year.takeIf { it < day.year && date.month == day.month && date.dayOfMonth == day.dayOfMonth }
}

/** 只读取当前账号已同步的普通正文；发件箱、计划、引用、健康与机器人卡片均不可用。 */
internal suspend fun localDay(dao: TimelineDao, member: Membership, day: LocalDate): List<LifeSource> {
    if (!member.writable || member.pair.id.isBlank()) return emptyList()
    val found = mutableListOf<LifeSource>()
    var through = Long.MAX_VALUE
    while (through > 0) {
        val page = dao.searchBatch(member.key, through, 128)
        for (stored in page) {
            currentCoroutineContext().ensureActive()
            if (stored.owner != member.key) continue
            val row = codec.decodeFromString<Message>(stored.payload)
            if (row.seq <= 0 || row.seq != stored.seq || row.coupleId != member.pair.id ||
                row.senderId.isBlank() || row.senderId != member.uid && row.senderId != member.pair.partnerId ||
                row.msgType != "text" && row.msgType != "markdown" || row.recalledAt != null ||
                row.dayExcluded != 0 || row.cycleCard != 0 || row.botCard != null || row.mediaId != null || row.attachmentsJson != null ||
                row.quoteMsgId != null || row.quotePostId != null || row.quoteTxId != null || row.quoteQuestionId != null ||
                row.contentMd.isBlank() || row.contentMd == "[[loomi:nudge]]") continue
            val source = LifeSource(row.id, "message", at = row.createdAt)
            if (source.priorYear(day) == null) continue
            val who = if (row.senderId == member.uid) "我" else "对方"
            found += source.copy(label = "聊天 · $who：" + row.contentMd.take(90))
        }
        if (page.size < 128) break
        through = page.last().seq - 1
    }
    val removed = dao.recalledIDs(member.key).toSet()
    return found.filterNot { it.id in removed }
}

/** [groups] 仅放当前筛选结果；[chosen] 不能保留任何隐藏条目。 */
@Immutable
internal data class DayView(
    val day: LocalDate,
    val filter: DayKind = DayKind.All,
    val groups: Map<Int, List<LifeSource>> = emptyMap(),
    val chosen: List<String> = emptyList(),
    val available: Boolean = false,
    val busy: Boolean = false,
    val notice: String = "",
    val preview: LifePanel? = null,
    val pending: String = "",
    val photo: String = "",
) {
    /** 同一年内按时间排列，年份从近到远。 */
    fun project(rows: List<LifeSource>): DayView {
        val years = sortedMapOf<Int, MutableList<LifeSource>>(reverseOrder())
        for (item in rows.sortedBy { it.at }) {
            if (filter != DayKind.All && item.kind != filter.key) continue
            val year = item.priorYear(day) ?: continue
            years.getOrPut(year) { mutableListOf() }.add(item)
        }
        return copy(groups = years, chosen = chosen.filter { id -> years.values.any { list -> list.any { it.id == id } } })
    }
}

/** 生成和确认分离，照片回调只对同一预览凭据有效。 */
internal sealed interface DayIntent {
    data class Date(val date: LocalDate) : DayIntent
    data class Filter(val kind: DayKind) : DayIntent
    data class Toggle(val id: String) : DayIntent
    data class Photo(val id: String) : DayIntent
    data class Decoded(val token: String, val index: Int, val ready: Boolean) : DayIntent
    data object Preview : DayIntent
    data object Edit : DayIntent
    data object Confirm : DayIntent
    data object Cancel : DayIntent
    data object Refresh : DayIntent
}
