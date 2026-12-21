package com.anki.loomi.sync

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.await
import androidx.work.WorkerParameters
import com.anki.loomi.database.Snapshot
import com.anki.loomi.database.TimelineDao
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import java.io.IOException
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** 线上请求按顺序落盘。本机操作和撤回不等待网络，交接时重读最新快照。 */
class MarkerService internal constructor(
    private val sync: Sync, private val api: Api, private val context: Context, private val io: CoroutineDispatcher,
) {
    private val requests = Mutex()

    /** 当前账号才能修改原件，本机置顶和稍后提醒不产生邀请或上传请求。 */
    suspend fun local(member: Membership, session: String, row: Marker, pin: Boolean, remove: Boolean): Unit =
        withContext(io) {
            sync.markerGuard(member, session) { dao ->
                val key = member.key
                val book = dao.markerBook(key)
                val rows = if (pin) book.pins else book.snoozes
                val kept = rows.filterNot { it.message == row.message }
                if (remove) require(row in rows) else {
                    val payload = requireNotNull(dao.storedPayload(key, row.seq))
                    val message = codec.decodeFromString<Message>(payload)
                    require(row.seq > 0 && row.message == message.id && message.coupleId == member.pair.id &&
                        message.recalledAt == null && dao.metadata(key, "chat-recall/${row.message}") == null)
                    require(!row.done && (row.at > now() || (pin && row.at == 0L)))
                }
                val next = if (remove) kept else listOf(row) + kept
                val changed = if (pin) book.copy(pins = next) else book.copy(snoozes = next)
                save(dao, member, changed.prune(now()))
            }
        }

    /** 只消耗旧规则或新规则会静音的到期项。符合条件的本机提醒仍由原来的工作领取。 */
    suspend fun settings(member: Membership, session: String, settings: MarkerSettings): Unit = withContext(io) {
        sync.markerGuard(member, session) { dao ->
            val book = dao.markerBook(member.key).silenceDue(member.uid, now(), settings)
            save(dao, member, book.copy(settings = settings))
            if (!settings.enabled) clearNotice(dao, member.key)
        }
    }

    /** 首次遇到到期项目就固化静音结论，网络恢复或重新授权后不可再响。 */
    private fun ChatMarkers.silenceDue(uid: String, time: Long, next: MarkerSettings = settings): ChatMarkers {
        val zone = ZoneId.systemDefault()
        val allowed = canNotifyMarkers(context)
        fun muted(at: Long): Boolean = !allowed || !settings.permits(at, time, zone) || !next.permits(at, time, zone)
        val suppressed = claimable(uid, time).filter { muted(it.at) }.map { it.message }
        return copy(silent = silent + suppressed, snoozes = snoozes.map {
            if (!it.done && it.at <= time && muted(it.at)) it.copy(done = true) else it
        })
    }

    /** 身份未加载时只核对账号。只有确认的配对变化、退出或换号才清理通知。 */
    internal suspend fun retainNotice(dao: TimelineDao, uid: String?, key: String? = null): Unit {
        val record = dao.markerNotice() ?: return
        if (uid.isNullOrEmpty() || !record.owner.startsWith("$uid/") || (key != null && key != record.owner)) {
            clearNotice(dao, record.owner)
            return
        }
        // 启动时也处理撤回事务已提交、通知尚未清理就中止的情况。
        val ids = codec.decodeFromString<Set<String>>(record.payload)
        val remaining = ids.filter { dao.metadata(record.owner, "chat-recall/$it") == null }.toSet()
        if (remaining.isEmpty()) clearNotice(dao, record.owner)
        else if (remaining != ids) dao.saveMarkerNotice(record.owner, remaining)
    }

    /** 合并通知中仍有未撤回消息时保留匿名提示。 */
    internal suspend fun recalled(dao: TimelineDao, key: String, id: String): Unit {
        val data = dao.metadata(key, "chat.marker-notice") ?: return
        val ids = codec.decodeFromString<Set<String>>(data)
        if (id !in ids) return
        if (ids.size == 1) clearNotice(dao, key) else dao.saveMarkerNotice(key, ids - id)
    }

    private suspend fun clearNotice(dao: TimelineDao, key: String): Unit {
        context.getSystemService(NotificationManager::class.java).cancel(MARKER_NOTIFICATION)
        dao.dropIndex(key, "chat.marker-notice")
    }

    /** 旧服务和失败响应不会修改当前快照。邀请必须经对方显式接受才调度。 */
    suspend fun remote(member: Membership, session: String, change: MarkerChange? = null): Unit = withContext(io) {
        require(change?.action != MarkerOp.Claim)
        requests.withLock {
            sync.markerGuard(member, session) { Unit }
            val board = api.chatMarkers(session, member.pair.id, change)
            sync.markerGuard(member, session) { dao ->
                val before = dao.markerBook(member.key)
                val next = merge(dao, member, before, board)
                if (next != before) save(dao, member, next)
            }
        }
    }

    /** 已知撤回永远优先于迟到的线上快照。 */
    private suspend fun merge(dao: TimelineDao, member: Membership, book: ChatMarkers, board: MarkerBoard): ChatMarkers {
        val removed = dao.recalledIDs(member.key).toSet()
        return book.copy(remote = board.copy(
            pins = board.pins.filterNot { it.message in removed },
            invites = board.invites.filterNot { it.message in removed },
        )).prune(now())
    }

    /** 参数里不放任何账号、配对、消息或提醒文本。不同入口的工作按最近一次合并。 */
    private suspend fun save(dao: TimelineDao, member: Membership, book: ChatMarkers): Unit {
        dao.index(Snapshot(member.key, "chat.markers", codec.encodeToString(book)))
        scheduleNext(member, book)
    }

    /** 每个到期秒只排一次。周期巡检或另一任务排队期间不替换正在执行的工作。 */
    private suspend fun scheduleNext(member: Membership, book: ChatMarkers): Unit {
        val time = now()
        val next = book.next(member.uid, time) ?: return
        val work = OneTimeWorkRequestBuilder<MarkerWorker>()
            .setInitialDelay(next - time, TimeUnit.SECONDS).build()
        WorkManager.getInstance(context).enqueueUniqueWork("loomi.markers.$next", ExistingWorkPolicy.KEEP, work).await()
    }

    /** 无网络时仅本人提醒可按本机原件执行。邀请必须再次向服务器原子领取，取消或多设备竞争均不补响。 */
    suspend fun check(session: Session): Unit = withContext(io) {
        val member = sync.member.value
        val sid = session.sessionId
        if (!member.writable || member.uid != session.user.id) return@withContext
        val time = now()
        val before = sync.markerGuard(member, sid) { dao ->
            val current = dao.markerBook(member.key)
            val book = current.silenceDue(member.uid, time)
            if (book != current) dao.index(Snapshot(member.key, "chat.markers", codec.encodeToString(book)))
            book
        }
        val due = before.claimable(member.uid, time)
        if (due.isEmpty() && before.snoozes.none { !it.done && it.at <= time }) {
            // 最近一条已撤回或取消，唤醒仍须为后面的记录续排。
            scheduleNext(member, before)
            return@withContext
        }
        try {
            sync.reconcileRecalls(member, sid)
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
        } catch (e: RequestFailure) {
            // 只有临时不可用才允许按已保存的本机记录执行。鉴权失败禁止继续。
            if (e.status !in 500..599 && e.status != 408 && e.status != 429) return@withContext
        }
        requests.withLock {
            val claims = mutableSetOf<String>()
            var latest: MarkerBoard? = null
            for (row in due) {
                val request = MarkerChange(member.pair.id, MarkerOp.Claim, row.message)
                try {
                    latest = api.chatMarkers(sid, member.pair.id, request)
                    claims.add(row.message)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: RequestFailure) {
                    if (e.status == 401 || e.status == 403) return@withLock
                    if (e.status == 409) safely { latest = api.chatMarkers(sid, member.pair.id) }
                } catch (_: IOException) {
                    currentCoroutineContext().ensureActive()
                    break
                }
            }
            sync.markerGuard(member, sid) { dao ->
                val current = dao.markerBook(member.key).silenceDue(member.uid, now())
                val book = latest?.let { merge(dao, member, current, it) } ?: current
                val delivery = book.consume(member.uid, now(), ZoneId.systemDefault(), claims)
                // 先写入领取记录，崩溃或工作重试也不会二次投递。
                dao.index(Snapshot(member.key, "chat.markers", codec.encodeToString(delivery.book)))
                try {
                    val active = api.sessions.first()
                    if (delivery.alerts.isNotEmpty() && active?.sessionId == sid && active.user.id == member.uid &&
                        sync.member.value.key == member.key && sync.member.value.writable) {
                        dao.saveMarkerNotice(member.key, delivery.alerts)
                        notifyMarkers(context, member.key)
                    }
                } finally {
                    scheduleNext(member, delivery.book)
                }
            }
        }
    }
}

/** 系统可延迟执行，定期巡检也走同一条去重路径。 */
class MarkerWorker(context: Context, params: WorkerParameters) : LoomiWorker(context, params) {
    override suspend fun execute(): Unit {
        val session = api.sessions.first() ?: return
        if (!sync.member.value.writable) sync.refresh()
        sync.markers.check(session)
    }
}

private const val MARKER_NOTIFICATION = 9106

/** 与普通聊天共用宿主的目标校验，不传正文。 */
const val MARKER_CHAT_TARGET: String = "com.anki.loomi.CHAT_TARGET"

private const val MARKER_CHANNEL = "chat.markers"

/** 系统总开关、独立频道和运行时权限同时有效才允许提醒。 */
private fun canNotifyMarkers(context: Context): Boolean {
    val manager = context.getSystemService(NotificationManager::class.java)
    return manager.areNotificationsEnabled() &&
        manager.getNotificationChannel(MARKER_CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE &&
        (Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED)
}

/** 锁屏隐藏，拒绝权限时只保留聊天页记录。 */
private fun notifyMarkers(context: Context, owner: String): Unit {
    if (!canNotifyMarkers(context)) return
    val manager = context.getSystemService(NotificationManager::class.java)
    val channel = MARKER_CHANNEL
    manager.createNotificationChannel(NotificationChannel(channel, "聊天提醒", NotificationManager.IMPORTANCE_DEFAULT))
    val intent = context.packageManager.getLaunchIntentForPackage(context.packageName)
        ?.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        ?.putExtra(MARKER_CHAT_TARGET, owner)
    val tap = intent?.let { PendingIntent.getActivity(context, MARKER_NOTIFICATION, it,
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT) }
    PrivateNotices.post(context, MARKER_NOTIFICATION, Notification.Builder(context, channel).setContentIntent(tap)
        .setSmallIcon(android.R.drawable.ic_popup_reminder).setContentTitle("恋屿 · 聊天提醒")
        .setContentText("有提醒到期，请到聊天页查看").setVisibility(Notification.VISIBILITY_SECRET)
        .setAutoCancel(true).setTimeoutAfter(TimeUnit.HOURS.toMillis(1)).build())
}
