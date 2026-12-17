package com.anki.loomi

import com.anki.loomi.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** 覆盖输入、预览、授权、重入及会话释放，全部使用虚拟调度器。 */
@OptIn(ExperimentalCoroutinesApi::class)
class LifeModelTest {
    private val main = StandardTestDispatcher()
    private val available = LifeState(
        enabled = true, autoChat = true,
        features = listOf("review", "chat", "date", "reflect", "memoir").map {
            LifeFeature(it, enabled = true)
        },
    )

    @Before fun start(): Unit = Dispatchers.setMain(main)

    @Test fun everyImageMustDecodeInTheCurrentPreview(): Unit = runTest(main) {
        var sent = 0
        val vm = LifeModel { _, request ->
            when (request?.action) {
                "preview" -> available.copy(preview = "摘要", token = "active", requestId = "images")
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
                "preview" -> available.copy(requestId = "id", preview = "摘要", token = "one-use")
                "confirm" -> available.copy(drafts = listOf(draft), tasks = listOf(
                    AiTask("id", "date", parts = listOf(AiPart(AiScope.Life, AiStatus.Done, resultId = draft.id)))))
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

    /** 只接受当前会话提供的聊天来源，解读仍需要一条已回答的问题。 */
    @Test fun invalidSourcesStayLocal(): Unit = runTest(main) {
        val vm = LifeModel { _, request ->
            check(request == null)
            available.copy(sources = listOf(LifeSource("m", "message")))
        }
        vm.accept(LifeIntent.Open("s", "chat", ids = listOf("unknown")))
        runCurrent()
        assertFalse(vm.state.value.canPreview)
        vm.accept(LifeIntent.Preview)
        assertFalse(vm.state.value.busy)
        vm.accept(LifeIntent.Open("s", "chat", ids = listOf("m")))
        runCurrent()
        assertTrue(vm.state.value.canPreview)
        vm.accept(LifeIntent.Select("reflect"))
        vm.accept(LifeIntent.Source("m"))
        assertFalse(vm.state.value.canPreview)
        assertTrue(vm.state.value.form.ids.isEmpty())
    }

    /** 相册预览与确认使用同一份脱敏图，旧服没有新协议时不发送素材。 */
    @Test fun safeAlbumPreviewAndLegacyBlock(): Unit = runTest(main) {
        var scans = 0
        val sent = mutableListOf<LifeRequest>()
        val remote = available.copy(sources = listOf(LifeSource("first", "photo"), LifeSource("second", "photo")))
        val vm = LifeModel(safePhoto = { scans++; "filtered-$it" }) { _, command ->
            if (command != null) sent.add(command)
            remote.copy(preview = "预览", token = "token", requestId = "request")
        }
        vm.accept(LifeIntent.Open("s", "memoir", ids = listOf("second", "first")))
        runCurrent()
        vm.accept(LifeIntent.Preview)
        runCurrent()
        assertFalse(vm.state.value.canConfirm)
        vm.accept(LifeIntent.ImageStatus("token", 0, true))
        vm.accept(LifeIntent.ImageStatus("token", 1, true))
        vm.accept(LifeIntent.Confirm)
        runCurrent()
        assertEquals(2, scans)
        assertEquals(listOf("preview", "confirm"), sent.map { it.action })
        assertTrue(sent.all { it.albumImages == listOf("filtered-second", "filtered-first") })
        assertFalse(LifePanel(form = LifeTool.Memoir.form(), remote = remote.copy(autoChat = false)).canPreview)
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

    /** 离线确认只提交一次，重连后按编号查询；相同功能的旧草稿不能误选。 */
    @Test fun reconnectPollsWithoutReplayingAndAcknowledgesExactDraft(): Unit = runTest(main) {
        val online = MutableStateFlow(false)
        val commands = mutableListOf<LifeRequest>()
        val old = LifeDraft("old", "date", owner = true)
        val result = old.copy(id = "new")
        val task = AiTask("q", "date", parts = listOf(AiPart(AiScope.Life, AiStatus.Done, resultId = result.id)))
        val vm = LifeModel(online) { _, cmd ->
            if (cmd != null) commands.add(cmd)
            when (cmd?.action) {
                null -> available
                "preview" -> available.copy(requestId = "q", token = "secret", preview = "预览")
                "confirm" -> throw RequestFailure(504, "响应超时")
                "status" -> available.copy(tasks = listOf(task), drafts = listOf(old, result))
                "ack" -> available
                else -> error("不应调用该操作")
            }
        }
        val observer = vm.watch()
        vm.accept(LifeIntent.Open("s", "date"))
        runCurrent()
        vm.accept(LifeIntent.Preview)
        runCurrent()
        vm.accept(LifeIntent.Confirm)
        runCurrent()
        assertTrue(vm.state.value.remote.tasks.single().pending)
        online.value = true
        runCurrent()
        assertEquals(result, vm.state.value.draft)
        assertEquals(listOf("preview", "confirm", "status", "ack"), commands.map { it.action })
        assertEquals(LifeRequest("status", requestId = "q"), commands[2])
        assertEquals(LifeRequest("ack", requestId = "q"), commands[3])
        assertTrue(vm.state.value.remote.tasks.isEmpty())
        observer.cancel()
    }

    /** 主动取消与关闭页面分开，取消按钮在确认等待期间也可用。 */
    @Test fun cancellationWhileConfirmingNeedsServerOutcome(): Unit = runTest(main) {
        val sent = mutableListOf<LifeRequest>()
        val task = AiTask("q", "date", parts = listOf(AiPart(AiScope.Life, AiStatus.Cancelled)))
        val vm = LifeModel { _, cmd ->
            if (cmd != null) sent.add(cmd)
            when (cmd?.action) {
                "preview" -> available.copy(requestId = "q", token = "t", preview = "预览")
                "confirm" -> awaitCancellation()
                "cancel" -> available.copy(tasks = listOf(task))
                else -> available
            }
        }
        vm.accept(LifeIntent.Open("s", "date"))
        runCurrent()
        vm.accept(LifeIntent.Preview)
        runCurrent()
        vm.accept(LifeIntent.Confirm)
        runCurrent()
        assertEquals("q", vm.state.value.confirming)
        vm.accept(LifeIntent.CancelTask("other"))
        vm.accept(LifeIntent.CancelTask("q"))
        runCurrent()
        assertEquals(LifeRequest("cancel", requestId = "q"), sent.last())
        assertEquals(task, vm.state.value.remote.tasks.single())
        vm.accept(LifeIntent.Acknowledge("q"))
        runCurrent()
        assertTrue(vm.state.value.remote.tasks.isEmpty())
        assertEquals(LifeRequest("ack", requestId = "q"), sent.last())
    }

    /** 新实例从服务端恢复，单个状态回执保留同页的其他失败。关页后停止轮询。 */
    @Test fun reopeningPollsWithBackoffAndPreservesFailures(): Unit = runTest(main) {
        val failed = AiTask("f", "date", parts = listOf(AiPart(AiScope.Life, AiStatus.Failed)))
        val pending = AiTask("p", "chat", parts = listOf(AiPart(AiScope.Life, AiStatus.Pending)))
        val times = mutableListOf<Long>()
        val vm = LifeModel { _, cmd ->
            if (cmd == null) available.copy(tasks = listOf(failed, pending))
            else {
                assertEquals(LifeRequest("status", requestId = "p"), cmd)
                times.add(currentTime)
                available.copy(tasks = listOf(pending))
            }
        }
        val observer = vm.watch()
        val first = currentTime
        vm.accept(LifeIntent.Open("s", ""))
        runCurrent()
        advanceTimeBy(7_100)
        assertEquals(listOf(1_000L, 3_000L, 7_000L), times.map { it - first })
        assertTrue(failed in vm.state.value.remote.tasks)
        vm.accept(LifeIntent.Close)
        advanceTimeBy(60_000)
        assertEquals(3, times.size)
        observer.cancel()
    }

    /** 明确拒绝优先展示原消息，不能继续轮询一个未创建的请求。 */
    @Test fun confirmRejectionPreservesReason(): Unit = runTest(main) {
        val vm = LifeModel { _, cmd ->
            when (cmd?.action) {
                "preview" -> available.copy(requestId = "q", token = "t", preview = "摘要")
                "confirm" -> available.copy(message = "素材已发生变化")
                else -> available
            }
        }
        vm.accept(LifeIntent.Open("s", "date"))
        runCurrent()
        vm.accept(LifeIntent.Preview)
        runCurrent()
        vm.accept(LifeIntent.Confirm)
        runCurrent()
        assertTrue(vm.state.value.error.isEmpty())
        assertEquals("素材已发生变化", vm.state.value.remote.message)
        assertTrue(vm.state.value.remote.tasks.isEmpty())
    }

    /** 多个已完成任务中，仅对当前实际打开的草稿确认已读。 */
    @Test fun acknowledgesOnlyVisibleRecoveredResults(): Unit = runTest(main) {
        val acknowledged = mutableListOf<String>()
        val drafts = listOf("a", "b").map { LifeDraft(it, "date", owner = true) }
        val tasks = drafts.map { AiTask("q" + it.id, "date",
            parts = listOf(AiPart(AiScope.Life, AiStatus.Done, resultId = it.id))) }
        val vm = LifeModel { _, cmd ->
            if (cmd != null) {
                assertEquals("ack", cmd.action)
                acknowledged.add(cmd.requestId)
            }
            available.copy(tasks = tasks, drafts = drafts)
        }
        val observer = vm.watch()
        vm.accept(LifeIntent.Open("s", ""))
        runCurrent()
        assertEquals("a", vm.state.value.selected)
        assertEquals(listOf("qa"), acknowledged)
        assertEquals("qb", vm.state.value.remote.tasks.single().requestId)
        vm.accept(LifeIntent.View("b"))
        runCurrent()
        assertEquals(listOf("qa", "qb"), acknowledged)
        observer.cancel()
    }

    /** 两次添加、超限失败、移除、再次选择和会话关闭均不能打乱已选页。 */
    @Test fun receiptBatchPreservesPagesAndRejectsOverflow(): Unit = runTest(main) {
        val vm = LifeModel { _, _ -> available }
        vm.accept(LifeIntent.Open("s", "receipt"))
        runCurrent()
        val payment = ScannedPayment(1800, "支出", merchant = "大米先生")
        fun add(name: String, n: Int) {
            vm.accept(LifeIntent.Scan { listOf(ReceiptScan(name, List(n) { payment })) })
            runCurrent()
        }
        add("a", 10)
        add("b", 10)
        add("c", 1)
        assertTrue(vm.state.value.error.contains("分批"))
        assertEquals(listOf("a", "b"), vm.state.value.form.images)
        vm.accept(LifeIntent.Remove(0))
        add("c", 1)
        assertEquals(listOf("b", "c"), vm.state.value.form.images)
        assertEquals(11, vm.state.value.scans.sumOf { it.payments.size })
        vm.accept(LifeIntent.Close)
        assertTrue(vm.state.value.scans.isEmpty())
    }

    /** 仅发送重绘摘要，异步返回的同号草稿才使用本地商户。 */
    @Test fun reviewedReceiptKeepsBothPayments(): Unit = runTest(main) {
        val panel = available.copy(features = listOf(LifeFeature("receipt", enabled = true)))
        val draft = LifeDraft("draft", "receipt", owner = true, createdAt = 1797000000,
            items = listOf(LifeItem(cents = 1800, category = "餐饮")))
        val done = AiTask("scan", "receipt", parts = listOf(AiPart(AiScope.Life, AiStatus.Done, resultId = draft.id)))
        val vm = LifeModel { _, request ->
            when (request?.action) {
                "preview" -> {
                    assertEquals(listOf("clean"), request.images)
                    assertTrue(request.text.isEmpty())
                    panel.copy(preview = "摘要", token = "token", requestId = "scan")
                }
                "confirm" -> panel.copy(tasks = listOf(done), drafts = listOf(draft))
                else -> panel
            }
        }
        vm.accept(LifeIntent.Open("s", "receipt"))
        runCurrent()
        val payment = ScannedPayment(1800, "支出", merchant = "大米先生")
        vm.accept(LifeIntent.Scan { listOf(ReceiptScan("clean", listOf(payment, payment.copy(merchant = "书店")))) })
        runCurrent()
        vm.accept(LifeIntent.Preview)
        runCurrent()
        vm.accept(LifeIntent.ImageStatus("token", 0, true))
        vm.accept(LifeIntent.Confirm)
        runCurrent()
        val state = vm.state.value
        val rows = draft.receiptRows(state.reviewScans.getValue(draft.id))
        assertEquals(listOf("大米先生", "书店"), rows.map { it.note })
        assertTrue(state.scans.isEmpty())
    }
}
