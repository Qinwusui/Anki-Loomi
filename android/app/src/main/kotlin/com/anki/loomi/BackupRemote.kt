package com.anki.loomi

import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.network.DraftKind
import kotlinx.coroutines.CancellationException
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first

/** 除了账本去重所需的在线数据，其他模块只保留比对摘要，永不向服务器提交变更。 */
internal data class BackupRemote(
    val marks: List<RemoteMark>, val unavailable: Set<Part>, val verified: Set<String>,
    val accounts: List<Account>, val transactions: List<Transaction>,
    val unused: Map<Part, Set<String>>,
) {
    /** 仅列出分类差异，不泄漏已撤回条目的标题或正文。 */
    fun differences(file: BackupFile, selected: Set<Part>): List<String> = buildList {
        for (part in selected.sortedBy { it.ordinal }) {
            if (part in unavailable) {
                add("${part.label} · 无权限或无法核实，跳过未核实内容")
                continue
            }
            val candidates = file.candidates(part)
            val skipped = candidates.count { it !in unused[part].orEmpty() }
            if (skipped > 0) add("${part.label} · 曾发布或已撤回，跳过 $skipped 项")
            val old = file.remote.filter { it.part == part }.associateBy { it.id }
            val latest = marks.filter { it.part == part }.associateBy { it.id }
            if (part in file.omitted) add("${part.label} · 备份时有未核实内容，已跳过")
            if (latest.isEmpty() && old.isEmpty()) continue
            val changed = latest.count { (id, row) -> id in old && old[id] != row }
            add("${part.label} · 服务器新增 ${(latest.keys - old.keys).size}，更改 $changed，移除或不可见 ${(old.keys - latest.keys).size}")
        }
    }
}

/** 只比较业务内容版本，不持久化完整账号、相册、位置或收据。 */
private inline fun <reified T> version(part: Part, id: String, value: T): RemoteMark {
    val digest = MessageDigest.getInstance("SHA-256").digest(codec.encodeToString(value).encodeToByteArray())
    return RemoteMark(part, id, Base64.getEncoder().encodeToString(digest))
}

/** 连续核实会话与服务器现行配对，冷静期、离线、跨身份均拒绝。 */
internal suspend fun Api.verifyBackupOwner(who: Membership, sid: String): Unit {
    require(sid.isNotBlank() && who.writable && who.pair.id.isNotBlank())
    val fresh = activeCouple(sid)
    require(fresh.status == "active" && fresh.id == who.pair.id &&
        sessions.first()?.let { it.sessionId == sid && it.user.id == who.uid } == true)
}

/** 这四个入口发布时沿用草稿编号。习惯邀请另建编号，原本机打卡保持私有。 */
private fun BackupFile.candidates(part: Part): List<String> = when (part) {
    Part.Calendar -> plans.map { it.id }
    Part.Tasks -> tasks.map { it.id }
    Part.Chores -> chores.map { it.id }
    Part.Desk -> listOfNotNull(desk?.id)
    Part.Habits, Part.Travel, Part.Favorites, Part.Games, Part.Chat, Part.Ledger, Part.Moments,
    Part.Dates, Part.Home, Part.Reminders, Part.Media, Part.Memory -> emptyList()
}

/** 判定依据是服务器对原配对的明确未使用证明，活动列表缺少记录不代表未发布。 */
private suspend fun Api.draftHistory(who: Membership, sid: String, file: BackupFile, selected: Set<Part>,
    unavailable: MutableSet<Part>, guard: () -> Unit): Map<Part, Set<String>> {
    val verified = mutableMapOf<Part, Set<String>>()
    for (kind in DraftKind.entries) {
        val part = when (kind) {
            DraftKind.Calendar -> Part.Calendar
            DraftKind.Todos -> Part.Tasks
            DraftKind.Chores -> Part.Chores
            DraftKind.Desk -> Part.Desk
        }
        if (part !in selected || part in unavailable) continue
        val ids = file.candidates(part)
        if (ids.isEmpty()) continue
        val unused = mutableSetOf<String>()
        try {
            for (batch in ids.chunked(256)) {
                guard()
                unused += unusedDrafts(sid, who, kind, batch)
            }
            verified[part] = unused
        } catch (e: CancellationException) {
            throw e
        } catch (e: RequestFailure) {
            if (e.status == 401) throw e
            unavailable += part
        } catch (_: IOException) {
            unavailable += part
        } catch (_: IllegalArgumentException) {
            unavailable += part
        }
        currentCoroutineContext().ensureActive()
    }
    return verified
}

/** 旧服或无权的独立模块不影响无来源的私人记录。候选记忆逐项沿用原有在线核验。 */
internal suspend fun Api.backupRemote(who: Membership, sid: String, selected: Set<Part>,
    memories: List<PersonalMemory>, guard: () -> Unit, restore: BackupFile? = null): BackupRemote {
    val marks = mutableListOf<RemoteMark>()
    val unavailable = mutableSetOf<Part>()
    val verified = mutableSetOf<String>()
    var accounts = emptyList<Account>()
    var transactions = emptyList<Transaction>()
    val pair = who.pair.id
    suspend fun fetch(part: Part, query: suspend () -> List<RemoteMark>) {
        if (part !in selected) return
        guard()
        try {
            marks += query()
        } catch (e: RequestFailure) {
            currentCoroutineContext().ensureActive()
            if (e.status == 401) throw e
            unavailable += part
        } catch (_: IOException) {
            currentCoroutineContext().ensureActive()
            unavailable += part
        }
    }
    fetch(Part.Tasks) {
        val book = todos(sid)
        require(book.couple == pair)
        book.items.map { version(Part.Tasks, it.id, it) }
    }
    fetch(Part.Calendar) {
        val book = calendar(sid)
        require(book.couple == pair)
        book.items.map { version(Part.Calendar, it.id, it) }
    }
    fetch(Part.Habits) {
        val book = habits(sid)
        require(book.couple == pair)
        book.items.map { version(Part.Habits, it.id, it) }
    }
    fetch(Part.Chores) {
        val book = chores(sid)
        require(book.couple == pair)
        book.items.map { version(Part.Chores, it.id, it) }
    }
    fetch(Part.Moments) {
        val albums = travelAlbums(sid)
        val feed = posts()
        require(albums.all { it.coupleId == pair } && feed.all { it.coupleId == pair })
        albums.map { version(Part.Moments, "album/${it.id}", it) } +
            feed.map { version(Part.Moments, "post/${it.id}", it) }
    }
    fetch(Part.Dates) {
        anniversaries().map { version(Part.Dates, "date/${it.id}", it) } +
            wishes().map { version(Part.Dates, "wish/${it.id}", it) } +
            capsules().map { version(Part.Dates, "capsule/${it.id}", it) }
    }
    fetch(Part.Ledger) {
        val targets = travelAccounts(sid)
        val live = travelBills(sid)
        require(targets.all { it.coupleId == pair } && live.all { it.coupleId == pair })
        accounts = targets
        transactions = live
        targets.map { version(Part.Ledger, "account/${it.id}", it) } +
            live.map { version(Part.Ledger, "bill/${it.id}", it) }
    }
    if (Part.Memory in selected) {
        for (row in memories.filter { it.source.isNotEmpty() }.take(100)) {
            fetch(Part.Memory) {
                val page = memories(sid, who, MemoryRequest(pair, MemoryAction.Verify, row.source))
                val original = page.suggestions.singleOrNull()
                if (page.viewer == who.uid && page.couple == pair && original?.id == row.source &&
                    original.at == row.at && (row.corrected || row.value == original.value)) verified.add(row.source)
                else unavailable.add(Part.Memory)
                emptyList()
            }
        }
    }
    val unused = if (restore == null) emptyMap() else draftHistory(who, sid, restore, selected, unavailable, guard)
    guard()
    verifyBackupOwner(who, sid)
    guard()
    return BackupRemote(marks.sortedWith(compareBy({ it.part.ordinal }, { it.id })), unavailable,
        verified, accounts, transactions, unused)
}
