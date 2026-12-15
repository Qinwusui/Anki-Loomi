package com.anki.loomi

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.anki.loomi.database.Outbox
import com.anki.loomi.database.Storage
import com.anki.loomi.model.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/** 在真实设备的加密数据库内使用唯一测试分区，避免触碰用户记录。 */
@RunWith(AndroidJUnit4::class)
class EncryptedTimelineTest : KoinComponent {
    private val storage: Storage by inject()
    private val vault: Vault by inject()
    private val context: Context by inject()

    @Test fun ciphertextAndAtomicCursor() = runTest {
        val key = vault.passphrase()
        assertEquals(32, key.size)
        assertArrayEquals(key, vault.passphrase())
        key.fill(0)
        val db = storage.open()
        val dao = db.timeline()
        val owner = "test/" + messageKey()
        val id = messageKey()
        val outgoing = Outgoing(id, "text", "仅用于加密测试")
        val row = Outbox(id, owner, codec.encodeToString(outgoing))
        try {
            assertTrue(dao.enqueue(row) > 0)
            assertEquals(-1L, dao.enqueue(row))
            assertEquals(1, dao.pending(owner).first().size)
            val second = Message("second", clientMsgId = id, seq = 2)
            dao.receive(owner, listOf(second))
            assertEquals(0L, dao.last(owner))
            assertTrue(dao.pending(owner).first().isEmpty())
            val page = listOf(Message("first", seq = 1), second)
            repeat(2) { dao.receive(owner, page) }
            assertEquals(2L, dao.last(owner))
            assertEquals(listOf(2L, 1L), dao.messages(owner).first().map { it.seq })
            val header = context.getDatabasePath("loomi.db").inputStream().use { input ->
                ByteArray(16).also { input.read(it) }
            }
            assertFalse(header.decodeToString().startsWith("SQLite format"))
        } finally {
            dao.remove(id)
            val writable = db.openHelper.writableDatabase
            writable.execSQL("DELETE FROM StoredMessage WHERE owner=?", arrayOf(owner))
            writable.execSQL("DELETE FROM Cursor WHERE owner=?", arrayOf(owner))
        }
    }
}
