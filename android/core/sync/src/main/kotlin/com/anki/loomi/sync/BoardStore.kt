package com.anki.loomi.sync

import com.anki.loomi.database.ArchiveDao
import com.anki.loomi.database.Snapshot
import com.anki.loomi.model.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

/** 与笔画同一事务更新。只保存端点能力和本机选择，不存身份凭证。 */
@Serializable
private data class BoardPrefs(val supported: Boolean, val example: Boolean, val blocked: Set<String>)

/** 登录核实后读取。序号断裂时不跳过缺失的清空记录。 */
suspend fun ArchiveDao.loadBoard(key: String): BoardBook {
    val prefs = read(key, "board/prefs")?.let { codec.decodeFromString<BoardPrefs>(it) } ?: return BoardBook()
    val rows = boardRows(key).mapIndexed { i, raw ->
        codec.decodeFromString<BoardRow>(raw).also { require(it.seq == i + 1L) }
    }
    val drafts = boardDrafts(key).map { codec.decodeFromString<BoardDraft>(it) }
    return BoardBook(rows, drafts, prefs.supported, prefs.example, prefs.blocked)
}

/** 调用方持有配对锁和 Room 事务。历史只增量追加，普通离线绘图仅追加新草稿。 */
suspend fun ArchiveDao.saveBoard(key: String, old: BoardBook, next: BoardBook): Unit {
    fun section(kind: String, seq: Long): String = "board/$kind/" + seq.toString().padStart(20, '0')
    for (row in next.rows.subList(old.rows.size, next.rows.size))
        put(Snapshot(key, section("row", row.seq), codec.encodeToString(row)))
    if (next.drafts != old.drafts) {
        val append = next.drafts.size >= old.drafts.size && next.drafts.subList(0, old.drafts.size) == old.drafts
        if (!append) clearBoardDrafts(key)
        val from = if (append) old.drafts.size else 0
        for (i in from until next.drafts.size)
            put(Snapshot(key, section("draft", i.toLong()), codec.encodeToString(next.drafts[i])))
    }
    put(Snapshot(key, "board/prefs", codec.encodeToString(BoardPrefs(next.supported, next.example, next.blocked))))
}
