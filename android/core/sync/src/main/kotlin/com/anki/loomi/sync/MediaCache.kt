package com.anki.loomi.sync

import android.content.Context
import com.anki.loomi.database.Snapshot
import com.anki.loomi.database.TimelineDao
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

private const val POLICY = "chat.cache.rule"
internal const val DOWNLOADS = "media-downloads"
private val mediaLink = Regex("loomi://media/([A-Za-z0-9_-]{1,128})")

/** 本机管理器。下载目录只存经鉴权完整下载的副本，上传暂存、模型及主动导出不在遍历范围内。 */
class MediaCache internal constructor(
    private val sync: Sync, private val api: Api, private val context: Context, private val io: CoroutineDispatcher,
) {
    /** 交给宿主进程作用域，登录、配对变化即取消上一轮。关闭策略时不遍历文件。 */
    suspend fun observe(): Unit = withContext(io) {
        combine(sync.member, api.sessions) { who, login ->
            login?.takeIf { who.writable && who.uid == it.user.id }?.let { who to it.sessionId }
        }.distinctUntilChangedBy { it?.first?.key to it?.second }.collectLatest { identity ->
            val (who, sid) = identity ?: return@collectLatest
            while (currentCoroutineContext().isActive) {
                safely { automatic(who, sid) }
                delay(86_400_000L)
            }
        }
    }

    /** 所有调用均在切入 IO 后与当前会话复核，连接令牌轮转不能转交其他账号。 */
    private suspend fun verify(who: Membership, sid: String): Unit {
        val session = api.sessions.first()
        require(sid.isNotBlank() && session?.sessionId == sid && session.user.id == who.uid &&
            sync.member.value.key == who.key && sync.member.value.paired == who.paired)
        currentCoroutineContext().ensureActive()
    }

    /** 只允许已登录者查看自己的未配对头像，其余下载均按账号与配对隔离。 */
    suspend fun download(who: Membership, folder: DownloadFolder, id: String, refresh: Boolean = false): File =
        withContext(io) {
            val login = requireNotNull(api.sessions.first())
            val sid = login.sessionId
            verify(who, sid)
            val owner = if (who.paired) who.key else {
                require(folder == DownloadFolder.Avatar && id == login.user.avatarUrl)
                "${who.uid}/unpaired"
            }
            val dir = File(ownerDirectory(File(context.cacheDir, DOWNLOADS), owner), folder.path)
            val file = MediaUse.cached(dir, id, refresh) { staging ->
                api.downloadAttachment(id, staging, sid) {}
                verify(who, sid)
            }
            verify(who, sid)
            requireNotNull(file)
        }

    /** 仅在广场发表或账单提交成功后交接上传预览；暂存文件从不参与常规扫描。 */
    suspend fun confirmed(who: Membership, folder: DownloadFolder, id: String, source: File): File = withContext(io) {
        require(folder == DownloadFolder.Plaza || folder == DownloadFolder.Receipt)
        val root = if (folder == DownloadFolder.Receipt) {
            require(source.name.startsWith("receipt-") && source.extension == "bin")
            ownerDirectory(File(context.cacheDir, RECEIPT_DRAFTS), who.key)
        } else context.cacheDir
        require(source.parentFile == root && source.canonicalFile == context.cacheDir.canonicalFile.resolve(source.relativeTo(context.cacheDir)))
        val sid = requireNotNull(api.sessions.first()).sessionId
        require(who.writable)
        verify(who, sid)
        val dir = File(ownerDirectory(File(context.cacheDir, DOWNLOADS), who.key), folder.path)
        val file = MediaUse.cached(dir, id) { staging ->
            MediaUse.copyToStage(source, staging)
            verify(who, sid)
        }
        verify(who, sid)
        requireNotNull(file)
    }

    /** 设定只存本机加密分区，与解除配对清档共用事务边界。 */
    suspend fun configure(who: Membership, sid: String, rule: CacheRule): Unit = withContext(io) {
        sync.markerGuard(who, sid) { dao -> dao.index(Snapshot(who.key, POLICY, codec.encodeToString(rule))) }
    }

    private suspend fun TimelineDao.rule(key: String): CacheRule =
        metadata(key, POLICY)?.let { codec.decodeFromString<CacheRule>(it) } ?: CacheRule()

    /** 初始扫描在收件锁外分页执行；确认时再校验每条来源及文件身份。 */
    suspend fun preview(who: Membership, sid: String): CachePlan = withContext(io) {
        val rule = sync.markerGuard(who, sid) { it.rule(who.key) }
        val rows = mutableListOf<CacheEntry>()
        val downloads = ownerDirectory(File(context.cacheDir, DOWNLOADS), who.key)
        for (folder in DownloadFolder.entries) {
            val dir = File(downloads, folder.path)
            for (file in dir.listFiles().orEmpty()) {
                ensureActive()
                file.candidate(folder.type, folder == DownloadFolder.Reference)?.let(rows::add)
            }
        }
        val dir = ownerDirectory(File(context.cacheDir, "session-media"), who.key)
        val files = dir.listFiles().orEmpty().filter { it.extension == "bin" }.associateBy { it.nameWithoutExtension }.toMutableMap()
        if (files.isNotEmpty()) {
            val dao = sync.timeline()
            files.keys.removeAll(dao.protectedIds(context, who.key))
            val recalled = dao.recalledIDs(who.key).toSet()
            var through = Long.MAX_VALUE
            while (files.isNotEmpty() && through > 0) {
                verify(who, sid)
                val batch = dao.searchBatch(who.key, through, 200)
                if (batch.isEmpty()) break
                for (row in batch) {
                    val msg = codec.decodeFromString<Message>(row.payload)
                    if (msg.seq != row.seq || msg.id in recalled) continue
                    for ((id, type) in msg.remoteMedia(who)) {
                        val file = files.remove(id) ?: continue
                        file.candidate(type, true, ChatSource(msg.id, row.seq))?.let(rows::add)
                    }
                }
                through = batch.last().seq - 1
            }
        }
        verify(who, sid)
        CachePlan(who.key, sid, rows, rule)
    }

    /** 自动清理不会采用手动筛选条件，禁用后在途的旧策略也不能继续删除。 */
    suspend fun automatic(who: Membership, sid: String): CacheResult = withContext(io) {
        val rule = sync.markerGuard(who, sid) { it.rule(who.key) }
        if (rule.mode == CacheMode.Off) return@withContext CacheResult(0, 0)
        val plan = preview(who, sid)
        val selected = plan.entries.automatic(rule, System.currentTimeMillis())
        remove(who, sid, selected, rule)
    }

    /** 确认仅能提交本次登录、当前配对的预览，不重新扩大范围。 */
    suspend fun clear(who: Membership, sid: String, plan: CachePlan): CacheResult = withContext(io) {
        require(plan.owner == who.key && plan.session == sid)
        remove(who, sid, plan.entries, null)
    }

    /** 固定配对锁 → 收件锁 → 文件登记顺序，小批次让出收件锁以免阻塞撤回。 */
    private suspend fun remove(who: Membership, sid: String, rows: List<CacheEntry>, automatic: CacheRule?): CacheResult {
        var bytes = 0L
        var removed = 0
        for (batch in rows.chunked(32)) sync.markerGuard(who, sid) { dao ->
            if (automatic != null && dao.rule(who.key) != automatic) return@markerGuard
            val protected = if (batch.any { it.source != null }) dao.protectedIds(context, who.key) else emptySet()
            for (row in batch) {
                val source = row.source
                if (source != null) {
                    val id = row.file.nameWithoutExtension
                    if (id in protected || dao.metadata(who.key, "chat-recall/${source.message}") != null) continue
                    val msg = dao.storedPayload(who.key, source.seq)?.let { codec.decodeFromString<Message>(it) } ?: continue
                    if (msg.id != source.message || msg.seq != source.seq || msg.remoteMedia(who)[id] != row.type) continue
                }
                verify(who, sid)
                if (row.removeIfUnchanged()) {
                    bytes += row.bytes
                    removed++
                }
            }
        }
        return CacheResult(bytes, rows.size - removed)
    }
}

/** 消息已入库且仍可见才认可媒体来源。无服务端记录的上传副本即使扩展名相同也保留。 */
private fun Message.remoteMedia(who: Membership): Map<String, CacheType> = buildMap {
    if (coupleId != who.pair.id || seq <= 0 || id.isBlank() || recalledAt != null ||
        senderId.isBlank() || senderId != who.uid && senderId != who.pair.partnerId) return@buildMap
    fun kind(value: String): CacheType? = when (value) {
        "voice" -> CacheType.Voice
        "image", "sticker" -> CacheType.Image
        "video" -> CacheType.Video
        "file" -> CacheType.Document
        else -> null
    }
    mediaId?.let { media -> kind(msgType)?.let { put(media, it) } }
    for (part in chatAttachments()) {
        kind(part.kind)?.let { put(part.mediaId, it) }
        if (part.thumbId.isNotBlank()) put(part.thumbId, CacheType.Image)
    }
    quotePostMediaId?.let { put(it, CacheType.Reference) }
    quoteTxReceiptMediaId?.let { put(it, CacheType.Reference) }
}

/** 落库回执可能早于上传队列释放。排除共享 ID、失败的发件箱及旧版内嵌草稿。 */
private suspend fun TimelineDao.protectedIds(context: Context, owner: String): Set<String> = buildSet {
    for (row in pending(owner).first()) {
        val out = codec.decodeFromString<Outgoing>(row.payload)
        add(out.mediaId)
        add(out.quotePostMediaId)
        add(out.quoteTxReceiptMediaId)
        mediaLink.findAll(out.contentMd).forEach { add(it.groupValues[1]) }
    }
    for (job in decodeLedger(metadata(owner, MEDIA_JOBS)).jobs) {
        add(job.message.mediaId)
        for (part in job.parts) {
            add(part.pick.mediaId)
            part.uploaded?.let { add(it.mediaId); add(it.thumbId) }
        }
    }
    val draft = metadata(owner, "chat.editor")
        ?: context.getSharedPreferences("loomi_chat_drafts", Context.MODE_PRIVATE).getString(owner, null)
    if (draft != null) {
        mediaLink.findAll(draft).forEach { add(it.groupValues[1]) }
        Regex(""""(?:mediaId|media_id)"\s*:\s*"([A-Za-z0-9_-]+)"""").findAll(draft).forEach { add(it.groupValues[1]) }
    }
}
