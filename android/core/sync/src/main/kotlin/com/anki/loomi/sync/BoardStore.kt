package com.anki.loomi.sync

import com.anki.loomi.database.ArchiveDao
import com.anki.loomi.database.Snapshot
import com.anki.loomi.model.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

/** 共享的前缀游标和下一顺序号与笔画在同一事务更新。null 标识按下标保存的旧格式。 */
@Serializable
private data class BoardPrefs(
    val supported: Boolean, val example: Boolean, val blocked: Set<String>,
    val prefixes: Map<String, Long> = emptyMap(), val nextOrder: Long? = null,
)

/** 编号只用于去重，按本机入队顺序补传，不依赖系统时钟或 SQLite rowid。 */
@Serializable
private data class BoardSlot(val order: Long, val draft: BoardDraft)

/** 登录核实后读取。序号断裂时不跳过缺失的清空记录。 */
suspend fun ArchiveDao.loadBoard(key: String): BoardBook {
    val prefs = read(key, "board/prefs")?.let { codec.decodeFromString<BoardPrefs>(it) } ?: return BoardBook()
    val rows = boardRows(key).mapIndexed { i, raw ->
        codec.decodeFromString<BoardRow>(raw).also { require(it.seq == i + 1L) }
    }
    val drafts = if (prefs.nextOrder == null) boardDrafts(key).map { codec.decodeFromString<BoardDraft>(it) }
        else boardDrafts(key).map { codec.decodeFromString<BoardSlot>(it) }.sortedBy { it.order }.map { it.draft }
    return BoardBook(rows, drafts, prefs.supported, prefs.example, prefs.blocked, prefs.prefixes)
}

/** 调用方持有配对锁和 Room 事务。历史只追加，确认一笔只删除该操作，不移动队尾。 */
suspend fun ArchiveDao.saveBoard(key: String, old: BoardBook, next: BoardBook): Unit {
    for (row in next.rows.subList(old.rows.size, next.rows.size)) {
        val section = "board/row/" + row.seq.toString().padStart(20, '0')
        put(Snapshot(key, section, codec.encodeToString(row)))
    }
    val prior = read(key, "board/prefs")?.let { codec.decodeFromString<BoardPrefs>(it) }
    var order = prior?.nextOrder ?: 0L
    val legacy = prior != null && prior.nextOrder == null
    if (legacy) clearBoardDrafts(key)
    if (legacy || next.drafts != old.drafts) {
        val before = if (legacy) mutableMapOf() else old.drafts.associateByTo(mutableMapOf()) { it.row.op.id }
        for (draft in next.drafts) {
            val id = draft.row.op.id
            val previous = before.remove(id)
            if (draft == previous) continue
            val section = "board/draft/$id"
            val position = if (previous == null) order++
                else codec.decodeFromString<BoardSlot>(requireNotNull(read(key, section))).order
            put(Snapshot(key, section, codec.encodeToString(BoardSlot(position, draft))))
        }
        for (id in before.keys) deleteBoardDraft(key, id)
    }
    val prefs = BoardPrefs(next.supported, next.example, next.blocked, next.prefixes, order)
    if (prefs != prior) put(Snapshot(key, "board/prefs", codec.encodeToString(prefs)))
}
