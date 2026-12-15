package com.anki.loomi.settings

import android.app.Application
import android.net.Uri
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.channels.Channel
import java.io.File

data class State(val theme: ThemeConfig = ThemeConfig(), val privacy: Privacy = Privacy(),
    val devices: List<Device> = emptyList(), val sid: String = "", val confirm: Boolean = false,
    val nickname: String = "", val email: String = "", val avatarUrl: String = "", val avatarFile: File? = null,
    val myCity: String = "", val sources: Sources? = null)

sealed interface Intent {
    data class Style(val config: ThemeConfig) : Intent
    data class Share(val privacy: Privacy) : Intent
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
    private val avatarCacheDir = File(context.cacheDir, "avatars")
    init {
        perform {
            val theme = prefs.theme.first()
            val privacy = prefs.privacy.first()
            val session = api.sessions.first()
            val sid = session?.sessionId.orEmpty()
            val user = session?.user
            reduce {
                copy(theme = theme, privacy = privacy, sid = sid,
                    nickname = user?.nickname.orEmpty(), email = user?.email.orEmpty(), avatarUrl = user?.avatarUrl.orEmpty())
            }
            if (!user?.avatarUrl.isNullOrBlank()) {
                safely {
                    val file = api.cachedMedia(user.avatarUrl, avatarCacheDir)
                    reduce { copy(avatarFile = file) }
                }
            }
            if (privacy.location) safely { loadMyCity() }
            safely {
                val sources = api.sources()
                reduce { copy(sources = sources) }
            }
            for (value in styles) prefs.changeTheme(value)
        }
        perform {
            for (value in sharing) {
                prefs.changePrivacy(value)
                if (sync.member.value.writable) safely { reporter.report() }
                if (!value.location) reduce { copy(myCity = "") }
                else safely { loadMyCity() }
            }
        }
        accept(Intent.Reload)
    }

    override fun accept(intent: Intent) {
        when (intent) {
            is Intent.Style -> {
                reduce { copy(theme = intent.config) }
                styles.trySend(intent.config)
            }
            is Intent.Share -> {
                reduce { copy(privacy = intent.privacy) }
                sharing.trySend(intent.privacy)
            }
            is Intent.Kick -> perform { api.kick(intent.id); accept(Intent.Reload) }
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
                    val cached = api.cachedMedia(media.id, avatarCacheDir)
                    reduce { copy(avatarUrl = updated.avatarUrl, avatarFile = cached) }
                    sync.refresh()
                    emit("头像已更新")
                } finally { tmp.delete() }
            }
            Intent.Reload -> perform {
                val list = api.devices()
                reduce { copy(devices = list) }
                safely {
                    val sources = api.sources()
                    reduce { copy(sources = sources) }
                }
            }
            Intent.Fence -> perform {
                val point = reporter.location() ?: throw RequestFailure(400, "暂时没有近期定位")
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

    /** 城市由服务端按坐标反查；每次定位上报后刷新只读展示，失败则显示城市未知。 */
    private suspend fun loadMyCity() {
        val presence = try { api.myPresence() }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { LoomiLogger.warn(e); null }
        reduce { copy(myCity = presence?.city.orEmpty()) }
    }
}
