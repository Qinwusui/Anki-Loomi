package com.anki.loomi.chat

import com.anki.loomi.model.*
import com.anki.loomi.sync.*
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

/** 未经请求不复制、不创建。迟到结果不能越过原件与登录身份校验。 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatImageTextTest {
    private val source = ChatSource("m", 7)
    private val target = ChatImage("u/p", source, "a")
    private val msg = Message("m", "p", "u", "client", 7, "image", "", mediaId = "a")
    private val member = Membership("u", Couple("p", status = "active", partnerId = "other"))

    @Test fun excludesWrongOwnerPairSenderAndForgedAttachment(): Unit {
        assertTrue(target.matches(msg, member))
        assertFalse(target.matches(msg, member.copy(uid = "someone")))
        assertFalse(target.matches(msg, member.copy(pair = member.pair.copy(id = "other"))))
        assertFalse(target.matches(msg.copy(senderId = "someone"), member))
        assertFalse(target.matches(msg.copy(recalledAt = 1), member))
        assertFalse(target.matches(msg.copy(mediaId = "b"), member))
        assertFalse(target.matches(msg.copy(msgType = "file"), member))
        assertFalse(target.matches(msg.copy(msgType = "markdown", contentMd = "loomi://media/a"), member))
    }

    @Test fun lateResultAfterRecallOrCloseIsDiscarded(): Unit = runTest {
        for (close in listOf(false, true)) {
            var live = true
            var view: ImageTextView? = null
            val reader = ChatImageText({ view }, { view = it }, { _, _ -> live },
                { _, _, _ -> withContext(NonCancellable) { delay(100) }; ImageText.Found("内容", emptyList()) },
                { fail() }, { _, _, _ -> fail() }, { launch(block = it) })
            reader.accept(ImageAction.Read(target), "session")
            runCurrent()
            assertNotNull(view)
            if (close) reader.clear() else live = false
            advanceUntilIdle()
            assertNull(view)
        }
    }

    @Test fun copyIsExplicitAndBillUsesSelectedRowOnly(): Unit = runTest {
        val rows = listOf(ScannedPayment(123, "支出"), ScannedPayment(456, "收入", "其他"))
        var view: ImageTextView? = null
        var clipboard = ""
        var selected: ScannedPayment? = null
        var live = true
        val reader = ChatImageText({ view }, { view = it }, { _, _ -> live },
            { _, _, _ -> ImageText.Found("原文", rows) }, { clipboard = it },
            { _, payment, _ -> selected = payment }, { launch(block = it) })
        reader.accept(ImageAction.Read(target), "session")
        advanceUntilIdle()
        assertTrue(clipboard.isEmpty())
        assertNull(selected)
        reader.accept(ImageAction.Copy(target), "session")
        advanceUntilIdle()
        assertEquals("原文", clipboard)
        reader.accept(ImageAction.Bill(target, 1), "session")
        advanceUntilIdle()
        assertEquals(rows.last(), selected)
        assertNull(view)
        clipboard = ""
        reader.accept(ImageAction.Read(target), "session")
        advanceUntilIdle()
        live = false
        reader.accept(ImageAction.Copy(target), "session")
        advanceUntilIdle()
        assertTrue(clipboard.isEmpty())
        assertNull(view)
    }

    @Test fun billUsesEditableMoneyTimeAndDirectionWithoutOriginalCaption(): Unit {
        val account = Account("bank", "p", "u", "personal", "银行卡", currency = "CNY")
        val book = CreationBook("任意私密图文", 100, listOf(account), emptyList(), emptyMap())
        val clock = Clock.fixed(Instant.EPOCH, ZoneId.of("Asia/Taipei"))
        val form = book.billForm(clock, ScannedPayment(456, "收款", "其他"))
        assertEquals(CreationDraft.Bill("图片账单", account, 456, "income", "其他", 100), form.draft())
        assertNull(book.billForm(clock, null).draft())
    }
}
