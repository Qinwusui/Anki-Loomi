package com.anki.loomi

import com.anki.loomi.database.Snapshot
import com.anki.loomi.model.*
import com.anki.loomi.sync.*

/** 只追加已验证的新记录；旧内容、已发布标识、动作与权限保持原样。 */
internal fun restorePlan(who: Membership, file: BackupFile, selected: Set<Part>,
    online: BackupRemote, old: LocalBackup): BackupPreview {
    val updates = mutableListOf<Snapshot>()
    val lines = online.differences(file, selected).toMutableList()
    val key = who.key
    var changes = 0
    fun report(part: Part, total: Int, count: Int) {
        if (total == 0) return
        changes += count
        lines += "${part.label} · 恢复 $count，重复、冲突或不可用 ${total - count}"
    }
    fun put(section: String, payload: String) {
        updates += Snapshot(key, section, payload)
    }
    fun <T> additions(part: Part, data: List<T>, existing: List<T>, id: (T) -> String,
        duplicate: (T, T) -> Boolean): List<T> {
        val blocked = online.marks.filter { it.part == part }.mapTo(mutableSetOf()) { it.id }
        file.remote.filter { it.part == part }.mapTo(blocked) { it.id }
        blocked += old.excluded
        if (part == Part.Tasks) {
            blocked += old.todos.publishing
            blocked += old.todos.alarms.keys
        }
        existing.mapTo(blocked, id)
        val fresh = mutableListOf<T>()
        for (item in data) {
            if ((part == Part.Tasks || part == Part.Calendar || part == Part.Chores) &&
                id(item) !in online.unused[part].orEmpty()) continue
            if (id(item) in blocked || existing.any { duplicate(it, item) } || fresh.any { duplicate(it, item) }) continue
            fresh += item
        }
        report(part, data.size, fresh.size)
        return fresh
    }
    if (Part.Tasks in selected) {
        val fresh = additions(Part.Tasks, file.tasks, old.todos.drafts, { it.id }) { a, b -> a.task == b.task }
        if (fresh.isNotEmpty()) put("todos", codec.encodeToString(old.todos.copy(drafts = old.todos.drafts + fresh)))
    }
    if (Part.Calendar in selected) {
        val fresh = additions(Part.Calendar, file.plans, old.plans.map { it.item }, { it.id }) { a, b -> a.plan == b.plan }
        if (fresh.isNotEmpty()) put("calendar", codec.encodeToString(old.plans + fresh.map { PersonalPlan(it) }))
    }
    if (Part.Habits in selected) {
        val fresh = additions(Part.Habits, file.habits, old.habits, { it.id }) { a, b -> a.rule == b.rule && a.start == b.start }
        if (fresh.isNotEmpty()) put("habits", codec.encodeToString(old.habits + fresh))
    }
    if (Part.Chores in selected) {
        val fresh = additions(Part.Chores, file.chores, old.chores, { it.id }) { a, b ->
            a.title == b.title && a.start == b.start && a.zone == b.zone && a.interval == b.interval
        }
        if (fresh.isNotEmpty()) put("chores", codec.encodeToString(old.chores + fresh))
    }
    if (Part.Travel in selected) {
        val fresh = additions(Part.Travel, file.travel, old.travel, { it.id }) { a, b ->
            a.title == b.title && a.start == b.start && a.end == b.end
        }
        if (fresh.isNotEmpty()) put("travel", codec.encodeToString(sortedItinerary(old.travel + fresh)))
    }
    if (Part.Favorites in selected) {
        val items = if (Part.Media in selected) file.favorites else file.favorites.map { it.copy(photo = null) }
        val fresh = additions(Part.Favorites, items, old.favorites, { it.id }) { a, b -> a.sameSource(b) }
        val photos = items.filter { row -> row.photo != null && (row in fresh ||
            old.favorites.any { it == row.copy(photo = null) }) }
        val byId = photos.associateBy { it.id }
        for (item in photos) put("favorite-photo/${item.id}", file.photos.getValue(item.id))
        if (fresh.isNotEmpty() || photos.isNotEmpty())
            put("favorites", codec.encodeToString(old.favorites.map { byId[it.id] ?: it } + fresh))
        if (Part.Media in selected) report(Part.Media, file.photos.size, photos.size)
    }
    if (Part.Games in selected) {
        val fresh = (file.games - old.games.toSet()).take((12 - old.games.size).coerceAtLeast(0))
        report(Part.Games, file.games.size, fresh.size)
        if (fresh.isNotEmpty()) put("line-records", codec.encodeToString(old.games + fresh))
    }
    if (Part.Chat in selected && file.chat != null) {
        val chat = if (Part.Media in selected) file.chat else file.chat.withoutImages()
        val add = chat != null && old.chat == null && old.restored == null
        report(Part.Chat, 1, if (add) 1 else 0)
        if (add) {
            put("chat.restored", codec.encodeToString(requireNotNull(chat)))
            lines += "聊天页手动取回 · 插图 ${chat.images.size} 张"
        }
    }
    if (Part.Ledger in selected && file.ledger != null) {
        val result = file.ledger.restore(who, online.accounts, online.transactions, old.budgets, old.bills, old.excluded)
        report(Part.Ledger, file.ledger.size, result.count)
        updates.addAll(result.rows)
    }
    if (Part.Home in selected && file.home != null) {
        val next = file.home.copy(seen = file.home.seen || old.home?.seen == true)
        if (next != old.home) {
            changes++
            lines += "生活首页排序将调整为 " + next.sorted.take(3).joinToString("、") { it.label }
            put("life-home", codec.encodeToString(next))
        } else lines += "生活页偏好 · 已一致"
    }
    var desk = old.desk ?: DeskLocal()
    if (Part.Desk in selected && file.desk != null) {
        val add = desk.draft == DeskDraft() && file.desk.id in online.unused[Part.Desk].orEmpty()
        report(Part.Desk, 1, if (add) 1 else 0)
        if (add) desk = desk.copy(draft = file.desk)
    }
    if (Part.Reminders in selected && file.hours != null) {
        val hours = file.hours
        var changed = 0
        fun applyHours(label: String, before: MarkerSettings, incoming: MarkerSettings?): MarkerSettings {
            if (incoming == null) return before
            // 配置时段可以恢复，但绝不使用文件中的开关重新启用本机已关闭的提醒。
            val next = incoming.copy(enabled = before.enabled && incoming.enabled)
            if (next == before) return before
            changed++
            lines += label + when {
                !next.enabled -> " · 保持或设为关闭"
                next.quiet -> " · 免打扰 ${next.start} 点至 ${next.end} 点"
                else -> " · 不设免打扰时段"
            }
            return next
        }
        val next = applyHours("桌面便签", desk.settings.hours, hours.desk)
        desk = desk.copy(settings = desk.settings.copy(hours = next))
        val markers = old.markers ?: ChatMarkers()
        val chat = applyHours("聊天", markers.settings, hours.chat)
        if (chat != markers.settings) put("chat.markers", codec.encodeToString(markers.copy(settings = chat)))
        report(Part.Reminders, listOfNotNull(hours.desk, hours.chat).size, changed)
    }
    if (desk != (old.desk ?: DeskLocal())) put("desk", codec.encodeToString(desk))
    if (Part.Memory in selected) {
        var book = old.memories
        for (entry in file.memories) {
            if (!entry.value.validAt(now()) || book.rows.any { it.id == entry.id || it.value.text == entry.value.text }) continue
            if (entry.source.isNotEmpty() && (entry.source !in online.verified ||
                entry.source in book.dismissed || entry.source in old.recalled)) continue
            book = book.save(entry, null)
        }
        report(Part.Memory, file.memories.size, book.rows.size - old.memories.rows.size)
        if (book != old.memories) put("assistant-memories", codec.encodeToString(book))
    }
    return BackupPreview(file, selected, online.marks, updates, lines, changes, old.home,
        ReminderHours(old.markers?.settings, old.desk?.settings?.hours))
}
