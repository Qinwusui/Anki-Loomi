package com.anki.loomi

import org.junit.Assert.assertEquals
import org.junit.Test

class TabsTest {
    @Test fun settingsPopsBackToEveryActiveTab() {
        assertEquals(listOf("此刻", "广场", "账本", "生活", "我的"), mainTabs.map { it.label })
        // 聊天移出主导航后仍需支持从设置返回。
        (mainTabs + Tab.Chat).forEach { tab ->
            val stack = destinations(tab, true)
            assertEquals(Tab.Settings, stack.last())
            assertEquals(destinations(tab, false), stack.dropLast(1))
            assertEquals(tab, stack.dropLast(1).last())
            assertEquals(stack.distinct(), stack)
        }
    }
}
