package com.anki.loomi.model

import org.junit.Assert.*
import org.junit.Test

/** 收藏按原始内容去重，不把路径、查询参数或同名的不同内容混为一谈。 */
class FavoriteTest {
    private val row = Favorite("one", "山间小屋", "https://EXAMPLE.org/A?a=1", note = "私人备注")

    @Test fun matchesExactSourcesWithoutFetchingOrLeaking(): Unit {
        assertTrue(row.sameSource(row.copy(id = "two", title = "周末", url = "https://example.org/A?a=1")))
        assertFalse(row.sameSource(row.copy(url = "https://example.org/a?a=1")))
        assertFalse(row.copy(url = "javascript:alert(1)").valid())
        assertFalse(row.copy(url = "https://me:secret@example.org").valid())
        assertFalse(row.copy(url = "file:///etc/passwd").valid())
        assertTrue(row.copy(url = "", place = "南湖").sameSource(Favorite("two", "喝茶", place = "南湖")))
        assertTrue(row.copy(photo = "abc").sameSource(Favorite("two", "喝茶", photo = "abc")))
        assertEquals("山间小屋", row.option)
        assertEquals("山".repeat(23), row.copy(title = "山".repeat(23) + "🌈").option)
    }

    @Test fun lifeShortcutCanUseEditedTextWithoutHiddenFields(): Unit {
        val plain = Favorite("id", "礼物", tags = "惊喜", note = "价格")
        assertTrue(plain.sameSource(plain.copy(id = "other", tags = "")))
        assertFalse(plain.sameSource(plain.copy(id = "other", note = "颜色")))
        assertEquals(plain, codec.decodeFromString<Favorite>(codec.encodeToString(plain)))
        assertFalse(plain.copy(title = " ").valid())
    }
}
