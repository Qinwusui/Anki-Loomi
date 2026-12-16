package com.anki.loomi.chat

import org.junit.Assert.assertEquals
import org.junit.Test

/** 导入 AI 回复只追加到编辑框，保留原文字及内嵌图片占位。 */
class LifeChatTest {
    @Test fun preserveExistingComposer(): Unit {
        assertEquals("原稿[图片1]\n你好", appendLifeText("原稿[图片1]", " 你好 "))
        assertEquals("你好", appendLifeText("", "你好"))
        assertEquals("原稿", appendLifeText("原稿", " "))
    }
}
