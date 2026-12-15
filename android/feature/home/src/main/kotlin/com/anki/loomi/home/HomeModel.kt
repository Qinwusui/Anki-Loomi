package com.anki.loomi.home

import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import android.app.Application
import java.io.File
import java.time.*
import java.time.temporal.ChronoUnit

data class Question(val id: String, val title: String, val mine: Boolean, val answers: List<Entry>)
fun unlock(rows: List<Entry>, uid: String): List<Question> = rows.groupBy { it.id }.map { (id, entries) ->
    val mine = entries.any { it.authorId == uid }
    val both = mine && entries.any { it.authorId != null && it.authorId != uid && !it.locked }
    Question(id, entries.first().title, mine, if (both) entries else emptyList())
}.sortedByDescending { q -> rows.first { it.id == q.id }.createdAt }

data class Draft(val question: String = "", val answer: String = "", val capsule: String = "",
    val date: String = "", val place: String = "", val wish: String = "",
    val meetingDate: String = "", val meetingNote: String = "")
data class State(val partner: Presence? = null, val distance: String = "", val days: Long? = null,
    val meetingDays: Long? = null, val myCity: String = "", val partnerAvatar: File? = null,
    val myPresence: Presence? = null, val locationShared: Boolean = false, val weatherShared: Boolean = false,
    val questions: List<Question> = emptyList(), val capsules: List<Entry> = emptyList(),
    val places: List<Entry> = emptyList(), val wishes: List<Entry> = emptyList(), val draft: Draft = Draft())
sealed interface Intent {
    data class Edit(val value: Draft) : Intent
    data class Answer(val id: String) : Intent
    data class Wish(val done: String? = null) : Intent
    data class ToggleWish(val id: String, val done: Boolean) : Intent
    data class RemoveWish(val id: String) : Intent
    data class RemovePin(val id: String) : Intent
    data class SaveMeeting(val date: String, val note: String) : Intent
    data object Nudge : Intent
    data object Night : Intent
    data object Ask : Intent
    data object Seal : Intent
    data object Pin : Intent
    data object Refresh : Intent
}

/** Home 的单向状态入口。 */
class HomeViewModel(private val api: Api, private val sync: Sync, private val reporter: Reporter,
    private val io: CoroutineDispatcher, private val prefs: PreferencesStore, private val context: Application) : ScreenModel<State, Intent>(State()) {
    private var loading: Job? = null
    private val avatarCacheDir = File(context.cacheDir, "avatars")
    init {
        reload()
        perform {
            api.events.filter { it.type == "presence.status" || it.type == "couple.meta" }
                .collect { reload() }
        }
        perform {
            prefs.privacy.collect { p ->
                reduce { copy(locationShared = p.location, weatherShared = p.weather) }
            }
        }
        perform { while (isActive) { delay(60000); reload() } }
    }
    private fun reload() {
        loading?.cancel()
        loading = perform {
            val member = sync.member.value
            val archive = sync.archive()
            val cached = archive.presence(member.key)
            val sealed = archive.capsules(member.key).orEmpty()
            val list = archive.wishes(member.key).orEmpty()
            val days = try { ChronoUnit.DAYS.between(LocalDate.parse(member.pair.loveStartDate), LocalDate.now()) + 1 }
                catch (_: DateTimeException) { null }
            val meetingDays = try {
                member.pair.nextMeetingDate.takeIf { it.isNotBlank() }?.let {
                    ChronoUnit.DAYS.between(LocalDate.now(), LocalDate.parse(it))
                }
            } catch (_: DateTimeException) { null }
            val privacy = prefs.privacy.first()
            reduce { copy(days = days, meetingDays = meetingDays, partner = cached, capsules = sealed, wishes = list,
                locationShared = privacy.location, weatherShared = privacy.weather) }
            if (member.partnerAvatar.isNotBlank()) {
                safely {
                    val file = api.cachedMedia(member.partnerAvatar, avatarCacheDir)
                    reduce { copy(partnerAvatar = file) }
                }
            }
            val partner = api.partner()
            val mine = try { api.myPresence() }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { LoomiLogger.warn(e); null }
            if (partner != null) archive.savePresence(member.key, partner)
            val distance = distanceLabel(mine, partner)
            reduce { copy(partner = partner, myPresence = mine, myCity = mine?.city.orEmpty(), distance = distance) }
            val questions = unlock(api.daily(), member.uid)
            val capsules = api.capsules().sortedBy { it.unlockAt }
            val places = api.footprints()
            val wishes = api.wishes().sortedBy { it.createdAt }.associateBy { it.title }.values.toList()
            archive.saveCapsules(member.key, capsules)
            archive.saveWishes(member.key, wishes)
            reduce { copy(questions = questions, capsules = capsules, places = places, wishes = wishes) }
        }
    }
    override fun accept(intent: Intent) {
        val d = state.value.draft
        when (intent) {
            is Intent.Edit -> reduce { copy(draft = intent.value) }
            Intent.Refresh -> reload()
            Intent.Nudge -> perform { api.nudge(); emit("想念已送出") }
            Intent.Night -> perform { reporter.report(true); emit("晚安，明天见") }
            else -> perform {
                when (intent) {
                    Intent.Ask -> api.daily(EntryInput(title = d.question))
                    is Intent.Answer -> api.daily(EntryInput(questionId = intent.id, content = d.answer))
                    is Intent.Wish -> api.wishes(EntryInput(title = intent.done ?: d.wish, done = intent.done != null))
                    is Intent.ToggleWish -> api.updateWish(intent.id, intent.done)
                    is Intent.RemoveWish -> api.deleteWish(intent.id)
                    is Intent.RemovePin -> api.deleteFootprint(intent.id)
                    is Intent.SaveMeeting -> {
                        val parsed = LocalDate.parse(intent.date.trim()).toString()
                        api.updateCoupleMeta(CoupleMetaInput(sync.member.value.pair.loveStartDate, parsed, intent.note.trim()))
                        sync.refresh()
                        emit("下次见面日已保存")
                    }
                    Intent.Seal -> {
                        val time = LocalDate.parse(d.date).atStartOfDay(ZoneId.systemDefault()).toEpochSecond()
                        require(time > now())
                        api.capsules(EntryInput(title = "给未来的你", content = d.capsule, unlockAt = time))
                    }
                    Intent.Pin -> {
                        val point = withContext(io) { reporter.location() }
                            ?: throw RequestFailure(400, "请授予定位权限并获取近期定位")
                        api.footprints(EntryInput(title = d.place, latitude = point.latitude, longitude = point.longitude))
                    }
                    is Intent.Edit, Intent.Night, Intent.Nudge, Intent.Refresh -> return@perform
                }
                reduce { copy(draft = Draft()) }
                reload()
            }
        }
    }
}
