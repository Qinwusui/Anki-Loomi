package com.anki.loomi.model

import org.junit.Test
import org.junit.Assert.*
import com.anki.loomi.model.*
import java.util.UUID
class DomainTest {
    @Test fun keysUseV7WithRandomRfcVariant() {
        val values = List(1000) { messageKey(1797139200123) }
        assertEquals(1000, values.toSet().size)
        values.map(UUID::fromString).forEach {
            assertEquals(7, it.version())
            assertEquals(2, it.variant())
            assertEquals(1797139200123, it.mostSignificantBits ushr 16)
        }
    }

    @Test fun deepReactionsKeepParentsAndOnlyCapVisualDepth() {
        val tree = (0..10000).map { Reaction(id = "$it", parentId = if (it > 0) "${it - 1}" else null, depth = it) }
        assertEquals(listOf(0, 1, 2, 3, 3), tree.take(5).map { it.indent })
        assertFalse(tree[3].showReplyBadge)
        assertTrue(tree[4].showReplyBadge)
        assertEquals("9999", tree.last().parentId)
        assertEquals(3, tree.last().indent)
    }

    @Test fun permissionsFailClosed() {
        assertTrue(Account(ownerUserId = "a", poolType = "personal").editableBy("a"))
        assertFalse(Account(ownerUserId = "b", poolType = "personal").editableBy("a"))
        assertTrue(Account(poolType = "shared").editableBy("a"))
        assertFalse(Account(poolType = "shared", ownerUserId = "b").editableBy("a"))
        assertFalse(Account(poolType = "mystery").editableBy("a"))
        assertFalse(Account(poolType = "shared").editableBy(""))
    }

    @Test fun coolingIsReadableOnlyUntilArchive() {
        val member = Membership("me", Couple(status = "cooling_off"))
        assertTrue(member.paired)
        assertFalse(member.writable)
        assertFalse(member.copy(pair = Couple(status = "archived")).paired)
    }

    @Test fun strictWriteProjectionExcludesServerMetadata() {
        val payload = codec.encodeToString(Outgoing("id", "markdown", "你好"))
        assertEquals("""{"client_msg_id":"id","msg_type":"markdown","content_md":"你好"}""", payload)
        val row = codec.decodeFromString<Message>("""{"seq":5,"media_id":null,"content_md":"好","quote_msg_id":null}""")
        assertEquals(5L, row.seq)
        assertNull(row.mediaId)
    }

    @Test fun logsNeverIncludeExceptionText() {
        assertFalse(LoomiLogger.mask(Exception("private-token")).contains("private-token"))
    }

    @Test fun flexIntDecodesBothBooleanAndInt() {
        val boolFocus = codec.decodeFromString<Entry>("""{"id":"f1","title":"学习","active":true,"done":false}""")
        val intFocus = codec.decodeFromString<Entry>("""{"id":"f2","title":"学习","active":1,"done":0}""")
        assertEquals(1, boolFocus.active)
        assertEquals(0, boolFocus.done)
        assertEquals(1, intFocus.active)
        assertEquals(0, intFocus.done)
        val p = codec.decodeFromString<Presence>("""{"fuzzy_distance_only":true,"is_charging":false,"dnd_enabled":1}""")
        assertEquals(1, p.fuzzyDistanceOnly)
        assertEquals(0, p.isCharging)
        assertEquals(1, p.dndEnabled)
    }
}
