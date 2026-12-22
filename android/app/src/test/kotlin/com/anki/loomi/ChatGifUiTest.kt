package com.anki.loomi

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.media.MediaMetadataRetriever
import android.os.ParcelFileDescriptor
import androidx.core.graphics.createBitmap
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.koin.core.module.dsl.viewModel
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import com.anki.loomi.chat.*
import com.anki.loomi.designsystem.FluentGlassTheme
import com.anki.loomi.designsystem.LocalMember
import com.anki.loomi.model.*
import com.anki.loomi.sync.prepareMedia
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.compose.KoinIsolatedContext
import org.koin.dsl.module
import org.koin.dsl.koinApplication
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowMediaMetadataRetriever
import org.robolectric.shadows.util.DataSource

/** 从真实菜单进入，系统选择器仅返回测试程序生成的两张 PNG。 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h844dp")
class ChatGifUiTest {
    @get:Rule val ui = createComposeRule()
    private val member = Membership("me", Couple("pair", status = "active", partnerId = "other"))
    private val events = mutableListOf<Intent>()
    private val screen = mutableStateOf(StarView())
    private val mine = ChatStar("m", 1, false, "猫 开心")
    private var denied = false
    private var video = false
    private val uri = Uri.parse("content://test.gif/image/1")
    private var delayed = false
    private var request = 0
    private val owner = object : ActivityResultRegistryOwner {
        override val activityResultRegistry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I,
                options: ActivityOptionsCompat?): Unit {
                if (delayed) {
                    request = requestCode
                    return
                }
                dispatchResult(requestCode, if (video) listOf(uri) else listOf(uri, Uri.parse("content://test.gif/image/2")))
            }
        }
    }

    private fun open(): Unit {
        val application = koinApplication { modules(module { single<CoroutineDispatcher> { Dispatchers.IO } }) }
        ui.setContent {
            DisposableEffect(application) { onDispose { application.close() } }
            KoinIsolatedContext(application) {
                FluentGlassTheme {
                    CompositionLocalProvider(LocalMember provides member, LocalActivityResultRegistryOwner provides owner) {
                        ChatScreen(State(stars = screen.value), draft = "保留草稿") { event ->
                            events.add(event)
                            val action = (event as? Intent.Stars)?.action as? StarAction.Open
                            if (action?.gif == true) screen.value = StarView(open = true, gif = GifTicket(member.key),
                                access = StarAccess.Online, items = listOf(StarItem(mine, "favorite", true),
                                    StarItem(mine.copy(message = "p"), "text"),
                                    StarItem(mine.copy(message = "q", shared = true), "shared", true),
                                    StarItem(mine.copy(message = "s", tags = "猫猫"), "similar", true)))
                        }
                    }
                }
            }
        }
        ui.onNodeWithTag("chat.more").performClick()
        ui.onNodeWithTag("chat.gif.open").performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun click(tag: String): Unit {
        ui.onNodeWithTag(tag).performScrollTo().performClick()
    }

    private fun await(tag: String): Unit {
        ui.waitUntil(8000) { ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    }

    /** 通过实际路由的暂停/恢复回调测试系统结果在暂停期间返回以及过时结果。 */
    @Test fun asynchronousPickerSurvivesPauseButNotPanelOrMemberChange(): Unit {
        delayed = true
        val app = RuntimeEnvironment.getApplication() as Application
        val file = File(app.cacheDir, "picker.png")
        val bitmap = createBitmap(32, 32)
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        registerProvider(app, listOf(file))
        val host = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry.createUnsafe(this)
        }
        val vm = mock(ChatViewModel::class.java)
        val active = mutableStateOf(member)
        val state = MutableStateFlow(State(stars = StarView(open = true, gif = GifTicket(member.key))))
        `when`(vm.state).thenReturn(state)
        `when`(vm.draft).thenReturn(MutableStateFlow(""))
        `when`(vm.effects).thenReturn(emptyFlow())
        val koin = koinApplication { modules(module {
            single<CoroutineDispatcher> { Dispatchers.IO }
            viewModel { vm }
        }) }
        ui.runOnIdle { host.lifecycle.currentState = Lifecycle.State.RESUMED }
        ui.setContent {
            DisposableEffect(koin) { onDispose { koin.close() } }
            KoinIsolatedContext(koin) {
                FluentGlassTheme {
                    CompositionLocalProvider(LocalMember provides active.value, LocalLifecycleOwner provides host,
                        LocalActivityResultRegistryOwner provides owner) { ChatRoute() }
                }
            }
        }
        fun pause(): Unit {
            click("gif.pick")
            ui.runOnIdle { host.lifecycle.currentState = Lifecycle.State.STARTED }
            ui.onNodeWithTag("gif.pick").assertDoesNotExist()
        }
        fun deliver(): Unit {
            ui.runOnIdle { owner.activityResultRegistry.dispatchResult(request, listOf(uri)) }
            ui.onNodeWithTag("gif.preview").assertDoesNotExist()
            ui.runOnIdle { host.lifecycle.currentState = Lifecycle.State.RESUMED }
        }
        pause()
        deliver()
        await("gif.size")
        ui.onNode(hasTestTag("sheet.close") and hasAnyAncestor(hasTestTag("gif.editor")))
            .performScrollTo().performClick()
        pause()
        ui.runOnIdle { state.value = State(stars = StarView(open = true, gif = GifTicket(member.key))) }
        deliver()
        ui.onNodeWithTag("gif.send").assertDoesNotExist()
        pause()
        ui.runOnIdle {
            active.value = member.copy(uid = "other")
            state.value = State(stars = StarView(open = true, gif = GifTicket(active.value.key)))
        }
        deliver()
        ui.onNodeWithTag("gif.send").assertDoesNotExist()
        ui.onNodeWithTag("gif.pick").assertExists()
    }

    @Test fun exactGroupsAndScopeNeverShowNonGifMessages(): Unit {
        open()
        click("gif.group.0")
        ui.onNodeWithText("favorite").assertExists()
        ui.onNodeWithText("similar").assertDoesNotExist()
        ui.onNodeWithText("shared").assertDoesNotExist()
        ui.onNodeWithText("text").assertDoesNotExist()
        click("chat.stars.scope.true")
        ui.onNodeWithText("shared").assertExists()
        ui.onNodeWithText("favorite").assertDoesNotExist()
        ui.runOnIdle { screen.value = screen.value.copy(items = emptyList()) }
        ui.onNodeWithText("shared").assertDoesNotExist()
    }

    /** 内容提供方拒绝后可重试，调小后必须重新预览，取消和换会话均不得发送。 */
    @Test fun previewCancelAndExplicitConfirmation(): Unit {
        val app = RuntimeEnvironment.getApplication() as Application
        val files = listOf(Color.RED, Color.GREEN).mapIndexed { index, color ->
            val bitmap = createBitmap(120, 80)
            bitmap.eraseColor(color)
            File(app.cacheDir, "synthetic-$index.png").apply {
                outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                bitmap.recycle()
            }
        }
        registerProvider(app, files)
        open()
        denied = true
        click("gif.pick")
        await("gif.retry")
        denied = false
        click("gif.retry")
        await("gif.size")
        click("gif.edge.160")
        await("gif.size")
        ui.onNodeWithTag("gif.size").assertTextContains("160", substring = true)
        ui.onNode(hasTestTag("sheet.close") and hasAnyAncestor(hasTestTag("gif.editor")))
            .performScrollTo().performClick()
        ui.onNodeWithTag("gif.size").assertDoesNotExist()
        click("gif.pick")
        await("gif.size")
        ui.runOnIdle { screen.value = screen.value.copy(gif = GifTicket(member.key)) }
        ui.onNodeWithTag("gif.size").assertDoesNotExist()
        assertTrue(events.none { it is Intent.SendGif || it is Intent.Send || it is Intent.ClearDraft })
        click("gif.pick")
        await("gif.size")
        click("gif.send")
        val sent = events.filterIsInstance<Intent.SendGif>().single()
        assertSame(screen.value.gif, sent.ticket)
        assertTrue(events.none { it is Intent.SendAttachments || it is Intent.ClearDraft || it is Intent.Send })
        ui.onNodeWithTag("gif.size").assertTextContains("${sent.bytes.size}", substring = true)
        // 原附件准备链必须保留动画的全部字节，原图、文件名和源 URI 都不入队。
        val dir = File(app.cacheDir, "gif-transfer").apply { mkdirs() }
        File(dir, "source.bin").writeBytes(sent.bytes)
        runTest {
            val media = prepareMedia(app, MediaPick("gif:id", "动图.gif", "image/gif", "image"), dir)
            assertArrayEquals(sent.bytes, File(media.path).readBytes())
            assertEquals("image/gif", media.mime)
        }
    }

    /** 仅替换系统解码接口，校验毫秒到微秒换算、首帧与选段帧数。 */
    @Test fun trimShortVideoAndPreviewAgain(): Unit {
        video = true
        val app = RuntimeEnvironment.getApplication() as Application
        registerProvider(app, listOf(File(app.cacheDir, "synthetic-video").apply { writeBytes(byteArrayOf(1)) }))
        open()
        click("gif.pick")
        await("gif.size")
        ui.onNodeWithTag("gif.size").assertTextContains("16 帧", substring = true)
        ui.onNodeWithTag("gif.start").performSemanticsAction(SemanticsActions.SetProgress) { assertTrue(it(1000f)) }
        ui.onNodeWithTag("gif.length").performSemanticsAction(SemanticsActions.SetProgress) { assertTrue(it(500f)) }
        await("gif.size")
        ui.onNodeWithTag("gif.size").assertTextContains("4 帧", substring = true)
        assertTrue(events.none { it is Intent.SendGif })
        click("gif.send")
        val bytes = events.filterIsInstance<Intent.SendGif>().single().bytes
        val first = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        assertEquals(Color.GREEN, first.getPixel(50, 50))
    }

    private fun registerProvider(app: Application, files: List<File>): Unit {
        val provider = object : ContentProvider() {
            override fun onCreate(): Boolean = true
            override fun getType(uri: Uri): String = if (video) "video/mp4" else "image/png"
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
                if (denied) throw SecurityException()
                val file = ParcelFileDescriptor.open(files[uri.lastPathSegment!!.toInt() - 1], ParcelFileDescriptor.MODE_READ_ONLY)
                if (video) {
                    val data = DataSource.toDataSource(file.fileDescriptor)
                    ShadowMediaMetadataRetriever.addMetadata(data, MediaMetadataRetriever.METADATA_KEY_DURATION, "3000")
                    ShadowMediaMetadataRetriever.addMetadata(data, MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH, "120")
                    ShadowMediaMetadataRetriever.addMetadata(data, MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT, "80")
                    repeat(24) { index ->
                        val frame = createBitmap(120, 80)
                        frame.eraseColor(if (index < 8) Color.RED else Color.GREEN)
                        ShadowMediaMetadataRetriever.addScaledFrame(data, index * 125000L, 960, 960, frame)
                    }
                }
                return file
            }
        }
        provider.attachInfo(app, ProviderInfo().apply { authority = "test.gif" })
        ShadowContentResolver.registerProviderInternal("test.gif", provider)
    }
}
