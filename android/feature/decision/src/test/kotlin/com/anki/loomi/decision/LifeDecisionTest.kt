package com.anki.loomi.decision

import org.junit.Assert.*
import org.junit.Test

/** 约会候选须能在原编辑器中修改，长标题不可生成重复项。 */
class LifeDecisionTest {
    @Test fun favoriteOnlySeedsOneEditableOption(): Unit {
        assertEquals(listOf("鲜花", ""), favoriteTopic("鲜花").options)
    }

    @Test fun preparesEditableOptions(): Unit {
        val from = "湖边散步".repeat(8)
        val options = dateTopic(listOf(from + "A", from + "B", "野餐")).options
        assertEquals(3, options.distinct().size)
        assertTrue(options.all { it.length <= 24 })
        assertTrue(options.last().contains("野餐"))
    }
}
