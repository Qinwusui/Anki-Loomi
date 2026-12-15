package com.anki.loomi.anniversary

import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.time.LocalDate

data class DateCard(val row: Entry, val days: Long?)
data class State(val editingId: String = "", val title: String = "", val lunar: Boolean = false, val date: String = "",
    val selected: List<Int> = offsets, val cards: List<DateCard> = emptyList())

sealed interface Intent {
    data class Edit(val value: State) : Intent
    data class UpdateLoveStart(val date: String) : Intent
    data class Delete(val id: String) : Intent
    data object Save : Intent
    data object Refresh : Intent
}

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
    init { accept(Intent.Refresh) }
    private suspend fun render(rows: List<Entry>) {
        val all = listOfNotNull(loveDate(sync.member.value.pair)) + rows
        val cards = withContext(io) {
            val today = LocalDate.now()
            all.map { row ->
                DateCard(row, try { anniversaryDays(row, today) }
                    catch (_: java.time.DateTimeException) { null }
                    catch (_: IllegalArgumentException) { null })
            }.sortedBy { it.days ?: Long.MAX_VALUE }
        }
        reduce { copy(cards = cards) }
    }

    override fun accept(intent: Intent) {
        if (intent is Intent.Edit) { reduce { intent.value }; return }
        perform {
            val archive = sync.archive()
            val key = sync.member.value.key
            when (intent) {
                is Intent.UpdateLoveStart -> {
                    val parsed = LocalDate.parse(intent.date.trim()).toString()
                    val pair = sync.member.value.pair
                    api.updateCoupleMeta(CoupleMetaInput(parsed, pair.nextMeetingDate, pair.nextMeetingNote))
                    sync.refresh()
                    render(archive.anniversaries(key).orEmpty())
                    emit("恋爱起始日已更新")
                }
                is Intent.Delete -> {
                    val rows = api.deleteAnniversary(intent.id)
                    archive.saveAnniversaries(key, rows)
                    reduce { State() }
                    render(rows)
                }
                Intent.Refresh -> {
                    render(archive.anniversaries(key).orEmpty())
                    val rows = api.anniversaries(null)
                    archive.saveAnniversaries(key, rows)
                    render(rows)
                }
                Intent.Save -> {
                    val input = state.value.input()
                    val eid = state.value.editingId
                    val rows = if (eid.isNotBlank()) api.updateAnniversary(eid, input) else api.anniversaries(input)
                    archive.saveAnniversaries(key, rows)
                    reduce { State() }
                    render(rows)
                }
                is Intent.Edit -> Unit
            }
        }
    }
}
