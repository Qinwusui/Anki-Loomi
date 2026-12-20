package com.anki.loomi

import android.app.Application
import androidx.room.Room
import com.anki.loomi.database.*
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.*
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
import org.robolectric.annotation.SQLiteMode

/** 真实 Room 历史、上传账本、发件箱及文件目录共同决定是否可删除。 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class MediaCacheIntegrationTest {
    /** 登出时不跟随受管目录内的链接，避免遍历到离线模型。 */
    @Test fun logoutDoesNotFollowLinksToPrivateFiles(): Unit {
        val app: Application = RuntimeEnvironment.getApplication()
        val model = File(app.noBackupFilesDir, "speech-fixture/model.bin")
        val link = File(app.cacheDir, "media-downloads/me/pair/avatar")
        try {
            model.parentFile!!.mkdirs()
            model.writeText("model")
            link.parentFile!!.mkdirs()
            Files.createSymbolicLink(link.toPath(), model.parentFile!!.toPath())
            app.clearSessionMedia()
            assertTrue(model.isFile)
            assertFalse(Files.isSymbolicLink(link.toPath()))
        } finally {
            link.delete()
            model.delete()
            model.parentFile!!.delete()
        }
    }

    /** 真实预览交接、离线命中和定时淘汰。切换账号时立即停止旧策略。 */
    @Test fun publicationHitAndAutomaticExpiryFollowSession(): Unit = runTest {
        val app: Application = RuntimeEnvironment.getApplication()
        val io = StandardTestDispatcher(testScheduler)
        val db = Room.inMemoryDatabaseBuilder(app, LoomiDatabase::class.java).setQueryCoroutineContext(io).build()
        val api = mock(Api::class.java)
        val storage = mock(Storage::class.java)
        val login = Session(User("me", gender = "female"), "one", "", "", 0)
        val sessions = MutableStateFlow<Session?>(login)
        `when`(storage.open()).thenReturn(db)
        `when`(api.sessions).thenReturn(sessions)
        `when`(api.couple()).thenReturn(Couple("pair", status = "active", partnerId = "other"))
        val sync = Sync(api, storage, app, io)
        val member = sync.refresh()
        val source = app.receiptDraft(member.key).apply { parentFile!!.mkdirs(); writeText("image") }
        val plaza = File.createTempFile("plaza_raw", ".bin", app.cacheDir).apply { writeText("photo") }
        val cache = sync.cache
        val day = 86_400_000L
        val observer = backgroundScope.launch(io) { cache.observe() }
        try {
            assertEquals(0, cache.preview(member, "one").count)
            val receipt = cache.confirmed(member, DownloadFolder.Receipt, "image", source)
            check(receipt.setLastModified(1000))
            assertEquals(receipt, cache.download(member, DownloadFolder.Receipt, "image"))
            assertTrue(receipt.lastModified() > 1000L)
            cache.configure(member, "one", CacheRule(CacheMode.Month))
            advanceTimeBy(day)
            runCurrent()
            assertTrue(receipt.exists())
            check(receipt.setLastModified(1000))
            sessions.value = null
            advanceTimeBy(day)
            runCurrent()
            assertTrue(receipt.exists())
            sessions.value = login
            runCurrent()
            assertFalse(receipt.exists())
            assertTrue(source.exists())
            val photo = cache.confirmed(member, DownloadFolder.Plaza, "shared", plaza)
            app.clearSessionMedia()
            assertFalse(photo.exists())
            assertFalse(source.exists())
            assertTrue(plaza.exists())
        } finally {
            observer.cancel()
            source.delete()
            plaza.delete()
            db.close()
        }
    }

    @Test fun previewRechecksIdentitySourcesUsageAndPrivacyBoundaries(): Unit = runTest {
        val app: Application = RuntimeEnvironment.getApplication()
        val io = StandardTestDispatcher(testScheduler)
        val db = Room.inMemoryDatabaseBuilder(app, LoomiDatabase::class.java).setQueryCoroutineContext(io).build()
        val api = mock(Api::class.java)
        val storage = mock(Storage::class.java)
        val sessions = MutableStateFlow<Session?>(Session(User("me", gender = "female"), "one", "", "", 0))
        `when`(storage.open()).thenReturn(db)
        `when`(api.sessions).thenReturn(sessions)
        val pair = Couple("pair", status = "active", partnerId = "other")
        `when`(api.couple()).thenReturn(pair, pair.copy(id = "next"))
        val sync = Sync(api, storage, app, io)
        val member = sync.refresh()
        val key = member.key
        val files = mutableListOf<File>()
        fun file(name: String, size: Int = 5): File = app.cacheDir.resolve(name).also {
            files.add(it)
            it.parentFile!!.mkdirs()
            it.writeBytes(ByteArray(size))
            check(it.setLastModified(1000))
        }
        try {
            val voice = file("session-media/$key/v.bin", 8)
            val image = file("session-media/$key/i.bin", 9)
            val plaza = file("media-downloads/$key/plaza-media/p.bin", 11)
            val protected = listOf("session-media/$key/u.bin", "session-media/$key/d.bin",
                "session-media/$key/unknown.bin", "session-media/$key/annual.mp4",
                "media-downloads/$key/plaza-media/upload.part", "plaza-media/legacy.bin",
                "session-media/else/pair/v.bin", "session-media/me/old/v.bin",
                "chat-drafts/$key/d.bin", "chat-exports/export.bin", "speech/model.bin").map { file(it) }
            val dao = db.timeline()
            dao.receive(key, listOf("v", "i", "u", "d").mapIndexed { i, id ->
                Message("m$id", "pair", "other", "c$id", i + 1L,
                    if (id == "i") "image" else "voice", mediaId = id)
            })
            val outgoing = Outgoing("draft", "voice", mediaId = "d")
            dao.enqueue(Outbox("draft", key, codec.encodeToString(outgoing)))
            val job = MediaTransfer(key, Outgoing("upload", "image"), listOf(MediaPart(
                MediaPick("file:local", "name", "image/jpeg", "image"),
                uploaded = ChatAttachment("u", kind = "image", name = "name", mime = "image/jpeg", sizeBytes = 5)
            )), 1)
            dao.index(Snapshot(key, "chat.media.jobs", codec.encodeToString(listOf(job))))
            val cache = sync.cache
            val plan = cache.preview(member, "one")
            assertEquals(CacheMode.Off, plan.rule.mode)
            assertEquals(28L, plan.bytes)
            assertEquals(8L, plan.select(CacheFilter(CacheScope.Chat, CacheType.Voice, 1001)).bytes)
            assertEquals(0L, plan.select(CacheFilter(before = 1000)).bytes)
            assertEquals(11L, plan.select(CacheFilter(CacheScope.Other)).bytes)
            assertEquals(0L, cache.automatic(member, "one").bytes)
            sessions.value = sessions.value!!.copy(sessionId = "two")
            try { cache.clear(member, "one", plan); fail() } catch (_: IllegalArgumentException) { }
            assertTrue(voice.isFile)
            sessions.value = sessions.value!!.copy(sessionId = "one")
            dao.markRecalled(key, "mv", 8)
            MediaUse.pin(image).use {
                val actual = cache.clear(member, "one", plan)
                assertEquals(CacheResult(11, 2), actual)
            }
            assertFalse(plaza.exists())
            assertTrue(voice.isFile && image.isFile)
            assertTrue(protected.all(File::isFile))
            cache.configure(member, "one", CacheRule(CacheMode.Month))
            assertEquals(CacheMode.Month, cache.preview(member, "one").rule.mode)
            assertEquals(9L, cache.automatic(member, "one").bytes)
            assertFalse(image.exists())
            assertTrue(protected.all(File::isFile))
            val next = sync.refresh()
            assertFalse(voice.exists())
            assertEquals(CacheMode.Off, cache.preview(next, "one").rule.mode)
            try { cache.clear(next, "one", plan); fail() } catch (_: IllegalArgumentException) { }
            assertTrue(protected[6].isFile)
        } finally {
            files.forEach(File::delete)
            db.close()
        }
    }
}
