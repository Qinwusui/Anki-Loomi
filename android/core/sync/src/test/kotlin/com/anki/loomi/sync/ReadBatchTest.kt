package com.anki.loomi.sync

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

/** 用虚拟时钟检查请求时序，不连接真实聊天。 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReadBatchTest {
    @Test fun oneScreenAndRepeatedExposure() = runTest {
        val queue = ReadBatch(Progress()) { currentTime }
        val requests = mutableListOf<Long>()
        backgroundScope.launch { queue.run { requests.add(it) } }
        queue.connection(true)
        (1L..1000L).forEach(queue::observe)
        advanceTimeBy(499)
        assertTrue(requests.isEmpty())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(1000L), requests)
        queue.observe(999)
        queue.observe(1000)
        queue.flush()
        advanceTimeBy(3000)
        assertEquals(1, requests.size)
    }

    @Test fun longBubblesWaitForScrollStopOrDeadline() = runTest {
        val queue = ReadBatch(Progress()) { currentTime }
        val requests = mutableListOf<Long>()
        backgroundScope.launch { queue.run { requests.add(it) } }
        queue.connection(true)
        queue.scroll(true)
        queue.observe(1)
        advanceTimeBy(900)
        queue.observe(2)
        advanceTimeBy(900)
        assertTrue(requests.isEmpty())
        advanceTimeBy(200)
        runCurrent()
        assertEquals(listOf(2L), requests)
        queue.observe(3)
        advanceTimeBy(750)
        queue.scroll(false)
        advanceTimeBy(499)
        assertEquals(1, requests.size)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(2L, 3L), requests)
    }

    @Test fun retryUsesLatestProgressWithoutStartingAnotherRequest() = runTest {
        val queue = ReadBatch(Progress()) { currentTime }
        val requests = mutableListOf<Long>()
        backgroundScope.launch {
            queue.run(onFailure = {}) { seq ->
                requests.add(seq)
                if (requests.size == 1) error("offline")
            }
        }
        queue.connection(true)
        queue.observe(1)
        queue.flush()
        runCurrent()
        queue.observe(2)
        advanceTimeBy(999)
        assertEquals(listOf(1L), requests)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(1L, 2L), requests)
    }

    @Test fun uninterruptedScrollingHasBoundedTraffic() = runTest {
        val queue = ReadBatch(Progress()) { currentTime }
        val requests = mutableListOf<Pair<Long, Long>>()
        backgroundScope.launch { queue.run { requests.add(currentTime to it) } }
        queue.connection(true)
        queue.scroll(true)
        repeat(1000) { queue.observe(it + 1L); advanceTimeBy(30) }
        queue.scroll(false)
        advanceTimeBy(600)
        assertTrue(requests.size in 15..16)
        assertTrue(requests.dropLast(1).zipWithNext().all { (a, b) -> b.first - a.first >= 2000 })
        assertEquals(1000L, queue.current.accepted)
    }

    @Test fun slowResponseCannotClearNewerReading() = runTest {
        val queue = ReadBatch(Progress()) { currentTime }
        val requests = mutableListOf<Long>()
        val wait = CompletableDeferred<Unit>()
        backgroundScope.launch { queue.run { requests.add(it); wait.await() } }
        queue.connection(true)
        queue.observe(150)
        queue.flush()
        runCurrent()
        queue.observe(165)
        queue.observe(180)
        advanceTimeBy(3000)
        assertEquals(listOf(150L), requests)
        wait.complete(Unit)
        runCurrent()
        assertEquals(listOf(150L, 180L), requests)
        queue.confirm(120, true)
        assertEquals(180L, queue.current.accepted)
    }

    @Test fun offlineRestoreSendsOnlyTheHighestSequence() = runTest {
        val old = ReadBatch(Progress()) { currentTime }
        (1L..1000L).forEach(old::observe)
        val restored = ReadBatch(old.current) { currentTime }
        val requests = mutableListOf<Long>()
        backgroundScope.launch { restored.run { requests.add(it) } }
        advanceTimeBy(3000)
        assertTrue(requests.isEmpty())
        restored.connection(true)
        runCurrent()
        assertEquals(listOf(1000L), requests)
        restored.connection(false)
        restored.connection(true)
        runCurrent()
        assertEquals(1, requests.size)
    }

    @Test fun multiDeviceWatermarksAndGapsDoNotInflateUnreadCount() {
        val rows = (1L..1500L).filter { it % 3L != 0L }
        var p = Progress().confirm(300, true).confirm(1499, false)
        assertEquals(800, p.summary("a/pair", rows).count)
        assertEquals(301L, p.summary("a/pair", rows).first)
        p = p.confirm(1300, true).confirm(12, true)
        assertEquals(1301L, p.summary("a/pair", rows).first)
        assertEquals(1499L, p.partner)
        assertEquals(0, p.confirm(1500, true).summary("a/pair", rows).count)
    }
}
