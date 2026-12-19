package com.anki.loomi.sync

import com.anki.loomi.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

/** 使用虚拟时间控制准备和上传的交界点，测试不接触设备、文件或真实账号。 */
@OptIn(ExperimentalCoroutinesApi::class)
class MediaTransfersTest {
    /** 白板仅交接最终 PNG，无原笔画、文本和磁盘路径。 */
    @Test fun boardPngHandoff(): Unit = runTest {
        val store = Store()
        val (queue) = boot(store)
        queue.chatActive(true)
        runCurrent()
        val bytes = java.util.Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=")
        try { queue.enqueueBoard(sender, "old", bytes); fail() } catch (_: RequestFailure) { }
        assertTrue(store.staged.isEmpty())
        val id = queue.enqueueBoard(sender, "session", bytes)
        runCurrent()
        val job = store.read(sender.key).jobs.single()
        assertEquals("image/png", job.parts.single().pick.mime)
        assertTrue(job.generatedImage)
        assertEquals("", job.message.contentMd)
        assertArrayEquals(bytes, store.staged[id])
        queue.cancel(id)
        runCurrent()
        assertTrue(store.staged.isEmpty())
    }

    private val sender = Membership("me", Couple(id = "pair", status = "active"))

    /** 按新客户端的选择顺序构造气泡，模拟真实 UUID 幂等标识。 */
    private fun task(index: Int, count: Int = 1): MediaTransfer {
        val tokens = List(count) { "[图片${it + 1}]" }
        val msg = if (count == 1) Outgoing(messageKey(), "file") else
            Outgoing(messageKey(), "quote", tokens.joinToString(" ") + " [图片9]", quoteMsgId = "quoted")
        return MediaTransfer(sender.key, msg, tokens.map {
            MediaPart(MediaPick("content://provider/$index/$it", "photo.jpg", "image/jpeg",
                if (count == 1) "file" else "image", token = if (count == 1) "" else it))
        }, index.toLong())
    }

    /** 内存后端保留序列化快照，重建队列时不共享任务对象。 */
    private inner class Store : TransferStore {
        override val member = MutableStateFlow(sender)
        override val sessions = MutableStateFlow<Session?>(Session(User(sender.uid), "session", "", "", 0))
        override val receipts = MutableSharedFlow<Message>()
        val committed = mutableSetOf<String>()
        val markers = mutableMapOf<String, ResumeMarker>()
        var failWrites = false
        var holdWrites: CompletableDeferred<Unit>? = null
        var holdSend: CompletableDeferred<Unit>? = null
        val snapshots = mutableMapOf<String, String>()
        val prepared = mutableListOf<String>()
        val attempts = mutableListOf<Pair<String, Int>>()
        val sent = mutableListOf<Pair<Outgoing, List<String>>>()
        val cancelled = mutableListOf<String>()
        val released = mutableListOf<String>()
        var active = 0
        var peak = 0
        var failPart: Int? = null
        var failPrepare: String? = null
        var failSend = false
        var failCancel = false
        val block = CompletableDeferred<Unit>()

        override suspend fun delivered(member: Membership, id: String): Boolean = id in committed

        override fun marker(job: MediaTransfer): ResumeMarker = markers[job.id] ?: ResumeMarker.Failed

        override fun mark(job: MediaTransfer, state: ResumeMarker): Unit {
            markers[job.id] = state
        }

        override suspend fun read(owner: String): TransferLedger = decodeLedger(snapshots[owner])

        override suspend fun write(owner: String, ledger: TransferLedger, gif: GifChange?): Unit {
            holdWrites?.await()
            if (failWrites) throw IOException()
            when (gif) {
                is GifChange.Save -> staged[gif.id] = gif.bytes
                is GifChange.Remove -> staged.remove(gif.id)
                null -> Unit
            }
            snapshots[owner] = ledger.encode()
        }

        val staged = mutableMapOf<String, ByteArray>()
        override suspend fun retain(jobs: List<MediaTransfer>): Unit = Unit

        override suspend fun prepare(job: MediaTransfer, index: Int): PreparedMedia {
            prepared.add(job.id)
            if (job.id == failPrepare) throw MediaPreparationException("附件过大")
            val pick = job.parts[index].pick
            if (job.generatedImage) return PreparedMedia(pick.uri, "", pick.name, pick.mime, pick.kind, pick.sizeBytes)
            return PreparedMedia("source-$index", "thumb-$index", pick.name, pick.mime, pick.kind, 100)
        }

        override suspend fun upload(identity: MediaSession, id: String, index: Int, part: PreparedMedia,
            progress: (Int) -> Unit): ChatAttachment {
            attempts.add(id to index)
            active++
            peak = maxOf(peak, active)
            try {
                progress(40)
                block.await()
                if (index == failPart) throw IOException("private detail")
                return ChatAttachment("id$index", "preview$index", part.kind, part.name, part.mime, part.sizeBytes)
            } finally {
                active--
            }
        }

        override suspend fun send(identity: MediaSession, job: MediaTransfer, outgoing: Outgoing, ids: List<String>): Unit {
            holdSend?.await()
            if (failSend) throw RequestFailure(503, "服务暂不可用")
            sent.add(outgoing to ids)
        }

        override suspend fun release(job: MediaTransfer, remaining: List<MediaTransfer>): Unit {
            released.add(job.id)
        }

        override suspend fun cancel(identity: MediaSession, id: String): Unit {
            cancelled.add(id)
            if (failCancel) throw RequestFailure(503, "服务暂不可用")
        }
    }

    /** 应用作用域和页面收集器分开，允许单独模拟进程退出。 */
    private fun TestScope.boot(store: Store): Pair<MediaTransfers, Job> {
        val queue = MediaTransfers(store, StandardTestDispatcher(testScheduler), backgroundScope)
        backgroundScope.launch { queue.tasks.collect() }
        return queue to backgroundScope.launch { queue.run() }
    }

    /** 待发 GIF 的旧文件描述绝不能回退到普通文件上传。 */
    @Test fun generatedGifCannotResumeFromPlainFile(): Unit = runTest {
        val store = Store()
        val row = task(1)
        val pick = MediaPick("gif:${row.id}", "动图.gif", "image/gif", "image", 34)
        val legacy = PreparedMedia("/old/source.bin", name = pick.name, kind = pick.kind, mime = pick.mime, sizeBytes = 34)
        val job = row.copy(parts = listOf(MediaPart(pick, legacy)))
        store.snapshots[sender.key] = TransferLedger(listOf(job)).encode()
        store.mark(job, ResumeMarker.Allowed)
        val (queue) = boot(store)
        runCurrent()
        assertTrue(store.attempts.isEmpty())
        assertEquals(TransferPhase.Failed, queue.tasks.value.single().phase)
    }

    /** 仅原会话能移交成品，落盘失败和取消都不会触碰同一配对中的其他消息。 */
    @Test fun gifHandoffChecksSessionAndCleansOnlyItsSource(): Unit = runTest {
        val store = Store()
        val (queue) = boot(store)
        queue.chatActive(true)
        val original = task(1)
        queue.enqueue(sender, listOf(original))
        runCurrent()
        val bytes = "GIF89a + test data;".encodeToByteArray()
        try {
            queue.enqueueGif(sender, "previous", bytes, false)
            fail("stale session")
        } catch (_: RequestFailure) { }
        assertTrue(store.staged.isEmpty())
        store.failWrites = true
        try {
            queue.enqueueGif(sender, "session", bytes, false)
            fail("disk full")
        } catch (_: RequestFailure) { }
        assertTrue(store.staged.isEmpty())
        store.failWrites = false
        val id = queue.enqueueGif(sender, "session", bytes, false)
        runCurrent()
        val task = store.read(sender.key).jobs.single { it.id == id }
        assertEquals("image/gif", task.parts.single().pick.mime)
        assertEquals(bytes.size.toLong(), task.parts.single().pick.sizeBytes)
        assertEquals("", task.message.contentMd)
        assertArrayEquals(bytes, store.staged[id])
        queue.cancel(id)
        runCurrent()
        assertTrue(store.staged.isEmpty())
        assertEquals(listOf(original.id), store.read(sender.key).jobs.map { it.id })
        assertTrue(store.sent.isEmpty())
    }

    /** 全部气泡先可见，真实预览已经落盘时仍未开始上传，任何时刻最多两条。 */
    @Test fun batchPreviewPrecedesBoundedUploadsAndDuplicatesAreIgnored(): Unit = runTest {
        val store = Store()
        val (queue) = boot(store)
        val jobs = List(9) { task(it) }
        queue.chatActive(true)
        queue.enqueue(sender, jobs.reversed())
        queue.enqueue(sender, jobs)
        runCurrent()
        assertEquals(jobs.map { it.id }, queue.tasks.value.map { it.id })
        assertTrue(queue.tasks.value.all { it.parts.single().prepared?.thumbPath == "thumb-0" })
        assertEquals(queue.tasks.value, store.read(sender.key).jobs)
        assertTrue(store.attempts.isEmpty())
        jobs.forEach { queue.previewPresented(it.id) }
        advanceTimeBy(200)
        assertEquals(2, store.active)
        assertEquals(2, queue.tasks.value.count { it.progress == 40 && it.phase == TransferPhase.Uploading })
        store.block.complete(Unit)
        runCurrent()
        assertEquals(2, store.peak)
        assertEquals(9, store.sent.size)
        assertTrue(store.sent.all { it.first.msgType == "file" && it.first.mediaId == "id0" })
        assertTrue(queue.tasks.value.isEmpty())
        assertTrue(store.read(sender.key).jobs.isEmpty())
    }

    /** 可见预览没有确认时不得抢跑，离开立即继续，离屏气泡无需等用户滚动。 */
    @Test fun previewGateFollowsPresentationLifecycleAndOffscreenTimeout(): Unit = runTest {
        val store = Store()
        val (queue) = boot(store)
        val jobs = List(3) { task(it) }
        queue.chatActive(true)
        queue.enqueue(sender, jobs)
        queue.previewPresented(jobs[0].id)
        advanceTimeBy(1000)
        assertTrue(store.attempts.isEmpty())
        queue.previewPresented(jobs[0].id)
        runCurrent()
        assertEquals(listOf(jobs[0].id to 0), store.attempts)
        advanceTimeBy(600)
        assertEquals(2, store.active)
        store.block.complete(Unit)
        runCurrent()
        assertEquals(3, store.sent.size)
        queue.enqueue(sender, listOf(task(4)))
        runCurrent()
        assertEquals(3, store.sent.size)
        queue.chatActive(false)
        runCurrent()
        assertEquals(4, store.sent.size)
    }

    /** 草稿清空的依据必须是快照写入完成。写入失败或会话中断时拒绝交接。 */
    @Test fun durableHandoffRequiresCommittedSnapshotAndOriginalSession(): Unit = runTest {
        val store = Store()
        val (queue) = boot(store)
        runCurrent()
        val jobs = listOf(task(1, 2))
        store.holdWrites = CompletableDeferred()
        val accepted = async { queue.enqueueDurably(sender, jobs) }
        runCurrent()
        assertFalse(accepted.isCompleted)
        store.holdWrites!!.complete(Unit)
        accepted.await()
        assertEquals(jobs.single().id, store.read(sender.key).jobs.single().id)
        store.failWrites = true
        val failed = task(2, 2)
        try {
            queue.enqueueDurably(sender, listOf(failed))
            fail("写入失败不可清空草稿")
        } catch (_: RequestFailure) {
            assertTrue(queue.tasks.value.none { it.id == failed.id })
        }
        store.holdWrites = CompletableDeferred()
        val interrupted = async {
            try {
                queue.enqueueDurably(sender, listOf(task(3, 2)))
                true
            } catch (_: RequestFailure) {
                false
            }
        }
        runCurrent()
        store.sessions.value = null
        assertFalse(interrupted.await())
    }

    /** Room 仍保留旧的上传中快照时，独立许可必须防止失败和已取消项目在重启后重发。 */
    @Test fun staleSnapshotCannotRestartCancelledOrFailedJobs(): Unit = runTest {
        val store = Store()
        val (queue, running) = boot(store)
        val jobs = List(2) { task(it) }
        queue.enqueue(sender, jobs)
        runCurrent()
        store.failWrites = true
        queue.cancel(jobs[0].id)
        store.failPart = 0
        store.block.complete(Unit)
        runCurrent()
        assertEquals(ResumeMarker.Cancelled, store.marker(jobs[0]))
        assertEquals(ResumeMarker.Failed, store.marker(jobs[1]))
        running.cancelAndJoin()
        store.failWrites = false
        store.failPart = null
        val (restored) = boot(store)
        advanceTimeBy(500)
        assertEquals(TransferPhase.Failed, restored.tasks.value.single().phase)
        assertEquals(jobs[1].id, restored.tasks.value.single().id)
        assertEquals(listOf(jobs[0].id), store.cancelled)
        assertEquals(2, store.attempts.size)
        assertTrue(store.sent.isEmpty())
    }

    /** 已入库消息抵消 HTTP 回执丢失；重启时先对账，正在提交的缓存和提醒不得被取消。 */
    @Test fun receiptsResolveFailuresAndDoNotInterruptActiveCommit(): Unit = runTest {
        val store = Store()
        val (queue, running) = boot(store)
        val jobs = List(4) { task(it) }
        store.block.complete(Unit)
        store.holdSend = CompletableDeferred()
        fun receipt(job: MediaTransfer): Message =
            Message(senderId = sender.uid, coupleId = sender.pair.id, clientMsgId = job.id)
        queue.enqueue(sender, jobs.take(1))
        runCurrent()
        store.receipts.emit(receipt(jobs[0]))
        runCurrent()
        assertEquals(TransferPhase.Sending, queue.tasks.value.single().phase)
        store.holdSend!!.complete(Unit)
        runCurrent()
        assertEquals(jobs[0].id, store.sent.single().first.clientMsgId)
        store.failSend = true
        store.committed.add(jobs[1].id)
        queue.enqueue(sender, jobs.drop(1))
        runCurrent()
        assertEquals(2, queue.tasks.value.size)
        store.receipts.emit(receipt(jobs[2]))
        runCurrent()
        assertEquals(jobs[3].id, queue.tasks.value.single().id)
        running.cancelAndJoin()
        store.committed.add(jobs[3].id)
        val (restored) = boot(store)
        runCurrent()
        assertTrue(restored.tasks.value.isEmpty())
        assertEquals(4, store.attempts.size)
        assertEquals(jobs.map { it.id }.toSet(), store.released.toSet())
    }

    /** 失败后重启和重新联网均不重发。显式重试沿用已上传部分，并只替换实际的图片占位。 */
    @Test fun failedInlineRetrySurvivesRestartAndSkipsUploadedParts(): Unit = runTest {
        val store = Store()
        store.failPart = 1
        store.block.complete(Unit)
        val (queue, running) = boot(store)
        val job = task(0, 2)
        queue.enqueue(sender, listOf(job))
        advanceTimeBy(500)
        val failed = queue.tasks.value.single()
        assertEquals(TransferPhase.Failed, failed.phase)
        assertFalse(failed.error.contains("private"))
        assertEquals("id0", failed.parts.first().uploaded!!.mediaId)
        assertTrue(store.sent.isEmpty())
        running.cancelAndJoin()
        store.failPart = null
        val (restored) = boot(store)
        advanceTimeBy(60_000)
        assertEquals(failed, restored.tasks.value.single())
        assertEquals(2, store.attempts.size)
        restored.retry(job.id)
        restored.retry(job.id)
        advanceTimeBy(500)
        assertEquals(listOf(0, 1, 1), store.attempts.map { it.second })
        assertEquals(2, store.prepared.size)
        val (sent, ids) = store.sent.single()
        assertEquals(job.id, sent.clientMsgId)
        assertEquals("quoted", sent.quoteMsgId)
        assertEquals("![照片](loomi://media/id0) ![照片](loomi://media/id1) [图片9]", sent.contentMd)
        assertEquals(listOf("id0", "id1"), ids)
    }

    /** 准备失败不能阻塞同批其他附件；昵称变化、刷新令牌也不能重启当前传输。 */
    @Test fun preparationFailureIsLocalAndProfileChangesDoNotRestartUploads(): Unit = runTest {
        val store = Store()
        val jobs = List(2) { task(it) }
        store.failPrepare = jobs[0].id
        val (queue) = boot(store)
        queue.enqueue(sender, jobs)
        advanceTimeBy(500)
        assertEquals(1, store.active)
        store.member.value = sender.copy(pair = sender.pair.copy(partnerNickname = "new"))
        store.sessions.value = store.sessions.value?.copy(expiresAt = 1000)
        advanceTimeBy(500)
        store.block.complete(Unit)
        runCurrent()
        assertEquals(listOf(jobs[1].id to 0), store.attempts)
        assertEquals(jobs[1].id, store.sent.single().first.clientMsgId)
        assertEquals("附件过大", queue.tasks.value.single().error)
        assertEquals(TransferPhase.Failed, store.read(sender.key).jobs.single().phase)
    }

    /** 中断的任务恢复后复用同一消息标识；失败的提交只手动重试提交。 */
    @Test fun interruptedTransferResumesAndFailedSendDoesNotReupload(): Unit = runTest {
        val store = Store()
        val job = task(0)
        val (queue, running) = boot(store)
        queue.enqueue(sender, listOf(job))
        advanceTimeBy(500)
        assertEquals(1, store.active)
        running.cancelAndJoin()
        assertEquals(0, store.active)
        store.block.complete(Unit)
        store.failSend = true
        val (restored) = boot(store)
        advanceTimeBy(500)
        assertEquals(TransferPhase.Failed, restored.tasks.value.single().phase)
        assertEquals(listOf(job.id, job.id), store.attempts.map { it.first })
        store.failSend = false
        restored.retry(job.id)
        advanceTimeBy(500)
        assertEquals(2, store.attempts.size)
        assertEquals(job.id, store.sent.single().first.clientMsgId)
        assertEquals(listOf(job.id), store.released)
    }

    /** 取消同时停止在途请求、删除持久化记录并清理服务端分片，身份变化不得串用旧任务。 */
    @Test fun cancelAndAccountChangesStopPendingRequests(): Unit = runTest {
        val store = Store()
        val (queue) = boot(store)
        val jobs = List(2) { task(it) }
        queue.enqueue(sender, jobs)
        advanceTimeBy(500)
        queue.cancel(jobs[0].id)
        runCurrent()
        assertEquals(1, store.active)
        assertEquals(listOf(jobs[0].id), store.cancelled)
        assertEquals(listOf(jobs[0].id), store.released)
        assertEquals(jobs[1].id, store.read(sender.key).jobs.single().id)
        store.sessions.value = null
        runCurrent()
        assertEquals(0, store.active)
        assertTrue(queue.tasks.value.isEmpty())
        store.member.value = Membership("another", sender.pair)
        store.sessions.value = Session(User("another"), "second", "", "", 0)
        store.block.complete(Unit)
        advanceTimeBy(500)
        assertTrue(queue.tasks.value.isEmpty())
        assertTrue(store.sent.isEmpty())
        assertTrue(store.read("another/pair").jobs.isEmpty())
    }

    /** 离线取消只保留待清理的 ID。其他配对不得接手，回到原配对也绝不重新上传。 */
    @Test fun offlineCancelOnlyResumesCleanupForOriginalPair(): Unit = runTest {
        val store = Store()
        val (queue, running) = boot(store)
        val job = task(0)
        queue.enqueue(sender, listOf(job))
        advanceTimeBy(500)
        store.failCancel = true
        queue.cancel(job.id)
        runCurrent()
        val ledger = store.read(sender.key)
        assertEquals(setOf(job.id), ledger.pendingCancels)
        assertTrue(ledger.jobs.isEmpty())
        running.cancelAndJoin()
        store.failCancel = false
        store.member.value = Membership(sender.uid, Couple(id = "other", status = "active"))
        boot(store)
        advanceTimeBy(500)
        assertEquals(listOf(job.id), store.cancelled)
        store.member.value = sender
        advanceTimeBy(500)
        assertEquals(listOf(job.id, job.id), store.cancelled)
        assertTrue(store.read(sender.key).pendingCancels.isEmpty())
        assertEquals(1, store.attempts.size)
        assertTrue(store.sent.isEmpty())
    }
}
