package com.anki.loomi

import com.anki.loomi.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** 覆盖输入、预览、授权、重入及会话释放，全部使用虚拟调度器。 */
@OptIn(ExperimentalCoroutinesApi::class)
class LifeModelTest {
    private val main = StandardTestDispatcher()
    private val available = LifeState(
        enabled = true,
        features = listOf("review", "chat", "date", "reflect", "memoir").map {
            LifeQuota(it, enabled = true, limit = 1, remaining = 1)
        },
    )

    @Before fun start(): Unit = Dispatchers.setMain(main)

    @Test fun everyImageMustDecodeInTheCurrentPreview(): Unit = runTest(main) {
        var sent = 0
        val vm = LifeModel { _, request ->
            when (request?.action) {
                "preview" -> available.copy(preview = "摘要", token = "active")
                "confirm" -> { sent++; available }
                else -> available
            }
        }
        vm.accept(LifeIntent.Open("s", "memoir"))
        runCurrent()
        vm.accept(LifeIntent.Attach { listOf("a", "b") })
        runCurrent()
        vm.accept(LifeIntent.Preview)
        runCurrent()
        vm.accept(LifeIntent.ImageStatus("active", 0, true))
        vm.accept(LifeIntent.ImageStatus("expired", 1, true))
        vm.accept(LifeIntent.Confirm)
        runCurrent()
        assertEquals(0, sent)
        vm.accept(LifeIntent.ImageStatus("active", 1, true))
        assertTrue(vm.state.value.canConfirm)
        vm.accept(LifeIntent.ImageStatus("active", 1, false))
        assertFalse(vm.state.value.canConfirm)
        vm.accept(LifeIntent.ImageStatus("active", 1, true))
        vm.accept(LifeIntent.Confirm)
        runCurrent()
        assertEquals(1, sent)
    }

    @Test fun refreshDuringReadChecksAgainAfterSave(): Unit = runTest(main) {
        var loads = 0
        val pause = CompletableDeferred<Unit>()
        val vm = LifeModel { _, _ ->
            if (++loads == 2) pause.await()
            available.copy(drafts = listOf(LifeDraft("id", "date", owner = true, title = loads.toString())))
        }
        vm.accept(LifeIntent.Open("s", "date"))
        runCurrent()
        vm.accept(LifeIntent.View("id"))
        vm.accept(LifeIntent.Refresh)
        runCurrent()
        repeat(2) { vm.accept(LifeIntent.Refresh) }
        pause.complete(Unit)
        runCurrent()
        assertEquals(3, loads)
        assertEquals("3", vm.state.value.draft?.title)
    }

    @Test fun missingServiceCanRecoverOnManualRefresh(): Unit = runTest(main) {
        var supported = false
        val vm = LifeModel { _, _ ->
            if (!supported) throw RequestFailure(404, "暂时没有记录")
            available
        }
        vm.accept(LifeIntent.Open("s", "date"))
        runCurrent()
        assertTrue(vm.state.value.unsupported)
        assertFalse(vm.state.value.canPreview)
        supported = true
        vm.accept(LifeIntent.Refresh)
        runCurrent()
        assertFalse(vm.state.value.unsupported)
        assertTrue(vm.state.value.canPreview)
    }
    @After fun stop(): Unit = Dispatchers.resetMain()

    /** 确认只允许引用未变的输入及对应令牌，不允许双击或跳过预览。 */
    @Test fun previewBeforeConfirmAndRejectReplay(): Unit = runTest(main) {
        val requests = mutableListOf<LifeRequest>()
        val draft = LifeDraft("one", "date", owner = true)
        val vm = LifeModel { _, request ->
            if (request != null) requests.add(request)
            when (request?.action) {
                "preview" -> available.copy(preview = "摘要", token = "one-use")
                "confirm" -> available.copy(drafts = listOf(draft))
                else -> available
            }
        }
        vm.accept(LifeIntent.Open("session", "date", "海边"))
        runCurrent()
        vm.accept(LifeIntent.Confirm)
        assertFalse(vm.state.value.busy)
        vm.accept(LifeIntent.Preview)
        runCurrent()
        assertEquals("摘要", vm.state.value.remote.preview)
        vm.accept(LifeIntent.Edit)
        vm.accept(LifeIntent.Text("山间"))
        vm.accept(LifeIntent.Confirm)
        assertFalse(vm.state.value.busy)
        vm.accept(LifeIntent.Preview)
        runCurrent()
        repeat(2) { vm.accept(LifeIntent.Confirm) }
        runCurrent()
        assertEquals(listOf("preview", "preview", "confirm"), requests.map { it.action })
        assertEquals(requests[1].copy(action = "confirm", token = "one-use"), requests.last())
        assertEquals("山间", requests.last().text)
        assertEquals(draft, vm.state.value.draft)
        assertTrue(vm.state.value.remote.token.isEmpty())
    }

    /** 长按的聊天消息在双方授权前不可发出，解读需要恰好一条已回答的问题。 */
    @Test fun invalidSourcesStayLocal(): Unit = runTest(main) {
        val vm = LifeModel { _, request ->
            check(request == null)
            available.copy(sources = listOf(LifeSource("m", "message")))
        }
        vm.accept(LifeIntent.Open("s", "chat", ids = listOf("m")))
        runCurrent()
        assertFalse(vm.state.value.canPreview)
        vm.accept(LifeIntent.Preview)
        assertFalse(vm.state.value.busy)
        vm.accept(LifeIntent.Select("reflect"))
        vm.accept(LifeIntent.Source("m"))
        assertFalse(vm.state.value.canPreview)
        assertTrue(vm.state.value.form.ids.isEmpty())
    }

    /** 关闭面板必须同步撤销挂起请求与敏感输入。 */
    @Test fun closeReleasesDraftAndCancelsWork(): Unit = runTest(main) {
        var cancelled = false
        val vm = LifeModel { _, _ ->
            try { awaitCancellation() } finally { cancelled = true }
        }
        vm.accept(LifeIntent.Open("s", "chat", "只在内存中"))
        runCurrent()
        vm.accept(LifeIntent.Close)
        runCurrent()
        assertTrue(cancelled)
        assertEquals(LifePanel(), vm.state.value)
    }

    /** 旧会话在取消时收到的迟到响应不能污染下一次打开的面板。 */
    @Test fun canceledResponseCannotRevealPreviousDrafts(): Unit = runTest(main) {
        val delayed = CompletableDeferred<Unit>()
        val vm = LifeModel { session, _ ->
            if (session == "first") {
                withContext(NonCancellable) { delayed.await() }
                available.copy(drafts = listOf(LifeDraft("old", "review")))
            } else available
        }
        vm.accept(LifeIntent.Open("first", "review"))
        runCurrent()
        vm.accept(LifeIntent.Open("second", "chat"))
        runCurrent()
        delayed.complete(Unit)
        runCurrent()
        assertTrue(vm.state.value.remote.drafts.isEmpty())
        assertEquals("second", vm.state.value.session)
    }

    /** 机密和测试草稿不可共享，测试时仍可使用已开启的工具。 */
    @Test fun testingAndPrivateDraftsCannotBeShared(): Unit = runTest(main) {
        val drafts = listOf(LifeDraft("a", "receipt", owner = true), LifeDraft("b", "surprise", owner = true),
            LifeDraft("c", "chat", owner = false, shared = true), LifeDraft("d", "review", owner = true))
        val vm = LifeModel { session, command ->
            check(command == null)
            available.copy(drafts = drafts, testing = session == "test")
        }
        vm.accept(LifeIntent.Open("regular", "review"))
        runCurrent()
        listOf("a", "b", "c").forEach { id ->
            vm.accept(LifeIntent.View(id))
            assertFalse(vm.state.value.canShare)
        }
        vm.accept(LifeIntent.View("d"))
        assertTrue(vm.state.value.canShare)
        vm.accept(LifeIntent.Open("test", "review"))
        runCurrent()
        assertTrue(vm.state.value.canPreview)
        vm.accept(LifeIntent.View("d"))
        assertFalse(vm.state.value.canShare)
    }

    /** 收藏只作用于本人草稿，成功后详情不丢失，历史中收藏优先。 */
    @Test fun favoriteUpdatesOwnedDraftAndHistoryOrder(): Unit = runTest(main) {
        val first = LifeDraft("first", "date", owner = false, shared = true)
        val mine = LifeDraft("mine", "chat", owner = true)
        val vm = LifeModel { _, command ->
            if (command != null) assertEquals(LifeRequest("favorite", id = "mine", agree = true), command)
            available.copy(drafts = listOf(first, mine.copy(favorite = command?.agree == true)))
        }
        vm.accept(LifeIntent.Open("s", ""))
        runCurrent()
        vm.accept(LifeIntent.View("first"))
        vm.accept(LifeIntent.Favorite)
        assertFalse(vm.state.value.busy)
        vm.accept(LifeIntent.View("mine"))
        vm.accept(LifeIntent.Favorite)
        runCurrent()
        assertTrue(vm.state.value.draft?.favorite == true)
        assertEquals("mine", vm.state.value.remote.drafts.first().id)
    }
}
