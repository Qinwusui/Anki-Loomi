package com.anki.loomi

import com.anki.loomi.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

/** Drive the real event reducer with a virtual clock and in-memory transport boundaries. */
@OptIn(ExperimentalCoroutinesApi::class)
class MemoryControllerTest {
    private val item = MemorySuggestion("source", 12, MemoryValue(MemoryKind.Preference, "我喜欢蓝色"))
    private val member = Membership("u", Couple("p", status = "active"))
    private val page = MemoryPage("p", "u", listOf(item), emptyList())
    private var book = MemoryBook()
    private var exported = ""
    private val requests = mutableListOf<MemoryRequest>()
    private var failure = 0
    private var time = 100L
    private val recalled = mutableSetOf<String>()
    private val invitation = SharedMemory("proposal", false, false, item.value)
    private var remote = page
    private var waitFor: MemoryAction? = null
    private val release = CompletableDeferred<Unit>()

    private fun TestScope.controller(): MemoryController = MemoryController(
        backgroundScope, member, "s", { _, _, change ->
            if (change != null) book = change(book)
            book
        }, { _, _, q ->
            requests.add(q)
            if (failure != 0) throw RequestFailure(failure, "")
            if (q.action == waitFor) withContext(NonCancellable) { release.await() }
            if (q.action == MemoryAction.Propose)
                page.copy(shared = listOf(SharedMemory(q.id, true, false, requireNotNull(q.value))))
            else remote
        }, { exported = it }, { time }, { recalled.toSet() },
    ).also { it.connection(true) }

    @Test fun sourceAndSeparateConfirmations(): Unit = runTest {
        val c = controller()
        fun tap(i: MemoryIntent) { c.accept(i); runCurrent() }
        tap(MemoryIntent.Refresh)
        assertTrue(book.rows.isEmpty())
        tap(MemoryIntent.Review(item))
        assertTrue(book.rows.isEmpty())
        tap(MemoryIntent.Save)
        val row = book.rows.single()
        assertEquals(item.id, row.source)
        assertTrue(c.state.value.suggestions.isEmpty())
        assertEquals(listOf(MemoryAction.List, MemoryAction.Verify), requests.map { it.action })
        tap(MemoryIntent.Preview(row, MemoryDestination.Couple))
        assertFalse(requests.any { it.action == MemoryAction.Propose })
        tap(MemoryIntent.Confirm)
        assertEquals(item.value, requests.last().value)
        assertNotEquals(item.id, requests.last().id)
        assertTrue(exported.isEmpty())
        tap(MemoryIntent.Preview(row, MemoryDestination.External))
        assertTrue(exported.isEmpty())
        tap(MemoryIntent.Confirm)
        assertEquals(item.value.text, exported)
        tap(MemoryIntent.Toggle(row))
        tap(MemoryIntent.Preview(book.rows.single(), MemoryDestination.Couple))
        tap(MemoryIntent.Confirm)
        assertEquals(1, requests.count { it.action == MemoryAction.Propose })
    }

    @Test fun withdrawnSourceAndOfflineFallback(): Unit = runTest {
        val c = controller()
        fun tap(i: MemoryIntent) { c.accept(i); runCurrent() }
        tap(MemoryIntent.Refresh)
        tap(MemoryIntent.Review(item))
        failure = 409
        tap(MemoryIntent.Save)
        assertTrue(book.rows.isEmpty())
        assertTrue(c.state.value.suggestions.isEmpty())
        assertNull(c.state.value.editor)
        failure = 404
        tap(MemoryIntent.Refresh)
        tap(MemoryIntent.Add)
        tap(MemoryIntent.Kind(MemoryKind.Health))
        tap(MemoryIntent.Text("手动记录"))
        tap(MemoryIntent.Expiry("2026-02-30"))
        tap(MemoryIntent.Save)
        assertTrue(book.rows.isEmpty())
        assertEquals("手动记录", c.state.value.editor?.text)
        tap(MemoryIntent.Expiry("2027-01-01"))
        tap(MemoryIntent.Save)
        val row = book.rows.single()
        assertEquals(MemoryKind.Health, row.value.kind)
        assertEquals("", row.source)
        tap(MemoryIntent.Preview(row, MemoryDestination.External))
        time = row.value.until
        tap(MemoryIntent.Confirm)
        assertEquals("", exported)
        assertFalse(requests.any { it.value != null })
    }

    @Test fun sourceDisappearsBetweenPreviewAndShare(): Unit = runTest {
        val c = controller()
        fun tap(i: MemoryIntent) { c.accept(i); runCurrent() }
        tap(MemoryIntent.Refresh)
        tap(MemoryIntent.Review(item))
        tap(MemoryIntent.Save)
        tap(MemoryIntent.Preview(book.rows.single(), MemoryDestination.Couple))
        failure = 409
        tap(MemoryIntent.Confirm)
        assertTrue(book.rows.isEmpty())
        assertNull(c.state.value.preview)
        assertFalse(requests.any { it.value != null })
        assertEquals("", exported)
    }

    @Test fun recalledWhileOpenAndStaleSave(): Unit = runTest {
        val c = controller()
        c.accept(MemoryIntent.Refresh)
        runCurrent()
        c.accept(MemoryIntent.Review(item))
        c.recalled(item.id)
        c.accept(MemoryIntent.Save)
        runCurrent()
        assertTrue(book.rows.isEmpty())
        assertNull(c.state.value.editor)
        assertTrue(c.state.value.suggestions.isEmpty())
    }

    @Test fun backgroundRecallDropsEditorPreviewAndStaleCandidates(): Unit = runTest {
        val c = controller()
        runCurrent()
        c.accept(MemoryIntent.Review(item))
        c.stop()
        assertFalse(c.state.value.ready)
        assertNull(c.state.value.editor)
        recalled.add(item.id)
        c.connection(true)
        runCurrent()
        assertNull(c.state.value.editor)
        assertTrue(c.state.value.suggestions.isEmpty())

        val row = PersonalMemory("a", item.value, "other", 13)
        book = book.save(row, null)
        c.accept(MemoryIntent.Refresh)
        runCurrent()
        c.accept(MemoryIntent.Preview(row, MemoryDestination.External))
        assertNotNull(c.state.value.preview)
        c.stop()
        assertFalse(c.state.value.ready)
        assertNull(c.state.value.preview)
        book = book.recall("other")
        c.connection(true)
        runCurrent()
        assertNull(c.state.value.preview)
        assertTrue(c.state.value.book.rows.isEmpty())
        c.accept(MemoryIntent.Confirm)
        runCurrent()
        assertTrue(exported.isEmpty())
    }

    @Test fun restoredEditorRequiresCurrentSourceAndPreservesValidEdits(): Unit = runTest {
        val c = controller()
        runCurrent()
        c.accept(MemoryIntent.Review(item))
        c.accept(MemoryIntent.Text("未保存修改"))
        c.stop()
        c.connection(true)
        assertNull(c.state.value.editor)
        runCurrent()
        assertEquals("未保存修改", c.state.value.editor?.text)
        c.stop()
        remote = page.copy(suggestions = emptyList())
        c.connection(true)
        runCurrent()
        assertNull(c.state.value.editor)
    }

    @Test fun restoringCandidateCannotReplaceNewPreviewOrChangedStoredRow(): Unit = runTest {
        val row = PersonalMemory("a", MemoryValue(MemoryKind.Date, "5月20日"), "other", 15)
        book = book.save(row, null)
        val c = controller()
        runCurrent()
        c.accept(MemoryIntent.Edit(row))
        c.stop()
        book = book.save(row.copy(enabled = false), row)
        c.connection(true)
        runCurrent()
        assertNull(c.state.value.editor)

        c.accept(MemoryIntent.Review(item))
        c.stop()
        waitFor = MemoryAction.List
        c.connection(true)
        runCurrent()
        c.accept(MemoryIntent.Preview(book.rows.single(), MemoryDestination.Delete))
        release.complete(Unit)
        runCurrent()
        assertNull(c.state.value.editor)
        assertEquals(MemoryDestination.Delete, c.state.value.preview?.destination)
    }

    @Test fun disconnectionRejectsLateReadAndStaysLocalUntilReconnected(): Unit = runTest {
        remote = page.copy(shared = listOf(invitation))
        waitFor = MemoryAction.List
        val c = controller()
        runCurrent()
        c.connection(false)
        c.accept(MemoryIntent.Refresh)
        release.complete(Unit)
        runCurrent()
        assertTrue(c.state.value.ready)
        assertFalse(c.state.value.online)
        assertTrue(c.state.value.shared.isEmpty())
        assertEquals(1, requests.size)
        c.connection(true)
        runCurrent()
        assertEquals(listOf(invitation), c.state.value.shared)
        assertTrue(c.state.value.online)
        c.connection(false)
        assertTrue(c.state.value.shared.isEmpty())
        c.accept(MemoryIntent.Accept(invitation))
        runCurrent()
        assertEquals(2, requests.size)
    }

    @Test fun disconnectionRejectsLateConsentAcknowledgement(): Unit = runTest {
        remote = page.copy(shared = listOf(invitation))
        val c = controller()
        runCurrent()
        waitFor = MemoryAction.Accept
        c.accept(MemoryIntent.Accept(invitation))
        runCurrent()
        assertTrue(c.state.value.busy)
        c.connection(false)
        release.complete(Unit)
        runCurrent()
        assertFalse(c.state.value.busy)
        assertFalse(c.state.value.online)
        assertTrue(c.state.value.shared.isEmpty())
        remote = page
        c.connection(true)
        runCurrent()
        assertTrue(c.state.value.online)
        assertTrue(c.state.value.shared.isEmpty())
    }

    @Test fun correctedComparesTheActualFields(): Unit {
        val initial = MemoryEditor(item = item)
        val row = requireNotNull(initial.row(time))
        assertFalse(row.corrected)
        assertFalse(requireNotNull(MemoryEditor(before = row).row(time)).corrected)
        val changed = requireNotNull(initial.copy(kind = MemoryKind.Promise).row(time))
        assertTrue(changed.corrected)
        assertTrue(requireNotNull(MemoryEditor(before = changed).row(time)).corrected)
        assertTrue(requireNotNull(initial.copy(expiry = "2027-09-18").row(time)).corrected)
    }
}
