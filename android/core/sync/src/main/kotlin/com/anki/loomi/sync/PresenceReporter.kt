package com.anki.loomi.sync

import android.app.NotificationManager
import android.content.Context
import android.location.Location
import android.os.BatteryManager
import androidx.work.WorkerParameters
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.decodeFromJsonElement
import org.koin.core.component.inject

/** 电量等状态和定位独立上报，后台任务、晚安和开关不再隐式唤起 GPS。 */
class Reporter(
    private val context: Context, private val prefs: PreferencesStore,
    private val api: Api, private val io: CoroutineDispatcher, private val sync: Sync,
    private val scope: CoroutineScope,
) {
    private val lock = Mutex()
    private val consent = LocationConsent(api, prefs, sync)
    private val sampler = LocationSampler(context)
    private val foreground = MutableStateFlow(false)
    private val viewing = MutableStateFlow(false)
    private val manual = MutableStateFlow(0L)
    private val completed = MutableStateFlow(0L)
    private val live = LiveLocation(api, prefs, sampler, consent, foreground)
    val locationNotice: StateFlow<String> = consent.notice.asStateFlow()
    /** 确认撤回后，即使页面退出也由应用作用域完成并核对结果。 */
    val withdrawal: TrendWithdrawal by lazy { TrendWithdrawal(scope, sync.member, api.sessions, api::meeting) }

    /** 宿主暂停后取消采样；消息保活不会开启定位。 */
    fun foreground(active: Boolean): Unit { foreground.value = active }
    fun viewingMap(viewing: Boolean): Unit { this.viewing.value = viewing }

    /** 仅供用户主动打卡或设置围栏，独立于自动位置共享。 */
    suspend fun location(): Location? = withContext(io) {
        val member = sync.member.value
        if (!foreground.value || !member.writable) return@withContext null
        val request = async { sampler.sample(sampler.hasPermission(true), manual = true, live = false) }
        val guard = launch { foreground.first { !it }; request.cancel() }
        try {
            request.await()?.takeIf { foreground.value && sync.member.value.key == member.key && sync.member.value.writable }
        } finally {
            guard.cancel()
        }
    }

    /** 用户的授权操作应在离开设置页后继续提交，作用域由应用提供。 */
    fun selectSharing(mode: SharingMode): Unit {
        val member = sync.member.value
        scope.launch(io, start = CoroutineStart.UNDISPATCHED) {
            if (mode != SharingMode.Off && !sampler.hasPermission(mode == SharingMode.Precise)) {
                consent.notice.value = "请先授予相应的位置权限"
                return@launch
            }
            consent.choose(member, mode)
        }
    }

    suspend fun editPrivacy(value: Privacy): Unit = consent.edit(value)

    suspend fun refreshLocation(): Unit {
        if (!foreground.value) return
        val member = sync.member.value
        if (consent.verified.value == null) consent.reconcile(member)
        if (consent.verified.value == null || !prefs.privacy.first().forMember(member).location) return
        val target = manual.updateAndGet { it + 1 }
        // 等本次采样完成后再从服务器取双方快照；网络拥塞时允许 UI 提前结束等待。
        withTimeoutOrNull(16_000L) {
            combine(completed, foreground, consent.verified) { done, active, share ->
                done >= target || !active || share == null
            }.first { it }
        }
    }

    /** 每次连接重建、切回前台或切换关系时校对授权，旧连接不复用对方前台状态。 */
    suspend fun run(): Unit = withContext(io) {
        sync.member.distinctUntilChangedBy { it.key to it.pair.status }.collectLatest { member ->
            consent.verified.value = null
            consent.notice.value = ""
            if (!member.paired) return@collectLatest
            if (!member.writable) {
                consent.reconcile(member)
                return@collectLatest
            }
            monitor(member)
        }
    }

    /** 每次切换配对都取消旧关系的监听及心跳。 */
    private suspend fun monitor(member: Membership): Unit = coroutineScope {
        val peer = MutableStateFlow(LocationFocus(false, false))
        launch {
            api.events.filter { it.couple_id == member.pair.id && it.user_id != member.uid && it.type == "location.focus" }
                .collectLatest { ev ->
                    safely { peer.value = codec.decodeFromJsonElement<LocationFocus>(ev.data) }
                    delay(35_000)
                    peer.value = LocationFocus(false, false)
                }
        }
        launch {
            api.events.filter { it.couple_id == member.pair.id && it.user_id == member.uid && it.type == "presence.location" }
                .collect { event ->
                    safely {
                        val row = codec.decodeFromJsonElement<Presence>(event.data)
                        if (row.locationRevision > (consent.verified.value?.revision ?: 0)) consent.reconcile(member)
                    }
                }
        }
        launch {
            combine(api.online, foreground) { online, active -> online to active }.collectLatest { (online, active) ->
                if (!online) peer.value = LocationFocus(false, false)
                if (online || active) {
                    do {
                        consent.reconcile(member)
                        delay(60_000)
                    } while (active || prefs.privacy.first().pendingRevoke)
                }
            }
        }
        launch {
            combine(api.online, foreground, viewing, consent.verified) { online, active, map, verified ->
                if (online && verified != null) LocationFocus(active, active && map) else null
            }.distinctUntilChanged().collectLatest { focus ->
                if (focus != null) {
                    do {
                        safely { api.signal("location.focus", focus) }
                        if (!focus.foreground) break
                        delay(15_000)
                    } while (isActive)
                }
            }
        }
        val watching = combine(viewing, peer) { local, remote -> remote.foreground && (remote.viewing || local) }
        var lastManual = manual.value
        combine(foreground, watching, prefs.privacy, consent.verified, manual) { active, watched, p, state, request ->
            val local = p.forMember(member)
            if (!active || !local.location || local.pendingRevoke || state?.coupleId != member.pair.id ||
                state.revision != local.sharingRevision || state.mode != local.sharing.wire) null
            // 无关的电量、勿扰、晚安和保活变化不能触发新一轮定位。
            else Tracking(local.locationOptions(),
                watched && local.sharing == SharingMode.Precise, request)
        }.distinctUntilChanged().collectLatest { plan ->
            if (plan == null) return@collectLatest
            val force = plan.request != lastManual
            lastManual = plan.request
            live.track(member, plan.privacy, plan.live, force) { completed.value = plan.request }
        }
    }

    /** 后台工作仅重试撤回、同步普通状态。 */
    suspend fun report(night: Boolean = false): Unit = lock.withLock {
        withContext(io) {
            if (prefs.privacy.first().pendingRevoke) consent.reconcile(sync.member.value)
            val p = if (night) consent.update { it.copy(night = now()) } else prefs.privacy.first()
            val battery = context.getSystemService(BatteryManager::class.java)
            val dnd = context.getSystemService(NotificationManager::class.java).currentInterruptionFilter
            api.presence(PresenceInput(
                fuzzyDistanceOnly = true,
                batteryPct = if (p.battery) battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                    .coerceIn(0, 100) else 0,
                isCharging = p.battery && battery.isCharging,
                dndEnabled = p.dnd && dnd > NotificationManager.INTERRUPTION_FILTER_ALL,
                goodnightAt = p.night,
            ))
        }
    }
}

private data class Tracking(val privacy: Privacy, val live: Boolean, val request: Long)

/** 采样开始与发送前使用同一份与定位有关的偏好。 */
internal fun Privacy.locationOptions(): Privacy = copy(battery = false, dnd = false, night = 0, keepAlive = false)

class PresenceWorker(context: Context, params: WorkerParameters) : LoomiWorker(context, params) {
    private val reporter: Reporter by inject()
    override suspend fun execute() {
        val member = sync.refresh()
        if (member.writable) {
            reporter.report()
            // 复用现有联网周期，不另起常驻服务。离线或被系统暂停后补收周报。
            sync.catchUp(member)
        }
    }
}
