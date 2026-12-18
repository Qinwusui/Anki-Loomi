package com.anki.loomi.sync

import com.anki.loomi.model.*
import java.security.GeneralSecurityException
import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

/** 文件不携带身份和授权。 */
class TodoExchangeTest {
    private val plan = Plan("排班", "2027-01-01", "09:00", "10:00", "UTC")
    private val task = Todo("工作", date = plan.date, time = plan.start, zone = "UTC")
    private val data = Exchange(listOf(task), listOf(plan))

    /** 私人批次在配对锁内比对完整快照，旧预览不会产生第二批。 */
    @Test fun purchaseReservesOnlyOnceAndExchangeNeverCopiesReceipt(): Unit {
        val row = TodoItem("a", "me", 0, Todo("茶", shopping = Product("小店", "1", "包")))
        val store = TodoStore(listOf(row))
        val publishing = store.publish(row, "me")
        assertThrows(IllegalArgumentException::class.java) { publishing.purchase(listOf(row), "me", "order") }
        val next = store.purchase(listOf(row), "me", "order")
        assertThrows(IllegalArgumentException::class.java) { next.publish(row, "me") }
        val bought = next.drafts.single()
        assertTrue(bought.task.done)
        assertEquals("order", bought.order)
        assertThrows(IllegalArgumentException::class.java) { next.purchase(listOf(row), "me", "again") }
        assertThrows(IllegalArgumentException::class.java) { store.purchase(listOf(row), "other", "again") }
        assertThrows(IllegalArgumentException::class.java) { store.purchase(listOf(row, row), "me", "again") }
        val file = Exchange(listOf(bought.task), emptyList())
        val password = messageKey().toCharArray()
        assertEquals(file, decryptExchange(file.encrypt(password).inputStream(), password))
        assertFalse(codec.encodeToString(file).contains("order"))
    }

    @Test fun authenticatedBoundedAndRandomized(): Unit {
        val password = messageKey().toCharArray()
        val bytes = data.encrypt(password)
        assertFalse(bytes.decodeToString().contains("排班"))
        assertFalse(bytes.contentEquals(data.encrypt(password)))
        assertEquals(data, decryptExchange(bytes.inputStream(), password))
        try { decryptExchange(bytes.inputStream(), messageKey().toCharArray()); fail() } catch (_: GeneralSecurityException) {}
        bytes[bytes.lastIndex]++
        try { decryptExchange(bytes.inputStream(), password); fail() } catch (_: GeneralSecurityException) {}
        bytes[0]++
        try { decryptExchange(bytes.inputStream(), password); fail() } catch (_: IllegalArgumentException) {}
        try { decryptExchange(ByteArray(1_500_001).inputStream(), password); fail() } catch (_: IllegalArgumentException) {}
        try { data.copy(plans = listOf(plan.copy(start = ""))).encrypt(password); fail() } catch (_: IllegalArgumentException) {}
    }

    /** 同日改时、换时区按新的截止瞬间重新提醒。 */
    @Test fun changedDeadlineIsNotSuppressedByMorningDelivery(): Unit {
        val row = TodoItem("id", "me", 1, task)
        val stored = TodoStore(alarms = mapOf("id" to TodoAlarm(10)))
        val morning = stored.remind(listOf(row), Instant.parse("2027-01-01T08:51:00Z")) { true }
        val evening = row.copy(task = task.copy(time = "18:00"))
        val later = morning.remind(listOf(evening), Instant.parse("2027-01-01T17:51:00Z")) { true }
        assertNotEquals(morning, later)
        val zoned = evening.copy(task = evening.task.copy(zone = "America/New_York"))
        val moved = later.remind(listOf(zoned), Instant.parse("2027-01-01T22:51:00Z")) { true }
        assertNotEquals(later, moved)
        assertEquals(moved, moved.remind(listOf(zoned), Instant.parse("2027-01-01T22:52:00Z")) { fail(); false })
    }

    @Test fun dueOnlyBeforeDeadlineAndOncePerDeadline(): Unit {
        val now = Instant.parse("2027-01-01T08:51:00Z")
        val row = TodoItem("id", "me", 0, task)
        val stored = TodoStore(listOf(row), mapOf("id" to TodoAlarm(10)))
        val result = stored.remind(listOf(row), now) { it == 1 }
        assertEquals("2027-01-01T09:00:00Z", result.alarms["id"]?.sent)
        assertEquals(result, result.remind(listOf(row), now) { fail(); false })
        assertEquals(stored, stored.remind(listOf(row.copy(task = task.complete())), now) { fail(); false })
    }
}
