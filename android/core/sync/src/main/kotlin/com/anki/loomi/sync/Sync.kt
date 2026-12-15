package com.anki.loomi.sync

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.edit
import androidx.work.*
import com.anki.loomi.database.*
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.decodeFromJsonElement
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.util.concurrent.TimeUnit

/** 界面和后台工作共享配对状态，账号切换会取消旧连接。 */
class Sync(private val api: Api, private val storage: Storage, private val context: Context,
    private val io: CoroutineDispatcher) {
    private val current = MutableStateFlow(Membership())
    val member: StateFlow<Membership> = current.asStateFlow()
    private val activeFocus = MutableStateFlow<List<Entry>>(emptyList())
    val focus: StateFlow<List<Entry>> = activeFocus.asStateFlow()
    private val lastBatteryAlertAt = MutableStateFlow(0L)
    private val lastFenceLabel = MutableStateFlow("")
    private val gate = Mutex()
    private val flushing = Mutex()
    private val historyLock = Mutex()

    suspend fun refresh(): Membership = gate.withLock {
        val session = api.sessions.first()
        val next = if (session == null) Membership() else Membership(session.user.id, api.couple())
        if (session?.sessionId == api.sessions.first()?.sessionId) {
            current.value = next
            saveWidgetMeta(next)
        }
        current.value
    }

    /** 在应用进程作用域中启动。轮询弥补配对状态没有 WS 事件的问题。 */
    suspend fun run(): Unit = coroutineScope {
        launch {
            api.sessions.map { it?.sessionId }.distinctUntilChanged().collectLatest { sid ->
                current.value = Membership()
                if (sid == null) return@collectLatest
                while (isActive) {
                    safely { refresh() }
                    delay(if (member.value.paired) 30000 else 6000)
                }
            }
        }
        launch {
            member.collectLatest { identity ->
                activeFocus.value = emptyList()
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
                launch(start = CoroutineStart.UNDISPATCHED) {
                    api.events.collect { event ->
                        if (event.couple_id != identity.pair.id) return@collect
                        safely {
                            when (event.type) {
                                "chat.message" -> {
                                    val row = codec.decodeFromJsonElement<Message>(event.data)
                                    dao.receive(identity.key, listOf(row))
                                    if ((dao.last(identity.key) ?: 0) < row.seq) catchUp(identity)
                                }
                                "chat.recall" -> {
                                    val ack = codec.decodeFromJsonElement<Accepted>(event.data)
                                    if (ack.id.isNotBlank()) dao.markRecalled(identity.key, ack.id, now())
                                    else catchUp(identity, true)
                                }
                                "chat.ack" -> {
                                    val receipt = codec.decodeFromJsonElement<ReadReceipt>(event.data)
                                    if (receipt.seq > 0) dao.markReadUpTo(identity.key, event.user_id, receipt.seq, now())
                                }
                                "chat.focus" -> activeFocus.value = codec.decodeFromJsonElement(event.data)
                                "couple.meta" -> safely { refresh() }
                                "presence.status" -> if (event.user_id != identity.uid) {
                                    val p = codec.decodeFromJsonElement<Presence>(event.data)
                                    handlePartnerPresence(identity, p)
                                }
                            }
                        }
                    }
                }
                launch {
                    while (isActive) {
                        delay(1000)
                        activeFocus.update { entries -> entries.filter { it.endsAt > now() } }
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

    /** 重新进入时还要核对旧消息的撤回和已读状态。 */
    suspend fun catchUp(identity: Membership, full: Boolean = false): Unit = historyLock.withLock {
        val dao = storage.open().timeline()
        var seq = if (full) 0L else dao.last(identity.key) ?: 0L
        while (current.value == identity) {
            val rows = api.history(seq)
            if (rows.isEmpty()) break
            if (rows.any { it.coupleId != identity.pair.id }) break
            dao.receive(identity.key, rows)
            seq = rows.last().seq
            if (rows.size < 100) break
        }
    }

    suspend fun archive(): ArchiveDao = storage.open().archive()
    suspend fun timeline(): TimelineDao = storage.open().timeline()
    suspend fun setFocus(value: EntryInput?) { activeFocus.value = api.focus(value) }

    private fun saveWidgetMeta(identity: Membership) {
        context.getSharedPreferences("loomi_widget", Context.MODE_PRIVATE).edit {
            putString("love_start_date", identity.pair.loveStartDate)
            putString("next_meeting_date", identity.pair.nextMeetingDate)
            putString("next_meeting_note", identity.pair.nextMeetingNote)
            putString("partner_name", identity.partnerName)
        }
    }

    private fun handlePartnerPresence(identity: Membership, p: Presence) {
        context.getSharedPreferences("loomi_widget", Context.MODE_PRIVATE).edit {
            putString("partner_city", p.city)
            putString("partner_weather", p.weatherSummary)
            putFloat("partner_temp", p.tempC.toFloat())
            putInt("partner_battery", p.batteryPct)
            putBoolean("partner_dnd", p.dndEnabled == 1)
        }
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
            manager.notify(9101, n)
        }
        if (p.geofenceLabel.isNotBlank() && p.geofenceLabel != lastFenceLabel.value) {
            lastFenceLabel.value = p.geofenceLabel
            val n = Notification.Builder(context, "guard")
                .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .setContentTitle("安全守护 · $name")
                .setContentText(p.geofenceLabel)
                .setVisibility(Notification.VISIBILITY_PRIVATE).build()
            manager.notify(9102, n)
        }
    }

    suspend fun enqueue(value: Outgoing) {
        val identity = current.value
        require(identity.writable)
        timeline().enqueue(Outbox(value.clientMsgId, identity.key, codec.encodeToString(value)))
        requestFlush(context)
        safely { flush() }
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
                dao.receive(identity.key, listOf(sent))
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
    manager.enqueueUniquePeriodicWork("loomi.report", ExistingPeriodicWorkPolicy.KEEP,
        PeriodicWorkRequestBuilder<PresenceWorker>(15, TimeUnit.MINUTES).setConstraints(connected).build())
    manager.enqueueUniquePeriodicWork("loomi.dates", ExistingPeriodicWorkPolicy.KEEP,
        PeriodicWorkRequestBuilder<ReminderWorker>(6, TimeUnit.HOURS).build())
}

abstract class LoomiWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params), KoinComponent {
    protected val sync: Sync by inject()
    protected val api: Api by inject()
    abstract suspend fun execute()
    final override suspend fun doWork(): Result = try {
        if (api.sessions.first() != null) execute()
        Result.success()
    } catch (e: CancellationException) { throw e }
    catch (e: Exception) { LoomiLogger.warn(e); Result.retry() }
}

class OutboxWorker(context: Context, params: WorkerParameters) : LoomiWorker(context, params) {
    override suspend fun execute(): Unit = sync.flush()
}
