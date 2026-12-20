package com.anki.loomi.sync

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.anki.loomi.database.Snapshot
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** 同一次 Room 写入完成任务删除和取消登记，进程中断后只清理，不重传。 */
internal data class TransferLedger(val jobs: List<MediaTransfer>, val pendingCancels: Set<String> = emptySet()) {
    /** 复用模型模块的序列化器，取消记录仅含当前配对的消息标识。 */
    fun encode(): String = codec.encodeToString(jobs to pendingCancels)
}

/** 恢复已存任务，兼容不含取消登记的列表快照。 */
internal fun decodeLedger(payload: String?): TransferLedger {
    if (payload == null) return TransferLedger(emptyList())
    if (payload.trimStart().startsWith("[")) return TransferLedger(codec.decodeFromString(payload))
    val (jobs, pending) = codec.decodeFromString<Pair<List<MediaTransfer>, Set<String>>>(payload)
    return TransferLedger(jobs, pending)
}

/** 只有具备显式许可的任务才能在进程重启后自动恢复。 */
internal enum class ResumeMarker { Allowed, Failed, Cancelled }

/** 上传任务的外部操作边界，便于在无设备环境下验证中断、进度和认证切换。 */
internal interface TransferStore {
    /** 当前账号与配对。 */
    val member: StateFlow<Membership>
    /** 登录身份，退出时为 null。 */
    val sessions: Flow<Session?>
    /** 已由实时推送或补拉写入本机的消息回执。 */
    val receipts: Flow<Message>
    /** 查询已提交消息，弥补进程结束、断网等导致的回执丢失。 */
    suspend fun delivered(member: Membership, id: String): Boolean
    /** 读取与加密快照独立的恢复许可，缺失时只能手动重试。 */
    fun marker(job: MediaTransfer): ResumeMarker
    /** 标记只使用应用私有目录和随机标识，不写入正文或来源。 */
    fun mark(job: MediaTransfer, state: ResumeMarker): Unit
    /** 读取指定身份的未结束消息。 */
    suspend fun read(owner: String): TransferLedger
    /** 原子替换同一身份的加密任务快照。 */
    suspend fun write(owner: String, ledger: TransferLedger, gif: GifChange? = null): Unit
    /** 为等待准备的来源保留跨进程读取权限。 */
    suspend fun retain(jobs: List<MediaTransfer>): Unit
    /** 在消息独有的目录准备指定序号的附件。 */
    suspend fun prepare(job: MediaTransfer, index: Int): PreparedMedia
    /** 上传单个分片，进度取值 0 到 100。 */
    suspend fun upload(identity: MediaSession, id: String, index: Int, part: PreparedMedia,
        progress: (Int) -> Unit): ChatAttachment
    /** 提交已上传的全部分片并接收入库。 */
    suspend fun send(identity: MediaSession, job: MediaTransfer, outgoing: Outgoing, ids: List<String>): Unit
    /** 标签是可选信息，任何失败都不改变已完成的附件发送状态。 */
    suspend fun tagImages(identity: MediaSession, job: MediaTransfer): Unit = Unit
    /** 释放任务独占的临时文件及权限。 */
    suspend fun release(job: MediaTransfer, remaining: List<MediaTransfer>): Unit
    /** 请求服务端清理未提交的分片。 */
    suspend fun cancel(identity: MediaSession, id: String): Unit
}

internal const val MEDIA_JOBS = "chat.media.jobs"
private val safeSegment = Regex("[A-Za-z0-9_-]+")

/** 仅使用服务器身份和本地生成的消息标识作为路径段，禁止使用附件名拼接路径。 */
internal fun ownerDirectory(parent: File, owner: String): File {
    val segments = owner.split('/')
    require(segments.size == 2 && segments.all { safeSegment.matches(it) })
    return File(parent, owner)
}

/** 应用私有目录承载可恢复原件；Room 加密快照只保存索引、元数据和消息。 */
internal class AndroidTransferStore(
    private val context: Context,
    private val sync: Sync,
    private val api: Api,
) : TransferStore {
    override val member: StateFlow<Membership> = sync.member
    override val sessions: Flow<Session?> = api.sessions
    override val receipts: Flow<Message> = sync.deliveredMedia

    override suspend fun delivered(member: Membership, id: String): Boolean = sync.mediaDelivered(member, id)

    override fun marker(job: MediaTransfer): ResumeMarker {
        val dir = staging(job)
        return when {
            File(dir, "cancelled").isFile -> ResumeMarker.Cancelled
            File(dir, "resume").isFile -> ResumeMarker.Allowed
            else -> ResumeMarker.Failed
        }
    }

    /** 取消时优先重命名已有许可，磁盘满时也尽量无需分配新文件。 */
    override fun mark(job: MediaTransfer, state: ResumeMarker): Unit {
        val dir = staging(job)
        val permit = File(dir, "resume")
        val cancelled = File(dir, "cancelled")
        when (state) {
            ResumeMarker.Allowed -> {
                if (!dir.isDirectory && !dir.mkdirs()) throw IOException()
                if (cancelled.exists() || (!permit.createNewFile() && !permit.isFile)) throw IOException()
            }
            ResumeMarker.Failed -> if (permit.exists() && !permit.delete()) throw IOException()
            ResumeMarker.Cancelled -> {
                if (permit.renameTo(cancelled)) return
                if (permit.exists() && !permit.delete()) throw IOException()
                if (dir.isDirectory && !cancelled.isFile) cancelled.createNewFile()
            }
        }
    }

    /** 仅清理原配对没有任务索引的成品；不读取原件，不碰普通附件或编辑草稿。 */
    override suspend fun read(owner: String): TransferLedger {
        val dao = sync.archive()
        val ledger = decodeLedger(dao.read(owner, MEDIA_JOBS))
        val active = ledger.jobs.filter { it.owner == owner && it.generatedImage && it.id !in ledger.pendingCancels }
            .mapTo(mutableSetOf()) { it.id }
        for (id in dao.gifIds(owner)) if (id !in active) dao.deleteGif(owner, id)
        // 旧开发格式的独占目录不作为恢复来源。新队列目录只存无内容的许可标记。
        val root = ownerDirectory(File(context.noBackupFilesDir, "chat-media"), owner)
        root.listFiles()?.forEach { dir ->
            if (File(dir, "generated-gif").isFile) dir.deleteRecursively()
        }
        return ledger
    }

    override suspend fun write(owner: String, ledger: TransferLedger, gif: GifChange?): Unit =
        sync.persistMedia(Snapshot(owner, MEDIA_JOBS, ledger.encode()), gif)

    override suspend fun retain(jobs: List<MediaTransfer>): Unit {
        for (part in jobs.flatMap { it.parts }.distinctBy { it.pick.uri }) {
            val uri = Uri.parse(part.pick.uri)
            if (uri.scheme != "content" || uri.authority == "${context.packageName}.fileprovider") continue
            // 部分提供者只授予临时权限，仍可在本次进程内将内容复制到私有目录。
            safely { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
    }

    /** 准备结果不放进可能在进程退出后被系统回收的缓存。 */
    private fun staging(job: MediaTransfer): File {
        require(safeSegment.matches(job.id))
        val root = ownerDirectory(File(context.noBackupFilesDir, "chat-media"), job.owner)
        return File(root, job.id)
    }

    override suspend fun prepare(job: MediaTransfer, index: Int): PreparedMedia {
        val pick = job.parts[index].pick
        // 成品和预览已经与任务一并写入 SQLCipher，描述中只保留逻辑键。
        if (job.generatedImage) {
            require(index == 0 && pick.kind == "image" && pick.mime in setOf("image/gif", "image/png"))
            return PreparedMedia(pick.uri, name = pick.name, mime = pick.mime, kind = pick.kind, sizeBytes = pick.sizeBytes)
        }
        val uri = Uri.parse(pick.uri)
        if (uri.scheme == "file") {
            val drafts = ownerDirectory(File(context.filesDir, "chat-drafts"), job.owner).canonicalFile
            val source = File(uri.path.orEmpty()).canonicalFile
            require(source.parentFile == drafts && source.extension == "bin")
        }
        return prepareMedia(context, pick, File(staging(job), index.toString()))
    }

    /** 配对变为只读或切换时拒绝继续发起请求，网络层再核对登录会话。 */
    private suspend fun checkIdentity(identity: MediaSession): Unit {
        currentCoroutineContext().ensureActive()
        val current = member.value
        if (!current.writable || current.key != identity.member.key)
            throw RequestFailure(403, "配对状态已变化")
    }

    override suspend fun upload(identity: MediaSession, id: String, index: Int, part: PreparedMedia,
        progress: (Int) -> Unit): ChatAttachment {
        checkIdentity(identity)
        if (part.path == "gif:$id") {
            require(index == 0)
            val dao = sync.archive()
            val owner = identity.member.key
            val bytes = dao.readGif(owner, id, part.sizeBytes)
            val thumbnail = dao.gifThumb(owner, id)
            checkIdentity(identity)
            return api.uploadGif(part, identity.member.pair.id, id, identity.sessionId, bytes, thumbnail, progress)
        }
        return api.uploadAttachment(part, identity.member.pair.id, id, index, identity.sessionId, progress)
    }

    override suspend fun send(identity: MediaSession, job: MediaTransfer, outgoing: Outgoing, ids: List<String>): Unit {
        checkIdentity(identity)
        val sender = identity.member
        val sent = api.sendAttachments(sender.pair.id, outgoing, ids, identity.sessionId)
        check(sent.clientMsgId == job.id && sent.coupleId == sender.pair.id && sent.senderId == sender.uid)
        checkIdentity(identity)
        // 制作成品没有文件路径，已送达消息继续走正常的缩略图和手动原件读取。
        if (!job.generatedImage) for (part in job.parts) {
            val media = part.uploaded ?: continue
            val ready = part.prepared ?: continue
            if (media.thumbId.isNotBlank()) safely { cache(identity, sent.id, ready.thumbPath, media.thumbId) }
            safely { cache(identity, sent.id, ready.path, media.mediaId) }
        }
        sync.receiveSentMedia(sender, sent)
        // 发送回包可能晚于撤回。旧回包携带的原件和缩略图都不能重新进入缓存。
        if (member.value.key != sender.key || sessions.first()?.sessionId != identity.sessionId ||
            sync.timeline().metadata(sender.key, "chat-recall/${sent.id}") != null) {
            val dir = ownerDirectory(File(context.cacheDir, "session-media"), sender.key)
            for (media in job.parts.mapNotNull { it.uploaded }) {
                for (name in listOf(media.mediaId, media.thumbId)) {
                    if (safeSegment.matches(name)) MediaUse.revoke(File(dir, "$name.bin"))
                }
            }
            return
        }
        // 加急提醒只有布尔信号，不能将草稿、内容或本机路径写入信令。
        if (job.urgent) safely {
            checkIdentity(identity)
            if (sessions.first()?.sessionId == identity.sessionId) api.signal("chat.urgent", mapOf("ok" to true))
        }
    }

    /** 仅发送端使用已缓存的原件，禁止为识别历史图片回源或请求对方文件。 */
    override suspend fun tagImages(identity: MediaSession, job: MediaTransfer): Unit {
        val dir = ownerDirectory(File(context.cacheDir, "session-media"), identity.member.key)
        val topics = linkedSetOf<String>()
        for (part in job.parts) {
            val media = part.uploaded ?: continue
            if (media.kind != "image" || !safeSegment.matches(media.mediaId)) continue
            val source = File(dir, media.mediaId + ".bin")
            if (!source.isFile) continue
            checkIdentity(identity)
            try {
                MediaUse.pin(source).use {
                    MediaUse.touch(source)
                    topics += SafeImages.chat { source.inputStream() }
                }
            } catch (_: RequestFailure) {
                // 不可靠的图片只跳过，不能改为发送原图。
                continue
            }
            if (topics.size >= 8) break
        }
        if (topics.isNotEmpty()) {
            checkIdentity(identity)
            api.chatImageTags(identity.member.pair.id, job.id, topics.take(8), identity.sessionId)
        }
    }

    /** 优先通过硬链接复用现成文件；文件系统不支持时原子发布副本，避免预览读到半个文件。 */
    private suspend fun cache(identity: MediaSession, message: String, path: String, id: String): Unit {
        currentCoroutineContext().ensureActive()
        if (path.isEmpty() || !safeSegment.matches(id)) return
        val source = File(path)
        if (!source.isFile) return
        val owner = identity.member
        val dir = ownerDirectory(File(context.cacheDir, "session-media"), owner.key)
        val target = File(dir, "$id.bin")
        // 只在最终创建目录项时持锁，避免大文件复制阻塞收件。迟到的回包不能恢复已撤回文件。
        suspend fun publish(write: () -> Unit): Unit = sync.markerGuard(owner, identity.sessionId) { dao ->
            check(dao.metadata(owner.key, "chat-recall/$message") == null)
            if (!target.isFile) write()
        }
        MediaUse.pin(target).use {
            dir.mkdirs()
            try {
                publish { Files.createLink(target.toPath(), source.toPath()) }
                return
            } catch (_: IOException) {
                if (target.isFile) return
            } catch (_: UnsupportedOperationException) {
                // 部分设备的应用目录禁止硬链接。
            }
            val temp = File.createTempFile("media-", ".part", dir)
            try {
                source.copyTo(temp, overwrite = true)
                publish { Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE) }
            } finally {
                temp.delete()
            }
        }
    }

    override suspend fun release(job: MediaTransfer, remaining: List<MediaTransfer>): Unit {
        staging(job).deleteRecursively()
        val drafts = ownerDirectory(File(context.filesDir, "chat-drafts"), job.owner).canonicalFile
        val used = remaining.flatMap { it.parts }.mapTo(mutableSetOf()) { it.pick.uri }
        for (part in job.parts.distinctBy { it.pick.uri }) {
            if (part.pick.uri in used) continue
            val uri = Uri.parse(part.pick.uri)
            if (uri.scheme == "file") {
                // 只删除已交接的本机 Markdown 草稿，绝不删除用户文件。
                val draft = File(uri.path ?: continue).canonicalFile
                if (draft.parentFile == drafts && draft.extension == "bin") draft.delete()
            }
            if (uri.scheme == "content" && context.contentResolver.persistedUriPermissions.any {
                    it.uri == uri && it.isReadPermission
                }) safely {
                context.contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
    }

    override suspend fun cancel(identity: MediaSession, id: String): Unit {
        checkIdentity(identity)
        api.cancelAttachments(identity.member.pair.id, id, identity.sessionId)
    }
}
