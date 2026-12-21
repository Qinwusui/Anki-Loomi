package com.anki.loomi.model

import org.junit.Assert.*
import org.junit.Test

/** Personal state never stores unconfirmed suggestions or retained deleted text. */
class AssistantMemoryTest {
    private val value = MemoryValue(MemoryKind.Avoid, "我不吃辣", 100)
    private val suggestion = MemorySuggestion("message", 50, value)
    private val saved = PersonalMemory("one", value, "message", 50)

    @Test fun confirmationDisableEditAndDeleteSuppressSource(): Unit {
        val first = MemoryBook()
        assertEquals(listOf(suggestion), first.pending(listOf(suggestion)))
        val book = first.save(saved, null)
        assertTrue(book.pending(listOf(suggestion)).isEmpty())
        assertTrue(saved.usable(99))
        assertFalse(saved.usable(100))
        val off = saved.copy(enabled = false)
        assertFalse(off.usable(80))
        val disabled = book.save(off, saved)
        assertTrue(disabled.pending(listOf(suggestion)).isEmpty())
        val edit = off.copy(value = value.copy(text = "我不吃葱"))
        val corrected = disabled.save(edit, off)
        assertTrue(corrected.pending(listOf(suggestion)).isEmpty())
        val deleted = corrected.delete(edit)
        val serialized = codec.encodeToString(deleted)
        assertFalse(serialized.contains("我不吃"))
        assertTrue(codec.decodeFromString<MemoryBook>(serialized).pending(listOf(suggestion)).isEmpty())
        assertTrue(first.dismiss("message").pending(listOf(suggestion)).isEmpty())
    }

    @Test fun recallRemovesReferenceWithoutTouchingManualHealth(): Unit {
        val manual = PersonalMemory("two", MemoryValue(MemoryKind.Health, "本人手填"), "", 60)
        val book = MemoryBook().save(saved, null).save(manual, null).recall("message")
        assertEquals(listOf(manual), book.rows)
        assertFalse(codec.encodeToString(book).contains("message"))
        try { MemoryBook().save(saved.copy(value = manual.value), null); fail() } catch (_: IllegalArgumentException) { }
        try { book.save(saved, saved); fail() } catch (_: IllegalArgumentException) { }
    }
}
