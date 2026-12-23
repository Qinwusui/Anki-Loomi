package com.anki.loomi

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.anki.loomi.designsystem.Action
import com.anki.loomi.designsystem.FluentGlassTheme
import com.anki.loomi.designsystem.LocalLifeAI
import com.anki.loomi.model.*
import org.koin.compose.KoinIsolatedContext
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.module
import org.koin.dsl.koinApplication
import androidx.compose.runtime.DisposableEffect
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Base64
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 在本地虚拟界面验证输入与预览分隔以及图片重编码。 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h844dp")
class LifeUiTest {
    @get:Rule val ui = createComposeRule()

    /** A candidate can open a review, never the outbound confirmation. */
    @Test fun memoryReviewIsLocal(): Unit {
        val events = mutableListOf<MemoryIntent>()
        val item = MemorySuggestion("m", 10, MemoryValue(MemoryKind.Avoid, "我不吃辣"))
        ui.setContent {
            FluentGlassTheme {
                MemorySheet(MemoryView(ready = true, suggestions = listOf(item)), { events.add(it) }, {})
            }
        }
        ui.onNodeWithTag("memory.confirm").assertDoesNotExist()
        ui.onNodeWithTag("memory.review.m").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(listOf(MemoryIntent.Review(item)), events) }
    }

    /** 功能页仅能请求预览，必须确认后才能生成。 */
    @Test fun inputCannotSkipPreview(): Unit {
        val events = mutableListOf<LifeIntent>()
        val state = LifePanel(session = "s", remote = LifeState(enabled = true, autoChat = true,
            features = listOf(LifeFeature("date", enabled = true))),
            form = LifeRequest("preview", "date"))
        ui.setContent {
            FluentGlassTheme {
                LifeSheet(state, { events.add(it) }, {})
            }
        }
        ui.onNodeWithTag("life.confirm").assertDoesNotExist()
        ui.onNodeWithTag("life.preview").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(listOf(LifeIntent.Preview), events) }
    }

    /** 本地导出时限制分辨率并去掉元数据。 */
    @Test fun photoIsResizedAndReencoded(): Unit {
        val source = Bitmap.createBitmap(2400, 800, Bitmap.Config.ARGB_8888)
        val out = ByteArrayOutputStream()
        source.compress(Bitmap.CompressFormat.PNG, 100, out)
        source.recycle()
        val raw = out.toByteArray()
        val jpeg = Base64.getDecoder().decode(lifeJPEG { ByteArrayInputStream(raw) })
        assertTrue(jpeg.size in 1..900 * 1024)
        val image = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
        assertTrue(image.width in 1..1600)
        assertEquals(3f, image.width.toFloat() / image.height, .02f)
        image.recycle()
    }

    /** 总入口经过预览进入私有草稿。点击分享后仍可以取消，不会触发网络回写。 */
    @Test fun menuPreviewAndPrivateDraft(): Unit {
        val calls = mutableListOf<String>()
        val state = LifeState(enabled = true, autoChat = true, features = listOf(LifeFeature("date", enabled = true)))
        val bindings = module {
            viewModel {
                LifeModel { _, request ->
                    calls.add(request?.action ?: "load")
                    when (request?.action) {
                        null -> state
                        "preview" -> state.copy(requestId = "id", token = "once", preview = "周末公园约会")
                        "confirm" -> state.copy(drafts = listOf(LifeDraft("new", "date", title = "野餐", owner = true)),
                            tasks = listOf(AiTask("id", "date", parts = listOf(AiPart(AiScope.Life, AiStatus.Done, resultId = "new")))))
                        "ack" -> state
                        else -> error("禁止自动分享")
                    }
                }
            }
        }
        // 隔离 Robolectric 同进程其他页面的全局 Koin，验证本次注册的生命周期。
        val application = koinApplication { modules(bindings) }
        ui.setContent {
            DisposableEffect(application) { onDispose { application.close() } }
            KoinIsolatedContext(application) {
                FluentGlassTheme {
                    LifeHost("session", {}) {
                        val launcher = LocalLifeAI.current
                        Action("打开", "open") { launcher?.open("") }
                    }
                }
            }
        }
        fun tap(tag: String): Unit {
            ui.waitUntil(5_000) { ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag(tag).performScrollTo().performClick()
        }
        ui.onNodeWithTag("open").performClick()
        ui.onNodeWithTag("life.memories").assertExists()
        tap("life.tool.date")
        tap("life.preview")
        tap("life.confirm")
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("life.result.menu").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithTag("life.result.menu").performClick()
        ui.onNodeWithTag("life.share").performClick()
        ui.onNodeWithTag("life.cancel").performClick()
        ui.onNodeWithTag("life.result.back").performClick()
        ui.onNodeWithTag("life.history.new").assertExists()
        ui.runOnIdle { assertEquals(listOf("load", "preview", "confirm", "ack"), calls) }
    }
}
