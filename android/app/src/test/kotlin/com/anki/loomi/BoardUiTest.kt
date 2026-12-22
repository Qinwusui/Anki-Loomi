package com.anki.loomi

import android.app.Application
import android.graphics.BitmapFactory
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 真正绘制、导出、解码，并验证弹层边界。 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h844dp")
class BoardUiTest {
    @get:Rule val ui = createComposeRule()
    private val create = BoardRow(1, "me", BoardOp(BoardKind.Create, "id", "id", name = "月亮"))
    private val line = BoardRow(2, "peer", BoardOp(BoardKind.Draw, "line", "id",
        points = listOf(0, 1002000), width = 8, color = 1))

    private fun node(tag: String) = ui.onNodeWithTag("board.$tag")

    @Test fun deskToBoardDrawAndUndo(): Unit {
        var data by mutableStateOf(BoardBook(listOf(create, line)))
        ui.setContent {
            var open by remember { mutableStateOf(false) }
            FluentGlassTheme {
                if (!open) DeskSheet(DeskView(ready = true), "me", {}, { open = true }) {}
                else BoardSheet(data, "me", true, "", {}, { data = it(data) }, {}, {})
            }
        }
        ui.onNodeWithTag("desk.board").performClick()
        node("undo").assertIsNotEnabled()
        node("pad").performTouchInput { swipeRight() }
        ui.runOnIdle { assertEquals(2, data.view("id").ink.size) }
        node("undo").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(line, data.view("id").ink.single()) }
        node("eraser").performScrollTo().performClick()
        node("pad").performTouchInput { click(center) }
        ui.runOnIdle {
            assertTrue(data.view("id").ink.isEmpty())
            assertEquals("line", data.drafts.last().row.op.target)
        }
    }

    @Test fun approvalIsNeverReboundToANewerRequest(): Unit {
        val ask = BoardRow(3,"peer",BoardOp(BoardKind.Ask, "ask", "id", base = 2))
        var data by mutableStateOf(BoardBook(listOf(create, line, ask)))
        val sent = mutableListOf<BoardOp>()
        ui.setContent {
            FluentGlassTheme { BoardSheet(data, "me", true, "", {}, {}, { sent.add(it) }, {}) }
        }
        node("menu").performClick()
        node("clear").performClick()
        node("confirm").assertExists()
        ui.runOnIdle {
            assertTrue(sent.isEmpty())
            data = data.merge(listOf(line.copy(seq = 4, op = line.op.copy(id = "next"))), "me")
        }
        node("confirm").assertDoesNotExist()
        node("menu").performClick()
        node("clear").assertDoesNotExist()
        node("ask").performClick()
        node("confirm").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(BoardKind.Ask, sent.single().kind)
            assertEquals(4L, sent.single().base)
        }
    }

    @Test fun historyCanCopyOrExportButCannotOverwrite() {
        var data by mutableStateOf(BoardBook(listOf(create, line,
            BoardRow(3, "me", BoardOp(BoardKind.Erase, "erase", "id", target = "line")))))
        var image = emptyList<BoardRow>()
        ui.setContent {
            FluentGlassTheme { BoardSheet(data, "me", true, "", {}, { data = it(data) }, {}, { image = it }) }
        }
        node("menu").performClick()
        node("history").performClick()
        node("previous").performScrollTo().performClick()
        node("undo").assertDoesNotExist()
        node("menu").performClick()
        node("export").performClick()
        node("menu").performClick()
        node("copy").performClick()
        node("create").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(line, image.single())
            assertEquals(2, data.boards.size)
            assertEquals(line, data.view(data.boards.last().id).ink.single())
            assertTrue(data.view("id").ink.isEmpty())
        }
    }

    @Test fun exportedPngContainsOnlySelectedVersion(): Unit {
        val data = BoardBook(listOf(create, line, BoardRow(3, "me", BoardOp(BoardKind.Erase, "erase", "id", target = "line"))))
        fun center(at: Long): Int {
            val bytes = boardPng(data.view("id", at).ink)
            val image = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
            try {
                assertEquals(1280, image.width)
                assertEquals(1280, image.height)
                return image.getPixel(640, 640)
            } finally { image.recycle() }
        }
        assertNotEquals(-1, center(2))
        assertEquals(-1, center(3))
    }

    @Test fun localMigrationShowsErasedContentAndOnlyPublishesSelectedBoard() {
        val first = create.op.copy(id = "first", board = "first")
        var data by mutableStateOf(BoardBook().enqueue(first,"me").enqueue(create.op, "me")
            .enqueue(line.op,"me").enqueue(BoardOp(BoardKind.Erase, "erase", "id", target = "line"), "me")
            .merge(emptyList(), "me"))
        var image = emptyList<BoardRow>()
        ui.setContent {
            FluentGlassTheme { BoardSheet(data, "me", true, "", {}, { data = it(data) }, {}, { image = it }) }
        }
        node("menu").performClick()
        node("publish").performClick()
        node("review").performScrollTo().performClick()
        node("previous").performScrollTo().performClick()
        node("menu").performClick()
        node("export").performClick()
        ui.runOnIdle {
            assertEquals("line", image.single().op.id)
            assertNull(data.next())
        }
        node("menu").performClick()
        node("history").performClick()
        node("menu").performClick()
        node("publish").performClick()
        node("confirm").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(create.op, data.next())
            assertTrue(data.drafts.first().local)
        }
    }

    @Test fun staleDrawingsDoNotHideCurrentClearActions() {
        val ask = BoardRow(2, "peer", BoardOp(BoardKind.Ask,"ask","id", base = 1))
        val clear = BoardRow(3, "me", BoardOp(BoardKind.Clear,"clear","id", base = 2))
        val data = BoardBook(listOf(create)).enqueue(line.op, "me").merge(listOf(ask, clear), "me")
        ui.setContent {
            FluentGlassTheme { BoardSheet(data,"me",true,"", {}, {}, {}, {}) }
        }
        node("menu").performClick()
        node("recover").assertExists()
        node("ask").assertIsEnabled()
    }

    @Test fun copyNamePreservesCompleteEmoji() {
        val prefix = "月".repeat(29) + "🌙"
        var data by mutableStateOf(BoardBook(listOf(create.copy(op = create.op.copy(name = prefix + "家")))))
        ui.setContent {
            FluentGlassTheme { BoardSheet(data,"me",true,"", {}, { data = it(data) }, {}, {}) }
        }
        node("menu").performClick()
        node("history").performClick()
        node("menu").performClick()
        node("copy").performClick()
        node("create").performScrollTo().performClick()
        ui.runOnIdle { assertEquals("$prefix · 副本", data.next()?.name) }
    }

    /** 落笔时标为仅本机，异步保存前即使升级服务并收到清空，也不能默认分享。 */
    @Test fun localStrokeKeepsItsVisibilityWhenReconnectWinsTheDiskLock() {
        val offline = BoardBook(listOf(create), supported = false, example = false)
        var queued: ((BoardBook) -> BoardBook)? = null
        ui.setContent {
            FluentGlassTheme { BoardSheet(offline, "me", false, "", {}, { queued = it }, {}, {}) }
        }
        node("pad").performTouchInput { swipeRight() }
        ui.runOnIdle {
            val ask = BoardRow(2, "peer", BoardOp(BoardKind.Ask, "ask", "id", base = 1))
            val clear = BoardRow(3, "me", BoardOp(BoardKind.Clear, "clear", "id", base = 2))
            val online = offline.merge(listOf(ask, clear), "me")
            val next = requireNotNull(queued).invoke(online).recover("id", "旧稿", "me", "fork")
            assertNull(next.next())
            assertTrue(next.pending("fork").all { it.local })
        }
    }

    /** 点击另存后暂缓入库，让对方先擦除预览里的共享笔画，再执行原来的保存操作。 */
    @Test fun copyingLocalHistoryPinsSharedVersionBeforeDelayedSave() {
        val mine = line.op.copy(id = "mine", points = listOf(250))
        val original = BoardBook(listOf(create, line), supported = false, example = false)
            .enqueue(mine, "me").merge(emptyList(), "me")
        var save: ((BoardBook) -> BoardBook)? = null
        ui.setContent {
            FluentGlassTheme { BoardSheet(original,"me",true,"", {}, { save = it }, {}, {}) }
        }
        node("menu").performClick()
        node("history").performClick()
        node("menu").performClick()
        node("copy").performClick()
        node("create").performScrollTo().performClick()
        ui.runOnIdle {
            val erase = BoardRow(3, "peer", BoardOp(BoardKind.Erase, "erase", "id", target = "line"))
            val newer = original.merge(listOf(erase), "me")
            val saved = requireNotNull(save).invoke(newer)
            val fork = saved.boards.single { it.id != "id" }
            assertEquals(listOf("peer", "me"), saved.view(fork.id).ink.map { it.actor })
            assertEquals(2L, fork.base)
            assertEquals(listOf(mine), saved.view("id").ink.map { it.op })
            assertEquals(erase, saved.rows.last())
            assertTrue(saved.pending(fork.id).all { it.local })
            assertNull(saved.next())
        }
    }
}
