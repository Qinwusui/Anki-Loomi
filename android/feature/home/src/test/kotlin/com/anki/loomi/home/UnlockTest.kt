package com.anki.loomi.home

import org.junit.Test
import org.junit.Assert.*
import com.anki.loomi.model.*
class UnlockTest {
    @Test fun keepSameTitleWishesFromBothPartners() {
        val first = Entry(id = "a", title = "看海", authorId = "me", createdAt = 1)
        val second = first.copy(id = "b", authorId = "partner", createdAt = 2)
        assertEquals(listOf(first, second), orderedWishes(listOf(second, first, first)))
    }
    @Test fun onlyDistinctAuthorsUnlockEachQuestion() {
        val row = Entry("1", authorId = "partner", content = "hidden")
        assertTrue(unlock(listOf(row, row), "me").single().answers.isEmpty())
        val rows = listOf(row, row.copy(authorId = "me"), row.copy(id = "2"))
        val result = unlock(rows, "me")
        assertEquals(2, result.first { it.id == "1" }.answers.size)
        assertTrue(result.first { it.id == "2" }.answers.isEmpty())
    }
}
