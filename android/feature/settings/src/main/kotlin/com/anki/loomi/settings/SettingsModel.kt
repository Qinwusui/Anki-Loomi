package com.anki.loomi.settings

import android.app.Application
import android.net.Uri
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.decodeFromJsonElement
import java.io.File

data class State(val theme: ThemeConfig = ThemeConfig(), val privacy: Privacy = Privacy(),
    val devices: List<Device> = emptyList(), val sid: String = "", val confirm: Boolean = false,
    val nickname: String = "", val email: String = "", val avatarUrl: String = "", val avatarFile: File? = null,
    val myCity: String = "", val sources: Sources? = null, val locationNotice: String = "",
    val refreshing: Boolean = false)

sealed interface Intent {
    data class Style(val config: ThemeConfig) : Intent
    data class Share(val privacy: Privacy) : Intent
    data class LocationMode(val mode: SharingMode) : Intent
    data class Kick(val id: String) : Intent
    data class Profile(val nickname: String) : Intent
    data class Avatar(val uri: Uri) : Intent
    data object Fence : Intent
    data object Reload : Intent
    data object Logout : Intent
    data object Unbind : Intent
    data object Cancel : Intent
    data object Dismiss : Intent
}

/** Settings 的单向状态入口。 */
class SettingsViewModel(private val api: Api, private val sync: Sync, private val prefs: PreferencesStore,
    private val reporter: Reporter, private val context: Application, private val io: CoroutineDispatcher) : ScreenModel<State, Intent>(State()) {
    private val styles = Channel<ThemeConfig>(Channel.CONFLATED)
    private val sharing = Channel<Privacy>(Channel.CONFLATED)
    private var reload: Job? = null
    init {
        perform {
            val theme = prefs.theme.first()
            val session = api.sessions.first()
            val sid = session?.sessionId.orEmpty()
            val user = session?.user
            reduce {
                copy(theme = theme, sid = sid,
                    nickname = user?.nickname.orEmpty(), email = user?.email.orEmpty(), avatarUrl = user?.avatarUrl.orEmpty())
            }
            if (!user?.avatarUrl.isNullOrBlank()) {
                safely {
                    val file = sync.cache.download(sync.member.value, DownloadFolder.Avatar, user.avatarUrl)
                    reduce { copy(avatarFile = file) }
                }
            }
            safely {
                val sources = api.sources()
                reduce { copy(sources = sources) }
            }
            for (value in styles) prefs.changeTheme(value)
        }
        perform {
            reporter.locationNotice.collect { reduce { copy(locationNotice = it) } }
        }
        perform {
            combine(prefs.privacy, sync.member) { privacy, member -> privacy.forMember(member) }
                .distinctUntilChanged().collectLatest { p ->
                    reduce { copy(privacy = p, myCity = if (p.location) myCity else "") }
                    if (p.location) safely { loadMyCity() }
                }
        }
        perform {
            api.events.filter { it.type == "presence.location" && it.user_id == sync.member.value.uid }
                .collect { event ->
                    val member = sync.member.value
                    if (member.writable && event.couple_id == member.pair.id) safely {
                        val p = codec.decodeFromJsonElement<Presence>(event.data).visibleLocation()
                        reduce { copy(myCity = if (privacy.location && privacy.sharingRevision == p.locationRevision) p.city else "") }
                    }
                }
        }
        perform {
            for (value in sharing) {
                reporter.editPrivacy(value)
                if (sync.member.value.writable) safely { reporter.report() }
            }
        }
        accept(Intent.Reload)
    }

    /** 处理设置交互，下载和刷新由页面作用域管理。 */
    override fun accept(intent: Intent): Unit {
        when (intent) {
            is Intent.LocationMode -> reporter.selectSharing(intent.mode)
            is Intent.Style -> {
                reduce { copy(theme = intent.config) }
                styles.trySend(intent.config)
            }
            is Intent.Share -> {
                reduce { copy(privacy = intent.privacy) }
                sharing.trySend(intent.privacy)
            }
            is Intent.Kick -> perform {
                api.kick(intent.id)
                reload?.join()
                accept(Intent.Reload)
            }
            is Intent.Profile -> perform {
                val updated = api.updateProfile(ProfileInput(intent.nickname.trim(), state.value.avatarUrl))
                reduce { copy(nickname = updated.nickname, avatarUrl = updated.avatarUrl) }
                sync.refresh()
                emit("资料已更新")
            }
            is Intent.Avatar -> perform {
                val tmp = withContext(io) {
                    val target = File.createTempFile("avatar", ".bin", context.cacheDir)
                    context.contentResolver.openInputStream(intent.uri)!!.use { input ->
                        target.outputStream().use { out -> input.copyTo(out) }
                    }
                    target
                }
                try {
                    val media = api.upload(tmp)
                    val updated = api.updateProfile(ProfileInput(state.value.nickname.ifBlank { "我" }, media.id))
                    val cached = sync.cache.download(sync.member.value, DownloadFolder.Avatar, media.id)
                    reduce { copy(avatarUrl = updated.avatarUrl, avatarFile = cached) }
                    sync.refresh()
                    emit("头像已更新")
                } finally { tmp.delete() }
            }
            Intent.Reload -> reloadSettings()
            Intent.Fence -> perform {
                if (state.value.privacy.sharing != SharingMode.Precise) return@perform
                val point = reporter.location() ?: throw RequestFailure(400, "暂时没有近期定位")
                if (point.accuracy > state.value.privacy.radius)
                    throw RequestFailure(400, "定位精度不足，请到开阔处重新设置安全区")
                accept(Intent.Share(state.value.privacy.copy(latitude = point.latitude, longitude = point.longitude, fence = true)))
            }
            Intent.Logout -> perform { api.logout() }
            Intent.Unbind -> if (!state.value.confirm) reduce { copy(confirm = true) } else perform {
                api.unbind(false)
                sync.refresh()
                reduce { copy(confirm = false) }
            }
            Intent.Cancel -> perform { api.unbind(true); sync.refresh() }
            Intent.Dismiss -> reduce { copy(confirm = false) }
        }
    }

    /** 合并滑动与无障碍重复刷新，完成或失败后都收起指示器。 */
    private fun reloadSettings(): Unit {
        if (reload?.isActive == true) return
        reload = perform {
            reduce { copy(refreshing = true) }
            try {
                val list = api.devices()
                reduce { copy(devices = list) }
                safely {
                    val sources = api.sources()
                    reduce { copy(sources = sources) }
                }
            } finally {
                reduce { copy(refreshing = false) }
            }
        }
    }

    /** 城市由服务端按坐标反查；每次定位上报后刷新只读展示，失败则显示城市未知。 */
    private suspend fun loadMyCity() {
        val presence = try { api.myPresence() }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { LoomiLogger.warn(e); null }
        reduce { copy(myCity = if (privacy.location && presence?.locationRevision == privacy.sharingRevision)
            presence.visibleLocation().city else "") }
    }
}
