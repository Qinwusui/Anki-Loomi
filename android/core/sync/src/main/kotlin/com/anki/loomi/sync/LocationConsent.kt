package com.anki.loomi.sync

import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 配对授权只从用户操作产生。远端更高版本只会使本机停发，不能替本机授权。 */
internal class LocationConsent(
    private val api: Api,
    private val prefs: PreferencesStore,
    private val sync: Sync,
) {
    val notice = MutableStateFlow("")
    val verified = MutableStateFlow<LocationShare?>(null)
    private val gate = Mutex()
    private val preferences = Mutex()
    private val changes = AtomicLong()

    /** 在读写临界区只合并当前设备设置，过时的界面状态不能复活已撤回授权。 */
    suspend fun update(change: (Privacy) -> Privacy): Privacy = preferences.withLock {
        val next = change(prefs.privacy.first())
        prefs.changePrivacy(next)
        next
    }

    suspend fun edit(value: Privacy): Unit {
        update { current ->
            val same = current.sharingKey == value.sharingKey && current.sharingRevision == value.sharingRevision
            val precise = same && current.sharing == SharingMode.Precise
            current.copy(
                battery = value.battery, dnd = value.dnd, keepAlive = value.keepAlive,
                weather = if (same && current.location) value.weather else current.weather,
                fence = if (precise) value.fence else current.fence,
                latitude = if (precise) value.latitude else current.latitude,
                longitude = if (precise) value.longitude else current.longitude,
                radius = if (precise) value.radius else current.radius,
            )
        }
    }

    /** 降级先停发并落盘，不排在旧网络请求后。离线时宁可撤回，也不恢复精确模式。 */
    suspend fun choose(member: Membership, mode: SharingMode): Unit {
        if (!member.writable || member.key != sync.member.value.key) return
        val ticket = changes.incrementAndGet()
        val remote = verified.value
        verified.value = null
        update { saved ->
            if (ticket != changes.get()) return@update saved
            val local = saved.forMember(member)
            val downgrade = mode == SharingMode.City &&
                (local.sharing == SharingMode.Precise || remote?.mode == "precise")
            if (mode == SharingMode.Off || downgrade) local.withoutLocation().copy(pendingRevoke = true)
            else local
        }
        reconcile(member, mode, ticket)
    }

    /** 重连、进前台以及后台工作都可补发撤回。被新选择取代的旧请求不能改写授权。 */
    suspend fun reconcile(
        member: Membership, requested: SharingMode? = null, ticket: Long = changes.get(),
    ): Unit = gate.withLock {
        fun current(): Boolean = ticket == changes.get() && sync.member.value.key == member.key &&
            sync.member.value.pair.status == member.pair.status
        if (!current() || !member.paired) return@withLock
        var local = prefs.privacy.first()
        if (!member.writable || local.sharingKey != member.key) {
            verified.value = null
            local = update { it.forMember(member) }
            notice.value = ""
            if (!member.writable) return@withLock
        }
        try {
            val id = member.pair.id
            val remote = if (local.pendingRevoke) {
                api.changeSharing(LocationShare(id, "off", local.sharingRevision))
            } else api.sharing()
            if (remote.coupleId != id || !current()) return@withLock
            val explicit = requested != null && requested != SharingMode.Off
            val state = if (explicit) {
                api.changeSharing(remote.copy(mode = requireNotNull(requested).wire))
            } else remote
            if (state.coupleId != id || !current()) return@withLock
            val matched = state.mode == local.sharing.wire && local.sharingRevision == state.revision
            val enabled = if (explicit && state.mode == requested?.wire) requested
                else if (matched) local.sharing else SharingMode.Off
            if (explicit || local.pendingRevoke || !matched) {
                update { p ->
                    if (!current()) return@update p
                    val sanitized = if (enabled == SharingMode.Precise && p.sharing == enabled) p
                        else p.withoutLocation()
                    sanitized.copy(sharing = enabled, sharingKey = member.key, pendingRevoke = false,
                        sharingRevision = state.revision)
                }
            }
            if (!current()) return@withLock
            verified.value = state
            notice.value = when {
                enabled == SharingMode.Off && state.mode != "off" -> "其他设备正在共享，可在此关闭全部设备的位置共享"
                requested != null || !matched -> ""
                notice.value.startsWith("服务端") || notice.value.startsWith("位置授权") -> ""
                else -> notice.value
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!current()) return@withLock
            verified.value = null
            notice.value = when {
                local.pendingRevoke -> "本机已停止共享，全部设备撤回待同步"
                e is RequestFailure && e.status == 404 -> "服务端尚未支持新版位置共享，已暂停上报"
                else -> "位置授权未确认，已暂停上报，请联网后重试"
            }
            LoomiLogger.warn(e)
        }
    }
}
