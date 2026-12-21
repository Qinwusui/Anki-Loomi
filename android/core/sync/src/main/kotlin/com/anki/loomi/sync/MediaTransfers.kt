package com.anki.loomi.sync

import android.content.Context
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.IOException

/** 仅在同一账号、配对和登录会话内工作。昵称等展示资料变化不打断传输。 */
internal data class MediaSession(val member: Membership, val sessionId: String)

/** 应用进程持有的上传队列。页面只向命令队列交接工作，所有子协程均由 [run] 启动和取消。 */
class MediaTransfers internal constructor(
    private val store: TransferStore,
    private val io: CoroutineDispatcher,
    private val scope: CoroutineScope,
) {
    /** 注入应用上下文、会话同步器、认证网络接口和进程作用域。 */
    constructor(context: Context, sync: Sync, api: Api, io: CoroutineDispatcher, scope: CoroutineScope) :
        this(AndroidTransferStore(context, sync, api), io, scope)

    private val queue = Channel<Command>(Channel.UNLIMITED)
    private val snapshot = MutableStateFlow<List<MediaTransfer>>(emptyList())
    private val activeChat = MutableStateFlow(false)
    private val presented = MutableStateFlow<Set<String>>(emptySet())
    @Volatile private var ready: SessionQueue? = null

    /** 仅供页面订阅，按入队时间升序。页面停止收集不会中断工作。 */
    val tasks: StateFlow<List<MediaTransfer>> =
        snapshot.stateIn(scope, SharingStarted.WhileSubscribed(5000, 0), emptyList())

    /** 同步交接整个批次，避免页面退出时丢失尚未开始准备的项目。 */
    fun enqueue(member: Membership, jobs: List<MediaTransfer>): Unit {
        validate(member, jobs)
        check(queue.trySend(Command.Add(member.key, jobs.toList())).isSuccess)
    }

    /** Markdown 草稿仅在本次会话的快照已写入后才能清空。接收器未就绪时保留原草稿。 */
    suspend fun enqueueDurably(member: Membership, jobs: List<MediaTransfer>): Unit =
        handOff(member, jobs, null, null)

    /** 仅接收已确认的 GIF 成品。独立消息无正文、引用、选择器 URI 或原视频。 */
    suspend fun enqueueGif(member: Membership, session: String, bytes: ByteArray, urgent: Boolean): String {
        require(bytes.size in 14..5_000_000 && bytes.decodeToString(0, 6) == "GIF89a" && bytes.last() == 59.toByte())
        val now = System.currentTimeMillis()
        val id = messageKey(now)
        val pick = MediaPick("gif:$id", "动图.gif", "image/gif", "image", bytes.size.toLong(), original = true)
        val job = MediaTransfer(member.key, Outgoing(id, "image"), listOf(MediaPart(pick)), now, urgent = urgent)
        handOff(member, listOf(job), session, bytes)
        return id
    }

    /** 复用受保护的成品存储键和上传队列。只有 PNG 和缩略图离开白板。 */
    suspend fun enqueueBoard(member: Membership, session: String, bytes: ByteArray): String {
        require(isBoardPng(bytes))
        val now = System.currentTimeMillis()
        val id = messageKey(now)
        val pick = MediaPick("gif:$id", "白板.png", "image/png", "image", bytes.size.toLong(), original = true)
        val job = MediaTransfer(member.key, Outgoing(id, "image"), listOf(MediaPart(pick)), now)
        handOff(member, listOf(job), session, bytes)
        return id
    }

    /** 消费者换代后即使账号和配对相同，也不接受上次会话的确认。 */
    private suspend fun handOff(member: Membership, jobs: List<MediaTransfer>, session: String?, gif: ByteArray?): Unit {
        validate(member, jobs)
        val consumer = ready ?: throw RequestFailure(503, "正在恢复附件队列，请稍后重试")
        if (session != null && !consumer.matches(session)) throw RequestFailure(403, "登录已变化，请重新选择")
        val accepted = CompletableDeferred<Boolean>()
        val stop = consumer.host.coroutineContext.job.invokeOnCompletion { accepted.complete(false) }
        try {
            queue.send(Command.Add(member.key, jobs.toList(), consumer, accepted, gif))
            if (!accepted.await()) throw RequestFailure(503, "附件未能保存，请检查登录状态和本机空间")
        } finally {
            stop.dispose()
            accepted.cancel()
        }
    }

    /** 入口只接收当前可写配对的一到九个合法任务。 */
    private fun validate(member: Membership, jobs: List<MediaTransfer>): Unit {
        scope.ensureActive()
        require(member.writable && member.key == store.member.value.key && store.member.value.writable)
        require(jobs.size in 1..9 && jobs.all { it.owner == member.key && it.parts.size in 1..9 })
    }

    /** 页面离开或进入后台时立即放行后台上传，避免依赖已销毁的绘制回调。 */
    fun chatActive(active: Boolean): Unit {
        activeChat.value = active
        if (!active) presented.value = emptySet()
    }

    /** 只承认当前气泡所有本地分片准备完成后的绘制确认，忽略占位图和过期回调。 */
    fun previewPresented(id: String): Unit {
        if (activeChat.value && snapshot.value.any { job ->
                job.id == id && job.phase == TransferPhase.Preparing &&
                    job.parts.all { it.prepared != null || it.pick.mediaId.isNotEmpty() }
            }) presented.update { it + id }
    }

    /** 只受理当前账号尚未提交的消息，取消后永不重发。 */
    fun cancel(id: String): Unit {
        if (scope.isActive) queue.trySend(Command.Cancel(store.member.value.key, id))
    }

    /** 只重启失败任务，重复点击不会重传已上传的分片。 */
    fun retry(id: String): Unit {
        if (scope.isActive) queue.trySend(Command.Retry(store.member.value.key, id))
    }

    /** 由应用启动一次。切换身份时先取消并等待上个会话的全部工作，再读取新账号的加密记录。 */
    suspend fun run(): Unit = withContext(io) {
        combine(store.member, store.sessions) { member, session ->
            if (member.writable && session != null && session.user.id == member.uid && session.sessionId.isNotBlank())
                MediaSession(member, session.sessionId) else null
        }.distinctUntilChangedBy { it?.member?.key to it?.sessionId }.collectLatest { identity ->
            if (identity == null) return@collectLatest
            try {
                coroutineScope { SessionQueue(identity, this).consume() }
            } finally {
                ready = null
                presented.value = emptySet()
                snapshot.value = emptyList()
            }
        }
    }

    /** 仅消费者修改任务、写入快照；网络线程投递的旧回调必须同时匹配工作协程。 */
    private sealed interface Command {
        data class Add(val owner: String, val jobs: List<MediaTransfer>, val consumer: SessionQueue? = null,
            val accepted: CompletableDeferred<Boolean>? = null, val gif: ByteArray? = null) : Command
        data class Delivered(val identity: MediaSession, val id: String) : Command
        data class Cancel(val owner: String, val id: String) : Command
        data class Retry(val owner: String, val id: String) : Command
        data class Cleared(val identity: MediaSession, val id: String) : Command
        data class Progress(val worker: Job, val id: String, val percent: Int) : Command
        data class Step(val worker: Job, val id: String, val next: MediaTransfer?) : Command
    }

    /** 会话级串行消费者。准备和上传各有独立上限，慢网络不阻塞后续本地预览。 */
    private inner class SessionQueue(private val identity: MediaSession, val host: CoroutineScope) {
        private val owner = identity.member.key
        private val workers = mutableMapOf<String, Job>()
        private val pendingCancels = mutableSetOf<String>()
        private val confirmed = mutableSetOf<String>()
        private val preparing = Semaphore(2)
        private val uploading = Semaphore(2)
        private val items get() = snapshot.value

        /** 匹配原登录代次，避免同账号重新登录后误发。 */
        fun matches(session: String): Boolean = identity.sessionId == session && host.isActive

        /** 恢复时仅调度未结束项目。磁盘读取失败时等待，防止用空快照覆盖原队列。 */
        suspend fun consume(): Unit {
            host.launch(start = CoroutineStart.UNDISPATCHED) {
                store.receipts.collect { message ->
                    if (message.senderId == identity.member.uid && message.coupleId == identity.member.pair.id &&
                        items.any { it.id == message.clientMsgId }) {
                        queue.send(Command.Delivered(identity, message.clientMsgId))
                    }
                }
            }
            while (true) {
                try {
                    val ledger = store.read(owner)
                    pendingCancels.addAll(ledger.pendingCancels)
                    snapshot.value = ledger.jobs.filter { it.owner == owner && it.id !in pendingCancels }
                        .distinctBy { it.id }.sortedBy { it.queuedAt }
                    for (job in items) {
                        when {
                            store.delivered(identity.member, job.id) -> finish(job, cancelled = false)
                            store.marker(job) == ResumeMarker.Cancelled -> finish(job, cancelled = true)
                            store.marker(job) != ResumeMarker.Allowed && job.phase != TransferPhase.Failed ->
                                replace(job.copy(phase = TransferPhase.Failed, error = "发送状态待确认，请手动重试"))
                        }
                    }
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LoomiLogger.warn(e)
                    delay(3000)
                }
            }
            ready = this
            pendingCancels.forEach(::clearRemote)
            items.filter { it.phase != TransferPhase.Failed }.forEach(::start)
            for (cmd in queue) {
                when (cmd) {
                    is Command.Add -> add(cmd)
                    is Command.Delivered -> if (cmd.identity === identity) {
                        val job = items.find { it.id == cmd.id } ?: continue
                        // 已在提交的工作继续写缓存并发送加急提醒，失败时再用回执核销。
                        if (job.phase == TransferPhase.Failed) finish(job, cancelled = false)
                        else confirmed.add(job.id)
                    }
                    is Command.Retry -> if (cmd.owner == owner) {
                        val job = items.find { it.id == cmd.id && it.phase == TransferPhase.Failed } ?: continue
                        if (alreadyDelivered(job)) {
                            finish(job, cancelled = false)
                            continue
                        }
                        val next = job.copy(phase = TransferPhase.Preparing, error = "", progress = 0)
                        replace(next)
                        if (persist(listOf(next), grant = true)) start(next)
                    }
                    is Command.Cancel -> if (cmd.owner == owner) {
                        val job = items.find { it.id == cmd.id && it.phase != TransferPhase.Sending } ?: continue
                        markTerminal(job, ResumeMarker.Cancelled)
                        workers.remove(cmd.id)?.cancelAndJoin()
                        finish(job, cancelled = true)
                    }
                    is Command.Cleared -> if (cmd.identity === identity && pendingCancels.remove(cmd.id)) {
                        persist(emptyList())
                    }
                    is Command.Progress -> if (workers[cmd.id] === cmd.worker) {
                        val job = items.find { it.id == cmd.id } ?: continue
                        replace(job.copy(phase = TransferPhase.Uploading, progress = cmd.percent))
                    }
                    is Command.Step -> if (workers[cmd.id] === cmd.worker) {
                        workers.remove(cmd.id)
                        if (cmd.next == null || cmd.next.phase == TransferPhase.Failed && alreadyDelivered(cmd.next)) {
                            finish(items.first { it.id == cmd.id }, cancelled = false)
                        } else {
                            replace(cmd.next)
                            if (persist(listOf(cmd.next)) && cmd.next.phase != TransferPhase.Failed) start(cmd.next)
                        }
                    }
                }
            }
        }

        /** 草稿交接绑定原接收器，待确认批次不得部分成功。 */
        private suspend fun add(cmd: Command.Add): Unit {
            if (cmd.owner != owner || cmd.consumer != null && cmd.consumer !== this ||
                cmd.accepted?.isCancelled == true || store.member.value.key != owner || !store.member.value.writable) {
                cmd.accepted?.complete(false)
                return
            }
            val added = cmd.jobs.distinctBy { it.id }.filter { job ->
                job.id !in pendingCancels && items.none { it.id == job.id }
            }
            if (added.isEmpty() || cmd.accepted != null && added.size != cmd.jobs.size) {
                cmd.accepted?.complete(false)
                return
            }
            val before = items
            snapshot.value = (items + added).sortedBy { it.queuedAt }
            store.retain(added)
            val saved = persist(added, grant = true, gif = cmd.gif?.let { GifChange.Save(added.single().id, it) })
            if (!saved && cmd.accepted != null) {
                snapshot.value = before
                if (cmd.gif != null) safely { store.release(added.single(), before) }
            }
            cmd.accepted?.complete(saved)
            if (saved) added.forEach(::start)
        }

        /** 异常和重试边界都核对本机已送达记录，不因为响应丢失重复发件。 */
        private suspend fun alreadyDelivered(job: MediaTransfer): Boolean {
            if (job.id in confirmed) return true
            return try {
                store.delivered(identity.member, job.id)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
        }

        /** 不就地修改列表，避免页面和数据库看见不同版本的分片。 */
        private fun replace(job: MediaTransfer): Unit {
            snapshot.value = items.map { if (it.id == job.id) job else it }
        }

        /** 独立撤销许可优先于快照写入。即便系统拒绝标记操作，仍须尝试写入加密快照。 */
        private fun markTerminal(job: MediaTransfer, state: ResumeMarker): Unit {
            try {
                store.mark(job, state)
            } catch (_: IOException) {
                // 文件系统不可写时仍尝试 Room，尽量避免旧记录恢复。
            }
        }

        /** 在每次可恢复的状态转换后落盘，进度回调除外。仅新任务和手动重试可签发恢复许可。 */
        private suspend fun persist(changed: List<MediaTransfer>, grant: Boolean = false, gif: GifChange? = null): Boolean {
            try {
                if (grant) changed.forEach { store.mark(it, ResumeMarker.Allowed) }
                store.write(owner, TransferLedger(items, pendingCancels.toSet()), gif)
                return true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e !is IOException) LoomiLogger.warn(e)
                for (job in changed) {
                    markTerminal(job, ResumeMarker.Failed)
                    replace(job.copy(phase = TransferPhase.Failed, error = "本机存储不可用，请检查可用空间"))
                }
                return false
            }
        }

        /** 先移除持久化任务，再释放本地内容。服务端取消始终携带原会话和消息标识。 */
        private suspend fun finish(job: MediaTransfer, cancelled: Boolean): Unit {
            if (!cancelled) markTerminal(job, ResumeMarker.Failed)
            confirmed.remove(job.id)
            presented.update { it - job.id }
            snapshot.value = items.filterNot { it.id == job.id }
            if (cancelled) pendingCancels.add(job.id)
            val remove = if (job.generatedImage) GifChange.Remove(job.id) else null
            if (!persist(emptyList(), gif = remove)) {
                pendingCancels.remove(job.id)
                snapshot.value = (items + job.copy(phase = TransferPhase.Failed, error = "本机存储不可用")).sortedBy { it.queuedAt }
                return
            }
            safely { store.release(job, items) }
            if (cancelled && ready === this) clearRemote(job.id)
        }

        /** 离线时保留取消登记，下次同一配对激活再清理。已提交的 409 不再清理。 */
        private fun clearRemote(id: String): Unit {
            host.launch {
                try {
                    uploading.withPermit { store.cancel(identity, id) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: RequestFailure) {
                    if (e.status != 409) return@launch
                } catch (e: Exception) {
                    LoomiLogger.warn(e)
                    return@launch
                }
                queue.send(Command.Cleared(identity, id))
            }
        }

        /** 一步只做一次准备、上传或提交，上一步持久化成功后才会继续。 */
        private fun start(job: MediaTransfer): Unit {
            workers[job.id] = host.launch {
                val worker = coroutineContext.job
                val next = try {
                    advance(job, worker)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    ensureActive()
                    markTerminal(job, ResumeMarker.Failed)
                    val reason = when (e) {
                        is MediaPreparationException -> e.message ?: "无法读取附件"
                        is RequestFailure -> e.reason
                        else -> "附件发送失败，请检查网络或文件后重试"
                    }
                    job.copy(phase = TransferPhase.Failed, error = reason)
                }
                queue.send(Command.Step(worker, job.id, next))
            }
        }

        /** 所有本地预览生成并发布后才能上传；分片全部就绪才可提交唯一一条消息。 */
        private suspend fun advance(job: MediaTransfer, worker: Job): MediaTransfer? {
            val local = job.parts.indices.filter { job.parts[it].pick.mediaId.isEmpty() }
            val missing = local.firstOrNull { job.parts[it].prepared == null && job.parts[it].uploaded == null }
            if (missing != null) {
                val part = job.parts[missing]
                val ready = preparing.withPermit { store.prepare(job, missing) }
                return job.withPart(missing, part.copy(prepared = ready))
            }
            val index = local.firstOrNull { job.parts[it].uploaded == null }
            if (index != null) {
                // 可见气泡等待绘制确认。离开页面时立即继续，懒列表屏外项有界等待且不占上传名额。
                if (job.phase == TransferPhase.Preparing && activeChat.value) {
                    withTimeoutOrNull(1500) {
                        combine(activeChat, presented) { active, ids -> !active || job.id in ids }.first { it }
                    }
                    presented.update { it - job.id }
                }
                val part = job.parts[index]
                val ready = requireNotNull(part.prepared)
                // 旧开发快照若保留了明文路径，只允许取消，不得通过普通文件接口上传。
                if (job.generatedImage && ready.path != "gif:${job.id}") {
                    throw MediaPreparationException("此图片需要取消后重新制作")
                }
                val selected = local.map { job.parts[it] }
                val total = selected.sumOf { it.prepared?.sizeBytes ?: it.uploaded!!.sizeBytes }.coerceAtLeast(1)
                val completed = selected.sumOf { it.uploaded?.sizeBytes ?: 0L }
                val attachment = uploading.withPermit {
                    fun progress(value: Int) {
                        val percent = ((completed * 100 + ready.sizeBytes * value.coerceIn(0, 100)) / total).toInt()
                        queue.trySend(Command.Progress(worker, job.id, percent.coerceIn(0, 100)))
                    }
                    progress(0)
                    store.upload(identity, job.id, local.indexOf(index), ready, ::progress)
                }
                val percent = ((completed + attachment.sizeBytes) * 100 / total).toInt()
                return job.withPart(index, part.copy(uploaded = attachment))
                    .copy(phase = TransferPhase.Uploading, progress = percent.coerceIn(0, 100))
            }
            if (job.phase != TransferPhase.Sending) return job.copy(phase = TransferPhase.Sending, progress = 100)
            uploading.withPermit {
                store.send(identity, job, job.outgoingMedia(), job.parts.mapNotNull { it.uploaded?.mediaId })
            }
            // 分析只在原消息送达后进入当前身份的作用域，不占用上传并发，不阻塞消息交付。
            if (job.parts.any { it.uploaded?.kind == "image" }) {
                host.launch { safely { store.tagImages(identity, job) } }
            }
            return null
        }
    }
}

/** 按原选择顺序保存分片，保证重试时服务端的幂等索引稳定。 */
private fun MediaTransfer.withPart(index: Int, part: MediaPart): MediaTransfer =
    copy(parts = parts.mapIndexed { i, existing -> if (index == i) part else existing })

/** 独立附件保留原消息类型；行内附件只替换已选择的字面标记，保留引用和旧链接。 */
internal fun MediaTransfer.outgoingMedia(): Outgoing {
    if (message.msgType != "markdown" && message.msgType != "quote")
        return message.copy(mediaId = requireNotNull(parts.single().uploaded).mediaId)
    var content = message.contentMd
    for (part in parts) {
        val token = part.pick.token
        require(token.isNotBlank() && token in content)
        val id = part.uploaded?.mediaId ?: part.pick.mediaId
        require(id.isNotBlank())
        content = content.replace(token, "![照片](loomi://media/$id)")
    }
    return message.copy(contentMd = content)
}
