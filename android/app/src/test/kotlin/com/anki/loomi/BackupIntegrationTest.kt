package com.anki.loomi

import android.app.Application
import androidx.room.Room
import com.anki.loomi.database.*
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.network.DraftKind
import com.anki.loomi.sync.*
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import com.anki.loomi.chat.chatDraftBackup
import com.anki.loomi.chat.ChatDraftBackup
import java.io.File
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import org.robolectric.annotation.GraphicsMode

/** 实际配对互斥锁和 Room 事务覆盖预览、复核、重放及取消。 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class BackupIntegrationTest {
    @Test fun restoreIsAdditiveAndRechecked(): Unit = runTest {
        val app = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(app, LoomiDatabase::class.java).build()
        try {
            val api = mock(Api::class.java)
            val storage = mock(Storage::class.java)
            `when`(storage.open()).thenReturn(db)
            `when`(api.sessions).thenReturn(flowOf(Session(User("me", gender = "female"), "sid", "", "", 0)))
            val pair = Couple("pair", status = "active", partnerId = "other")
            `when`(api.couple()).thenReturn(pair)
            `when`(api.activeCouple("sid")).thenReturn(pair)
            val sync = Sync(api, storage, app, StandardTestDispatcher(testScheduler))
            val who = sync.refresh()
            val dao = db.archive()
            val local = TodoItem("task", "me", 0, Todo("milk"))
            val remote = local.copy(id = "shared", revision = 1)
            `when`(api.todos("sid")).thenReturn(TodoBook(pair.id, listOf(remote)))
            val memory = PersonalMemory("m", MemoryValue(MemoryKind.Preference, "tea"), "", 10)
            val parts = setOf(Part.Tasks, Part.Memory, Part.Desk, Part.Reminders)
            val repo = BackupRepository(app, sync, api, who, "sid") { }
            `when`(api.unusedDrafts("sid", who, DraftKind.Todos, listOf("task"))).thenReturn(setOf("task"))
            `when`(api.unusedDrafts("sid", who, DraftKind.Desk, listOf("id"))).thenReturn(setOf("id"))
            val desk = DeskLocal(DeskSettings(reveal = true), DeskDraft("id", "draft"), pendingNudge = "secret")
            dao.put(Snapshot(who.key, "desk", codec.encodeToString(desk)))
            dao.put(Snapshot(who.key, "todos", codec.encodeToString(TodoStore(listOf(local, remote)))))
            sync.memories(who, "sid") { MemoryBook(listOf(memory)) }
            val file = repo.capture(parts)
            assertEquals(listOf(local), file.tasks)
            assertFalse(codec.encodeToString(file).contains("secret"))
            assertFalse(codec.encodeToString(file).contains("sid"))
            repo.verifyExport(file)
            dao.clearOldLife("me", "")
            try { repo.verifyExport(file); fail() } catch (_: StaleBackup) { }
            val preview = repo.preview(file, parts)
            assertNull(dao.read(who.key, "todos"))
            `when`(api.todos("sid")).thenReturn(TodoBook(pair.id, emptyList()))
            try { repo.apply(preview); fail() } catch (_: StaleBackup) { }
            assertNull(dao.read(who.key, "desk"))
            `when`(api.todos("sid")).thenAnswer { throw RequestFailure(403, "denied") }
            assertEquals(0, repo.preview(file, setOf(Part.Tasks)).changes)
            doReturn(TodoBook(pair.id, emptyList())).`when`(api).todos("sid")
            val beforeWithdrawal = repo.preview(file, setOf(Part.Tasks, Part.Desk))
            assertEquals(2, beforeWithdrawal.changes)
            doReturn(emptySet<String>()).`when`(api).unusedDrafts("sid", who, DraftKind.Desk, listOf("id"))
            doReturn(emptySet<String>()).`when`(api).unusedDrafts("sid", who, DraftKind.Todos, listOf("task"))
            try { repo.apply(beforeWithdrawal); fail() } catch (_: StaleBackup) { }
            assertNull(dao.read(who.key, "desk"))
            val withdrawn = repo.preview(file, setOf(Part.Desk, Part.Tasks))
            assertEquals(0, withdrawn.changes)
            assertTrue(withdrawn.summary.any { it.contains("曾发布") })
            `when`(api.unusedDrafts("sid", who, DraftKind.Desk, listOf("id"))).thenAnswer { throw RequestFailure(404, "old") }
            assertEquals(0, repo.preview(file, setOf(Part.Desk)).changes)
            doReturn(setOf("task")).`when`(api).unusedDrafts("sid", who, DraftKind.Todos, listOf("task"))
            doReturn(setOf("id")).`when`(api).unusedDrafts("sid", who, DraftKind.Desk, listOf("id"))
            val changed = repo.preview(file, parts)
            assertTrue(changed.summary.any { it.contains("移除") })
            repo.apply(changed)
            assertEquals(listOf(local), codec.decodeFromString<TodoStore>(dao.read(who.key, "todos")!!).drafts)
            assertFalse(sync.memories(who, "sid", null).rows.single().enabled)
            val restored = sync.deskLocal(who, "sid")
            assertEquals("draft", restored.draft.text)
            assertTrue(restored.pendingNudge.isBlank())
            assertFalse(restored.settings.reveal)
            assertEquals(0, repo.preview(file, parts).changes)
            dao.clearOldLife("me", "")
            // 写入后、Room 提交前失去授权也回滚。
            var rollback = false
            try {
                sync.backupTransaction(who, "sid", { if (rollback) throw CancellationException() }) { tx, _ ->
                    tx.put(Snapshot(who.key, "desk", codec.encodeToString(desk)))
                    rollback = true
                }
                fail()
            } catch (_: CancellationException) { }
            assertNull(dao.read(who.key, "desk"))
            val source = memory.copy(source = "msg", enabled = false)
            val request = MemoryRequest("pair", MemoryAction.Verify, "msg")
            val page = MemoryPage("pair", "me", listOf(MemorySuggestion("msg", 10, memory.value)), emptyList())
            `when`(api.memories("sid", who, request)).thenReturn(page)
            val confirmed = file.copy(memories = listOf(source))
            val candidate = repo.preview(confirmed, setOf(Part.Memory))
            assertEquals(1, candidate.changes)
            db.timeline().markRecalled(who.key, "msg", 30)
            try { repo.apply(candidate); fail() } catch (_: StaleBackup) { }
            assertEquals(0, repo.preview(confirmed, setOf(Part.Memory)).changes)
            `when`(api.memories("sid", who, request)).thenAnswer { throw RequestFailure(403, "denied") }
            val denied = repo.preview(confirmed, setOf(Part.Memory))
            assertTrue(denied.summary.any { it.contains("无权限") })
            assertEquals(0, denied.changes)
            val late = repo.preview(file, parts)
            `when`(api.activeCouple("sid")).thenReturn(pair.copy(id = "new"))
            try { repo.apply(late); fail() } catch (_: IllegalArgumentException) { }
            assertNull(dao.read(who.key, "desk"))
        } finally { db.close() }
    }

    /** 只读取本机配对目录，禁止借其他账号文件路径或远端媒体编号带出正文。 */
    @Test fun chatMediaIsOptInPrivateAndBounded(): Unit {
        val context = RuntimeEnvironment.getApplication()
        val who = Membership("me", Couple("pair", status = "active"))
        val dir = File(context.filesDir, "chat-drafts/${who.key}").apply { mkdirs() }
        val file = File(dir, "${messageKey()}.bin")
        val image = Bitmap.createBitmap(60, 40, Bitmap.Config.ARGB_8888)
        file.outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.JPEG, 80, it)) }
        image.recycle()
        val prefs = context.getSharedPreferences("loomi_chat_drafts", 0)
        fun save(path: String) {
            val pick = MediaPick("content://private", "private", "image/jpeg", "image")
            val data = """{"text":"abc [图片1]","images":[{"token":"[图片1]","path":"$path","pick":${codec.encodeToString(pick)}}]}"""
            prefs.edit().putString(who.key, data).apply()
        }
        save(file.absolutePath)
        assertEquals(ChatDraftBackup("abc "), chatDraftBackup(context, who, false))
        val draft = requireNotNull(chatDraftBackup(context, who, true))
        assertEquals(1, draft.images.size)
        val payload = BackupFile("me", "pair", setOf(Part.Chat, Part.Media), chat = draft)
        val raw = Json.encodeToString(payload)
        assertFalse(raw.contains("private"))
        assertFalse(raw.contains(dir.path))
        assertEquals(payload, decodeBackup(raw, who))
        val bad = draft.copy(images = mapOf("[图片1]" to "YWJj"))
        assertThrows(Exception::class.java) { payload.copy(chat = bad).checked(who) }
        save(File(dir, "../other/${file.name}").path)
        assertTrue(chatDraftBackup(context, who, true)!!.images.isEmpty())
        assertNull(chatDraftBackup(context, who.copy(uid = "other"), true))
    }

    /** 跨模块恢复只带入可独立编辑的本人记录，二次选择图片只补图，不再复制收藏。 */
    @Test fun localRecordsOmitBindingsAndRemoteRows(): Unit = runTest {
        val app = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(app, LoomiDatabase::class.java).build()
        try {
            val api = mock(Api::class.java)
            val storage = mock(Storage::class.java)
            `when`(storage.open()).thenReturn(db)
            `when`(api.sessions).thenReturn(flowOf(Session(User("me", gender = "female"), "sid", "", "", 0)))
            val pair = Couple("pair", status = "active", partnerId = "other")
            `when`(api.couple()).thenReturn(pair)
            `when`(api.activeCouple("sid")).thenReturn(pair)
            val sync = Sync(api, storage, app, StandardTestDispatcher(testScheduler))
            val who = sync.refresh()
            val repo = BackupRepository(app, sync, api, who, "sid") {}
            val item = CalendarItem("own", "me", 0, PlanStatus.Private,
                Plan("日程", "2026-12-24", "16:00", "17:00", "UTC"))
            val plans = listOf(PersonalPlan(item, 30), PersonalPlan(item.copy(id = "online")),
                PersonalPlan(item.copy(id = "invited", status = PlanStatus.Accepted)),
                PersonalPlan(item.copy(id = "chat")))
            `when`(api.calendar("sid")).thenReturn(CalendarBook(pair.id, listOf(item.copy(id = "online", revision = 3))))
            `when`(api.chores("sid")).thenReturn(ChoreBook(pair.id, emptyList()))
            `when`(api.habits("sid")).thenReturn(HabitBook(pair.id, 1, emptyList(), 0, 0, 0, 0))
            val dao = db.archive()
            val travel = TravelStop("trip", "旅行", TravelKind.Stay, 10, 25, "UTC",
                links = setOf(TravelRef(TravelSource.Bill, "old")))
            dao.put(Snapshot(who.key, "travel", codec.encodeToString(listOf(travel))))
            val chore = Chore("chore", "me", "清洁", "UTC", 1, "2026-12-24")
            val habit = Habit("habit", "me", HabitRule("早睡", "UTC"), "2026-12-24")
            dao.put(Snapshot(who.key, "chores", codec.encodeToString(listOf(chore))))
            dao.put(Snapshot(who.key, "habits", codec.encodeToString(listOf(habit))))
            dao.put(Snapshot(who.key, "calendar", codec.encodeToString(plans)))
            dao.put(Snapshot(who.key, "chat-create/msg", """{"seq":1,"ids":{"Event":"chat"}}"""))
            val bitmap = Bitmap.createBitmap(12, 12, Bitmap.Config.ARGB_8888)
            val image = File(app.cacheDir, "photo.jpg")
            image.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 83, it)) }
            bitmap.recycle()
            val data = backupThumbnail(image)
            val favorite = Favorite("fav", "收藏", photo = favoritePhotoId(data), trip = "trip")
            dao.put(Snapshot(who.key, "favorites", codec.encodeToString(listOf(favorite))))
            dao.put(Snapshot(who.key, "favorite-photo/fav", data))
            val parts = setOf(Part.Calendar, Part.Travel, Part.Habits, Part.Chores, Part.Favorites, Part.Media)
            val file = repo.capture(parts)
            assertEquals(listOf(item), file.plans)
            assertTrue(file.travel.single().links.isEmpty())
            assertNull(file.favorites.single().trip)
            dao.clearOldLife("me", "")
            `when`(api.unusedDrafts("sid", who, DraftKind.Calendar, listOf("own"))).thenReturn(emptySet())
            `when`(api.unusedDrafts("sid", who, DraftKind.Chores, listOf("chore"))).thenReturn(emptySet())
            assertEquals(0, repo.preview(file, setOf(Part.Calendar, Part.Chores)).changes)
            doReturn(setOf("own")).`when`(api).unusedDrafts("sid", who, DraftKind.Calendar, listOf("own"))
            doReturn(setOf("chore")).`when`(api).unusedDrafts("sid", who, DraftKind.Chores, listOf("chore"))
            repo.apply(repo.preview(file, parts - Part.Media))
            assertNull(dao.read(who.key, "favorite-photo/fav"))
            assertEquals(listOf(PersonalPlan(item)), codec.decodeFromString<List<PersonalPlan>>(dao.read(who.key, "calendar")!!))
            // 本机草稿的图片即使超过导出限制，也只应跳过冲突草稿，不阻断收藏补图。
            saveOversizeDraft(app, who)
            val combined = file.copy(parts = parts + Part.Chat, chat = ChatDraftBackup("归档文字"))
            val media = repo.preview(combined, combined.parts)
            assertEquals(1, media.changes)
            repo.apply(media)
            assertNull(dao.read(who.key, "chat.restored"))
            assertEquals(data, dao.read(who.key, "favorite-photo/fav"))
            assertEquals(0, repo.preview(file, parts).changes)
        } finally { db.close() }
    }

    /** JPEG 方向要在去掉元数据前应用。 */
    @Test fun correctsRotationBeforeReencoding(): Unit {
        val context = RuntimeEnvironment.getApplication()
        val image = File(context.cacheDir, "rotated.jpg")
        val bitmap = Bitmap.createBitmap(30, 70, Bitmap.Config.ARGB_8888)
        image.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 80, it)) }
        bitmap.recycle()
        ExifInterface(image.absolutePath).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
            saveAttributes()
        }
        val bytes = Base64.getDecoder().decode(backupThumbnail(image))
        val result = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        assertEquals(70, result.width)
        assertEquals(30, result.height)
        result.recycle()
    }

    /** 插图过大时不能静默把整份草稿丢掉。 */
    @Test fun oversizeChatImagesBlockExport(): Unit {
        val context = RuntimeEnvironment.getApplication()
        val who = Membership("me", Couple("pair", status = "active"))
        saveOversizeDraft(context, who)
        assertThrows(IllegalArgumentException::class.java) { chatDraftBackup(context, who, true) }
        assertEquals("保留文字", chatDraftBackup(context, who, false)?.text)
    }

    private fun saveOversizeDraft(context: Application, who: Membership) {
        val dir = File(context.filesDir, "chat-drafts/${who.key}").apply { mkdirs() }
        val image = File(dir, "${messageKey()}.bin")
        val bitmap = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)
        val random = kotlin.random.Random(33)
        bitmap.setPixels(IntArray(512 * 512) { random.nextInt() or -16777216 }, 0, 512, 0, 0, 512, 512)
        image.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 100, it)) }
        bitmap.recycle()
        val pick = MediaPick("content://private", "private", "image/jpeg", "image")
        val blocks = (1..9).joinToString(",") {
            """{"token":"[图片$it]","path":"${image.absolutePath}","pick":${codec.encodeToString(pick)}}"""
        }
        val text = "保留文字" + (1..9).joinToString("") { "[图片$it]" }
        val data = """{"text":"$text","images":[$blocks]}"""
        context.getSharedPreferences("loomi_chat_drafts", 0).edit().putString(who.key, data).apply()
    }
}
