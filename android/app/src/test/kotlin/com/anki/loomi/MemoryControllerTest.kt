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

    private fun TestScope.controller(): MemoryController = MemoryController(
        backgroundScope, member, "s", { _, _, change ->
            if (change != null) book = change(book)
            book
        }, { _, _, q ->
            requests.add(q)
            if (failure != 0) throw RequestFailure(failure, "")
            if (q.action == MemoryAction.Propose)
                page.copy(shared = listOf(SharedMemory(q.id, true, false, requireNotNull(q.value))))
            else page
        }, { exported = it }, { time },
    )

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
}
