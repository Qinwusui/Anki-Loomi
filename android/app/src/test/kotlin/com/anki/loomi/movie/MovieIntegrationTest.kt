package com.anki.loomi.movie

import android.app.Application
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.anki.loomi.anniversary.LifeHomeScreen
import com.anki.loomi.anniversary.LifeHomeState
import com.anki.loomi.anniversary.LifePreferences
import com.anki.loomi.designsystem.FluentGlassTheme
import com.anki.loomi.designsystem.LocalMember
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.Sync
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondOk
import io.ktor.http.HttpMethod
import java.io.File
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 生活页入口、临时文件、真实 API 编解码与登录变更。 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h844dp")
class MovieIntegrationTest {
    @get:Rule val ui = createComposeRule()
    private val owner = Membership("me", Couple("ab", status = "active", partnerId = "other"))
    private val app get() = RuntimeEnvironment.getApplication()

    @Test fun lifeEditorOrdersCaptionsAndDoesNotPublishBeforePreview(): Unit {
        val first = MovieSource.Phone("content://phone/p", false)
        val second = MovieSource.Phone("content://phone/v", true)
        var draft by mutableStateOf(MovieDraft().add(listOf(first, second)))
        var request: MovieAction? = null
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides owner) {
                    LifeHomeScreen(LifeHomeState(preferences = LifePreferences()), {}, {}, {}, {}, movie = { close ->
                        MovieSheet(MovieState(draft), 0, close) { action ->
                            if (action is MovieAction.Edit) draft = action.change(draft) else request = action
                        }
                    })
                }
            }
        }
        fun click(tag: String) { ui.onNodeWithTag(tag).performScrollTo().performClick() }
        click("life.all")
        click("life.open.Movie")
        ui.onNodeWithTag("movie.save").assertDoesNotExist()
        ui.onNodeWithTag("movie.share").assertDoesNotExist()
        click("movie.seconds.90")
        click("movie.cover.1")
        ui.onNodeWithTag("movie.caption.1").performScrollTo().performTextInput("明年见")
        click("movie.up.1")
        click("movie.render")
        ui.runOnIdle {
            assertEquals(MovieAction.Render, request)
            assertEquals(second, draft.cover)
            assertEquals(MovieClip(second, "明年见"), draft.clips.first())
            assertEquals(90, draft.seconds)
        }
    }

    /** 复用真实历史与相册接口，不把第一次成功或磁盘副本当授权。 */
    @Test fun staleSourceOfflineAndAccountChangeBlockACompletedMovie(): Unit = runTest {
        val vault = object : Vault {
            override val session = MutableStateFlow<Session?>(Session(User("me"), "session", "access", "refresh", Long.MAX_VALUE))
            override suspend fun save(session: Session?): Unit { this.session.value = session }
            override suspend fun deviceId(): String = "test"
            override suspend fun passphrase(): ByteArray = ByteArray(32)
        }
        val message = Message("m", "ab", "me", seq = 753, msgType = "image", mediaId = "original")
        val photo = PlazaAlbumPhoto("p", "album", "ab", "original")
        var current = message
        var existing = photo
        var pair = owner.pair
        var offline = false
        var downloadable = true
        val sync = mock(Sync::class.java)
        `when`(sync.member).thenReturn(MutableStateFlow(owner))
        val dispatcher = StandardTestDispatcher(testScheduler)
        HttpClient(MockEngine { request ->
            check(request.method == HttpMethod.Get)
            if (offline) throw IOException()
            when (request.url.encodedPath) {
                "/api/v1/chat/messages" -> {
                    check(request.url.parameters["after_seq"] == "752")
                    respondOk(codec.encodeToString(listOf(current)))
                }
                "/api/v1/plaza/albums/album/photos" -> respondOk(codec.encodeToString(listOf(existing)))
                "/api/v1/media/sign/original" -> respondOk(codec.encodeToString(
                    Signed(if (downloadable) "/api/v1/media/download/original?valid=1" else "")))
                "/api/v1/couple" -> respondOk(codec.encodeToString(pair))
                else -> error("Unexpected endpoint")
            }
        }).use { client ->
            val api = Api(vault, dispatcher, client, base = "https://test.invalid")
            val inputs = MovieInputs(app, api, sync, owner, "session")
            val files = MovieFiles(app, owner)
            val source = files.target()
            source.parentFile!!.mkdirs()
            source.writeText("completed")
            val draft = MovieDraft().add(listOf(message.movieSources("ab").single(), photo.movieSource("ab")!!))
            suspend fun deliver(): File {
                val file = files.shareTarget()
                var published = false
                try {
                    produceMovie(file, { files.copyForShare(source, it) }, { inputs.verify(draft) }) { published = true }
                } finally { assertEquals(published, file.exists()) }
                return file
            }
            suspend fun denied() {
                try { deliver(); fail() } catch (_: IOException) { /* 禁止交接。 */ }
            }
            try {
                val copy = deliver()
                try { assertEquals("completed", copy.readText()) } finally { copy.delete() }
                current = message.copy(recalledAt = 1)
                denied()
                current = message
                existing = photo.copy(id = "replacement")
                denied()
                existing = photo
                pair = pair.copy(status = "cooling_off")
                denied()
                pair = owner.pair
                downloadable = false
                denied()
                downloadable = true
                offline = true
                denied()
                offline = false
                vault.save(vault.session.value!!.copy(sessionId = "second"))
                denied()
            } finally { source.delete() }
        }
    }

    /** 取消时停止复制，进程启动只清理旧代预览。 */
    @Test fun copyingStopsAndOldProcessesAreSwept(): Unit {
        val fresh = MovieFiles(app, owner).target()
        fresh.parentFile!!.mkdirs()
        fresh.writeBytes(ByteArray(180_000))
        val expired = File(fresh.parentFile, "annual-older.mp4").apply { writeText("old") }
        app.clearOldMovies()
        assertFalse(expired.exists())
        val job = Job()
        var written = 0
        val sink = object : OutputStream() {
            override fun write(b: Int) = error("Unexpected single byte")
            override fun write(b: ByteArray, off: Int, len: Int) {
                written += len
                job.cancel()
            }
        }
        try { copyMovie(fresh, sink, job); fail() } catch (_: CancellationException) {
            assertEquals(65_536, written)
        } finally { fresh.delete() }
    }
}
