package com.anki.loomi.model

import org.junit.Assert.*
import org.junit.Test

/** 本地授权只跟随一次已验证的前台使用，绝不随配置持久化。 */
class AppLockTest {
    private val all = LockOptions(app = true, ledger = true, album = true)

    @Test fun optInAndIndependentNotificationPrivacy() {
        val off = LockSession()
        assertFalse(off.locked)
        assertTrue(off.notifications)
        assertFalse(off.copy(options = LockOptions(previews = false)).notifications)
        assertTrue(off.copy(options = LockOptions(previews = false)).widgets)
        assertFalse(LockSession(all).widgets)
    }

    @Test fun appAuthNeverGrantsEitherModuleAndBothExpireOnBackground() {
        val initial = LockSession(all)
        val opened = initial.grant(LockArea.App, initial.epoch)
        assertTrue(opened.widgets)
        assertFalse(opened.allowed(LockArea.Ledger))
        val ledger = opened.grant(LockArea.Ledger, opened.epoch)
        assertTrue(ledger.allowed(LockArea.Ledger))
        assertFalse(ledger.allowed(LockArea.Album))
        val both = ledger.grant(LockArea.Album, ledger.epoch)
        assertTrue(both.allowed(LockArea.Ledger))
        assertTrue(both.allowed(LockArea.Album))
        val background = both.leave(80)
        assertTrue(background.locked)
        assertFalse(background.notifications)
        assertFalse(background.widgets)
        assertFalse(background.grant(LockArea.App, background.epoch).allowed(LockArea.Album))
        assertTrue(LockSession(both.options).locked)
    }

    @Test fun elapsedDeadlineIncludesSleepButScreenOffHasNoGrace() {
        val initial = LockSession(all.copy(delayMs = 30_000))
        val open = initial.grant(LockArea.App, initial.epoch)
        val left = open.leave(100)
        assertTrue(left.resume(30_099).notifications)
        assertTrue(left.resume(30_100).locked)
        assertTrue(left.invalidate().locked)
        assertFalse(left.resume(200).expire(35_000).locked)
        assertTrue(left.leave(500).expire(30_100).locked)
    }

    @Test fun moduleOnlyAndStaleSuccessfulSystemResults() {
        val initial = LockSession(LockOptions(album = true))
        val photos = initial.grant(LockArea.Album, initial.epoch)
        assertTrue(photos.allowed(LockArea.Album))
        val next = photos.leave(1)
        assertFalse(next.locked)
        assertTrue(next.allowed(LockArea.Ledger))
        assertFalse(next.grant(LockArea.Album, photos.epoch).allowed(LockArea.Album))
        val changed = photos.invalidate()
        assertFalse(changed.grant(LockArea.Album, photos.epoch).allowed(LockArea.Album))
        val locked = LockSession(all)
        assertFalse(locked.grant(LockArea.Album, locked.epoch).grant(LockArea.App, locked.epoch).allowed(LockArea.Album))
    }

    @Test fun pickerNeedsExactlyTheFormerGrantsInOrder() {
        val initial = LockSession(all)
        val ledger = initial.grant(LockArea.App, initial.epoch).grant(LockArea.Ledger, initial.epoch)
        val left = ledger.leave(0)
        assertEquals(LockArea.App, left.missing(ledger.grants))
        val restored = left.grant(LockArea.App, left.epoch)
        assertEquals(LockArea.Ledger, restored.missing(ledger.grants))
        assertNull(restored.grant(LockArea.Ledger, restored.epoch).missing(ledger.grants))
    }

    @Test fun referenceAndAssistantRoutesUseTheSameGrantAsTheOriginal() {
        val initial = LockSession(all)
        val opened = initial.grant(LockArea.App, initial.epoch)
        val photos = opened.grant(LockArea.Album, opened.epoch)
        for (source in listOf("photo", "album", "memoir", "on_day")) {
            assertTrue(photos.allowed(requireNotNull(protectedSource(source))))
        }
        for (source in listOf("transaction", "transaction_batch", "receipt")) {
            assertFalse(photos.allowed(requireNotNull(protectedSource(source))))
        }
        assertNull(protectedSource("post"))
        assertEquals(LockArea.Ledger, ChatCard(BotIdentity.Zhang, "analysis", "分析").protection())
        assertEquals(LockArea.Album, ChatCard(BotIdentity.Ji, "reference", "合影", source = "photo").protection())
        assertNull(ChatCard(BotIdentity.Xuan, "decision", "决定").protection())
        assertFalse(photos.invalidate().allowed(requireNotNull(protectedSource("photo"))))
    }

    @Test fun changingProtectionNeverGrantsNewModules() {
        val active = LockSession().configure(all)
        assertFalse(active.locked)
        assertFalse(active.allowed(LockArea.Album))
        val album = active.grant(LockArea.Album, active.epoch)
        assertFalse(album.configure(all.copy(album = false)).configure(all).allowed(LockArea.Album))
    }
}
