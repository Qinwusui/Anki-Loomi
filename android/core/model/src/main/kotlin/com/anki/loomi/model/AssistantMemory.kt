package com.anki.loomi.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable

/** Health is only offered in the manual editor. */
@Serializable
enum class MemoryKind(val label: String) {
    Preference("偏好"), Avoid("忌口"), Date("重要日期"), Promise("约定"), Health("健康"),
}

/** Only these three fields may be included in a proposal. Until is exclusive Unix seconds. */
@Serializable @Immutable
data class MemoryValue(val kind: MemoryKind, val text: String, val until: Long = 0) {
    fun validAt(time: Long): Boolean = until == 0L || until > time
}

/** A recommendation is transient and must still match the original when confirmed. */
@Serializable @Immutable
data class MemorySuggestion(val id: String, val at: Long, val value: MemoryValue)

/** A proposed copy is read-only even after acceptance. */
@Serializable @Immutable
data class SharedMemory(val id: String, val mine: Boolean, val accepted: Boolean, val value: MemoryValue)

/** Always bind both the target couple and the authenticated viewer. */
@Serializable @Immutable
data class MemoryPage(
    val couple: String, val viewer: String,
    val suggestions: List<MemorySuggestion>, val shared: List<SharedMemory>,
)

@Serializable
enum class MemoryAction { List, Verify, Propose, Accept, Revoke }

/** Verify uses a message ID. Propose uses an unrelated random ID, separate from the local key. */
@Serializable
data class MemoryRequest(
    val couple: String, val action: MemoryAction, val id: String = "", val value: MemoryValue? = null,
)

/** Local-only provenance. An empty source denotes an explicitly typed entry. */
@Serializable @Immutable
data class PersonalMemory(
    val id: String, val value: MemoryValue, val source: String, val at: Long,
    val enabled: Boolean = true, val corrected: Boolean = false,
) {
    fun usable(time: Long): Boolean = enabled && value.validAt(time)
}

/** One encrypted account/pair partition. Dismissals retain only opaque message IDs. */
@Serializable @Immutable
data class MemoryBook(
    val rows: List<PersonalMemory> = emptyList(),
    val dismissed: Set<String> = emptySet(),
    val introduced: Boolean = false,
) {
    /** Filter even disabled and expired sources. Do not expose duplicates from a single page. */
    fun pending(items: List<MemorySuggestion>): List<MemorySuggestion> {
        val existing = rows.mapTo(mutableSetOf()) { it.value.text }
        return items.filter { it.id !in dismissed && it.value.kind != MemoryKind.Health && existing.add(it.value.text) }
    }

    /** Prevent a stale editor from replacing a changed or withdrawn entry. */
    fun save(row: PersonalMemory, previous: PersonalMemory?): MemoryBook {
        require(row.id.isNotBlank() && row.value.text.isNotBlank() && row.value.text.length <= 200)
        require(rows.find { it.id == row.id } == previous)
        if (previous != null) require(row.id == previous.id && row.source == previous.source && row.at == previous.at)
        if (row.source.isNotBlank()) {
            require(row.value.kind != MemoryKind.Health && (previous != null || row.source !in dismissed))
        }
        return dismiss(row.source).copy(rows = listOf(row) + rows.filterNot { it.id == row.id })
    }

    /** Keep the suppression marker after deletion without retaining original text. */
    fun delete(row: PersonalMemory): MemoryBook {
        require(row in rows)
        return dismiss(row.source).copy(rows = rows - row)
    }

    fun dismiss(id: String): MemoryBook = if (id.isBlank()) this else copy(dismissed = dismissed + id)

    /** Called atomically with the chat tombstone, including for offline catch-up. */
    fun recall(id: String): MemoryBook = if (id.isBlank() || id !in dismissed) this
        else copy(rows = rows.filterNot { it.source == id }, dismissed = dismissed - id)
}
