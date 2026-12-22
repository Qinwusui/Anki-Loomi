package com.anki.loomi.anniversary

import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.DateTimeException
import java.time.LocalDate

/** 纪念卡片及当前剩余天数。 */
data class DateCard(val row: Entry, val days: Long?)
/** 纪念日列表、编辑草稿与下拉刷新状态。 */
data class State(val editingId: String = "", val title: String = "", val lunar: Boolean = false, val date: String = "",
    val selected: List<Int> = offsets, val cards: List<DateCard> = emptyList(), val refreshing: Boolean = false)

sealed interface Intent {
    data class Edit(val value: State) : Intent
    data class UpdateLoveStart(val date: String) : Intent
    data class Delete(val id: String) : Intent
    data object Save : Intent
    data object Refresh : Intent
}

/** 把已校验的公历或农历输入转换为纪念日请求。 */
fun State.input(): EntryInput {
    require(title.isNotBlank())
    if (!lunar) return EntryInput(title, calendarType = "gregorian",
        dateStr = LocalDate.parse(date).toString(), remindDays = selected)
    val parts = date.split("-")
    require(parts.size == 2)
    val month = parts.first().toInt()
    val day = parts.last().toInt()
    require(month in 1..12 && day in 1..30)
    return EntryInput(title, calendarType = "lunar", lunarMonth = month, lunarDay = day, remindDays = selected)
}

/** Anniversary 的单向状态入口。 */
class AnniversaryViewModel(private val api: Api, private val sync: Sync, private val io: CoroutineDispatcher) : ScreenModel<State, Intent>(State()) {
    private val requests = Mutex()
    private var refreshJob: Job? = null

    init { accept(Intent.Refresh) }

    /** 只发布当前配对的卡片，读取期间允许会话切换。 */
    private suspend fun render(rows: List<Entry>, key: String): Unit {
        val member = sync.member.value
        if (member.key != key) return
        val all = listOfNotNull(loveDate(member.pair)) + rows
        val cards = withContext(io) {
            val today = LocalDate.now()
            all.map { row ->
                DateCard(row, try { anniversaryDays(row, today) }
                    catch (_: DateTimeException) { null }
                    catch (_: IllegalArgumentException) { null })
            }.sortedBy { it.days ?: Long.MAX_VALUE }
        }
        if (sync.member.value.key == key) reduce { copy(cards = cards) }
    }

    /** 编辑只替换草稿字段，防止旧的界面快照覆盖刷新状态与卡片。 */
    override fun accept(intent: Intent): Unit {
        if (intent is Intent.Edit) {
            reduce { intent.value.copy(cards = cards, refreshing = refreshing) }
            return
        }
        if (intent == Intent.Refresh) {
            refresh()
            return
        }
        val draft = state.value
        val key = sync.member.value.key
        perform {
            // 下拉读取与保存、删除串行处理，迟到的列表响应不能盖掉写入结果。
            requests.withLock {
                if (sync.member.value.key != key) return@withLock
                when (intent) {
                    is Intent.UpdateLoveStart -> {
                        val parsed = LocalDate.parse(intent.date.trim()).toString()
                        val pair = sync.member.value.pair
                        api.updateCoupleMeta(CoupleMetaInput(parsed, pair.nextMeetingDate, pair.nextMeetingNote))
                        sync.refresh()
                        render(sync.archive().anniversaries(key).orEmpty(), key)
                        emit("恋爱起始日已更新")
                    }
                    is Intent.Delete -> {
                        val rows = api.deleteAnniversary(intent.id)
                        sync.saveDates(key, rows)
                        render(rows, key)
                    }
                    Intent.Save -> {
                        val input = draft.input()
                        val eid = draft.editingId
                        val rows = if (eid.isNotBlank()) api.updateAnniversary(eid, input) else api.anniversaries(input)
                        sync.saveDates(key, rows)
                        render(rows, key)
                    }
                    is Intent.Edit, Intent.Refresh -> Unit
                }
                if (intent == Intent.Save || intent is Intent.Delete) {
                    reduce {
                        if (copy(cards = draft.cards, refreshing = draft.refreshing) == draft) {
                            State(cards = cards, refreshing = refreshing)
                        } else this
                    }
                }
            }
        }
    }

    /** 合并重复刷新，并在请求失败或取消后清除刷新指示。 */
    private fun refresh(): Unit {
        if (refreshJob?.isActive == true) return
        val key = sync.member.value.key
        refreshJob = perform {
            requests.withLock {
                if (sync.member.value.key != key) return@withLock
                reduce { copy(refreshing = true) }
                try {
                    render(sync.archive().anniversaries(key).orEmpty(), key)
                    val rows = api.anniversaries(null)
                    sync.saveDates(key, rows)
                    render(rows, key)
                } finally {
                    reduce { copy(refreshing = false) }
                }
            }
        }
    }
}
