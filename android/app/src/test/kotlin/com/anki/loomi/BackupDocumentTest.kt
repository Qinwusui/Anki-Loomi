package com.anki.loomi

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.room.Room
import com.anki.loomi.anniversary.LifePreferences
import com.anki.loomi.database.*
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.*
import java.io.File
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

/** 本地文件提供方只收到密文，取消和过期回调都不能提交。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class BackupDocumentTest {
    @Test fun pickerToArchiveAndPreviewToCommit(): Unit = runTest {
        val context = RuntimeEnvironment.getApplication()
        val file = File(context.cacheDir, "test.loomi")
        val uri = Uri.parse("content://test.backup/archive")
        val provider = object : ContentProvider() {
            override fun onCreate(): Boolean = true
            override fun getType(uri: Uri): String = "application/octet-stream"
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode))
        }
        provider.attachInfo(context, ProviderInfo().apply { authority = "test.backup" })
        ShadowContentResolver.registerProviderInternal("test.backup", provider)
        DeviceLock.install(context, backgroundScope)
        val db = Room.inMemoryDatabaseBuilder(context, LoomiDatabase::class.java).build()
        try {
            val api = mock(Api::class.java)
            val storage = mock(Storage::class.java)
            `when`(storage.open()).thenReturn(db)
            `when`(api.sessions).thenReturn(flowOf(Session(User("me", gender = "female"), "sid", "", "", 0)))
            val pair = Couple("pair", status = "active", partnerId = "other")
            `when`(api.couple()).thenReturn(pair)
            `when`(api.activeCouple("sid")).thenReturn(pair)
            val io = StandardTestDispatcher(testScheduler)
            val sync = Sync(api, storage, context, io)
            val who = sync.refresh()
            DeviceLock.bind("sid", who.key)
            val controller = BackupController(this, io, context, sync, api, who, "sid")
            val password = messageKey()
            val parts = setOf(Part.Chat, Part.Home, Part.Reminders)
            val prefs = context.getSharedPreferences("loomi_chat_drafts", 0)
            prefs.edit().putString(who.key, """{"text":"personal only"}""").apply()
            val home = LifePreferences(listOf("Chat", "Calendar"), true)
            val settings = MarkerSettings(quiet = true, start = 21, end = 7)
            db.archive().put(Snapshot(who.key, "life-home", codec.encodeToString(home)))
            db.archive().put(Snapshot(who.key, "chat.markers", codec.encodeToString(ChatMarkers(
                settings = settings, pins = listOf(Marker("revoked", 2, 3))))))
            val export = BackupState(parts = parts, password = password, repeat = password)
            controller.edit(export)
            controller.startPicker { }
            controller.selected(null)
            controller.selected(uri)
            assertFalse(file.exists())
            controller.startPicker { }
            controller.selected(uri)
            suspend fun ready(): BackupState = controller.state.first { !it.busy }
            assertTrue(ready().message.contains("已保存"))
            assertFalse(file.readBytes().decodeToString().contains("personal only"))
            val decoded = file.inputStream().use { openBackup(it, password.toCharArray(), who) }
            assertFalse(codec.encodeToString(decoded).contains("revoked"))
            prefs.edit().clear().apply()
            db.archive().clearOldLife("me", "")
            db.archive().put(Snapshot(who.key, "chat.markers",
                codec.encodeToString(ChatMarkers(settings = MarkerSettings(enabled = false)))))
            val restore = BackupState(restore = true, password = password)
            controller.edit(restore)
            controller.startPicker { }
            controller.selected(uri)
            assertEquals(3, ready().preview?.changes)
            assertNull(db.archive().read(who.key, "chat.restored"))
            controller.stop()
            controller.confirm()
            assertNull(db.archive().read(who.key, "life-home"))
            controller.edit(restore)
            controller.startPicker { }
            controller.selected(uri)
            assertEquals(3, ready().preview?.changes)
            controller.confirm()
            assertTrue(ready().message.contains("已恢复"))
            assertEquals(settings.copy(enabled = false), db.timeline().markerBook(who.key).settings)
            assertTrue(db.timeline().markerBook(who.key).pins.isEmpty())
            assertTrue(db.archive().read(who.key, "chat.restored")!!.contains("personal only"))
            assertEquals(codec.encodeToString(home), db.archive().read(who.key, "life-home"))
            assertNull(db.timeline().next(who.key))
            db.timeline().clearOldChat("me", "")
            assertNull(db.archive().read(who.key, "chat.restored"))
            // 合并后单分区超限，已验证的文件仍可重选旁边的聊天草稿。
            val photos = List(500) { Favorite("id$it", "收藏$it", note = "x".repeat(1800)) }
            db.archive().put(Snapshot(who.key, "favorites", codec.encodeToString(photos)))
            val large = decoded.copy(parts = decoded.parts + Part.Favorites, favorites = photos.map {
                it.copy(id = "next" + it.id, title = "另" + it.title)
            })
            file.writeBytes(large.seal(password.toCharArray()))
            controller.edit(restore)
            controller.startPicker { }
            controller.selected(uri)
            val tooLarge = ready()
            assertNotNull(tooLarge.file)
            assertTrue(tooLarge.message.contains("收藏"))
            controller.edit(tooLarge.copy(parts = setOf(Part.Chat)))
            controller.confirm()
            assertEquals(1, ready().preview?.changes)
            controller.stop()
            controller.edit(restore)
            controller.startPicker { }
            DeviceLock.bind("sid2", "me/other")
            controller.selected(uri)
            assertNull(ready().preview)
        } finally { db.close() }
    }
}
