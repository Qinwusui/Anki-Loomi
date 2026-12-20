package com.anki.loomi.database

import android.content.Context
import java.io.File
import java.util.Base64
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import androidx.room.*
import androidx.room.Transaction as Atomic
import com.anki.loomi.model.Transaction
import com.anki.loomi.model.*
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory

private val mediaLink = Regex("loomi://media/([a-zA-Z0-9_-]+)")
private val mediaName = Regex("[A-Za-z0-9_-]{1,128}")

/** 缓存名称仅来自协议允许的 ID，绝不拼接附件名或原始路径。 */
private fun Message.cacheIds(): Set<String> = buildSet {
    mediaId?.let(::add)
    quotePostMediaId?.let(::add)
    quoteTxReceiptMediaId?.let(::add)
    for (item in chatAttachments()) {
        add(item.mediaId)
        add(item.thumbId)
    }
    for (match in mediaLink.findAll(contentMd)) add(match.groupValues[1])
    removeAll { !mediaName.matches(it) }
}

/** 每条消息和游标都限定在同一账号和配对内。 */
@Entity(primaryKeys = ["owner", "seq"])
data class StoredMessage(val owner: String, val seq: Long, val payload: String)
@Entity
data class Cursor(@PrimaryKey val owner: String, val seq: Long)
@Entity
data class Outbox(@PrimaryKey val clientId: String, val owner: String, val payload: String,
    val queued: Long = System.currentTimeMillis(), val failed: Boolean = false)

/** 只保存最近一次完整查询，空数组也应覆盖上一次结果。 */
@Entity(primaryKeys = ["owner", "section"])
data class Snapshot(val owner: String, val section: String, val payload: String)

/** 仅在查询期间联表，不保存预览。 */
data class StarRecord(val reference: String, val original: String)

@Dao
interface TimelineDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun enqueue(row: Outbox): Long
    @Query("SELECT * FROM Outbox WHERE owner=:key AND failed=0 ORDER BY queued, rowid LIMIT 1")
    suspend fun next(key: String): Outbox?
    @Query("SELECT * FROM Outbox WHERE owner=:key ORDER BY queued, rowid")
    fun pending(key: String): Flow<List<Outbox>>
    /** 生活页只读取计数，避免收集消息正文。 */
    @Query("SELECT COUNT(*) FROM Outbox WHERE owner=:key AND failed=1")
    fun failedCount(key: String): Flow<Int>
    @Query("UPDATE Outbox SET failed=:failed WHERE clientId=:id")
    suspend fun setFailed(id: String, failed: Boolean)
    @Query("DELETE FROM Outbox WHERE clientId=:id")
    suspend fun remove(id: String)
    @Query("SELECT seq FROM Cursor WHERE owner=:key")
    suspend fun last(key: String): Long?
    @Query("SELECT * FROM StoredMessage WHERE owner=:key ORDER BY seq DESC")
    fun messages(key: String): Flow<List<StoredMessage>>
    @Query("SELECT * FROM StoredMessage WHERE owner=:key ORDER BY seq DESC LIMIT :limit")
    fun messagesPaged(key: String, limit: Int): Flow<List<StoredMessage>>
    /** 沿账号与序号主键向前分页。搜索条件不进入数据库，排除未发送计划和发件箱。 */
    @Query("SELECT * FROM StoredMessage WHERE owner=:owner AND seq<=:through ORDER BY seq DESC LIMIT :limit")
    suspend fun searchBatch(owner: String, through: Long, limit: Int): List<StoredMessage>
    @Query("SELECT count(*) FROM StoredMessage WHERE owner=:key")
    fun messageCount(key: String): Flow<Int>
    /** 只投影序号，不把整段聊天正文载入内存；累计水位以下不再参与统计。 */
    @Query("""SELECT seq FROM StoredMessage WHERE owner=:owner AND seq>:floor
        AND json_extract(payload,'$.sender_id')=:sender
        AND json_extract(payload,'$.read_at') IS NULL AND json_extract(payload,'$.recalled_at') IS NULL
        AND coalesce(json_extract(payload,'$.msg_type'),'') != 'system' ORDER BY seq""")
    fun unreadSequences(owner: String, sender: String, floor: Long): Flow<List<Long>>

    @Query("""SELECT max(seq) FROM StoredMessage WHERE owner=:owner
        AND json_extract(payload,'$.sender_id')=:sender AND json_extract(payload,'$.read_at') IS NOT NULL""")
    suspend fun lastRead(owner: String, sender: String): Long?

    @Query("SELECT count(*) FROM StoredMessage WHERE owner=:owner AND seq>=:seq")
    suspend fun windowSize(owner: String, seq: Long): Int

    @Query("SELECT seq FROM StoredMessage WHERE owner=:owner AND json_extract(payload,'$.id')=:id LIMIT 1")
    suspend fun sequenceOf(owner: String, id: String): Long?

    @Query("""SELECT * FROM StoredMessage WHERE owner=:owner AND seq<=:seq
        AND json_extract(payload,'$.read_at') IS NULL ORDER BY seq DESC""")
    suspend fun recentUpTo(owner: String, seq: Long): List<StoredMessage>
    @Query("SELECT * FROM StoredMessage WHERE owner=:owner AND payload LIKE '%' || :token || '%' LIMIT 5")
    suspend fun findByToken(owner: String, token: String): List<StoredMessage>
    /** 离线时只回查还在等待评价的旧卡片，避免全量拉取。 */
    @Query("""SELECT min(seq) FROM StoredMessage WHERE owner=:key AND
        json_extract(json_extract(payload,'$.bot_card'),'$.pending')=1""")
    suspend fun pendingReview(key: String): Long?
    @Upsert suspend fun put(row: StoredMessage)
    @Query("SELECT payload FROM StoredMessage WHERE owner=:owner AND seq=:seq")
    suspend fun storedPayload(owner: String, seq: Long): String?
    @Upsert suspend fun advance(row: Cursor)

    /** 局部更新已读回执，避免触发全量历史重拉。 */
    @Atomic
    suspend fun markReadUpTo(owner: String, readerUid: String, seq: Long, readAt: Long) {
        for (row in recentUpTo(owner, seq)) {
            val msg = codec.decodeFromString<Message>(row.payload)
            if (msg.senderId != readerUid && msg.readAt == null) {
                put(StoredMessage(owner, msg.seq, codec.encodeToString(msg.copy(readAt = readAt))))
            }
        }
    }

    /** 清理范围与生活档案一致，保留当前配对及本机其他账号。 */
    @Query("DELETE FROM StoredMessage WHERE substr(owner,1,length(:uid)+1)=:uid || '/' AND owner!=:keep")
    suspend fun clearMessages(uid: String, keep: String): Unit
    @Query("DELETE FROM Outbox WHERE substr(owner,1,length(:uid)+1)=:uid || '/' AND owner!=:keep")
    suspend fun clearPending(uid: String, keep: String): Unit
    @Query("DELETE FROM Cursor WHERE substr(owner,1,length(:uid)+1)=:uid || '/' AND owner!=:keep")
    suspend fun clearCursors(uid: String, keep: String): Unit
    @Query("""DELETE FROM Snapshot WHERE substr(owner,1,length(:uid)+1)=:uid || '/' AND owner!=:keep
        AND (section GLOB 'chat-star/*' OR section GLOB 'chat-recall/*' OR section GLOB 'receipt.*'
        OR section GLOB 'chat-create/*' OR section GLOB 'chat-gif/*' OR section GLOB 'chat-purge/*' OR section GLOB 'chat-day-denied/*' OR section GLOB 'chat-editor/*' OR section IN ('chat.editor', 'chat.restored', 'chat.media.jobs', 'chat.cache.rule', 'chat.read.progress', 'chat.markers', 'chat.marker-notice'))""")
    suspend fun clearChatMetadata(uid: String, keep: String): Unit

    /** 已在线确认的归档才允许原文、索引、撤回标记与待发送记录一并销毁。 */
    @Atomic
    suspend fun clearOldChat(uid: String, keep: String): Unit {
        clearMessages(uid, keep)
        clearPending(uid, keep)
        clearCursors(uid, keep)
        clearChatMetadata(uid, keep)
    }

    /** 服务器已核实配对归属。按 owner 整体清除，不依赖各功能维护分区名清单。 */
    @Query("DELETE FROM Snapshot WHERE substr(owner,1,length(:uid)+1)=:uid || '/' AND owner!=:keep")
    suspend fun clearArchivedSnapshots(uid: String, keep: String): Unit

    /** 与收件、回执共用事务，避免中断后只清掉部分旧档。 */
    @Atomic
    suspend fun clearArchived(uid: String, keep: String): Unit {
        clearMessages(uid, keep)
        clearPending(uid, keep)
        clearCursors(uid, keep)
        clearArchivedSnapshots(uid, keep)
    }

    /** 收藏与撤回共用同一个账户分区和 Room 事务。预览仅从实时原件解析。 */
    @Query("""SELECT s.payload AS reference,m.payload AS original FROM Snapshot s JOIN StoredMessage m
        ON m.owner=s.owner AND m.seq=json_extract(s.payload,'$.seq')
        WHERE s.owner=:owner AND s.section GLOB 'chat-star/*'
        AND json_extract(m.payload,'$.id')=json_extract(s.payload,'$.message')
        AND json_extract(m.payload,'$.recalled_at') IS NULL ORDER BY m.seq DESC,s.section""")
    fun stars(owner: String): Flow<List<StarRecord>>

    @Query("SELECT payload FROM Snapshot WHERE owner=:owner AND section=:section")
    suspend fun metadata(owner: String, section: String): String?

    /** 合并通知只有一条。归属与消息编号只写入加密库，不出现在系统通知数据中。 */
    @Query("SELECT * FROM Snapshot WHERE section='chat.marker-notice' LIMIT 1")
    suspend fun markerNotice(): Snapshot?

    /** 切换归属时同时替换记录，避免进程中断留下两套引用。 */
    @Atomic
    suspend fun saveMarkerNotice(owner: String, ids: Set<String>): Unit {
        val before = markerNotice()
        if (before != null && before.owner != owner) dropIndex(before.owner, before.section)
        index(Snapshot(owner, "chat.marker-notice", codec.encodeToString(ids)))
    }

    /** 只观察本账号配对的加密引用，原文另行读取。 */
    @Query("SELECT payload FROM Snapshot WHERE owner=:owner AND section='chat.markers'")
    fun observeMarkers(owner: String): Flow<String?>

    /** 事务中重读最新快照，避免刷新覆盖离线修改。 */
    suspend fun markerBook(owner: String): ChatMarkers =
        metadata(owner, "chat.markers")?.let { codec.decodeFromString<ChatMarkers>(it) } ?: ChatMarkers()

    /** 在途的共同置顶响应不允许恢复已知撤回。 */
    @Query("SELECT substr(section,13) FROM Snapshot WHERE owner=:owner AND section GLOB 'chat-recall/*'")
    suspend fun recalledIDs(owner: String): List<String>

    @Upsert suspend fun index(row: Snapshot): Unit

    @Query("DELETE FROM Snapshot WHERE owner=:owner AND section=:section")
    suspend fun dropIndex(owner: String, section: String): Unit

    @Query("DELETE FROM Snapshot WHERE owner=:owner AND section GLOB 'chat-star/*/false'")
    suspend fun dropRemoteStars(owner: String): Unit

    /** 本机编辑必须匹配现有版本。刷新只替换线上版本，不能擦掉离线草稿。 */
    @Atomic
    suspend fun saveStars(owner: String, remote: List<ChatStar>?, before: ChatStar?, local: ChatStar?): Unit {
        if (before != null) {
            require(before.local && metadata(owner, "chat-star/${before.key}") == codec.encodeToString(before))
            dropIndex(owner, "chat-star/${before.key}")
        }
        if (remote != null) {
            dropRemoteStars(owner)
            for (row in remote) {
                require(!row.local && row.message.isNotBlank() && row.seq > 0)
                if (metadata(owner, "chat-recall/${row.message}") == null)
                    index(Snapshot(owner, "chat-star/${row.key}", codec.encodeToString(row)))
            }
        }
        if (local != null) {
            val message = codec.decodeFromString<Message>(requireNotNull(storedPayload(owner, local.seq)))
            require(local.local && local.tags.length <= 100 && message.id == local.message &&
                message.recalledAt == null && metadata(owner, "chat-star/${local.key}") == null)
            index(Snapshot(owner, "chat-star/${local.key}", codec.encodeToString(local)))
        }
    }

    @Query("""DELETE FROM Snapshot WHERE owner=:owner AND section GLOB 'chat-star/*'
        AND json_extract(payload,'$.message')=:id""")
    suspend fun removeStars(owner: String, id: String): Unit

    @Query("""UPDATE StoredMessage SET payload=json_set(json_remove(payload,'$.quote_msg_id'),'$.day_excluded',1)
        WHERE owner=:owner AND json_extract(payload,'$.quote_msg_id')=:id""")
    suspend fun unlinkReplies(owner: String, id: String): Unit

    @Query("""UPDATE Outbox SET payload=json_set(json_remove(payload,'$.quote_msg_id'),'$.msg_type','markdown')
        WHERE owner=:owner AND json_extract(payload,'$.quote_msg_id')=:id""")
    suspend fun unlinkPending(owner: String, id: String): Unit

    /** 仅删除或发布目标时读取引用编号，不读取聊天内容。 */
    @Query("SELECT * FROM Snapshot WHERE owner=:owner AND section GLOB 'chat-create/*'")
    suspend fun creationLinks(owner: String): List<Snapshot>

    /** 旧服按已关联来源所在的历史页核对撤回。 */
    @Query("""SELECT json_extract(payload,'$.seq') FROM Snapshot
        WHERE owner=:owner AND section GLOB 'chat-create/*'""")
    suspend fun creationSequences(owner: String): List<Long>

    /** 与撤回占位同事务创建，进程中断后只需重试这些不含原文的 ID。 */
    @Query("SELECT * FROM Snapshot WHERE section GLOB 'chat-purge/*'")
    suspend fun pendingPurges(): List<Snapshot>

    /** 先于原消息到达的撤回也要落盘。按精确 ID 查找，不受同一消息被多次引用影响。 */
    @Atomic
    suspend fun markRecalled(owner: String, msgId: String, recalledAt: Long): Unit {
        if (metadata(owner, "chat-recall/$msgId") != null) return
        index(Snapshot(owner, "chat-recall/$msgId", recalledAt.toString()))
        // Even a tombstone arriving before the message must invalidate its private derivatives.
        metadata(owner, "assistant-memories")?.let { raw ->
            val book = codec.decodeFromString<MemoryBook>(raw)
            val next = book.recall(msgId)
            if (next != book) index(Snapshot(owner, "assistant-memories", codec.encodeToString(next)))
        }
        removeStars(owner, msgId)
        val markers = markerBook(owner)
        val remaining = markers.without(msgId)
        if (remaining != markers) index(Snapshot(owner, "chat.markers", codec.encodeToString(remaining)))
        dropIndex(owner, "chat-create/$msgId")
        dropIndex(owner, "receipt.$msgId")
        unlinkReplies(owner, msgId)
        unlinkPending(owner, msgId)
        val seq = sequenceOf(owner, msgId) ?: return
        val msg = codec.decodeFromString<Message>(requireNotNull(storedPayload(owner, seq)))
        val media = msg.cacheIds()
        if (media.isNotEmpty()) index(Snapshot(owner, "chat-purge/$msgId", codec.encodeToString(media)))
        put(StoredMessage(owner, seq, codec.encodeToString(msg.tombstone(msg.recalledAt ?: recalledAt))))
    }

    /** 包括连续游标之后的乱序回执，防止旧载荷覆盖已知排除位。 */
    @Query("SELECT max(seq) FROM StoredMessage WHERE owner=:owner")
    suspend fun highestStored(owner: String): Long?

    /** HTTP 发送回执可能先于旧消息到达，游标只能沿连续前缀推进。 */
    @Atomic
    suspend fun receive(owner: String, messages: List<Message>) {
        var seq = last(owner) ?: 0
        var storedThrough = highestStored(owner) ?: 0
        for (incoming in messages) {
            incoming.recalledAt?.let { markRecalled(owner, incoming.id, it) }
            val removed = metadata(owner, "chat-recall/${incoming.id}")?.toLong()
            val message = when {
                removed != null -> incoming.tombstone(removed)
                incoming.quoteMsgId != null && metadata(owner, "chat-recall/${incoming.quoteMsgId}") != null ->
                    incoming.copy(quoteMsgId = null, dayExcluded = 1)
                else -> incoming
            }
            // 在线卡片的 HTTP 回执可能晚于推送、已读或撤回，不能让旧回执复活消息。
            val previous = if (message.botCard != null || message.seq <= storedThrough || message.cycleCard == 1 || !message.attachmentsJson.isNullOrEmpty()) storedPayload(owner, message.seq)?.let {
                codec.decodeFromString<Message>(it)
            } else null
            if (previous?.recalledAt == null) {
                // 防止延迟的初始推送覆盖已完成的评价。
                if (message.chatCard()?.pending == true && previous?.chatCard()?.pending == false) {
                    if (message.seq == seq + 1) seq++
                    continue
                }
                val value = if (previous?.readAt != null && message.readAt == null)
                    message.copy(readAt = previous.readAt) else message
                // 断线重放或旧版本响应不得让已知受限消息重新出现在离线回看。
                val kept = if (previous != null && previous.dayExcluded != 0) value.copy(dayExcluded = 1) else value
                put(StoredMessage(owner, message.seq, codec.encodeToString(kept)))
                storedThrough = maxOf(storedThrough, message.seq)
            }
            remove(message.clientMsgId)
            if (message.seq == seq + 1) seq++
        }
        advance(Cursor(owner, seq))
    }
}

/** 账本请求发出前仅记录批次行和已入账流水的稳定编号。 */
data class SavedReceipt(val section: String, val transactionId: String)

@Dao
interface ArchiveDao {
    @Upsert suspend fun put(row: Snapshot)
    @Query("SELECT payload FROM Snapshot WHERE owner=:key AND section=:section")
    suspend fun read(key: String, section: String): String?

    /** 本人确认放弃无法读取的编辑稿时，连同其图块清除，保留待取副本和发件箱。 */
    @Query("DELETE FROM Snapshot WHERE owner=:key AND (section='chat.editor' OR section GLOB 'chat-editor/*')")
    suspend fun clearEditor(key: String): Unit

    /** SQLCipher 按笔保存，按配对分区。单行始终小于 CursorWindow。 */
    @Query("SELECT payload FROM Snapshot WHERE owner=:key AND section GLOB 'board/row/*' ORDER BY section")
    suspend fun boardRows(key: String): List<String>

    @Query("SELECT payload FROM Snapshot WHERE owner=:key AND section GLOB 'board/draft/*' ORDER BY section")
    suspend fun boardDrafts(key: String): List<String>

    /** 只删除已确认或已另存的一笔，其他待发笔画保留原记录。 */
    @Query("DELETE FROM Snapshot WHERE owner=:key AND section='board/draft/' || :id")
    suspend fun deleteBoardDraft(key: String, id: String): Unit

    /** 仅首次升级旧版按下标存储的草稿时使用。 */
    @Query("DELETE FROM Snapshot WHERE owner=:key AND section GLOB 'board/draft/*'")
    suspend fun clearBoardDrafts(key: String): Unit

    /** 只取分块的任务键，队列恢复时不把媒体内容装入内存。 */
    @Query("""SELECT DISTINCT substr(section,10,instr(substr(section,10),'/')-1) FROM Snapshot
        WHERE owner=:key AND section GLOB 'chat-gif/*/*'""")
    suspend fun gifIds(key: String): List<String>

    /** 精确匹配本配对的单条任务，不接受通配符。 */
    @Query("DELETE FROM Snapshot WHERE owner=:key AND instr(section,'chat-gif/' || :id || '/')=1")
    suspend fun deleteGif(key: String, id: String): Unit

    /** 内容按行加密，单个附件以 192 KiB 分块，避免超出 CursorWindow。 */
    @Query("SELECT payload FROM Snapshot WHERE owner=:key AND section GLOB 'scheduled/*'")
    suspend fun scheduledRows(key: String): List<String>

    /** 正文和附件一起删除。 */
    @Query("DELETE FROM Snapshot WHERE owner=:key AND (section='scheduled/' || :id OR section GLOB 'scheduled-part/' || :id || '/*')")
    suspend fun deleteScheduled(key: String, id: String): Unit

    /** 改期仅重命名原加密分块，不解密或复制大附件。 */
    @Query("""UPDATE Snapshot SET section='scheduled-part/' || :next || substr(section,length('scheduled-part/' || :old)+1)
        WHERE owner=:key AND section GLOB 'scheduled-part/' || :old || '/*'""")
    suspend fun moveScheduledParts(key: String, old: String, next: String): Int

    /** 仅在服务器原子关闭原编号之后改写计划。断电后保留完整的原计划或新计划。 */
    @Atomic
    suspend fun replaceScheduled(key: String, old: ScheduledChat, next: ScheduledChat): Unit {
        check(old.id != next.id && old.awaitingReceipt)
        check(read(key, "scheduled/${old.id}")?.let { codec.decodeFromString<ScheduledChat>(it) } == old)
        check(read(key, "scheduled/${next.id}") == null)
        if (old.prepared != null) check(moveScheduledParts(key, old.id, next.id) > 0)
        saveScheduled(key, next, null)
        deleteScheduled(key, old.id)
    }

    /** 在 SQLCipher 事务中先写附件后写索引，中断时不会留下半份计划。 */
    @Atomic
    suspend fun saveScheduled(key: String, row: ScheduledChat, file: File?): Unit {
        if (file != null) {
            check(file.length() == row.prepared?.sizeBytes)
            file.inputStream().buffered().use { input ->
                val buffer = ByteArray(192 * 1024)
                var index = 0
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = input.read(buffer)
                    if (n < 0) break
                    val chunk = Base64.getEncoder().encodeToString(buffer.copyOf(n))
                    put(Snapshot(key, "scheduled-part/${row.id}/${index++}", chunk))
                }
            }
        }
        put(Snapshot(key, "scheduled/${row.id}", codec.encodeToString(row)))
    }

    /** 只观察本人当前配对的通知草稿，供导入卡片展示待核对总数。 */
    @Query("SELECT payload FROM Snapshot WHERE owner=:key AND section='bill-notices'")
    fun observePaymentInbox(key: String): Flow<String?>

    /** 导入按行归档，整批首次写入使用同一个 Room 事务。 */
    @Upsert suspend fun saveBillImports(rows: List<Snapshot>): Unit

    /** 一条记录仅占一个结果行，避免大文件超出 CursorWindow 单行限制。 */
    @Query("SELECT payload FROM Snapshot WHERE owner=:key AND section GLOB 'bill-import/*' ORDER BY rowid DESC")
    suspend fun billImports(key: String): List<String>

    /** 排除未决行。避免每次刷新将整个历史账单和商户信息加载到内存。 */
    @Query("""SELECT section, json_extract(payload,'$.transaction.id') AS transactionId
        FROM Snapshot WHERE owner=:key AND section GLOB 'bill-import/*'
        AND CASE WHEN json_valid(payload) THEN json_extract(payload,'$.stage')='Saved'
            AND length(json_extract(payload,'$.transaction.id'))>0 ELSE 0 END""")
    suspend fun savedReceipts(key: String): List<SavedReceipt>

    /** 同一导入批次内的对账补差，账本刷新无需反序列化所有文件与通知记录。 */
    @Query("SELECT payload FROM Snapshot WHERE owner=:key AND section GLOB 'bill-import/reconcile-*/*'")
    suspend fun corrections(key: String): List<String>

    /** 仅清理本账号已解除的配对，不影响其他用户和其他档案。 */
    @Query("DELETE FROM Snapshot WHERE substr(owner,1,length(:uid)+1)=:uid || '/' AND owner!=:keep AND (section GLOB 'bill-import/*' OR section IN ('accounts','transactions','bill-notices','budgets','recurring','assets','jars','places'))")
    suspend fun clearOldFinance(uid: String, keep: String): Unit

    /** 收藏索引、图片与目标一并提交，移除图片或删除条目时不留旧副本。 */
    @Atomic
    suspend fun saveFavorites(rows: List<Snapshot>, removePhoto: String?): Unit {
        if (removePhoto != null) deleteFavoritePhoto(rows.first().owner, removePhoto)
        saveBillImports(rows)
    }

    @Query("DELETE FROM Snapshot WHERE owner=:key AND section='favorite-photo/' || :id")
    suspend fun deleteFavoritePhoto(key: String, id: String): Unit

    /** 删除当前用户已解除配对的生活档案及分行保存的收藏图片。 */
    @Query("DELETE FROM Snapshot WHERE substr(owner,1,length(:uid)+1)=:uid || '/' AND owner!=:keep AND (section GLOB 'board/*' OR section GLOB 'scheduled/*' OR section GLOB 'scheduled-part/*' OR section GLOB 'favorite-photo/*' OR section IN ('assistant-memories','desk','favorites','life-home','life-edits','line-records','anniversaries','calendar','device-calendar','todos','chores','habits','travel'))")
    suspend fun clearOldLife(uid: String, keep: String): Unit

    /** posts 的最近一次同步结果。 */
    suspend fun posts(key: String): List<Post>? =
        read(key, "posts")?.let { codec.decodeFromString<List<Post>>(it) }
    suspend fun savePosts(key: String, value: List<Post>): Unit =
        put(Snapshot(key, "posts", codec.encodeToString(value)))
    /** reactions 的最近一次同步结果。 */
    suspend fun reactions(key: String): List<Reaction>? =
        read(key, "reactions")?.let { codec.decodeFromString<List<Reaction>>(it) }
    suspend fun saveReactions(key: String, value: List<Reaction>): Unit =
        put(Snapshot(key, "reactions", codec.encodeToString(value)))

    /** 每个账号与配对只记录最近一次删除的版本，刷新发起前读取。 */
    suspend fun plazaRevision(key: String): String? = read(key, "plaza-revision")

    /** 删除确认后同时清除说说和回复，撤销已发出刷新请求的写入资格。 */
    @Atomic
    suspend fun removePost(key: String, id: String): Unit {
        savePosts(key, posts(key).orEmpty().filterNot { it.id == id })
        saveReactions(key, reactions(key).orEmpty().filterNot { it.postId == id })
        put(Snapshot(key, "plaza-revision", messageKey()))
    }

    /** 版本核对与整组替换在同一事务内，避免迟到的旧页面覆盖删除结果。 */
    @Atomic
    suspend fun savePlaza(key: String, revision: String?, posts: List<Post>, replies: List<Reaction>): Boolean {
        if (plazaRevision(key) != revision) return false
        savePosts(key, posts)
        saveReactions(key, replies)
        return true
    }

    /** accounts 的最近一次同步结果。 */
    suspend fun accounts(key: String): List<Account>? =
        read(key, "accounts")?.let { codec.decodeFromString<List<Account>>(it) }
    suspend fun saveAccounts(key: String, value: List<Account>): Unit =
        put(Snapshot(key, "accounts", codec.encodeToString(value)))
    /** transactions 的最近一次同步结果。 */
    suspend fun transactions(key: String): List<Transaction>? =
        read(key, "transactions")?.let { codec.decodeFromString<List<Transaction>>(it) }
    suspend fun saveTransactions(key: String, value: List<Transaction>): Unit =
        put(Snapshot(key, "transactions", codec.encodeToString(value)))
    /** anniversaries 的最近一次同步结果。 */
    suspend fun anniversaries(key: String): List<Entry>? =
        read(key, "anniversaries")?.let { codec.decodeFromString<List<Entry>>(it) }
    suspend fun saveAnniversaries(key: String, value: List<Entry>): Unit =
        put(Snapshot(key, "anniversaries", codec.encodeToString(value)))
    /** 升级后删除旧位置快照，避免离线重放已撤回的信息。 */
    @Query("DELETE FROM Snapshot WHERE section='presence'")
    suspend fun clearPresence(): Unit
    /** capsules 的最近一次同步结果。 */
    suspend fun capsules(key: String): List<Entry>? =
        read(key, "capsules")?.let { codec.decodeFromString<List<Entry>>(it) }
    suspend fun saveCapsules(key: String, value: List<Entry>): Unit =
        put(Snapshot(key, "capsules", codec.encodeToString(value)))
    /** wishes 的最近一次同步结果。 */
    suspend fun wishes(key: String): List<Entry>? =
        read(key, "wishes")?.let { codec.decodeFromString<List<Entry>>(it) }
    suspend fun saveWishes(key: String, value: List<Entry>): Unit =
        put(Snapshot(key, "wishes", codec.encodeToString(value)))
}

@Database(entities = [StoredMessage::class, Cursor::class, Outbox::class, Snapshot::class],
    version = 1, exportSchema = false)
abstract class LoomiDatabase : RoomDatabase() {
    abstract fun timeline(): TimelineDao
    abstract fun archive(): ArchiveDao
}

/** 挂起式单例，避免在主线程同步加载原生库或读取密钥。 */
class Storage(private val context: Context, private val vault: Vault, private val io: CoroutineDispatcher) {
    private val lock = Mutex()
    private var db: LoomiDatabase? = null
    suspend fun open(): LoomiDatabase = lock.withLock {
        db ?: withContext(io) {
            System.loadLibrary("sqlcipher")
            val factory = SupportOpenHelperFactory(vault.passphrase())
            Room.databaseBuilder(context, LoomiDatabase::class.java, "loomi.db")
                .openHelperFactory(factory).build()
        }.also { db = it }
    }
}
