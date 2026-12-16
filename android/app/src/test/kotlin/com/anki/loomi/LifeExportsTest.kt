package com.anki.loomi

import org.junit.Assert.assertEquals
import org.junit.Test

/** 分页始终对齐完整行，首张照片占位不能导致正文丢行。 */
class LifeExportsTest {
    @Test fun pageRangesCoverEveryLine(): Unit {
        val pages = storyPages(81, 8, 32)
        assertEquals(listOf(0 until 8, 8 until 40, 40 until 72, 72 until 81), pages)
        assertEquals(listOf(0 until 1), storyPages(1, 8, 32))
    }
}
