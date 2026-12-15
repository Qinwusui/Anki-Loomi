package com.anki.loomi

import org.junit.Assert.assertEquals
import org.junit.Test

class TabsTest {
    @Test fun settingsPopsBackToEveryActiveTab() {
        assertEquals(listOf("此刻", "聊天", "广场", "账本", "纪念"), mainTabs.map { it.label })
        mainTabs.forEach { tab ->
            val stack = destinations(tab, true)
            assertEquals(Tab.Settings, stack.last())
            assertEquals(destinations(tab, false), stack.dropLast(1))
            assertEquals(tab, stack.dropLast(1).last())
            assertEquals(stack.distinct(), stack)
        }
    }
}
