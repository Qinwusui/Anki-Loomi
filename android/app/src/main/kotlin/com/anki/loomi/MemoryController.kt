package com.anki.loomi

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.*
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** Shared proposals, external handoff and irreversible deletion all need a distinct preview. */
internal enum class MemoryDestination { Couple, External, Delete }

@Immutable
internal data class MemoryPreview(val row: PersonalMemory, val destination: MemoryDestination, val operation: String)

/** Source identity is fixed at open. Editing a suggestion never promotes it to manual health data. */
@Immutable
internal data class MemoryEditor(
    val before: PersonalMemory? = null, val item: MemorySuggestion? = null,
    val kind: MemoryKind = before?.value?.kind ?: item?.value?.kind ?: MemoryKind.Preference,
    val text: String = before?.value?.text ?: item?.value?.text.orEmpty(),
    val expiry: String = before?.value?.expiry().orEmpty(),
) {
    val source: String get() = before?.source ?: item?.id.orEmpty()

    /** A typed inclusive local date is stored as the first excluded instant. */
    fun row(time: Long): PersonalMemory? {
        val content = text.trim()
        if (content.isBlank() || content.length > 200) return null
        val until = when {
            expiry.isBlank() -> 0L
            before != null && expiry == before.value.expiry() -> before.value.until
            else -> lifeDate(expiry)?.plusDays(1)?.atStartOfDay(ZoneId.systemDefault())?.toEpochSecond() ?: return null
        }
        val value = MemoryValue(kind, content, until)
        if (!value.validAt(time)) return null
        return PersonalMemory(before?.id ?: UUID.randomUUID().toString(), value, source, before?.at ?: item?.at ?: time,
            before?.enabled ?: true, before != null || item != null && item.value.text != content)
    }
}

/** Display dates in the device's current time zone. */
internal fun MemoryValue.expiry(): String = if (until == 0L) ""
    else Instant.ofEpochSecond(until - 1).atZone(ZoneId.systemDefault()).toLocalDate().toString()

@Immutable
internal data class MemoryView(
    val ready: Boolean = false,
    val busy: Boolean = false,
    val online: Boolean = false,
    val book: MemoryBook = MemoryBook(),
    val suggestions: List<MemorySuggestion> = emptyList(),
    val shared: List<SharedMemory> = emptyList(),
    val editor: MemoryEditor? = null,
    val preview: MemoryPreview? = null,
    val status: String = "",
    val time: Long = now(),
)

/** All state-changing events originate in the active memory panel. */
internal sealed interface MemoryIntent {
    data object Refresh : MemoryIntent
    data object Skip : MemoryIntent
    data object Add : MemoryIntent
    data object Back : MemoryIntent
    data object Save : MemoryIntent
    data object Confirm : MemoryIntent
    data class Review(val item: MemorySuggestion) : MemoryIntent
    data class Dismiss(val item: MemorySuggestion) : MemoryIntent
    data class Edit(val row: PersonalMemory) : MemoryIntent
    data class Toggle(val row: PersonalMemory) : MemoryIntent
    data class Text(val text: String) : MemoryIntent
    data class Expiry(val date: String) : MemoryIntent
    data class Kind(val kind: MemoryKind) : MemoryIntent
    data class Preview(val row: PersonalMemory, val destination: MemoryDestination) : MemoryIntent
    data class Accept(val item: SharedMemory) : MemoryIntent
    data class Revoke(val item: SharedMemory) : MemoryIntent
}

/** Scoped to one sheet/login. The only transport DTO with content is the previewed proposal. */
internal class MemoryController(
    private val scope: CoroutineScope,
    private val member: Membership,
    private val session: String,
    private val local: suspend (Membership, String, ((MemoryBook) -> MemoryBook)?) -> MemoryBook,
    private val request: suspend (String, Membership, MemoryRequest) -> MemoryPage,
    private val external: (String) -> Unit,
    private val clock: () -> Long = ::now,
) {
    private val view = MutableStateFlow(MemoryView(time = clock()))
    val state: StateFlow<MemoryView> = view.asStateFlow()
    private var fetching: Job? = null
    private var action: Job? = null
    private var refreshDue = false
    private val revoked = mutableSetOf<String>()

    /** Drop all derived content immediately, even if recall races a preview or confirmation. */
    fun recalled(id: String): Unit {
        revoked.add(id)
        val s = view.value
        if (s.editor?.source == id || s.preview?.row?.source == id) {
            action?.cancel()
            view.update { it.copy(editor = null, preview = null, busy = false, status = "来源已失效") }
        }
        view.update { it.copy(book = it.book.recall(id), suggestions = it.suggestions.filterNot { row -> row.id == id }) }
    }

    /** Do not retain shared projections if the panel loses its authenticated connection. */
    fun invalidate(): Unit {
        fetching?.cancel()
        view.update { it.copy(shared = emptyList(), online = false, suggestions = emptyList()) }
        if (view.value.busy) refreshDue = true else refresh()
    }

    /** Expires both the presentation and any open handoff without trusting a stale button. */
    fun tick(): Unit {
        val time = clock()
        view.update { it.copy(time = time, shared = it.shared.filter { row -> row.value.validAt(time) }) }
    }

    fun accept(intent: MemoryIntent): Unit {
        val s = view.value
        if (!scope.isActive || s.busy) return
        if (intent == MemoryIntent.Refresh) return refresh()
        if (!s.ready) return
        val e = s.editor
        when (intent) {
            MemoryIntent.Refresh -> Unit
            MemoryIntent.Skip -> work { update { it.copy(introduced = true) } }
            MemoryIntent.Add -> edit(MemoryEditor())
            MemoryIntent.Back -> edit(null)
            is MemoryIntent.Review -> if (intent.item in s.suggestions) edit(MemoryEditor(item = intent.item))
            is MemoryIntent.Dismiss -> if (intent.item in s.suggestions) work { update { it.dismiss(intent.item.id) } }
            is MemoryIntent.Edit -> if (intent.row in s.book.rows) edit(MemoryEditor(before = intent.row))
            is MemoryIntent.Text -> if (e != null) edit(e.copy(text = intent.text))
            is MemoryIntent.Expiry -> if (e != null) edit(e.copy(expiry = intent.date))
            is MemoryIntent.Kind -> if (e != null && (e.source.isEmpty() || intent.kind != MemoryKind.Health)) {
                edit(e.copy(kind = intent.kind))
            }
            MemoryIntent.Save -> if (e != null) work { save(e) }
            is MemoryIntent.Toggle -> if (intent.row in s.book.rows) work {
                val row = intent.row
                if (!row.enabled) verify(row.source)
                update { it.save(row.copy(enabled = !row.enabled), row) }
            }
            is MemoryIntent.Preview -> if (intent.row in s.book.rows &&
                (intent.destination == MemoryDestination.Delete || intent.row.usable(clock()))) {
                view.update { it.copy(preview = MemoryPreview(intent.row, intent.destination, UUID.randomUUID().toString()),
                    editor = null, status = "") }
            }
            MemoryIntent.Confirm -> if (s.preview != null) work { confirm(s.preview) }
            is MemoryIntent.Accept -> if (intent.item in s.shared && !intent.item.mine &&
                !intent.item.accepted && intent.item.value.validAt(clock())) work {
                change(MemoryAction.Accept, intent.item.id)
            }
            is MemoryIntent.Revoke -> if (intent.item in s.shared) work { change(MemoryAction.Revoke, intent.item.id) }
        }
    }

    private fun edit(editor: MemoryEditor?): Unit {
        view.update { it.copy(editor = editor, preview = null, status = "") }
    }

    /** Personal entries remain usable while remote discovery is slow or unsupported. */
    private fun refresh(): Unit {
        fetching?.cancel()
        fetching = scope.launch {
            try {
                val book = local(member, session, null)
                ensureActive()
                view.update { it.copy(ready = true, book = book, status = "正在同步", time = clock()) }
                val page = call(MemoryAction.List)
                val current = local(member, session, null)
                ensureActive()
                view.update { it.copy(online = true, book = current,
                    suggestions = current.pending(page.suggestions.filterNot { item -> item.id in revoked }),
                    shared = page.shared, status = "", time = clock()) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { failure(e) }
        }
    }

    /** Requests are serialized with local edits. A concurrent invalidation wins over late responses. */
    private fun work(block: suspend () -> Unit): Unit {
        if (fetching?.isActive == true) refreshDue = true
        fetching?.cancel()
        view.update { it.copy(busy = true, status = "") }
        action = scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { failure(e) }
            finally {
                if (isActive) {
                    view.update { it.copy(busy = false, time = clock()) }
                    if (refreshDue) {
                        refreshDue = false
                        refresh()
                    }
                }
            }
        }
    }

    private fun failure(e: Exception): Unit {
        val code = (e as? RequestFailure)?.status
        if (code == 401 || code == 403) {
            view.value = MemoryView(status = "请重新核对登录与配对")
            return
        }
        val notice = when (code) {
            404 -> "服务端暂不支持建议与共同记忆，可在本机手填"
            409 -> "状态已变更，请刷新核对"
            else -> "操作未确认，请检查网络和本机存储后重试"
        }
        view.update { it.copy(shared = emptyList(), suggestions = emptyList(), online = false, status = notice) }
    }

    private suspend fun call(op: MemoryAction, id: String = "", value: MemoryValue? = null): MemoryPage {
        val result = request(session, member, MemoryRequest(member.pair.id, op, id, value))
        currentCoroutineContext().ensureActive()
        return result
    }

    private suspend fun update(transform: (MemoryBook) -> MemoryBook): Unit {
        val book = local(member, session, transform)
        currentCoroutineContext().ensureActive()
        view.update { it.copy(book = book, suggestions = book.pending(it.suggestions), editor = null, preview = null) }
    }

    /** An explicit 409 invalidates a source. Offline errors keep the editor for retry. */
    private suspend fun verify(id: String, item: MemorySuggestion? = null): Unit {
        if (id.isEmpty()) return
        require(id !in revoked)
        try {
            val original = call(MemoryAction.Verify, id).suggestions.single()
            require(original.id == id && (item == null || item == original))
        } catch (e: RequestFailure) {
            if (e.status != 409) throw e
            revoked.add(id)
            edit(null)
            update { it.recall(id) }
            throw e
        }
    }

    private suspend fun save(e: MemoryEditor): Unit {
        val row = e.row(clock())
        if (row == null) {
            view.update { it.copy(status = "请输入 1～200 字，有效期请留空或填今天及以后的日期") }
            return
        }
        verify(e.source, e.item)
        update { it.save(row, e.before) }
        view.update { it.copy(status = "已保存到本机") }
    }

    private suspend fun confirm(preview: MemoryPreview): Unit {
        val row = preview.row
        if (preview.destination == MemoryDestination.Delete) {
            update { it.delete(row) }
            return
        }
        require(row.usable(clock()))
        verify(row.source)
        val latest = local(member, session, null)
        currentCoroutineContext().ensureActive()
        require(row in latest.rows && row.usable(clock()) && view.value.preview == preview)
        when (preview.destination) {
            MemoryDestination.Couple -> change(MemoryAction.Propose, preview.operation, row.value)
            MemoryDestination.External -> external(row.value.text)
            MemoryDestination.Delete -> return
        }
        edit(null)
    }

    /** Never derive success from local optimistic state. */
    private suspend fun change(op: MemoryAction, id: String, value: MemoryValue? = null): Unit {
        val page = call(op, id, value)
        val book = local(member, session, null)
        currentCoroutineContext().ensureActive()
        if (!refreshDue) view.update { it.copy(book = book, shared = page.shared, online = true) }
    }
}
