package com.anki.loomi.anniversary

import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.network.Envelope
import com.anki.loomi.sync.Sync
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.awaitCancellation
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito.*
import java.io.IOException

/** 丢回执后只读核对，不重发，不让旧会话或旧版本复活已跳过的题目。 */
@OptIn(ExperimentalCoroutinesApi::class)
class QuizControllerTest {
    private val member = Membership("me", Couple("pair", status = "active", partnerId = "other"))
    private val row = QuizRound("r", QuizKind.Match, "提问", true, false, QuizPhase.Open)
    private val book = QuizBook("pair", "me", 1, listOf(row))
    private val read = QuizRequest("pair", QuizAction.Read)
    private val answer = QuizRequest("pair", QuizAction.Answer, id = "r", answer = "秘密")

    /** 验证待处理、重连、跳过与过期投影。 */
    @Test fun reconcileDroppedReply(): Unit = runTest {
        val api = mock(Api::class.java)
        val sync = mock(Sync::class.java)
        val online = MutableStateFlow(true)
        val events = MutableSharedFlow<Envelope>()
        val members = MutableStateFlow(member)
        val skipped = book.copy(revision = 3, rounds = listOf(row.copy(phase = QuizPhase.Skipped)))
        `when`(sync.member).thenReturn(members)
        `when`(api.events).thenReturn(events)
        `when`(api.cardOnline).thenReturn(online)
        `when`(api.quiz("s", member, read)).thenReturn(book).thenAnswer { throw IOException() }
            .thenReturn(skipped, book, skipped)
        `when`(api.quiz("s", member, answer)).thenAnswer { throw IOException() }
        var state = QuizState()
        val controller = QuizController(api, sync, { state }, { state = it }, { backgroundScope.launch(block = it) })
        controller.start("s")
        runCurrent()
        assertTrue(state.pending)
        controller.dispatch(QuizIntent.Send(book, answer))
        runCurrent()
        assertNull(state.book)
        assertTrue(state.pending)
        online.value = false
        runCurrent()
        online.value = true
        runCurrent()
        assertEquals(skipped, state.book)
        assertFalse(state.pending)
        controller.dispatch(QuizIntent.Send(book, answer))
        events.emit(Envelope("quiz.changed", couple_id = "pair"))
        runCurrent()
        assertNull(state.book)
        controller.dispatch(QuizIntent.Refresh)
        runCurrent()
        assertEquals(skipped, state.book)
        verify(api, times(1)).quiz("s", member, answer)
        members.value = member.copy(uid = "new")
        runCurrent()
        assertNull(state.book)
        controller.stop()
    }

    /** 切后台取消在途请求，只保留当前登录的一次核对；旧服和换号都不启用邀请。 */
    @Test fun pauseWhileSubmittingThenChangeAccount(): Unit = runTest {
        val api = mock(Api::class.java)
        val sync = mock(Sync::class.java)
        `when`(sync.member).thenReturn(MutableStateFlow(member))
        `when`(api.events).thenReturn(MutableSharedFlow<Envelope>())
        `when`(api.cardOnline).thenReturn(MutableStateFlow(true))
        `when`(api.quiz("s", member, read)).thenReturn(book).thenAnswer { throw IOException() }
        `when`(api.quiz("next", member, read)).thenAnswer { throw RequestFailure(404, "旧服") }
        var cancelled = false
        val delayed: suspend () -> QuizBook = {
            try { awaitCancellation() } finally { cancelled = true }
        }
        `when`(api.quiz("s", member, answer)).thenAnswer { call ->
            @Suppress("UNCHECKED_CAST")
            delayed.startCoroutineUninterceptedOrReturn(call.rawArguments.last() as Continuation<QuizBook>)
        }
        var state = QuizState()
        val controller = QuizController(api, sync, { state }, { state = it }, { backgroundScope.launch(block = it) })
        controller.start("s")
        runCurrent()
        controller.dispatch(QuizIntent.Send(book, answer))
        runCurrent()
        assertTrue(state.busy)
        controller.stop()
        runCurrent()
        assertTrue(cancelled)
        assertEquals(QuizState(), state)
        controller.start("s")
        runCurrent()
        assertTrue(state.review)
        assertNull(state.book)
        controller.start("next")
        runCurrent()
        assertEquals(QuizState(), state)
        controller.dispatch(QuizIntent.Send(book, answer))
        runCurrent()
        assertEquals(QuizState(), state)
        controller.stop()
    }

    /** 在线写入失败且核对结果仍可作答时，不能销毁当前输入框或静默假装成功。 */
    @Test fun failedWritePreservesSameOpenEditor(): Unit = runTest {
        val api = mock(Api::class.java)
        val sync = mock(Sync::class.java)
        `when`(sync.member).thenReturn(MutableStateFlow(member))
        `when`(api.events).thenReturn(MutableSharedFlow<Envelope>())
        `when`(api.cardOnline).thenReturn(MutableStateFlow(true))
        `when`(api.quiz("s", member, read)).thenReturn(book)
        `when`(api.quiz("s", member, answer)).thenAnswer { throw IOException() }
        val changes = mutableListOf<QuizState>()
        val controller = QuizController(api, sync, { changes.last() }, { changes.add(it) }, { backgroundScope.launch(block = it) })
        controller.start("s")
        runCurrent()
        val start = changes.size
        controller.dispatch(QuizIntent.Send(book, answer))
        runCurrent()
        assertTrue(changes.last().failed)
        assertFalse(changes.last().busy)
        assertTrue(changes.drop(start).all { it.book?.open?.id == "r" })
        verify(api, times(1)).quiz("s", member, answer)
        controller.stop()
    }

    /** 对方先交触发重读，连续网络错误只能保留未提交的题号。失权或跳过后不能恢复。 */
    @Test fun temporaryReadFailurePreservesOnlyUnsubmittedRound(): Unit = runTest {
        val api = mock(Api::class.java)
        val sync = mock(Sync::class.java)
        val events = MutableSharedFlow<Envelope>()
        `when`(sync.member).thenReturn(MutableStateFlow(member))
        `when`(api.events).thenReturn(events)
        `when`(api.cardOnline).thenReturn(MutableStateFlow(true))
        val skipped = book.copy(revision = 3, rounds = listOf(row.copy(phase = QuizPhase.Skipped)))
        `when`(api.quiz("s", member, read)).thenReturn(book).thenAnswer { throw IOException() }
            .thenAnswer { throw RequestFailure(503, "稍后重试") }.thenReturn(book.copy(revision = 2))
            .thenAnswer { throw RequestFailure(403, "权限变更") }.thenReturn(skipped)
            .thenAnswer { throw IOException() }
        var state = QuizState()
        val controller = QuizController(api, sync, { state }, { state = it }, { backgroundScope.launch(block = it) })
        controller.start("s")
        runCurrent()
        events.emit(Envelope("quiz.changed", couple_id = "pair"))
        runCurrent()
        assertNull(state.book)
        assertEquals("r", state.retryRound)
        fun refresh() {
            controller.dispatch(QuizIntent.Refresh)
            runCurrent()
        }
        refresh()
        assertEquals("r", state.retryRound)
        refresh()
        assertEquals("r", state.book?.open?.id)
        refresh()
        assertNull(state.retryRound)
        assertNull(state.book)
        refresh()
        assertEquals(skipped, state.book)
        refresh()
        assertNull(state.retryRound)
        controller.stop()
    }
}
