package com.anki.loomi.model

import org.junit.Assert.*
import org.junit.Test

/** 累计养护不依赖连续天数，购买只接受用户所见报价。 */
class CottageTest {
    private val day = "2026-12-20"
    private val room = Cottage(day, listOf(Decoration("Lantern", 3)))
    private val book = HabitBook("pair", 3, emptyList(), 100, 4, 100, 0, coupons = CouponWallet("me"), cottage = room)
    private val buy = CottageOrder(CottageAction.Buy, item = "Lantern", price = 3, pool = 4)

    @Test fun previewAndReceiptAreBoundToSamePriceActorAndPool(): Unit {
        assertTrue(book.permitsCottage("id", buy))
        assertFalse(book.permitsCottage("id", buy.copy(price = 2)))
        assertFalse(book.copy(pool = 5).permitsCottage("id", buy))
        assertFalse(book.copy(pool = 2).permitsCottage("id", buy.copy(pool = 2)))
        val done = DecorationReceipt("id", "me", "Lantern", 3, 10)
        val change = HabitChange("pair", "id", 3, HabitAction.Cottage, cottage = buy)
        val next = book.copy(revision = 4, pool = 1, cottage = room.copy(purchases = listOf(done)))
        assertTrue(next.confirmsCottage(change))
        assertFalse(next.copy(pool = 4).confirmsCottage(change))
        assertFalse(next.copy(coupons = CouponWallet("other")).confirmsCottage(change))
        assertFalse(next.permitsCottage("new", buy.copy(pool = 1)))
    }

    @Test fun sharedProgressIsPermanentAndDoesNotRewardSoloMarksTwice(): Unit {
        val old = CottageCare("id", "me", CottageAction.Feed, "2025-01-01", 8)
        val now = old.copy(id = "new", actor = "other", day = day, count = 1)
        val habit = Habit("h", "me", HabitRule("跑步", "UTC"), day, 1, marks = listOf(HabitMark("me", day)))
        val solo = book.copy(items = listOf(habit), cottage = room.copy(care = listOf(old)))
        assertTrue(solo.achievements().isEmpty())
        val both = solo.copy(items = listOf(habit.copy(marks = habit.marks + HabitMark("other", day))),
            cottage = room.copy(care = listOf(old, now)))
        assertEquals(9, both.cottage!!.count(CottageAction.Feed))
        assertEquals(2, both.achievements().size)
        val reopened = codec.decodeFromString<HabitBook>(codec.encodeToString(both))
        assertEquals(both.achievements(), reopened.achievements())
        assertFalse(both.permitsCottage("new", CottageOrder(CottageAction.Feed, day)))
        assertTrue(both.permitsCottage("third", CottageOrder(CottageAction.Feed, day)))
    }
}
