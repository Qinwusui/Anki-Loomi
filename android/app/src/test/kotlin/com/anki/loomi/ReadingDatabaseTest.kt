package com.anki.loomi

import android.app.Application
import androidx.room.Room
import com.anki.loomi.database.LoomiDatabase
import com.anki.loomi.model.Message
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** 分页、撤回、已读和关系隔离都在独立的内存数据库里验证。 */
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ReadingDatabaseTest {
    @Test fun unreadIsNotLimitedToTheLatestTwoHundred() = runTest {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), LoomiDatabase::class.java).build()
        try {
            val dao = db.timeline()
            val rows = (1L..1000L).map { n ->
                Message(id = "m$n", clientMsgId = "c$n", senderId = if (n == 7L) "me" else "other",
                    msgType = if (n == 8L) "system" else "text", seq = n, coupleId = "pair",
                    recalledAt = if (n == 9L) 12 else null, readAt = if (n == 1L) 11 else null)
            }
            dao.receive("me/pair", rows)
            assertEquals(996, dao.unreadSequences("me/pair", "other", 0).first().size)
            assertTrue(dao.unreadSequences("me/previous", "other", 0).first().isEmpty())
            assertEquals(1L, dao.lastRead("me/pair", "other"))
            assertEquals(999, dao.windowSize("me/pair", 2))
            assertEquals(2L, dao.sequenceOf("me/pair", "m2"))
            assertEquals(10, dao.unreadSequences("me/pair", "other", 990).first().size)
            dao.markReadUpTo("me/pair", "me", 999, 123)
            dao.receive("me/pair", listOf(rows[1]))
            assertEquals(listOf(1000L), dao.unreadSequences("me/pair", "other", 0).first())
        } finally {
            db.close()
        }
    }
}
