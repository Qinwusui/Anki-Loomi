package com.anki.loomi.sync

import android.Manifest
import android.net.Uri
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.edit
import androidx.work.*
import androidx.room.withTransaction
import com.anki.loomi.database.*
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.network.sameSocketOwner
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.encodeToString
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

private const val FOCUS_RECEIPT = "receipt.focus-completion"

/** 新消息与已读、撤回事件共用一个有序流，避免先撤销再补发通知。 */
sealed interface ChatNotice {
    data class Incoming(val message: Message) : ChatNotice
    data class Recall(val pair: String, val id: String, val media: Set<String> = emptySet()) : ChatNotice
    data class Read(val pair: String, val through: Long) : ChatNotice
}

/** null 表示未确认关系，不允许清档。空字符串表示服务器确认已无有效配对。 */
internal fun Membership.financeRetention(confirmedAbsent: Boolean = false): String? = when {
    uid.isBlank() -> null
    paired && pair.id.isNotBlank() -> key
    pair.id.isNotBlank() && pair.status in setOf("pending", "archived") -> ""
    confirmedAbsent && pair == Couple() -> ""
    else -> null
}

/** 登录切换、配对改变后，禁止迟到的网络结果回填旧分区。 */
internal fun Membership.acceptsFinance(expected: String): Boolean =
    paired && pair.id.isNotBlank() && uid.isNotBlank() && key == expected

/** 只允许同一登录和配对最近发起的一次完整账本查询回写。 */
class LedgerRead internal constructor(internal val key: String, internal val session: String)

/** 预览时的批次快照与完整在线对账后的替换内容。仅删除时携带待清理的聊天关联编号。 */
data class BillRefresh(val before: Snapshot, val after: Snapshot, val removed: String?)

/** 界面和后台工作共享配对状态，账号切换会取消旧连接。 */
class Sync(private val api: Api, private val storage: Storage, private val context: Context,
    private val io: CoroutineDispatcher) {
    private val current = MutableStateFlow(Membership())
    /** 缓存策略与媒体访问沿用同一账号、配对及收件锁。 */
    val cache: MediaCache by lazy { MediaCache(this, api, context, io) }
    val member: StateFlow<Membership> = current.asStateFlow()
    private val delivered = MutableSharedFlow<Message>(extraBufferCapacity = 16)
    /** 消费实时回执和断线补拉。即使 HTTP 回包丢失也能完成对应的上传任务。 */
    val deliveredMedia: SharedFlow<Message> = delivered.asSharedFlow()
    private val notices = MutableSharedFlow<ChatNotice>(extraBufferCapacity = 16)
    val chatNotices: SharedFlow<ChatNotice> = notices.asSharedFlow()
    private val incoming = MutableSharedFlow<Message>(extraBufferCapacity = 16)
    val incomingMessages: SharedFlow<Message> = incoming.asSharedFlow()
    private val receiveLock = Mutex()
    private val timers = FocusRelay(api::duo, { who, session ->
        sameSocketOwner(current.value, who) && api.sessions.first()?.sessionId == session
    })
    /** 来电和紧急穿透始终共用一份计时。 */
    val focus: StateFlow<List<Entry>> = timers.focus
    val duo: StateFlow<FocusView> = timers.view
    private val lastBatteryAlertAt = MutableStateFlow(0L)
    private val lastFenceLabel = MutableStateFlow("")
    /** 桌面只接收当前关系的城市和天气。撤回、解绑和过期时立即刷新。 */
    private val latestCity = MutableStateFlow<Presence?>(null)
    val widgetCity: StateFlow<Presence?> = latestCity.asStateFlow()
    private val gate = Mutex()
    /** 定时任务不进入普通发件箱。 */
    val scheduled: ScheduledQueue = ScheduledQueue(this, api, context, io)

    /** 已提交的普通编辑与聊天队列分离，复用同一配对锁和加密分区。 */
    val edits: LifeEdits = LifeEdits(this, api, io)

    /** 读改写期间不允许解绑清档与旧会话交错。 */
    internal suspend fun <T> editGuard(key: String, session: String, block: suspend (ArchiveDao) -> T): T =
        gate.withLock {
            checkFavoriteOwner(key, session)
            val result = block(archive())
            checkFavoriteOwner(key, session)
            result
        }

    /** 与 refresh 共用身份锁，防止解除配对清理后旧任务再次落盘。 */
    internal suspend fun scheduleWrite(who: MediaSession, block: suspend (ArchiveDao) -> Unit): Unit =
        gate.withLock {
            val session = api.sessions.first()
            check(current.value.writable && who.member.key == current.value.key &&
                session?.sessionId == who.sessionId && session.user.id == who.member.uid)
            block(archive())
        }

    /** 与定时发送共用配对锁，投递前后复核会话，网络等待不占锁。 */
    val markers: MarkerService = MarkerService(this, api, context, io)

    internal suspend fun <T> markerGuard(member: Membership, session: String,
        block: suspend (TimelineDao) -> T): T = gate.withLock {
        checkFavoriteOwner(member.key, session)
        receiveLock.withLock {
            val value = block(timeline())
            checkFavoriteOwner(member.key, session)
            value
        }
    }

    private val flushing = Mutex()
    private val historyLock = Mutex()

    private val progress = MutableStateFlow(Reading())
    val reading: StateFlow<Reading> = progress.asStateFlow()
    @Volatile private var reader: ReadingSession? = null

    /** 界面只上报已经曝光的序号，退出页面时仍由应用作用域提交。 */
    fun viewed(owner: String, seq: Long) {
        val active = reader ?: return
        if (active.member.key == owner && member.value.key == owner && member.value.writable)
            active.batch.observe(seq)
    }

    /** 用户查询历史核对成功时，同时补齐漏掉的实时回执。 */
    fun verifiedPartnerRead(owner: String, seq: Long) {
        reader?.takeIf { it.member.key == owner }?.batch?.confirm(seq, false)
    }

    fun scrolling(owner: String, active: Boolean) {
        reader?.takeIf { it.member.key == owner }?.batch?.scroll(active)
    }

    fun flushReading(owner: String) {
        scrolling(owner, false)
        reader?.takeIf { it.member.key == owner }?.batch?.flush()
    }

    private suspend fun readings() {
        combine(member, api.sessions) { m, login ->
            if (login != null && login.user.id == m.uid && m.paired) m to login.sessionId else null
        }.distinctUntilChangedBy { Triple(it?.first?.key, it?.first?.writable, it?.second) }.collectLatest { pair ->
            progress.value = Reading()
            if (pair == null) return@collectLatest
            val (m, sid) = pair
            while (currentCoroutineContext().isActive) {
                try {
                    val dao = timeline()
                    val cache = archive()
                    val session = ReadingSession(m, sid, api, dao, ::saveReadingSnapshot, ReadingSession.restore(m, dao, cache))
                    reader = session
                    session.run(reconcileIncoming = {
                        safely { reconcileRecalls(m, sid) }
                        reconcileUnread(m, dao, session.batch.current.accepted)
                    }) { state ->
                        val old = progress.value
                        progress.value = state
                        if (state.through > old.through) notices.emit(ChatNotice.Read(m.pair.id, state.through))
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LoomiLogger.warn(e)
                } finally {
                    reader = null
                }
                delay(2_000)
            }
        }
    }

    private var lastArchiveScope: Pair<String, String>? = null

    /** 只有重新核实当前登录和配对后才允许读取传情分区。 */
    suspend fun refresh(): Membership = refreshMembership(recoverDesk = true)

    private suspend fun refreshMembership(recoverDesk: Boolean): Membership = gate.withLock {
        val permit = deskAccess.value
        val session = api.sessions.first()
        val next = if (session?.user?.hasGender != true) Membership() else Membership(session.user.id, api.couple())
        // 老服务、代理或不存在的路由都可能返回同样的 404。只有当前登录的二次证明可清档。
        val absent = session != null && next.uid.isNotBlank() && next.pair == Couple() &&
            api.confirmUnpaired(session.sessionId)
        val login = api.sessions.first()
        if (session?.sessionId == login?.sessionId && session?.user?.id == login?.user?.id) {
            if (current.value.key != next.key || current.value.writable != next.writable || absent || session == null) safely {
                // 首次订阅时成员尚未加载。只有本次会话核实的身份变化才能清除旧通知。
                val verified = when {
                    next.writable -> next.key
                    next.paired || absent -> ""
                    else -> null
                }
                receiveLock.withLock { markers.retainNotice(timeline(), session?.user?.id, verified) }
            }
            current.value = next
            val verified = if (next.writable && session != null) DeskAccess(next.key, session.sessionId) else null
            // 权限错误触发的立即复核不得自动重试同一笔被拒请求。仅在后续常规核实后恢复。
            if (permit != verified && (recoverDesk || permit?.copy(denied = false) != verified) &&
                deskAccess.compareAndSet(permit, verified)) deskChanged()

            safely { retryPurges() }
            val keep = next.financeRetention(confirmedAbsent = absent)
            if (keep != null && lastArchiveScope != (next.uid to keep)) safely {
                // 固定锁顺序：配对锁在前，收件锁在后。与迟到的历史页和发送回执互斥。
                receiveLock.withLock { timeline().clearArchived(next.uid, keep) }
                withContext(io) { context.clearArchivedChat(next.uid, keep) }
                lastArchiveScope = next.uid to keep
            }
        }
        current.value
    }

    /** 在应用进程作用域中启动。轮询弥补配对状态没有 WS 事件的问题。 */
    suspend fun run(): Unit = coroutineScope {
        safely { clearLegacyWidget() }
        // 宿主处理复核，避免失效事件取消发起请求的页面或桌面协程时连带取消复核。
        launch {
            deskAccess.collect { access ->
                if (access?.denied == true) safely { refreshMembership(recoverDesk = false) }
            }
        }
        launch(io) { boardSessions() }
        launch { readings() }
        launch { safely { retryPurges() } }
        launch { safely { scheduled.clearStaging() } }
        launch { safely { archive().clearPresence() } }
        launch {
            latestCity.collectLatest { status ->
                if (status != null) {
                    delay((status.sampledAt + 900 - now()).coerceAtLeast(0) * 1000)
                    latestCity.compareAndSet(status, null)
                }
            }
        }
        launch {
            // 同一会话补选成功后立即启动配对查询；补选前不启动位置、通话或情侣连接。
            api.sessions.map { it?.takeIf { s -> s.user.hasGender }?.sessionId }.distinctUntilChanged().collectLatest { sid ->
                current.value = Membership()
                deskAccess.value = null
                deskChanged()
                // 退出和换号不依赖服务端在线。暂未核实配对时仅比对登录账号。
                safely {
                    receiveLock.withLock {
                        val uid = api.sessions.first()?.user?.id
                        markers.retainNotice(timeline(), uid)
                    }
                }
                if (sid == null) return@collectLatest
                while (isActive) {
                    safely { refresh() }
                    delay(if (member.value.paired) 30000 else 6000)
                }
            }
        }
        launch {
            // 每 30 秒刷新可能只改变对方在线状态或资料，保留相同身份下已授权的语音连接。
            member.distinctUntilChanged(::sameSocketOwner).collectLatest { identity ->
                val session = api.sessions.first()?.takeIf { it.user.id == identity.uid }?.sessionId.orEmpty()
                timers.reset(identity, session)
                if (!identity.writable || latestCity.value?.coupleId != identity.pair.id) {
                    latestCity.value = null
                    lastFenceLabel.value = ""
                    context.getSystemService(NotificationManager::class.java).cancel(9102)
                }
                if (!identity.paired) {
                    // 未配对设备也必须接收 session.kick，不能等到下一次轮询。
                    if (identity.uid.isBlank()) return@collectLatest
                    while (isActive) {
                        safely { api.listen(identity, 0) }
                        delay(2500)
                    }
                    return@collectLatest
                }
                val dao = storage.open().timeline()
                // 消息帧只使缓存失效，串行重读由连接作用域托管，不阻塞收信。
                if (identity.writable) launch { edits.watch(identity.key, session) }
                val invalidated = Channel<Unit>(Channel.CONFLATED)
                if (identity.writable) launch {
                    api.cardOnline.collectLatest { online ->
                        if (!online) {
                            timers.offline()
                            return@collectLatest
                        }
                        while (isActive) {
                            try {
                                timers.refreshLive(session, identity.pair.id)
                            } catch (e: CancellationException) { throw e }
                            catch (_: Exception) { timers.offline() }
                            val interval = if (duo.value.online) 60_000L else 5_000L
                            withTimeoutOrNull(interval) { invalidated.receive() }
                        }
                    }
                }
                launch(start = CoroutineStart.UNDISPATCHED) {
                    api.events.collect { event ->
                        val observed = current.value
                        if (event.couple_id != identity.pair.id || !sameSocketOwner(identity, observed)) return@collect
                        safely {
                            when (event.type) {
                                "chat.message", "chat.card" -> {
                                    val row = codec.decodeFromJsonElement<Message>(event.data)
                                    receiveMessages(dao, identity, listOf(row))
                                    if (row.senderId == identity.uid && !row.attachmentsJson.isNullOrBlank()) delivered.emit(row)
                                    if ((dao.last(identity.key) ?: 0) < row.seq) catchUp(identity)
                                }
                                "chat.recall" -> {
                                    val ack = codec.decodeFromJsonElement<Accepted>(event.data)
                                    if (ack.id.isNotBlank()) recalled(identity, ack.id, now())
                                    else catchUp(identity, true)
                                }
                                "chat.ack" -> {
                                    // WebSocket 发送确认也叫 chat.ack，只有纯序号事件代表阅读。
                                    val data = event.data as? JsonObject ?: return@safely
                                    if (data.keys != setOf("seq")) return@safely
                                    val seq = codec.decodeFromJsonElement<ReadReceipt>(data).seq
                                    if (seq > 0 && event.user_id in listOf(identity.uid, identity.pair.partnerId)) {
                                        reader?.takeIf { it.member.key == identity.key }?.batch
                                            ?.confirm(seq, event.user_id == identity.uid)
                                    }
                                }
                                "chat.focus", "duo.changed" -> {
                                    if (duo.value.missing && event.type == "chat.focus") {
                                        timers.legacy(codec.decodeFromJsonElement(event.data))
                                    } else invalidated.trySend(Unit)
                                }
                                "board.changed" -> activeBoard.value?.refresh()
                                "desk.changed" -> deskChanged()
                                "couple.meta" -> safely { refresh() }
                                "presence.status", "presence.location" -> if (identity.writable && event.user_id == identity.pair.partnerId) {
                                    val p = codec.decodeFromJsonElement<Presence>(event.data)
                                    if (p.coupleId == identity.pair.id && p.userId == event.user_id)
                                        handlePartnerPresence(observed, p.visibleLocation())
                                }
                            }
                        }
                    }
                }
                launch {
                    while (isActive) {
                        delay(1000)
                        if (timers.tick()) invalidated.trySend(Unit)
                    }
                }
                if (identity.writable) schedule(context)
                safely { catchUp(identity, dao.last(identity.key) == null) }
                while (isActive) {
                    safely { api.listen(identity, dao.last(identity.key) ?: 0L) }
                    delay(2500)
                    safely { catchUp(identity, false) }
                }
            }
        }
    }

    /** 撤回不产生新序号。只请求有未读记录的页，避免旧内容覆盖新状态或重复提醒。 */
    private suspend fun reconcileUnread(identity: Membership, dao: TimelineDao, floor: Long) {
        val partner = identity.pair.partnerId
        // 阅读会话只随账号、配对和写权限切换。昵称或在线状态变化不应中断核对。
        fun samePair(): Boolean {
            val active = current.value
            return active.key == identity.key && active.pair.partnerId == partner &&
                active.writable == identity.writable
        }
        val unread = dao.unreadSequences(identity.key, partner, floor).first()
        var index = 0
        while (index < unread.size && samePair()) {
            val start = unread[index]
            val page = api.history(start - 1)
            if (!samePair() || page.firstOrNull()?.seq != start ||
                page.any { it.coupleId != identity.pair.id }) return
            val updates = page.filter { row ->
                row.senderId == partner && (row.recalledAt != null || row.readAt != null) &&
                    unread.binarySearch(row.seq) >= 0
            }
            if (updates.isNotEmpty()) receiveMessages(dao, identity, updates)
            val end = page.last().seq
            if (end < start) return
            while (index < unread.size && unread[index] <= end) index++
        }
    }

    /** 重新进入时还要核对旧消息的撤回和已读状态。 */
    suspend fun catchUp(identity: Membership, full: Boolean = false): Unit = historyLock.withLock {
        val dao = storage.open().timeline()
        val cursor = dao.last(identity.key)
        // 后台同步可能没有常驻阅读会话，前台则由连接建立后的回调核对。
        if (!full && cursor != null && reader?.member?.key != identity.key) {
            val floor = ReadingSession.restore(identity, dao, archive()).accepted
            reconcileUnread(identity, dao, floor)
        }
        val pending = if (full || cursor == null) null else dao.pendingReview(identity.key)
        var seq = if (full) 0L else minOf(cursor ?: 0L, pending?.minus(1) ?: Long.MAX_VALUE)
        // 首次拉取整个历史库时，沿用原来的 30 秒新消息窗口。
        val since = if (cursor == null) now() - 30 else 0L
        while (sameSocketOwner(current.value, identity)) {
            val rows = api.history(seq)
            if (rows.isEmpty()) break
            if (rows.any { it.coupleId != identity.pair.id }) break
            receiveMessages(dao, identity, rows, since)
            rows.filter { it.senderId == identity.uid && !it.attachmentsJson.isNullOrBlank() }
                .forEach { delivered.emit(it) }
            seq = rows.last().seq
            if (rows.size < 100) break
        }
    }

    /** 实时推送与补拉可能交错。检查连续游标和乱序入库记录，保证每条新消息只提醒一次。 */
    private suspend fun receiveMessages(
        dao: TimelineDao, identity: Membership, rows: List<Message>, since: Long = 0L,
    ): Unit = receiveLock.withLock {
        if (current.value.key != identity.key || !current.value.paired) return@withLock
        val cursor = dao.last(identity.key) ?: 0L
        for (row in rows) row.recalledAt?.let { removeOriginal(dao, identity, row.id, it) }
        val fresh = rows.filter { row ->
            row.seq > cursor && row.createdAt >= since && row.readAt == null && row.recalledAt == null &&
                row.coupleId == identity.pair.id && row.senderId == identity.pair.partnerId &&
                row.senderId.isNotBlank() && row.senderId != identity.uid &&
                dao.storedPayload(identity.key, row.seq) == null &&
                dao.metadata(identity.key, "chat-recall/${row.id}") == null
        }
        dao.receive(identity.key, rows)
        val batch = reader?.takeIf { it.member.key == identity.key }?.batch
        rows.filter { it.senderId == identity.uid && it.readAt != null }.maxOfOrNull { it.seq }
            ?.let { batch?.confirm(it, false) }
        for (row in fresh) {
            if (row.seq <= (batch?.current?.seen ?: 0L) || row.msgType == "system") continue
            notices.emit(ChatNotice.Incoming(row))
            incoming.emit(row)
        }
        // 补拉可能同时包含较早的已读消息和更新的未读消息。
        val partnerRows = rows.filter { it.senderId == identity.pair.partnerId }
        partnerRows.filter { it.readAt != null }.maxOfOrNull { it.seq }?.let {
            batch?.confirm(it, true)
            notices.emit(ChatNotice.Read(identity.pair.id, it))
        }
    }

    /** 多端撤回、实时回执与补拉共用一条清理路径。 */
    suspend fun recalled(identity: Membership, id: String, at: Long): Unit = receiveLock.withLock {
        if (member.value.key == identity.key) removeOriginal(timeline(), identity, id, at)
    }

    /** 与撤回清理共用收件锁，每个进程只清理一次异常中断的暂存文件。 */
    private var interruptedMediaCleared = false

    /** 启动即重试，不要求联网，保留未撤回的常规预览缓存。 */
    private suspend fun retryPurges(): Unit = receiveLock.withLock {
        if (!interruptedMediaCleared) interruptedMediaCleared = withContext(io) { context.clearInterruptedMedia() }
        val dao = timeline()
        for (pending in dao.pendingPurges()) {
            finishPurge(dao, pending.owner, pending.section, codec.decodeFromString(pending.payload))
        }
    }

    /** 删除与通知可能因取消中断，直至全部文件确认消失才移除重试标记。 */
    private suspend fun finishPurge(dao: TimelineDao, owner: String, section: String, ids: Set<String>): Unit {
        if (withContext(io) { context.purgeChatMedia(owner, ids) }) dao.dropIndex(owner, section)
    }

    /** 原消息和待清理媒体 ID 在同一事务内交接。重复事件仍应重试失败的文件清理。 */
    private suspend fun removeOriginal(dao: TimelineDao, identity: Membership, id: String, at: Long): Unit {
        val key = identity.key
        val known = dao.metadata(key, "chat-recall/$id") != null
        if (!known) dao.markRecalled(key, id, at)
        val section = "chat-purge/$id"
        val payload = dao.metadata(key, section)
        if (known && payload == null) return
        val media = payload?.let { codec.decodeFromString<Set<String>>(it) }.orEmpty()
        markers.recalled(dao, key, id)
        notices.emit(ChatNotice.Recall(identity.pair.id, id, media))
        if (payload != null) finishPurge(dao, key, section, media)
    }

    /** 已读消息也可能在离线时撤回。旧服没有撤回接口时，按收藏所在的历史页核对。 */
    suspend fun reconcileRecalls(identity: Membership, session: String): Unit {
        var after = 0L
        try {
            while (member.value.key == identity.key) {
                val rows = api.chatRecalls(session, identity.pair.id, after)
                for (row in rows) {
                    require(row.id.isNotBlank() && row.seq > after)
                    recalled(identity, row.id, row.at)
                    after = row.seq
                }
                if (rows.size < 500) return
            }
        } catch (e: RequestFailure) {
            if (e.status != 404) throw e
            val seqs = timeline().stars(identity.key).first().map { codec.decodeFromString<ChatStar>(it.reference).seq }
            var end = 0L
            val marks = timeline().markerBook(identity.key)
            val markers = (marks.pins + marks.snoozes).map { it.seq }
            for (seq in (seqs + markers + timeline().creationSequences(identity.key)).sorted()) {
                if (seq <= end) continue
                if (api.sessions.first()?.sessionId != session || member.value.key != identity.key) return
                val page = api.scheduledHistory(session, seq - 1)
                if (page.any { it.coupleId != identity.pair.id }) return
                for (row in page) row.recalledAt?.let { recalled(identity, row.id, it) }
                end = page.lastOrNull()?.seq ?: seq
            }
        }
    }

    /** 网络请求不占用配对锁。写入前复核身份，撤回标记和收藏在同一事务中检查。 */
    suspend fun saveStars(key: String, session: String, remote: List<ChatStar>? = null,
        before: ChatStar? = null, local: ChatStar? = null): Unit {
        if (local != null && before == null) {
            val identity = gate.withLock {
                checkFavoriteOwner(key, session)
                require(timeline().metadata(key, "chat-recall/${local.message}") == null)
                current.value
            }
            require(local.local)
            verifyChatSource(identity, session, ChatSource(local.message, local.seq))
        }
        gate.withLock {
            checkFavoriteOwner(key, session)
            timeline().saveStars(key, remote, before, local)
        }
    }

    /** 原页核对不持锁。确认时在配对锁和 Room 事务内重新验证来源及目标，撤回和创建不可交错。 */
    suspend fun chatCreation(key: String, session: String, source: ChatSource, change: CreationChange,
        bills: ChatBills): CreationBook = withContext(io) {
        if (change is CreationChange.Add || change is CreationChange.Link) {
            val identity = gate.withLock {
                checkFavoriteOwner(key, session)
                require(timeline().metadata(key, "chat-recall/${source.message}") == null)
                current.value
            }
            verifyChatSource(identity, session, source)
        }
        gate.withLock {
            checkFavoriteOwner(key, session)
            val db = storage.open()
            db.withTransaction {
                val result = db.archive().creation(current.value, db.timeline(), source, change, bills)
                checkFavoriteOwner(key, session)
                result
            }
        }
    }

    /** 首次加入收藏或确认新关联前回查原页。仅网络不可达时允许离线副本。 */
    private suspend fun verifyChatSource(identity: Membership, session: String, row: ChatSource): Unit {
        require(row.seq > 0)
        val page = try {
            api.scheduledHistory(session, row.seq - 1)
        } catch (_: IOException) {
            currentCoroutineContext().ensureActive()
            return
        }
        val original = page.firstOrNull()?.takeIf {
            it.seq == row.seq && it.id == row.message && it.coupleId == identity.pair.id
        } ?: throw RequestFailure(409, "暂时无法核对原消息，请刷新")
        original.recalledAt?.let {
            recalled(identity, original.id, it)
            throw RequestFailure(410, "原消息已撤回")
        }
    }

    private var ledgerRead: LedgerRead? = null

    /** 在请求之前绑定原登录。新的刷新先开始时，旧请求不能覆盖较新的删除结果。 */
    suspend fun beginLedgerRead(key: String): LedgerRead = gate.withLock {
        val login = requireNotNull(api.sessions.first())
        require(current.value.acceptsFinance(key) && login.user.id == current.value.uid)
        LedgerRead(key, login.sessionId).also { ledgerRead = it }
    }

    /** 不含对账证据的缓存写入不清理已确认批次。 */
    suspend fun saveFinanceLedger(key: String, accounts: List<Account>, rows: List<Transaction>): Unit =
        commitLedger(key, accounts, rows, null, emptyList())

    /** 完整刷新只移除请求前已存在且当前版本未变化的回执。 */
    suspend fun saveFinanceLedger(read: LedgerRead, accounts: List<Account>, rows: List<Transaction>,
        changes: List<BillRefresh>): Unit = commitLedger(read.key, accounts, rows, read, changes)

    private suspend fun commitLedger(key: String, accounts: List<Account>, rows: List<Transaction>,
        read: LedgerRead?, changes: List<BillRefresh>): Unit = gate.withLock {
        val active = current.value
        if (read != null) require(ledgerRead === read && api.sessions.first()?.sessionId == read.session)
        require(active.acceptsFinance(key) && accounts.all { it.coupleId == active.pair.id } &&
            rows.all { it.coupleId == active.pair.id })
        val dao = archive()
        // 同一事务清掉已删除支出的本机地点，热力图未打开时也不留下引用。
        val snapshots = mutableListOf(Snapshot(key, "accounts", codec.encodeToString(accounts)),
            Snapshot(key, "transactions", codec.encodeToString(rows)))
        val places = dao.read(key, "places")
        if (places != null) {
            val local = codec.decodeFromString<Map<String, PlaceDraft>>(places)
            val live = rows.filter { it.operatorId == active.uid && it.txType == "expense" }.mapTo(hashSetOf()) { it.id }
            val updated = local.filterKeys { it in live }
            if (updated.size != local.size) snapshots += Snapshot(key, "places", codec.encodeToString(updated))
        }
        val liveIds = rows.mapTo(hashSetOf()) { "tx/${it.id}" }
        val db = storage.open()
        db.withTransaction {
            dao.saveBillImports(snapshots)
            val removed = dao.applyBillRefresh(key, changes)
            db.timeline().pruneCreations(key) { kind, id ->
                kind == CreationKind.Bill && (id in removed || id.startsWith("tx/") && id !in liveIds)
            }
            if (read != null) require(api.sessions.first()?.sessionId == read.session)
        }
        ledgerRead = null
    }

    /** 缓存和聊天引用共用事务。跳过请求期间刚变更的批次，尤其是新成功的回执。 */
    private suspend fun ArchiveDao.applyBillRefresh(key: String, changes: List<BillRefresh>): Set<String> {
        val removed = hashSetOf<String>()
        for ((before, after, target) in changes) {
            require(before.owner == key && after.owner == key && before.section == after.section &&
                before.section.startsWith("bill-import/"))
            if (read(key, before.section) != before.payload) continue
            put(after)
            if (target != null) removed.add(target)
        }
        return removed
    }

    /** 导入页的完整在线核对也只能清理原请求发出时已存在的回执。 */
    suspend fun reconcileImports(key: String, session: String, changes: List<BillRefresh>): Unit = gate.withLock {
        checkFavoriteOwner(key, session)
        val db = storage.open()
        db.withTransaction {
            val removed = db.archive().applyBillRefresh(key, changes)
            if (removed.isNotEmpty()) db.timeline().pruneCreations(key) { kind, id ->
                kind == CreationKind.Bill && id in removed
            }
            checkFavoriteOwner(key, session)
        }
    }

    /** 旧服务下只保存本人已有支出的地点，与完整账本刷新和解绑定互斥。 */
    suspend fun savePlace(key: String, id: String, value: PlaceDraft?): Unit = gate.withLock {
        val active = current.value
        require(active.writable && active.acceptsFinance(key))
        val dao = archive()
        if (value != null) require(dao.transactions(key).orEmpty().any {
            it.id == id && it.operatorId == active.uid && it.coupleId == active.pair.id && it.txType == "expense"
        })
        val local = dao.read(key, "places")?.let { codec.decodeFromString<Map<String, PlaceDraft>>(it) }.orEmpty()
        val updated = if (value == null) local - id else local + (id to value)
        val payload = codec.encodeToString(updated)
        require(payload.toByteArray().size <= 1_500_000)
        dao.put(Snapshot(key, "places", payload))
    }

    /** 与配对刷新串行，避免旧任务在清理之后复写已解除的配对。 */
    suspend fun saveBillImports(key: String, rows: List<Snapshot>): Unit = gate.withLock {
        require(current.value.writable && current.value.acceptsFinance(key) && rows.all { it.owner == key })
        archive().saveBillImports(rows)
    }

    /** 放弃、重试与回执竞争时，只有持有当前完整阶段快照的一方能继续。 */
    suspend fun replaceChatBill(key: String, session: String, before: Snapshot, after: Snapshot,
        batch: String, removeLink: Boolean): Unit = gate.withLock {
        checkFavoriteOwner(key, session)
        require(before.owner == key && after.owner == key && before.section == "bill-import/$batch/0" &&
            after.section == before.section && batch.isNotBlank())
        val db = storage.open()
        db.withTransaction {
            require(db.archive().read(key, before.section) == before.payload)
            db.archive().put(after)
            if (removeLink) db.timeline().pruneCreations(key) { kind, id -> kind == CreationKind.Bill && id == batch }
            checkFavoriteOwner(key, session)
        }
    }

    /** 导入撤销或跳过后，同时清理对应批次行的聊天入口。 */
    suspend fun removeBillLinks(key: String, rows: List<Snapshot>, ids: Set<String>): Unit = gate.withLock {
        require(current.value.writable && current.value.acceptsFinance(key) &&
            rows.all { it.owner == key && it.section.startsWith("bill-import/") })
        val db = storage.open()
        db.withTransaction {
            db.archive().saveBillImports(rows)
            db.timeline().pruneCreations(key) { kind, id -> kind == CreationKind.Bill && id in ids }
        }
    }

    private val purchaseUpdates = MutableStateFlow(0L)
    /** 页面留在前台期间，即使直接关闭核对弹层也能获知已购状态。 */
    val purchaseChanges: StateFlow<Long> = purchaseUpdates.asStateFlow()

    /** 共享购物每次持久化都在配对锁内核对当前登录和分区。 */
    suspend fun saveCheckoutArchive(key: String, session: String, order: String, rows: List<Snapshot>): Unit =
        gate.withLock {
            require(current.value.writable && current.value.acceptsFinance(key) && order.isNotBlank() && rows.isNotEmpty())
            require(rows.all { it.owner == key && (it.section == "bill-notices" || it.section.startsWith("bill-import/$order/")) })
            val dao = archive()
            require(api.sessions.first()?.sessionId == session)
            dao.saveBillImports(rows)
        }

    /** 本地购物、已选支付通知和导入批次同一事务落盘。必须先持有通知锁。 */
    suspend fun reservePurchase(key: String, session: String, products: List<TodoItem>, order: String,
        rows: List<Snapshot>): Unit = gate.withLock {
        val member = current.value
        require(member.writable && member.acceptsFinance(key) && order.isNotBlank() && rows.isNotEmpty())
        require(rows.all { it.owner == key && (it.section == "bill-notices" || it.section.startsWith("bill-import/$order/")) })
        val dao = archive()
        val old = codec.decodeFromString<TodoStore>(requireNotNull(dao.read(key, "todos")))
        val next = old.purchase(products, member.uid, order)
        require(api.sessions.first()?.sessionId == session)
        dao.saveBillImports(rows + lifeSnapshot(key, "todos", codec.encodeToString(next)))
        purchaseUpdates.update { it + 1 }
    }

    /** 在配对锁中复查会话。图片读取和写入均不得跨账号、配对或冷静期。 */
    private suspend fun checkFavoriteOwner(key: String, session: String): Unit {
        val member = current.value
        val login = api.sessions.first()
        require(member.writable && member.acceptsFinance(key) && session.isNotEmpty() &&
            login?.sessionId == session && login.user.id == member.uid)
        currentCoroutineContext().ensureActive()
    }

    /** 图片仅在查看对应条目时读取，不随整张列表载入。 */
    suspend fun favoritePhoto(key: String, session: String, row: Favorite): String = withContext(io) {
        gate.withLock {
            checkFavoriteOwner(key, session)
            val dao = archive()
            require(row.photo != null && row in dao.favorites(key))
            val image = requireNotNull(dao.read(key, "favorite-photo/${row.id}"))
            checkFavoriteOwner(key, session)
            image
        }
    }

    /** 来源和目标一同落盘，确认过期时不产生孤立行程或购物条目。 */
    suspend fun editFavorites(key: String, session: String, change: FavoriteChange): List<Favorite> = withContext(io) {
        gate.withLock {
            checkFavoriteOwner(key, session)
            val dao = archive()
            val plan = dao.favoritePlan(key, current.value.uid, change)
            checkFavoriteOwner(key, session)
            if (plan.rows.isNotEmpty()) dao.saveFavorites(plan.rows, plan.removePhoto)
            plan.items
        }
    }

    /** 只解码本人经系统选择的本地图片，原图不进入缓存、上传队列或分享草稿。 */
    suspend fun pickFavoritePhoto(uri: Uri): String = withContext(io) { favoriteImage(context, uri) }

    /** 对当前会话做比较后更新，避免离线编辑、关联清理或解绑彼此覆盖。 */
    suspend fun editTravel(key: String, session: String, edit: (List<TravelStop>) -> List<TravelStop>): List<TravelStop> =
        withContext(io) {
            gate.withLock {
                val member = current.value
                require(member.writable && member.acceptsFinance(key) && api.sessions.first()?.sessionId == session)
                val dao = archive()
                val old = dao.read(key, "travel")?.let { codec.decodeFromString<List<TravelStop>>(it) }.orEmpty()
                val rows = edit(old)
                require(rows.distinctBy { it.id }.size == rows.size)
                require(current.value.key == key && api.sessions.first()?.sessionId == session)
                if (rows != old) {
                    val snapshot = lifeSnapshot(key, "travel", codec.encodeToString(rows))
                    // 在会话读取和序列化期间也可能收到撤权通知。
                    currentCoroutineContext().ensureActive()
                    dao.saveFavoriteTarget(snapshot, old.map { it.id } - rows.map { it.id }.toSet(), true)
                }
                rows
            }
        }

    /** 完成提示沿用加密聊天回执分区，解绑时与其他 receipt.* 一并清除。 */
    suspend fun focusReceipt(key: String, session: String, hide: String? = null): String = withContext(io) {
        gate.withLock {
            checkFavoriteOwner(key, session)
            val dao = archive()
            if (hide != null) {
                require(hide.isNotBlank())
                dao.put(Snapshot(key, FOCUS_RECEIPT, hide))
            }
            val result = hide ?: dao.read(key, FOCUS_RECEIPT).orEmpty()
            checkFavoriteOwner(key, session)
            result
        }
    }

    /** 本机确认与收起完成提示同一笔落盘，保留手动复查入口。 */
    suspend fun markFocusHabit(key: String, session: String, target: FocusTarget, at: Long): Unit {
        editHabitRows(key, session, target.timer) { target.markLocal(it, current.value.uid, at) }
    }

    /** 仅本机打卡与解绑共用配对锁，拒绝跨登录或带积分的快照。 */
    suspend fun editHabits(key: String, session: String, edit: (List<Habit>) -> List<Habit>): List<Habit> =
        editHabitRows(key, session, null, edit)

    private suspend fun editHabitRows(key: String, session: String, timer: String?,
        edit: (List<Habit>) -> List<Habit>): List<Habit> =
        withContext(io) {
            gate.withLock {
                val identity = current.value
                require(identity.writable && identity.acceptsFinance(key) && api.sessions.first()?.sessionId == session)
                val dao = archive()
                val old = dao.read(key, "habits")?.let { codec.decodeFromString<List<Habit>>(it) }.orEmpty()
                val next = edit(old)
                require(next.distinctBy { it.id }.size == next.size && next.all { it.privateFor(identity.uid) })
                require(current.value.key == key && api.sessions.first()?.sessionId == session)
                val changes = buildList {
                    if (next != old) add(lifeSnapshot(key, "habits", codec.encodeToString(next)))
                    if (timer != null) add(Snapshot(key, FOCUS_RECEIPT, timer))
                }
                if (changes.isNotEmpty()) dao.saveBillImports(changes)
                next
            }
        }

    /** 仅本机家务与解绑共用配对锁，拒绝跨登录或带积分的快照。 */
    suspend fun editChores(key: String, session: String, edit: (List<Chore>) -> List<Chore>): List<Chore> =
        withContext(io) {
            gate.withLock {
                val identity = current.value
                require(identity.writable && identity.acceptsFinance(key) && api.sessions.first()?.sessionId == session)
                val dao = archive()
                val old = dao.read(key, "chores")?.let { codec.decodeFromString<List<Chore>>(it) }.orEmpty()
                val next = edit(old)
                require(next.distinctBy { it.id }.size == next.size && next.all { it.privateFor(identity.uid) })
                require(current.value.key == key && api.sessions.first()?.sessionId == session)
                if (next != old) dao.put(lifeSnapshot(key, "chores", codec.encodeToString(next)))
                next
            }
        }

    /** 待办与日历共用配对锁，隔离会话和冷静期。 */
    suspend fun editTodos(key: String, session: String, edit: (TodoStore) -> TodoStore): TodoStore =
        requireNotNull(editTodosIfPending(key, session, null, edit))

    /** 提交与放弃共用配对锁。过期的回执返回 null，不更新提醒也不触发调度。 */
    internal suspend fun editTodosIfPending(key: String, session: String, pending: LifeEdit?,
        edit: (TodoStore) -> TodoStore): TodoStore? =
        withContext(io) {
            gate.withLock {
                val identity = current.value
                require(identity.writable && identity.acceptsFinance(key) && api.sessions.first()?.sessionId == session)
                val dao = archive()
                if (pending != null && !dao.hasLifeEdit(key, pending)) return@withLock null
                val old = dao.read(key, "todos")?.let { codec.decodeFromString<TodoStore>(it) } ?: TodoStore()
                val edited = edit(old)
                val next = edited.copy(publishing = edited.publishing.intersect(edited.drafts.map { it.id }.toSet()))
                require(next.drafts.distinctBy { it.id }.size == next.drafts.size && next.drafts.all {
                    it.owner == identity.uid && it.revision == 0L && it.task.valid() &&
                        it.assignee.isEmpty() && it.requestedBy.isEmpty()
                } && next.alarms.values.all { it.minutes in 1..10080 })
                require(current.value.key == key && api.sessions.first()?.sessionId == session)
                if (next != old) {
                    val removed = old.drafts.map { it.id } - next.drafts.map { it.id }.toSet()
                    val target = lifeSnapshot(key, "todos", codec.encodeToString(next))
                    if (removed.isEmpty()) dao.put(target)
                    else {
                        val db = storage.open()
                        db.withTransaction {
                            dao.saveFavoriteTarget(target, removed, false)
                            db.timeline().pruneCreations(key) { kind, id ->
                                (kind == CreationKind.Task || kind == CreationKind.Shop) && id in removed
                            }
                        }
                    }
                }
                next
            }
        }

    /** 两个分类一次落盘。锁内重读去重，副本不继承链接、指派、授权或提醒。 */
    suspend fun importExchange(key: String, session: String, file: Exchange): Int = withContext(io) {
        gate.withLock {
            val identity = current.value
            require(identity.writable && identity.acceptsFinance(key) && api.sessions.first()?.sessionId == session)
            val dao = archive()
            val old = dao.read(key, "todos")?.let { codec.decodeFromString<TodoStore>(it) } ?: TodoStore()
            val plans = dao.read(key, "calendar")?.let { codec.decodeFromString<List<PersonalPlan>>(it) }.orEmpty()
            val selected = file.checked()
            val newTasks = (selected.tasks - old.drafts.map { it.task }.toSet()).map {
                TodoItem(messageKey(), identity.uid, 0, it)
            }
            val newPlans = (selected.plans - plans.map { it.item.plan }.toSet()).map {
                PersonalPlan(CalendarItem(messageKey(), identity.uid, 0, PlanStatus.Private, it))
            }
            val changes = buildList {
                if (newTasks.isNotEmpty()) add(lifeSnapshot(key, "todos",
                    codec.encodeToString(old.copy(drafts = old.drafts + newTasks))))
                if (newPlans.isNotEmpty()) add(lifeSnapshot(key, "calendar", codec.encodeToString(plans + newPlans)))
            }
            require(current.value.key == key && api.sessions.first()?.sessionId == session)
            if (changes.isNotEmpty()) dao.saveBillImports(changes)
            newTasks.size + newPlans.size
        }
    }

    private fun lifeSnapshot(key: String, section: String, data: String): Snapshot {
        require(data.toByteArray().size <= 1_500_000)
        return Snapshot(key, section, data)
    }

    /** 不在配对锁内等待文件提供方。读写只允许系统授权的内容地址。 */
    suspend fun readExchange(uri: Uri, password: CharArray): Exchange = withContext(io) {
        require(uri.scheme == "content")
        runInterruptible {
            requireNotNull(context.contentResolver.openInputStream(uri)).use { decryptExchange(it, password) }
        }
    }

    /** 写出前再次核对会话，仅将已完成加密的字节交给提供方。 */
    suspend fun writeExchange(key: String, session: String, uri: Uri, file: Exchange, password: CharArray): Unit =
        withContext(io) {
            require(uri.scheme == "content")
            val bytes = file.encrypt(password)
            val identity = current.value
            require(identity.writable && identity.acceptsFinance(key) && api.sessions.first()?.sessionId == session)
            runInterruptible {
                requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { it.write(bytes) }
            }
        }

    /** 仅有已上传任务的个人提醒时才需联网，旧接口或断网不会阻止本机提醒。 */
    internal suspend fun checkTodoReminders(session: Session): Unit {
        val who = member.value
        if (!who.writable || who.uid != session.user.id) return
        val store = editTodos(who.key, session.sessionId) { it }
        if (store.alarms.isEmpty()) return
        val ids = store.drafts.mapTo(hashSetOf()) { it.id }
        val shared = if (store.alarms.keys.all { it in ids }) null else try {
            api.todos(session.sessionId).takeIf { it.couple == who.pair.id }?.items
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }
        armTodos(who.key, session.sessionId, shared)
    }

    /** 已撤回或完成前关闭的提醒不会补发。 */
    suspend fun armTodos(key: String, session: String, shared: List<TodoItem>?): Unit {
        val now = Instant.now()
        editTodos(key, session) { store ->
            val rows = store.drafts + shared.orEmpty().filter { it.task.valid() }
            val next = if (shared == null) store else store.copy(alarms = store.alarms.filterKeys { id ->
                rows.any { it.id == id && it.task.date.isNotEmpty() }
            })
            val delivered = next.remind(rows, now) { notifyCalendar(context, it, todos = true) }
            delivered.schedule(context, rows, now)
            delivered
        }
    }

    /** 与解绑、冷静期、提醒投递共用配对锁。只持久化本人日程，邀请和授权日期均不落盘。 */
    suspend fun editCalendar(key: String, session: String,
        edit: (List<PersonalPlan>) -> List<PersonalPlan>): List<PersonalPlan> =
        requireNotNull(editCalendarIfPending(key, session, null, edit))

    /** 在写日程和本人提醒的同一临界区重读待处理记录，已放弃返回 null。 */
    internal suspend fun editCalendarIfPending(key: String, session: String, pending: LifeEdit?,
        edit: (List<PersonalPlan>) -> List<PersonalPlan>): List<PersonalPlan>? = gate.withLock {
        val identity = current.value
        require(identity.writable && identity.acceptsFinance(key) && api.sessions.first()?.sessionId == session)
        val dao = archive()
        if (pending != null && !dao.hasLifeEdit(key, pending)) return@withLock null
        val previous = dao.read(key, "calendar")?.let { codec.decodeFromString<List<PersonalPlan>>(it) }.orEmpty()
        val next = withContext(io) { edit(previous) }
        require(next.distinctBy { it.item.id }.size == next.size && next.all {
            it.item.owner == identity.uid && it.minutes in 0..10080 && (!it.atStart || it.minutes == 0) && it.item.plan.valid()
        })
        require(current.value.key == key && api.sessions.first()?.sessionId == session)
        if (next != previous) {
            val data = codec.encodeToString(next)
            require(data.toByteArray().size <= 1_500_000)
            val removed = previous.map { it.item.id } - next.map { it.item.id }.toSet()
            saveCalendarTargets(key, listOf(Snapshot(key, "calendar", data)), removed)
        }
        next
    }

    /** 系统日历同步与手动删除沿用同一套引用清理。 */
    private suspend fun saveCalendarTargets(key: String, rows: List<Snapshot>, removed: List<String>): Unit {
        val db = storage.open()
        db.withTransaction {
            db.archive().saveBillImports(rows)
            if (removed.isNotEmpty()) db.timeline().pruneCreations(key) { kind, id ->
                kind == CreationKind.Event && id in removed
            }
        }
    }

    /** 仅在日历页显式授权后调用。预览和确认共用配对锁，确认必须重新读取两端并核对原预览。 */
    suspend fun deviceCalendar(key: String, session: String, date: LocalDate,
        choice: DeviceChoice? = null): List<DeviceChange> = devicePreview(key, session, date, choice).changes

    /** 除可处理差异外，一并返回专用日历中已保留原样的事件数量。 */
    suspend fun devicePreview(key: String, session: String, date: LocalDate,
        choice: DeviceChoice? = null): DevicePreview = withContext(io) {
        gate.withLock {
            val identity = current.value
            suspend fun checkOwner() {
                val login = api.sessions.first()
                require(identity.writable && identity.acceptsFinance(key) && current.value.key == key &&
                    login?.sessionId == session && login.user.id == identity.uid)
                currentCoroutineContext().ensureActive()
            }
            checkOwner()
            val dao = archive()
            val prior = dao.read(key, "device-calendar")
            var book = prior?.let { codec.decodeFromString<DeviceBook>(it) } ?: DeviceBook()
            val provider = LocalCalendarProvider(context, book.account)
            provider.checkAccess()
            fun binding(): Snapshot {
                val data = codec.encodeToString(book)
                require(data.toByteArray().size <= 1_500_000)
                return Snapshot(key, "device-calendar", data)
            }
            if (prior == null) dao.put(binding())
            val calendar = provider.open(book.calendar)
            if (book.calendar == null) {
                checkOwner()
                book = book.copy(calendar = calendar)
                dao.put(binding())
            }
            var rows = dao.read(key, "calendar")?.let { codec.decodeFromString<List<PersonalPlan>>(it) }.orEmpty()
            suspend fun preview(): DevicePreview {
                checkOwner()
                val events = provider.events(calendar)
                val changes = deviceChanges(identity.uid, rows, events, book.links, date, ZoneId.systemDefault())
                provider.checkAccess()
                checkOwner()
                return DevicePreview(changes, events.count { it.slot == null })
            }
            val available = preview()
            if (choice == null) return@withLock available
            val change = choice.change
            require(change in available.changes)
            var id = change.item ?: messageKey()
            var event = change.event
            var anchor = change.anchor
            when {
                change.difference == DeviceDifference.Recover -> Unit
                choice.direction == DeviceDirection.ToSystem -> {
                    require(change.app != null || change.link != null)
                    event = provider.write(calendar, change)
                }
                else -> {
                    require(change.importable && (event != null || change.link != null))
                    val before = change.before
                    val plan = change.importPlan(before)
                    val old = rows.find { it.item.id == id }
                    require(old?.item == before)
                    val next = if (before != null && before.revision > 0) {
                        // 只在明确确认后更新本人已上传日程。沿用 L02 版本校验，冲突不改本机。
                        provider.checkAccess()
                        val action = if (plan == null) PlanAction.Delete else PlanAction.Save
                        val result = api.changeCalendar(CalendarChange(identity.pair.id, id, before.revision, action, plan), session)
                        require(result.couple == identity.pair.id)
                        val updated = result.items.find { it.id == id }
                        if (plan == null) require(updated == null)
                        else require(updated?.owner == identity.uid && updated.plan == plan && updated.revision > before.revision)
                        updated
                    } else if (plan == null) null
                    else if (before != null) before.copy(plan = plan)
                    else {
                        // 恋屿已删除的安排只可作为新的本机副本恢复。
                        id = messageKey()
                        anchor = ""
                        CalendarItem(id, identity.uid, 0, PlanStatus.Private, plan)
                    }
                    rows = rows.filterNot { it.item.id == id } + listOfNotNull(next?.let {
                        old?.copy(item = it) ?: PersonalPlan(it)
                    })
                }
            }
            val link = event?.let { DeviceLink(id, anchor, it.id, it.tag, requireNotNull(it.slot)) }
            book = book.copy(links = book.links.filterNot { it == change.link } + listOfNotNull(link))
            checkOwner()
            provider.checkAccess()
            val data = codec.encodeToString(rows)
            require(data.toByteArray().size <= 1_500_000)
            // 两个分区必须一起落盘，防止导入重试产生副本。
            val removed = if (rows.none { it.item.id == id }) listOf(id) else emptyList()
            saveCalendarTargets(key, listOf(binding(), Snapshot(key, "calendar", data)), removed)
            preview()
        }
    }

    /** 保存成功后立即检查新提醒。WorkManager 定期补偿系统延迟。 */
    suspend fun armCalendar(sessionId: String): Unit {
        val session = api.sessions.first()?.takeIf { it.sessionId == sessionId } ?: return
        checkPlanReminders(session)
    }

    /** 以最新档案重算，旧任务不持有日程内容，也不能在退出后补发。 */
    suspend fun checkPlanReminders(session: Session): Unit {
        val active = member.value
        if (!active.writable || active.uid != session.user.id) return
        val now = Instant.now()
        val next = editCalendar(active.key, session.sessionId) { rows ->
            if (current.value.key != active.key) return@editCalendar rows
            deliverPlanReminders(rows, now) { count -> notifyCalendar(context, count) }
        }
        withContext(io) { queuePlanReminder(context, next, now) }
    }

    /** 只在当前登录与配对下编辑本机加密棋谱。满额须手动删除，绝不覆盖旧局。 */
    suspend fun editLines(key: String, session: String, edit: (List<LineRecord>) -> List<LineRecord>): List<LineRecord> =
        withContext(io) {
            gate.withLock {
                val member = current.value
                require(member.writable && member.key == key && member.pair.id.isNotBlank() && session.isNotBlank())
                require(api.sessions.first()?.let { it.user.id == member.uid && it.sessionId == session } == true)
                val dao = archive()
                val old = dao.read(key, "line-records")?.let { codec.decodeFromString<List<LineRecord>>(it) }.orEmpty()
                val rows = edit(old)
                require(rows.size <= 12 && rows.distinct().size == rows.size && rows.all { it.moves.isNotEmpty() && it.valid() })
                require(current.value.key == key && api.sessions.first()?.sessionId == session)
                currentCoroutineContext().ensureActive()
                if (rows != old) dao.put(lifeSnapshot(key, "line-records", codec.encodeToString(rows)))
                rows
            }
        }

    /** 生活偏好只写入当前可写配对的加密档案，与解绑共用同一把锁。 */
    suspend fun saveLifeHome(key: String, payload: String): Unit = gate.withLock {
        val active = current.value
        require(active.writable && active.key == key && active.pair.id.isNotBlank())
        archive().put(Snapshot(key, "life-home", payload))
    }

    /** 已读进度和补查回执也可能晚于解绑通知，锁内只写当前配对的回执分区。 */
    suspend fun saveReadingSnapshot(row: Snapshot): Unit = gate.withLock {
        require(row.section == "chat.read.progress" || row.section.startsWith("receipt."))
        if (current.value.acceptsFinance(row.owner)) archive().put(row)
    }

    /** 网络查询不持锁。首页的两份快照在同一次配对复核后保存。 */
    suspend fun saveHome(key: String, capsules: List<Entry>, wishes: List<Entry>): Boolean = gate.withLock {
        if (!current.value.acceptsFinance(key)) return@withLock false
        val dao = archive()
        dao.saveCapsules(key, capsules)
        dao.saveWishes(key, wishes)
        true
    }

    /** 清档也会移除广场版本，故空版本不能代替锁内的配对校验。 */
    suspend fun savePlaza(key: String, revision: String?, posts: List<Post>, replies: List<Reaction>): Boolean =
        gate.withLock {
            current.value.acceptsFinance(key) && archive().savePlaza(key, revision, posts, replies)
        }

    /** 迟到的删除确认不能重新创建旧配对的空列表和版本。 */
    suspend fun removePost(key: String, id: String): Unit = gate.withLock {
        if (current.value.acceptsFinance(key)) archive().removePost(key, id)
    }

    /** 只读期可刷新纪念缓存，解绑后的迟到响应不得恢复已清理的数据。 */
    suspend fun saveDates(key: String, entries: List<Entry>): Unit = gate.withLock {
        val active = current.value
        require(active.paired && active.key == key && active.pair.id.isNotBlank())
        archive().saveAnniversaries(key, entries)
    }

    /** 网络预检在锁外完成。按配对、收件、Room 顺序复核，事务内任何取消或上锁都回滚。 */
    suspend fun <T> backupTransaction(member: Membership, session: String, guard: () -> Unit,
        block: suspend (ArchiveDao, TimelineDao) -> T): T = withContext(io) {
        gate.withLock {
            checkFavoriteOwner(member.key, session)
            receiveLock.withLock {
                val db = storage.open()
                db.withTransaction {
                    guard()
                    val result = block(db.archive(), db.timeline())
                    checkFavoriteOwner(member.key, session)
                    guard()
                    result
                }
            }
        }
    }

    suspend fun archive(): ArchiveDao = storage.open().archive()
    /** 保存在线回执中的日历卡片占位消息。只允许当前发送者，发现序号空洞后补拉。 */
    suspend fun receiveSentCard(member: Membership, message: Message): Unit {
        if (message.cycleCard == 1) receiveSentMedia(member, message)
    }

    /** 线上回执可能早于实时推送；按当前配对写入，缺少中间消息时补拉。 */
    suspend fun receiveSentMedia(member: Membership, message: Message): Unit {
        if (current.value.key != member.key || !current.value.writable || message.coupleId != member.pair.id ||
            message.senderId != member.uid) return
        val dao = timeline()
        receiveLock.withLock {
            if (current.value.key != member.key || !current.value.writable) return
            message.recalledAt?.let { removeOriginal(dao, member, message.id, it) }
            dao.receive(member.key, listOf(message))
        }
        if ((dao.last(member.key) ?: 0) < message.seq) safely { catchUp(current.value) }
    }
    suspend fun timeline(): TimelineDao = storage.open().timeline()
    /** 只核对本账号、原配对以及相同幂等键，撤回的已送达消息也不能重发。 */
    suspend fun mediaDelivered(member: Membership, clientId: String): Boolean =
        timeline().findByToken(member.key, clientId).any { row ->
            val message = codec.decodeFromString<Message>(row.payload)
            message.clientMsgId == clientId && message.senderId == member.uid &&
                message.coupleId == member.pair.id && (message.recalledAt != null || !message.attachmentsJson.isNullOrBlank())
        }
    /** 保留原个人专注入口。新服停止操作须带上本人当前计时编号。 */
    suspend fun setFocus(value: EntryInput?) {
        val who = current.value
        val session = api.sessions.first()?.takeIf { it.user.id == who.uid }?.sessionId ?: return
        val state = duo.value.state
        when {
            duo.value.missing -> legacyFocus(who, session, value)
            value != null && state != null -> {
                val minutes = ((value.endsAt - now() + 30) / 60).toInt()
                timers.submit(session, DuoRequest(who.pair.id, DuoAction.Start, state.key, minutes, value.title))
            }
            state != null && state.mine.isNotBlank() ->
                timers.submit(session, DuoRequest(who.pair.id, DuoAction.Stop, state.mine))
        }
    }

    /** 不让旧聊天页的延迟点击借用新登录。 */
    suspend fun legacyFocus(who: Membership, session: String, value: EntryInput?) {
        require(who.writable && sameSocketOwner(current.value, who) && duo.value.missing && duo.value.online)
        val rows = api.personalFocus(session, value)
        if (sameSocketOwner(current.value, who) && api.sessions.first()?.sessionId == session) timers.legacy(rows)
    }

    /** 不重试用户写操作。失败后只允许重新读取权威状态。 */
    suspend fun duoFocus(session: String, command: DuoRequest): DuoState? = timers.submit(session, command)

    /** 清理旧版本曾写入普通偏好的见面备注和成员资料。 */
    private fun clearLegacyWidget(): Unit {
        context.getSharedPreferences("loomi_widget", Context.MODE_PRIVATE).edit { clear() }
    }

    /** 只授予当前会话，拒绝事件不能阻断换号后的新关系。 */
    private val activeBoard = MutableStateFlow<BoardRoom?>(null)
    val board: StateFlow<BoardRoom?> = activeBoard.asStateFlow()

    /** 复用身份核实和归档锁。切换登录、配对或冷静期立即取消旧收发器，延迟响应不能回填。 */
    private suspend fun boardSessions(): Unit {
        deskAccess.collectLatest { permit ->
            activeBoard.value = null
            if (permit == null || permit.denied) return@collectLatest
            val who = current.value
            suspend fun guard() {
                checkFavoriteOwner(permit.owner, permit.session)
                require(deskAllowed(who, permit.session))
            }
            while (currentCoroutineContext().isActive) {
                try {
                    coroutineScope {
                        val initial = gate.withLock { guard(); archive().loadBoard(who.key) }
                        guard()
                        val room = BoardRoom(this, who, permit.session, initial, ::guard, { old, next ->
                            gate.withLock {
                                guard()
                                val db = storage.open()
                                db.withTransaction { db.archive().saveBoard(who.key, old, next) }
                            }
                        }) { request ->
                            try { api.board(permit.session, request) }
                            catch (e: RequestFailure) {
                                if ((e.status == 401 || e.status == 403) &&
                                    deskAccess.compareAndSet(permit, permit.copy(denied = true))) deskChanged()
                                throw e
                            }
                        }
                        activeBoard.value = room
                        room.run(api.cardOnline)
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { /* 数据库暂不可用，禁止用空画面覆盖历史。 */ }
                finally { activeBoard.value = null }
                delay(5000)
            }
        }
    }

    /** 拒绝状态只在同一次登录、账号与配对下生效。null 仅读取，成功联网复核后传 false。 */
    suspend fun dayDenied(member: Membership, session: String, update: Boolean?): Boolean =
        markerGuard(member, session) { dao ->
            val section = "chat-day-denied/$session"
            when (update) {
                true -> dao.index(Snapshot(member.key, section, "1"))
                false -> dao.dropIndex(member.key, section)
                null -> return@markerGuard dao.metadata(member.key, section) != null
            }
            update
        }

    /** The session gate and the same Room transaction as markRecalled prevent stale saves. */
    suspend fun memories(member: Membership, session: String,
        change: ((MemoryBook) -> MemoryBook)?): MemoryBook = withContext(io) {
        gate.withLock {
            checkFavoriteOwner(member.key, session)
            val db = storage.open()
            db.withTransaction {
                val timeline = db.timeline()
                val raw = timeline.metadata(member.key, "assistant-memories")
                val old = raw?.let { codec.decodeFromString<MemoryBook>(it) } ?: MemoryBook()
                val next = change?.invoke(old) ?: old
                if (next != old) {
                    for (id in next.dismissed - old.dismissed) {
                        require(timeline.metadata(member.key, "chat-recall/$id") == null)
                    }
                    timeline.index(Snapshot(member.key, "assistant-memories", codec.encodeToString(next)))
                }
                checkFavoriteOwner(member.key, session)
                next
            }
        }
    }

    private data class DeskAccess(val owner: String, val session: String, val denied: Boolean = false)
    private val deskAccess = MutableStateFlow<DeskAccess?>(null)

    /** 桌面与页面共用同一权限屏障，阻止迟到的列表响应重新显示正文。 */
    fun deskAllowed(member: Membership, session: String): Boolean =
        member.writable && member.key == current.value.key && current.value.writable &&
            deskAccess.value == DeskAccess(member.key, session)

    /** 冷静期已由网络层与普通 409 冲突分开。失效时先清投影，再由同步宿主核实。 */
    suspend fun deskRequest(member: Membership, session: String, request: DeskRequest): DeskPage {
        require(request.couple == member.pair.id)
        deskLocal(member, session)
        val result = try { api.desk(session, request) } catch (e: RequestFailure) {
            val expected = DeskAccess(member.key, session)
            if ((e.status == 401 || e.status == 403) && deskAccess.compareAndSet(expected, expected.copy(denied = true))) {
                deskChanged()
            }
            throw e
        }
        deskLocal(member, session)
        return result
    }

    /** 配对切换和草稿写入共用同一把锁，网络请求始终在锁外执行。 */
    suspend fun deskLocal(member: Membership, session: String,
        change: ((DeskLocal) -> DeskLocal)? = null): DeskLocal = withContext(io) {
        gate.withLock {
            require(deskAllowed(member, session))
            checkFavoriteOwner(member.key, session)
            val dao = archive()
            val raw = dao.read(member.key, "desk")
            val old = raw?.let { codec.decodeFromString<DeskLocal>(it) } ?: DeskLocal()
            val next = change?.invoke(old) ?: old
            checkFavoriteOwner(member.key, session)
            require(deskAllowed(member, session))
            if (next != old) dao.put(Snapshot(member.key, "desk", codec.encodeToString(next)))
            if (next.settings != old.settings) deskChanged()
            next
        }
    }

    /** 失效事件不携带正文，撤回时先丢弃旧画面再重取。 */
    private val deskVersion = MutableStateFlow(0L)
    val deskChanges: StateFlow<Long> = deskVersion.asStateFlow()
    fun deskChanged(): Unit = deskVersion.update { it + 1 }

    private fun handlePartnerPresence(identity: Membership, p: Presence) {
        latestCity.value = if (p.locationMode == "off") null else Presence(
            coupleId = identity.pair.id, city = p.city, weatherSummary = p.weatherSummary,
            batteryPct = p.batteryPct, tempC = p.tempC, sampledAt = p.sampledAt, locationMode = "city",
        )
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("guard", "伴侣状态守护", NotificationManager.IMPORTANCE_DEFAULT))
        val name = identity.partnerName
        val ts = now()
        if (p.batteryPct in 1..20 && p.isCharging == 0 && ts - lastBatteryAlertAt.value > 1800) {
            lastBatteryAlertAt.value = ts
            val n = Notification.Builder(context, "guard")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("$name 电量偏低")
                .setContentText("当前仅剩 ${p.batteryPct}%，记得提醒 TA 充电哦")
                .setVisibility(Notification.VISIBILITY_PRIVATE).build()
            PrivateNotices.post(context, 9101, n)
        }
        if (p.geofenceLabel.isBlank() || ts - p.sampledAt >= 120) {
            lastFenceLabel.value = ""
            manager.cancel(9102)
        } else if (p.geofenceLabel != lastFenceLabel.value) {
            lastFenceLabel.value = p.geofenceLabel
            val n = Notification.Builder(context, "guard")
                .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .setContentTitle("安全守护 · $name")
                .setTimeoutAfter((p.sampledAt + 120 - ts).coerceIn(1L, 120L) * 1000)
                .setContentText(p.geofenceLabel)
                .setVisibility(Notification.VISIBILITY_PRIVATE).build()
            PrivateNotices.post(context, 9102, n)
        }
    }

    /** 延迟的媒体队列写入不得在已清档的分区恢复索引。 */
    internal suspend fun persistMedia(row: Snapshot, gif: GifChange? = null): Unit {
        // 解码在进入配对锁和 Room 事务之前完成。普通任务仍只更新原有索引。
        val thumbnail = (gif as? GifChange.Save)?.let { gifThumbnail(it.bytes) }
        gate.withLock {
            require(current.value.key == row.owner && current.value.paired)
            if (gif == null) return@withLock archive().put(row)
            val db = storage.open()
            db.withTransaction {
                db.archive().changeGif(row.owner, gif, thumbnail)
                db.archive().put(row)
            }
        }
    }

    suspend fun enqueue(value: Outgoing) {
        stageOutgoing(current.value.key, value)
        safely { flush() }
    }

    /** 本机发件箱提交后即可交还输入框，防止网络等待期间清掉下一条输入。 */
    suspend fun stageOutgoing(owner: String, value: Outgoing): Unit {
        val identity = current.value
        receiveLock.withLock {
            require(identity.writable && identity.key == owner && current.value.key == owner && current.value.writable)
            val dao = timeline()
            val message = if (value.quoteMsgId.isNotEmpty() &&
                dao.metadata(identity.key, "chat-recall/${value.quoteMsgId}") != null)
                value.copy(msgType = "markdown", quoteMsgId = "") else value
            dao.enqueue(Outbox(value.clientMsgId, identity.key, codec.encodeToString(message)))
        }
        requestFlush(context)
    }

    suspend fun retry(id: String) {
        timeline().setFailed(id, false)
        requestFlush(context)
    }

    /** 网络失败保留原 UUID。不可重试的单条错误不阻塞后续消息。 */
    suspend fun flush(): Unit = flushing.withLock {
        val identity = current.value.takeIf { it.writable } ?: refresh()
        if (!identity.writable) return@withLock
        val dao = timeline()
        while (current.value == identity) {
            val row = dao.next(identity.key) ?: break
            try {
                val sent = deliver(codec.decodeFromString(row.payload), api::send)
                check(sent.coupleId == identity.pair.id && sent.senderId == identity.uid)
                receiveLock.withLock {
                    if (current.value.key == identity.key) {
                        sent.recalledAt?.let { removeOriginal(dao, identity, sent.id, it) }
                        dao.receive(identity.key, listOf(sent))
                    }
                }
            } catch (e: RequestFailure) {
                if (e.status !in listOf(400, 404, 409)) throw e
                dao.setFailed(row.clientId, true)
            }
        }
    }
}

suspend fun deliver(value: Outgoing, send: suspend (Outgoing) -> Message): Message {
    val result = send(value)
    check(result.clientMsgId == value.clientMsgId)
    return result
}

suspend fun safely(block: suspend () -> Unit) {
    try { block() } catch (e: CancellationException) { throw e }
    catch (e: Exception) { LoomiLogger.warn(e) }
}

private val connected = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

fun requestFlush(context: Context) {
    WorkManager.getInstance(context).enqueueUniqueWork("loomi.outbox", ExistingWorkPolicy.APPEND_OR_REPLACE,
        OneTimeWorkRequestBuilder<OutboxWorker>().setConstraints(connected).build())
}

fun schedule(context: Context) {
    requestFlush(context)
    val manager = WorkManager.getInstance(context)
    manager.enqueueUniquePeriodicWork("loomi.scheduled", ExistingPeriodicWorkPolicy.KEEP,
        PeriodicWorkRequestBuilder<ScheduledChatWorker>(15, TimeUnit.MINUTES).setConstraints(connected).build())
    manager.enqueueUniquePeriodicWork("loomi.report", ExistingPeriodicWorkPolicy.KEEP,
        PeriodicWorkRequestBuilder<PresenceWorker>(15, TimeUnit.MINUTES).setConstraints(connected).build())
    manager.enqueueUniquePeriodicWork("loomi.calendar.check", ExistingPeriodicWorkPolicy.KEEP,
        PeriodicWorkRequestBuilder<CalendarWorker>(15, TimeUnit.MINUTES).build())
    manager.enqueueUniquePeriodicWork("loomi.dates", ExistingPeriodicWorkPolicy.KEEP,
        PeriodicWorkRequestBuilder<ReminderWorker>(6, TimeUnit.HOURS).build())
}

abstract class LoomiWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params), KoinComponent {
    protected val sync: Sync by inject()
    protected val api: Api by inject()
    abstract suspend fun execute()
    final override suspend fun doWork(): Result = try {
        if (api.sessions.first()?.user?.hasGender == true) execute()
        Result.success()
    } catch (e: CancellationException) { throw e }
    catch (e: Exception) { LoomiLogger.warn(e); Result.retry() }
}

class OutboxWorker(context: Context, params: WorkerParameters) : LoomiWorker(context, params) {
    override suspend fun execute(): Unit = sync.flush()
}
