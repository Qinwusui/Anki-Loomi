package com.anki.loomi.movie

import android.app.Application
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Looper
import androidx.core.content.IntentCompat
import androidx.core.content.FileProvider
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
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowStatFs
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 生活页入口、临时文件、真实 API 编解码与登录变更。 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h844dp")
@OptIn(ExperimentalCoroutinesApi::class)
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
        click("movie.clip.1.menu")
        ui.onNodeWithTag("movie.cover.1").performClick()
        ui.onNodeWithTag("movie.caption.1").performScrollTo().performTextInput("明年见")
        click("movie.clip.1.menu")
        ui.onNodeWithTag("movie.up.1").performClick()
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

    /** 首个附件返回前切换账号。下一次签名、相册和配对查询均不能发送旧标识。 */
    @Test fun sessionChangeDuringSigningStopsTheNextRequest(): Unit = runTest {
        val initial = Session(User("me"), "first", "one", "refresh", Long.MAX_VALUE)
        val vault = object : Vault {
            override val session = MutableStateFlow<Session?>(initial)
            override suspend fun save(session: Session?): Unit { this.session.value = session }
            override suspend fun deviceId(): String = "test"
            override suspend fun passphrase(): ByteArray = ByteArray(32)
        }
        val sync = mock(Sync::class.java)
        `when`(sync.member).thenReturn(MutableStateFlow(owner))
        val calls = mutableListOf<String>()
        val photo = PlazaAlbumPhoto("p", "album", "ab", "original")
        val first = photo.movieSource("ab")!!
        HttpClient(MockEngine { request ->
            calls.add(request.url.encodedPath)
            vault.save(Session(User("other"), "new", "two", "refresh", Long.MAX_VALUE))
            val id = request.url.encodedPath.substringAfterLast('/')
            when (id) {
                "photos" -> respondOk(codec.encodeToString(listOf(photo)))
                "couple" -> respondOk(codec.encodeToString(owner.pair))
                else -> respondOk(codec.encodeToString(Signed("/api/v1/media/download/$id?valid=1")))
            }
        }).use { client ->
            val api = Api(vault, StandardTestDispatcher(testScheduler), client, base = "https://test.invalid")
            val inputs = MovieInputs(app, api, sync, owner, "first")
            for (sources in listOf(listOf(first, first.copy(media = "second", row = "p2")), listOf(first))) {
                vault.save(initial)
                calls.clear()
                try {
                    inputs.verify(MovieDraft().add(sources))
                    fail()
                } catch (e: RequestFailure) { assertEquals(401, e.status) }
                catch (_: MovieAccessDenied) { /* 结束时的检查不能替代逐请求绑定。 */ }
                assertEquals(listOf("/api/v1/media/sign/original"), calls)
            }
        }
    }

    /** 原进程没有选接收方就退出时，下一次启动删除遗留交接件。 */
    @Test fun restartRemovesUnselectedShare(): Unit = runTest {
        val share = MovieFiles(app, owner).shareTarget()
        share.parentFile!!.mkdirs()
        val stale = File(share.parentFile, "annual-previous.mp4").apply { writeText("pending") }
        app.clearOldMovies(this)
        assertFalse(stale.exists())
    }

    /** 进程恢复不延长接收方的有效期。 */
    @Test fun restartPreservesOnlyTheRemainingSelectedLifetime(): Unit = runTest {
        val folder = MovieFiles(app, owner).shareTarget().parentFile!!
        folder.mkdirs()
        val issued = File(folder, "annual-previous.mp4").apply { writeText("issued") }
        val marker = File(folder, "annual-previous.mp4.selected")
        check(marker.createNewFile() && marker.setLastModified(System.currentTimeMillis() - 180_000))
        app.clearOldMovies(this)
        runCurrent()
        advanceTimeBy(60_000)
        assertTrue(issued.exists())
        advanceTimeBy(61_000)
        assertFalse(issued.exists() || marker.exists())
    }

    /** Robolectric 每个测试用不同的缓存根目录，重新挂载真实供应商以刷新静态路径表。 */
    private fun attachProvider() {
        val provider = app.packageManager.resolveContentProvider(app.packageName + ".fileprovider",
            PackageManager.GET_META_DATA)
        FileProvider().attachInfo(app, requireNotNull(provider))
    }

    /** 系统返回值不区分未选和接收方返回取消。选择回调到达后关窗仍保留短暂读取期。 */
    @Test fun onlySelectedShareSurvivesReturnAndWindowClose(): Unit = runTest {
        attachProvider()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val files = MovieFiles(app, owner)
        ShadowStatFs.registerStats(files.target().parentFile!!, 100_000, 90_000, 80_000)
        val editor = MovieEditor(this, dispatcher, mock(MovieInputs::class.java), files, this) { _, file, _ ->
            file.writeText("preview")
        }
        editor.edit { it.add(listOf(MovieSource.Phone("content://test", false))) }
        editor.render()
        runCurrent()
        assertTrue(editor.state.playing)
        editor.back()
        val exports = files.shareTarget().parentFile!!
        fun begin(): Pair<File, IntentSender> {
            var chooser: Intent? = null
            editor.share { chooser = it }
            runCurrent()
            val pending = exports.listFiles()!!.single { it.extension == "mp4" }
            // Android 15 部分实现把回调键从 CHOSEN_COMPONENT 切到 CHOOSER_RESULT。
            val launch = requireNotNull(chooser)
            val key = requireNotNull(launch.extras).keySet().single { it.endsWith("_INTENT_SENDER") }
            val sender = IntentCompat.getParcelableExtra(launch, key, IntentSender::class.java)
            return pending to requireNotNull(sender)
        }
        val (cancelled, _) = begin()
        editor.pause()
        editor.shareReturned()
        advanceTimeBy(2_000)
        assertFalse(cancelled.exists())
        val (sent, callback) = begin()
        editor.shareReturned()
        // API 35 的五参数重载直达 Binder，Robolectric 4.14 的替身只接管六参数重载。
        callback.sendIntent(app, 0, null, null, null, null)
        shadowOf(Looper.getMainLooper()).idle()
        runCurrent()
        assertTrue("系统选择回调应先标记交接，再关闭编辑器", File(exports, "${sent.name}.selected").isFile)
        editor.dispose()
        advanceTimeBy(2_000)
        assertTrue("已交接的副本应在关窗后留给接收方读取", sent.isFile)
        assertEquals("preview", sent.readText())
        advanceTimeBy(300_000)
        assertFalse(sent.exists())
    }

    /** 未选择接收方就关窗应立即删除副本。 */
    @Test fun closingPendingShareRevokesTheCopy(): Unit = runTest {
        attachProvider()
        val files = MovieFiles(app, owner)
        val dispatcher = StandardTestDispatcher(testScheduler)
        ShadowStatFs.registerStats(files.target().parentFile!!, 100_000, 90_000, 80_000)
        val editor = MovieEditor(this, dispatcher, mock(MovieInputs::class.java), files, this) { _, file, _ ->
            file.writeText("preview")
        }
        editor.render()
        runCurrent()
        editor.back()
        editor.share {}
        runCurrent()
        val file = files.shareTarget().parentFile!!.listFiles()!!.single { it.extension == "mp4" }
        editor.dispose()
        assertFalse(file.exists())
    }

    /** 模拟平台原生调用在取消后才返回，禁止发布旧片或把迟到的系统音乐回执写进草稿。 */
    @Test fun editorPauseAndLateResultsCannotRestoreCancelledWork(): Unit = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val files = MovieFiles(app, owner)
        val finish = CompletableDeferred<Unit>()
        var output: File? = null
        ShadowStatFs.registerStats(files.target().parentFile!!, 100_000, 90_000, 80_000)
        val editor = MovieEditor(this, dispatcher, mock(MovieInputs::class.java), files, this) { _, file, _ ->
            output = file
            file.writeText("partial")
            withContext(NonCancellable) { finish.await() }
        }
        editor.pick(MoviePicker.Music) {}
        editor.stop()
        editor.picked(MoviePicker.Music, listOf(Uri.parse("content://old/music")))
        assertNull(editor.state.draft.music)
        editor.render()
        runCurrent()
        assertTrue(requireNotNull(output).exists())
        editor.pause()
        editor.edit { it.copy(seconds = 90) }
        finish.complete(Unit)
        runCurrent()
        assertFalse(requireNotNull(output).exists())
        assertEquals(90, editor.state.draft.seconds)
        assertNull(editor.state.preview)
        assertFalse(editor.state.busy)
        editor.dispose()
    }

    /** 取消时停止复制，进程启动只清理旧代预览。 */
    @Test fun copyingStopsAndOldProcessesAreSwept(): Unit = runTest {
        val fresh = MovieFiles(app, owner).target()
        fresh.parentFile!!.mkdirs()
        fresh.writeBytes(ByteArray(180_000))
        val expired = File(fresh.parentFile, "annual-older.mp4").apply { writeText("old") }
        app.clearOldMovies(this)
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
