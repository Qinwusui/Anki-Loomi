package com.anki.loomi.sync

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.Immutable
import androidx.work.*
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.decodeFromString
import java.io.File
import java.util.Base64
import java.util.concurrent.TimeUnit

/** 交接一经开始便禁止本机再投递，直至本人处理未确认的任务。 */
internal enum class Delivery { Server, Wait, Send, Confirm }

internal fun ScheduledChat.delivery(at: Long): Delivery = when {
    delegating || revision > 0 -> Delivery.Server
    awaitingReceipt -> Delivery.Confirm
    at < due -> Delivery.Wait
    at - due > 1800L -> Delivery.Confirm
    else -> Delivery.Send
}

/** 旧服务仅识别文件类的音频分片，使用可播放的 m4a，绝不通过普通共享媒体接口上传。 */
internal val ScheduledChat.usesParts: Boolean get() = kind in setOf("image", "voice", "file")

internal fun ScheduledChat.localMessage(): Outgoing =
    Outgoing(id, if (kind == "voice") "file" else kind, if (kind == "text") body else "", media)

/** 本机与云端的同一标识只显示一次，交接回包丢失时以服务端为准。 */
internal fun reconcileSchedules(local: List<ScheduledChat>, remote: List<ScheduledChat>): List<ScheduledChat> =
    (remote + local).distinctBy { it.id }.sortedBy { it.due }

/** 调度界面只展示当前有效账号的任务。 */
@Immutable
data class ScheduleView(
    val rows: List<ScheduledChat> = emptyList(),
    val supported: Boolean = false,
    val warning: String = "",
)

/** 用户主动发起的操作。创建只读取本次填写的内容，不使用聊天输入框的草稿。 */
sealed interface ScheduleAction {
    data object Refresh : ScheduleAction
    data class Create(val due: Long, val text: String, val uri: Uri?, val voice: Boolean, val remote: Boolean) : ScheduleAction
    data class Move(val row: ScheduledChat, val due: Long) : ScheduleAction
    data class Cancel(val row: ScheduledChat) : ScheduleAction
    data class Delegate(val row: ScheduledChat) : ScheduleAction
    /** 原请求可能晚到，仅本人明确确认后以原幂等键再试一次。 */
    data class RetryText(val row: ScheduledChat) : ScheduleAction
    /** 仅放弃本机记录，不向服务端宣称撤回。 */
    data class DiscardText(val row: ScheduledChat) : ScheduleAction
}

/** 只在应用进程的 Sync 单例内串行化，后台 worker 与页面操作共享同一互斥锁。 */
class ScheduledQueue internal constructor(
    private val sync: Sync,
    private val api: Api,
    private val context: Context,
    private val io: CoroutineDispatcher,
    private val clock: () -> Long = ::now,
) {
    private val mutex = Mutex()
    private val scratch = File(context.cacheDir, "scheduled-staging")
    private val previews = File(context.cacheDir, "scheduled-previews")
    private val openPreviews = mutableSetOf<File>()

    /** 进程在上传中途被系统回收时，下一次启动即清理已解密的临时文件。 */
    internal suspend fun clearStaging(): Unit = withContext(io) {
        mutex.withLock {
            if (scratch.exists()) check(scratch.deleteRecursively())
            previews.listFiles()?.filterNot { it in openPreviews }?.forEach { it.delete() }
        }
    }

    private suspend fun verify(identity: MediaSession): Unit {
        currentCoroutineContext().ensureActive()
        val member = sync.member.value
        val session = api.sessions.first()
        check(member.writable && member.key == identity.member.key && session?.user?.id == member.uid &&
            session.sessionId == identity.sessionId)
    }

    private suspend fun rows(owner: String): List<ScheduledChat> =
        sync.archive().scheduledRows(owner).map { codec.decodeFromString(it) }

    /** 写入与解绑清档共用配对锁。网络和媒体准备期间不占用配对锁。 */
    private suspend fun save(who: MediaSession, row: ScheduledChat, file: File? = null): Unit =
        sync.scheduleWrite(who) { it.saveScheduled(who.member.key, row, file) }

    private suspend fun remove(who: MediaSession, row: ScheduledChat): Unit =
        sync.scheduleWrite(who) { it.deleteScheduled(who.member.key, row.id) }

    /** 在设备上加密落盘后才允许运行调度。录音仅接受本应用录音缓存。 */
    private suspend fun create(who: MediaSession, action: ScheduleAction.Create): ScheduledChat {
        require(action.due > clock() && (!action.voice || action.uri != null))
        val uri = action.uri
        val ready = when {
            uri == null -> null
            action.voice -> {
                val file = File(uri.path.orEmpty()).canonicalFile
                require(uri.scheme == "file" && file.parentFile == context.cacheDir.canonicalFile &&
                    file.name.startsWith("voice-") && file.extension == "mp4" && file.length() in 1..MAX_ATTACHMENT_BYTES)
                PreparedMedia(file.path, name = "语音.m4a", mime = "audio/mp4", kind = "file", sizeBytes = file.length())
            }
            else -> {
                require(uri.scheme == "content")
                val pick = inspectMedia(context, uri)
                prepareMedia(context, pick.copy(kind = if (pick.kind == "image") "image" else "file"), scratch)
            }
        }
        val body = ready?.name ?: action.text.trim()
        require(body.isNotBlank() && body.toByteArray().size <= 32000 && !body.contains("loomi://media/"))
        val kind = if (action.voice) "voice" else ready?.kind ?: "text"
        val row = ScheduledChat(messageKey(), action.due, kind, body, delegating = action.remote,
            prepared = ready?.copy(path = "", thumbPath = ""))
        save(who, row, ready?.let { File(it.path) })
        if (!action.remote) arm(row)
        return row
    }

    /** 复用同一分块读取路径。预览和上传各持有独立的临时文件。 */
    private suspend fun restore(who: MediaSession, row: ScheduledChat, file: File): Unit {
        val dao = sync.archive()
        file.outputStream().use { output ->
            var i = 0
            while (true) {
                currentCoroutineContext().ensureActive()
                val part = dao.read(who.member.key, "scheduled-part/${row.id}/${i++}") ?: break
                output.write(Base64.getDecoder().decode(part))
            }
        }
        check(file.length() == row.prepared?.sizeBytes)
        verify(who)
    }

    /** 只允许读取本人当前选中的本机副本，离开预览或会员身份失效时立即销毁临时文件。 */
    suspend fun preview(owner: String, session: String, row: ScheduledChat, show: (File) -> Unit): Unit {
        var temp: File? = null
        try {
            val file = withContext(io) {
                mutex.withLock {
                    val who = MediaSession(sync.member.value, session)
                    verify(who)
                    require(who.member.key == owner && row.revision == 0L && row.kind in setOf("voice", "image"))
                    require(row in rows(owner))
                    check(previews.isDirectory || previews.mkdirs())
                    val copy = File.createTempFile("preview-", ".bin", previews)
                    temp = copy
                    openPreviews.add(copy)
                    restore(who, row, copy)
                    copy
                }
            }
            show(file)
            awaitCancellation()
        } finally {
            withContext(NonCancellable + io) {
                mutex.withLock {
                    temp?.let { file ->
                        openPreviews.remove(file)
                        file.delete()
                    }
                }
            }
        }
    }

    /** 图片、语音和文件均走私有暂存，提交前取消可统一撤销原件。 */
    private suspend fun upload(who: MediaSession, row: ScheduledChat): String {
        if (row.media.isNotBlank() || row.prepared == null) return row.media
        val metadata = requireNotNull(row.prepared)
        check(scratch.isDirectory || scratch.mkdirs())
        val file = File(scratch, "out.bin")
        try {
            restore(who, row, file)
            return api.uploadAttachment(metadata.copy(path = file.path), who.member.pair.id,
                row.id, 0, who.sessionId) {}.mediaId
        } finally {
            file.delete()
        }
    }

    private suspend fun change(who: MediaSession, row: ScheduledChat, action: String, due: Long = 0): Unit {
        verify(who)
        val request = ScheduleChange(who.member.pair.id, row.id, action, row.revision, due,
            if (action == "create") row.kind else "", if (action == "create") row.body else "",
            if (action == "create") row.media else "")
        val book = api.schedules(who.sessionId, request)
        check(book.couple == who.member.pair.id)
        verify(who)
    }

    /** 先持久化移交意图。即使网络在服务端提交后中断，设备也不会重复发送。 */
    private suspend fun delegate(who: MediaSession, original: ScheduledChat): Unit {
        require(!original.attempted && original.revision == 0L && original.due > clock())
        val row = original.copy(delegating = true, after = if (original.delegating) original.after
            else sync.timeline().last(who.member.key) ?: 0)
        save(who, row)
        val media = upload(who, row)
        change(who, row.copy(media = media), "create", row.due)
        remove(who, row)
    }

    private suspend fun delivered(who: MediaSession, row: ScheduledChat): Boolean =
        sync.timeline().findByToken(who.member.key, row.id).any { stored ->
            val m = codec.decodeFromString<Message>(stored.payload)
            m.senderId == who.member.uid && m.coupleId == who.member.pair.id && m.clientMsgId == row.id
        }

    /** 查到回执才允许视为送达。历史暂时缺失不能证明未发送。 */
    private suspend fun onlineReceipt(who: MediaSession, row: ScheduledChat): Boolean {
        sync.refresh()
        verify(who)
        var cursor = row.after
        while (true) {
            val page = api.scheduledHistory(who.sessionId, cursor)
            verify(who)
            check(page.all { it.coupleId == who.member.pair.id })
            val sent = page.firstOrNull { it.senderId == who.member.uid && it.clientMsgId == row.id }
            if (sent != null) {
                sync.receiveSentMedia(who.member, sent)
                return true
            }
            if (page.size < 100) return false
            val next = page.last().seq
            check(next > cursor)
            cursor = next
        }
    }

    /** 取消、改期前处理迟到回执。待移交仅在旧创建未生效时以原键重试。 */
    private suspend fun resolve(who: MediaSession, row: ScheduledChat): Unit {
        if (delivered(who, row) || ((row.attempted || row.delegating) && onlineReceipt(who, row))) {
            remove(who, row)
            throw RequestFailure(409, "消息已送达，无法改期或取消")
        }
        if (row.delegating) {
            val book = api.schedules(who.sessionId)
            verify(who)
            check(book.couple == who.member.pair.id)
            if (book.items.any { it.id == row.id }) throw RequestFailure(409, "原计划已由服务端接管，请核对原时间")
        }
    }

    /** 只有服务端在同一事务内确认未发送并封闭旧键，才能真正取消或改期。 */
    private suspend fun closeOriginal(who: MediaSession, row: ScheduledChat): Unit {
        verify(who)
        if (row.usesParts) {
            api.cancelAttachments(who.member.pair.id, row.id, who.sessionId)
        } else {
            require(row.kind == "text")
            try {
                change(who, row, "cancel")
            } catch (failure: RequestFailure) {
                if (failure.status != 404) throw failure
                throw RequestFailure(409, "发送结果未知，已暂停重发，请联网刷新核对")
            }
        }
        verify(who)
    }

    /** 旧文字接口没有撤回未决请求的功能。手工重试沿用原键，失败后仍保持暂停。 */
    private suspend fun retryText(who: MediaSession, row: ScheduledChat): Unit {
        require(row.awaitingReceipt && row.kind == "text" && row.revision == 0L && !row.delegating)
        verify(who)
        val sent = api.scheduledSend(who.sessionId, who.member.pair.id, row.localMessage())
        check(sent.coupleId == who.member.pair.id && sent.senderId == who.member.uid && sent.clientMsgId == row.id)
        sync.receiveSentMedia(who.member, sent)
        remove(who, row)
    }

    /** 每次修改前重读持久化版本，避免过期界面覆盖已执行或改期的任务。 */
    private suspend fun edit(who: MediaSession, action: ScheduleAction): Unit {
        val row = when (action) {
            ScheduleAction.Refresh -> return
            is ScheduleAction.Create -> {
                val created = create(who, action)
                // 创建已完成，移交失败后保留原标识供手动重试，不能引导再次创建。
                if (action.remote) {
                    try {
                        delegate(who, created)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        verify(who)
                    }
                }
                return
            }
            is ScheduleAction.RetryText -> action.row
            is ScheduleAction.DiscardText -> action.row
            is ScheduleAction.Delegate -> action.row
            is ScheduleAction.Move -> action.row
            is ScheduleAction.Cancel -> action.row
        }
        if (row.revision == 0L) {
            check(rows(who.member.key).contains(row))
            if (action !is ScheduleAction.DiscardText) resolve(who, row)
        }
        when (action) {
            is ScheduleAction.RetryText -> retryText(who, row)
            is ScheduleAction.DiscardText -> {
                require(row.awaitingReceipt && row.kind == "text" && row.revision == 0L && !row.delegating)
                remove(who, row)
            }
            is ScheduleAction.Delegate -> delegate(who, row)
            is ScheduleAction.Cancel -> {
                if (row.revision > 0 || row.delegating) change(who, row, "cancel")
                else if (row.awaitingReceipt || (row.attempted && row.usesParts)) closeOriginal(who, row)
                if (row.revision == 0L) remove(who, row)
            }
            is ScheduleAction.Move -> {
                require(action.due > clock())
                if (row.revision > 0) change(who, row, "move", action.due)
                else if (row.delegating) delegate(who, row.copy(due = action.due))
                else if (row.awaitingReceipt) {
                    // 若确认响应丢失，原记录仍暂停。再次请求关闭同一编号是幂等的。
                    closeOriginal(who, row)
                    val moved = row.copy(id = messageKey(), due = action.due, media = "", after = 0,
                        attempted = false, awaitingReceipt = false)
                    sync.scheduleWrite(who) { it.replaceScheduled(who.member.key, row, moved) }
                    arm(moved)
                } else {
                    val moved = row.copy(due = action.due)
                    save(who, moved)
                    arm(moved)
                }
            }
            is ScheduleAction.Create, ScheduleAction.Refresh -> error("unreachable")
        }
    }

    /** 旧服务或离线时仍可创建本机任务。服务器不可达时决不将移交中的任务降级为自动发送。 */
    suspend fun update(owner: String, session: String, action: ScheduleAction): ScheduleView = withContext(io) {
        mutex.withLock {
            val who = MediaSession(sync.member.value, session)
            check(who.member.key == owner)
            verify(who)
            if (scratch.exists()) check(scratch.deleteRecursively())
            var warning = ""
            try {
                edit(who, action)
            } catch (failure: RequestFailure) {
                if (failure.status != 409) throw failure
                warning = when (failure.reason) {
                    "消息已送达，无法改期或取消", "发送结果未知，已暂停重发，请联网刷新核对",
                    "原计划已由服务端接管，请核对原时间" -> failure.reason
                    else -> "原计划状态已变更，本次操作未确认，请核对时间与聊天记录"
                }
            } finally {
                scratch.deleteRecursively()
            }
            val remote = try {
                api.schedules(session).also { check(it.couple == who.member.pair.id) }.items
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                if (warning.isEmpty() && (failure !is RequestFailure || failure.status != 404)) warning = "暂时无法核对服务端计划，请刷新"
                null
            }
            verify(who)
            val local = rows(owner).filter { row ->
                val done = (row.delegating || row.attempted) &&
                    (remote.orEmpty().any { it.id == row.id } || delivered(who, row))
                val received = if (!done && row.awaitingReceipt && action == ScheduleAction.Refresh) {
                    try {
                        onlineReceipt(who, row)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        false
                    }
                } else false
                if (done || received) remove(who, row)
                !done && !received
            }
            ScheduleView(reconcileSchedules(local, remote.orEmpty()), remote != null, warning)
        }
    }

    /** 唯一任务按消息键唤醒。旧唤醒信号只能读当前时间，无法绕过改期。 */
    private fun arm(row: ScheduledChat): Unit {
        val request = OneTimeWorkRequestBuilder<ScheduledChatWorker>()
            .setInitialDelay((row.due - clock()).coerceAtLeast(0), TimeUnit.SECONDS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork("scheduled.${row.id}", ExistingWorkPolicy.REPLACE, request)
    }

    /** 休眠唤醒、重启或退后台时重新在线核对配对，单条失败不阻塞后续任务。 */
    suspend fun deliverDue(): Unit = withContext(io) {
        mutex.withLock {
            val sid = api.sessions.first()?.sessionId ?: return@withLock
            val member = sync.refresh()
            if (!member.writable) return@withLock
            val who = MediaSession(member, sid)
            verify(who)
            var retry = false
            for (row in rows(member.key)) {
                if (row.delivery(clock()) != Delivery.Send) continue
                try {
                    deliverLocal(who, row)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    retry = true
                }
            }
            check(!retry)
        }
    }

    private suspend fun deliverLocal(who: MediaSession, row: ScheduledChat): Unit {
        verify(who)
        if (delivered(who, row)) return remove(who, row)
        var current = row.copy(attempted = true, awaitingReceipt = false,
            after = sync.timeline().last(who.member.key) ?: 0)
        save(who, current)
        if (row.prepared != null && row.media.isEmpty()) {
            if (row.delivery(clock()) != Delivery.Send) return
            current = current.copy(media = upload(who, current))
            save(who, current)
        }
        sync.refresh()
        verify(who)
        if (current.delivery(clock()) != Delivery.Send) return
        val message = current.localMessage()
        val cid = who.member.pair.id
        // 持久化最终投递边界。未决请求不能被重启、周期唤醒或空历史自动重发。
        save(who, current.copy(awaitingReceipt = true))
        verify(who)
        if (current.delivery(clock()) != Delivery.Send) return save(who, current)
        val sent = try {
            if (row.usesParts) api.sendAttachments(cid, message, listOf(current.media), who.sessionId)
            else api.scheduledSend(who.sessionId, cid, message)
        } catch (failure: RequestFailure) {
            if (failure.status in listOf(400, 403, 404)) save(who, current)
            throw failure
        }
        check(sent.clientMsgId == row.id && sent.coupleId == cid && sent.senderId == who.member.uid)
        sync.receiveSentMedia(who.member, sent)
        remove(who, row)
    }
}

/** WorkManager 在进程恢复后重新装配 Sync，任务参数不保存正文或身份。 */
class ScheduledChatWorker(context: Context, params: WorkerParameters) : LoomiWorker(context, params) {
    override suspend fun execute(): Unit = sync.scheduled.deliverDue()
}
