package com.anki.loomi

import android.app.Application
import androidx.room.Room
import com.anki.loomi.database.LoomiDatabase
import com.anki.loomi.database.Storage
import com.anki.loomi.database.Snapshot
import com.anki.loomi.database.Outbox
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.chatExportDirectory
import com.anki.loomi.sync.ChatNotice
import com.anki.loomi.sync.FavoriteChange
import com.anki.loomi.sync.Sync
import com.anki.loomi.sync.Exchange
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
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
    /** SQLCipher snapshot partition is purged on verified re-pair, including unsent local drawings. */
    @Test fun deskLocalAndLateWrites(): Unit = runTest {
        val app = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(app, LoomiDatabase::class.java).build()
        try {
            val api = mock(Api::class.java)
            val storage = mock(Storage::class.java)
            `when`(storage.open()).thenReturn(db)
            `when`(api.sessions).thenReturn(flowOf(Session(User("me", gender = "female"), "sid", "", "", 0)))
            val pair = Couple("pair", status = "active", partnerId = "other")
            `when`(api.couple()).thenReturn(pair, pair.copy(id = "new"))
            val sync = Sync(api, storage, app, StandardTestDispatcher(testScheduler))
            val member = sync.refresh()
            val local = DeskLocal(draft = DeskDraft(ink = listOf(listOf(12))), settings = DeskSettings(reveal = true))
            sync.deskLocal(member, "sid") { local }
            assertEquals(local, sync.deskLocal(member, "sid"))
            val fresh = sync.refresh()
            assertEquals(DeskLocal(), sync.deskLocal(fresh, "sid"))
            try { sync.deskLocal(member, "sid") { local }; fail() } catch (_: IllegalArgumentException) { }
            assertNull(db.archive().read(member.key, "desk"))
        } finally { db.close() }
    }

    /** 原文撤回、旧服务和配对切换不能留下引用，迟到的响应不能复活旧数据。 */
    @Test fun chatMarkersCleanUpAndLateResponses(): Unit = runTest {
        val app = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(app, LoomiDatabase::class.java).build()
        try {
            val api = mock(Api::class.java)
            val storage = mock(Storage::class.java)
            `when`(storage.open()).thenReturn(db)
            `when`(api.sessions).thenReturn(flowOf(Session(User("me", gender = "female"), "sid", "", "", 0)))
            val pair = Couple("pair", status = "active", partnerId = "other")
            `when`(api.couple()).thenReturn(pair, pair.copy(id = "new"))
            val sync = Sync(api, storage, app, StandardTestDispatcher(testScheduler))
            val member = sync.refresh()
            val key = member.key
            val dao = db.timeline()
            val original = Message("mid", "pair", "other", "client", 1, "text", "private")
            dao.receive(key, listOf(original))
            val pin = Marker("mid", 1, 0)
            sync.markers.local(member, "sid", pin, pin = true, remove = false)
            val board = MarkerBoard(listOf(pin), emptyList(), false)
            `when`(api.chatMarkers("sid", "pair")).thenAnswer { throw RequestFailure(404, "old") }.thenReturn(board)
            try { sync.markers.remote(member, "sid"); fail() } catch (e: RequestFailure) { assertEquals(404, e.status) }
            assertEquals(listOf(pin), dao.markerBook(key).pins)
            assertTrue(dao.markerBook(key).remote.pins.isEmpty())
            sync.markers.remote(member, "sid")
            assertEquals(board, dao.markerBook(key).remote)
            assertFalse(dao.metadata(key, "chat.markers")!!.contains("private"))
            dao.markRecalled(key, "mid", 42)
            sync.markers.remote(member, "sid")
            assertEquals(ChatMarkers(), dao.markerBook(key))
            try { sync.markers.local(member, "sid", pin, pin = true, remove = false); fail() }
            catch (_: IllegalArgumentException) { }
            dao.index(Snapshot("other/pair", "chat.markers", codec.encodeToString(ChatMarkers(pins = listOf(pin)))))
            sync.refresh()
            try { sync.markers.remote(member, "sid"); fail() } catch (_: IllegalArgumentException) { }
            assertNull(dao.metadata(key, "chat.markers"))
            assertEquals(listOf(pin), dao.markerBook("other/pair").pins)
        } finally { db.close() }
    }

    /** 模拟撤回事务刚提交便被杀进程，复用数据库再启动，其他导出件保持可读。 */
    @Test fun recoverPendingMediaAndVerifyOldServerSource(): Unit = runTest {
        val app = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(app, LoomiDatabase::class.java).build()
        try {
            val api = mock(Api::class.java)
            val storage = mock(Storage::class.java)
            `when`(storage.open()).thenReturn(db)
            `when`(api.sessions).thenReturn(flowOf(Session(User("me", gender = "female"), "sid", "", "", 0)))
            val pair = Couple("pair", status = "active", partnerId = "other")
            `when`(api.couple()).thenReturn(pair, pair, pair, pair.copy(id = "new"))
            val io = StandardTestDispatcher(testScheduler)
            val sync = Sync(api, storage, app, io)
            val key = sync.refresh().key
            val dao = db.timeline()
            val original = Message("mid", "pair", "other", "client", 1, "voice", mediaId = "audio", readAt = 1)
            val second = original.copy(id = "two", clientMsgId = "c2", seq = 2, mediaId = "audio2")
            dao.receive(key, listOf(original, second))
            fun file(path: String) = app.cacheDir.resolve(path).also { it.parentFile!!.mkdirs(); it.writeText("copy") }
            val audio = file("session-media/$key/audio.bin")
            // 进程被终止，未撤回原件的历史识别临时文件也不能留下。
            val interrupted = file("session-media/$key/photo.ocr/image-text-42.part")
            val partial = file("session-media/$key/audio.download-1.part")
            // 无法删除的同名目录模拟第一次回收失败。重试标记必须保留至目录可被清理。
            val blocked = file("session-media/$key/audio.download-2.part/block")
            val anonymous = file("session-media/$key/media-123.part")
            val otherPartial = file("media-downloads/$key/plaza-media/media-456.part")
            val unrecognized = file("session-media/$key/annual-keep.part")
            val oldReceipt = file("receipt123.bin")
            val receipt = file("receipt-drafts/$key/receipt-old.bin")
            val active = file("receipt-drafts/$key/receipt-active.bin")
            val borrowing = MediaUse.pin(active)
            val originalPhoto = file("session-media/$key/photo.bin")
            fun exported(owner: String, id: String) = app.chatExportDirectory(app.cacheDir.resolve("session-media/$owner/$id.bin"))
                .resolve("rand/doc").also { it.parentFile!!.mkdirs(); it.writeText("export") }
            val exported = exported(key, "audio")
            val retained = exported(key, "another")
            val other = exported("other/pair", "audio")
            dao.markRecalled(key, "mid", 3)
            val restarted = Sync(api, storage, app, io)
            restarted.refresh()
            assertFalse(interrupted.exists())
            assertFalse(partial.exists())
            assertFalse(anonymous.exists())
            assertFalse(otherPartial.exists())
            assertTrue(unrecognized.isFile)
            assertFalse(oldReceipt.exists() || receipt.exists())
            assertTrue(active.isFile)
            assertFalse(dao.pendingPurges().isEmpty())
            assertTrue(blocked.delete())
            restarted.refresh()
            assertTrue(dao.pendingPurges().isEmpty())
            assertTrue(active.isFile)
            borrowing.close()
            assertTrue(originalPhoto.exists())
            assertFalse(audio.exists())
            assertFalse(exported.exists())
            assertTrue(retained.exists())
            assertTrue(other.exists())
            `when`(api.scheduledHistory("sid", 1)).thenReturn(listOf(second.copy(recalledAt = 4)))
            try {
                restarted.saveStars(key, "sid", local = ChatStar("two", 2, false, "old"))
                fail()
            } catch (e: RequestFailure) { assertEquals(410, e.status) }
            assertTrue(dao.stars(key).first().isEmpty())
            assertEquals(4L, codec.decodeFromString<Message>(dao.storedPayload(key, 2)!!).recalledAt)
            restarted.refresh()
            assertFalse(retained.exists())
            assertFalse(active.exists())
            assertTrue(other.exists())
        } finally { db.close() }
    }

    /** 老接口的宽泛 404 和空对象都映射成空关系，不能当作解除证明。 */
    @Test fun missingCoupleAloneDoesNotPurge(): Unit = runTest {
        val app = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(app, LoomiDatabase::class.java).build()
        try {
            val api = mock(Api::class.java)
            val storage = mock(Storage::class.java)
            `when`(storage.open()).thenReturn(db)
            `when`(api.sessions).thenReturn(flowOf(Session(User("me", gender = "female"), "sid", "", "", 0)))
            `when`(api.couple()).thenReturn(Couple())
            `when`(api.confirmUnpaired("sid")).thenReturn(false, true)
            val sync = Sync(api, storage, app, StandardTestDispatcher(testScheduler))
            val key = "me/pair"
            db.timeline().enqueue(Outbox("pending", key, "draft"))
            val sections = listOf("posts", "reactions", "plaza-revision", "capsules", "wishes", "receipt.late", "chat.read.progress", "future-section")
            for (name in sections) {
                db.archive().put(Snapshot(key, name, "old"))
                db.archive().put(Snapshot("me2/pair", name, "other"))
            }
            sync.refresh()
            assertNotNull(db.timeline().next(key))
            for (name in sections) assertEquals("old", db.archive().read(key, name))
            sync.refresh()
            assertNull(db.timeline().next(key))
            // 清档后空版本再次匹配，旧请求仍必须被配对锁拒绝。
            assertFalse(sync.savePlaza(key, null, emptyList(), emptyList()))
            assertFalse(sync.saveHome(key, emptyList(), emptyList()))
            sync.removePost(key, "late")
            sync.saveReadingSnapshot(Snapshot(key, "receipt.late", "42"))
            sync.saveReadingSnapshot(Snapshot(key, "chat.read.progress", "1,1,1"))
            for (name in sections) {
                assertNull(name, db.archive().read(key, name))
                assertEquals("other", db.archive().read("me2/pair", name))
            }
        } finally { db.close() }
    }

    /** 只有当前登录在线确认的配对变更才能清档，失败、冷静期和退出均保留历史。 */
    @Test fun archiveOnlyAfterConfirmation(): Unit = runTest {
        val app = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(app, LoomiDatabase::class.java).build()
        try {
            val api = mock(Api::class.java)
            val storage = mock(Storage::class.java)
            `when`(storage.open()).thenReturn(db)
            val session = Session(User("me", gender = "female"), "sid", "", "", 0)
            `when`(api.sessions).thenReturn(flowOf(session))
            val pair = Couple("pair", status = "active", partnerId = "other")
            `when`(api.couple()).thenReturn(pair, pair.copy(status = "cooling_off"))
                .thenThrow(IllegalStateException("offline")).thenReturn(pair.copy(id = "new"))
            val sync = Sync(api, storage, app, StandardTestDispatcher(testScheduler))
            val first = sync.refresh()
            val dao = db.timeline()
            val key = first.key
            val row = Message("mid", "pair", "other", "client", 1, "text", "secret")
            dao.receive(key, listOf(row))
            dao.enqueue(Outbox("queued", key, "draft"))
            dao.receive("other/pair", listOf(row))
            val staged = app.noBackupFilesDir.resolve("chat-media/$key")
            staged.mkdirs()
            staged.resolve("file").writeText("temporary")
            val drafts = app.getSharedPreferences("loomi_chat_drafts", Application.MODE_PRIVATE)
            drafts.edit().putString(key, "secret").apply()
            val star = ChatStar("mid", 1, false, "private")
            `when`(api.scheduledHistory("sid", 0)).thenReturn(listOf(row))
            sync.saveStars(key, "sid", local = star)
            sync.refresh()
            assertEquals(1, dao.stars(key).first().size)
            try { sync.refresh(); fail() } catch (_: IllegalStateException) {}
            `when`(api.sessions).thenReturn(flowOf(null))
            sync.refresh()
            assertNotNull(dao.storedPayload(key, 1))
            assertNotNull(dao.next(key))
            assertTrue(staged.exists())
            assertTrue(drafts.contains(key))
            `when`(api.sessions).thenReturn(flowOf(session))
            db.archive().savePosts("me/new", listOf(Post(id = "keep")))
            dao.receive("me/new", listOf(row.copy(coupleId = "new")))
            sync.refresh()
            assertTrue(dao.stars(key).first().isEmpty())
            assertNull(dao.storedPayload(key, 1))
            assertNull(dao.last(key))
            assertNull(dao.next(key))
            assertFalse(staged.exists())
            assertFalse(drafts.contains(key))
            assertNotNull(dao.storedPayload("other/pair", 1))
            assertNotNull(dao.storedPayload("me/new", 1))
            assertEquals("keep", db.archive().posts("me/new")!!.single().id)
        } finally { db.close() }
    }

    /** 本机标签、线上冲突、过期写入、断线已读撤回与解配。 */
    @Test fun chatStarMigrationAndRecall(): Unit = runTest {
        val app = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(app, LoomiDatabase::class.java).build()
        try {
            val api = mock(Api::class.java)
            val storage = mock(Storage::class.java)
            `when`(storage.open()).thenReturn(db)
            `when`(api.sessions).thenReturn(flowOf(Session(User("me", gender = "female"), "sid", "", "", 0)))
            val pair = Couple("pair", status = "active", partnerId = "other")
            `when`(api.couple()).thenReturn(pair, pair.copy(id = "new"))
            val sync = Sync(api, storage, app, StandardTestDispatcher(testScheduler))
            val member = sync.refresh()
            val key = member.key
            val dao = db.timeline()
            val original = Message("mid", "pair", "other", "client", 1, "image", "secret",
                mediaId = "original", readAt = 1, attachmentsJson = """[{"media_id":"original","thumb_id":"small","kind":"image","name":"a","mime":"image/png","size_bytes":2}]""")
            val cache = app.cacheDir.resolve("session-media/$key")
            cache.mkdirs()
            cache.resolve("small.bin").writeText("a")
            // 下载时进程中断，后续收到撤回也要清掉尚未识别的原图。
            val pending = cache.resolve("original.ocr")
            pending.mkdirs()
            pending.resolve("staged.part").writeText("a")
            dao.receive(key, listOf(original))
            val star = ChatStar("mid", 1, false, "private")
            `when`(api.scheduledHistory("sid", 0)).thenReturn(listOf(original))
            sync.saveStars(key, "sid", local = star)
            assertTrue(dao.stars("other/pair").first().isEmpty())
            try { sync.saveStars(key, "obsolete", local = star); fail() } catch (_: IllegalArgumentException) {}
            val remote = listOf(star.copy(tags = "online", revision = "r"))
            sync.saveStars(key, "sid", remote = remote)
            assertEquals(2, dao.stars(key).first().size)
            sync.saveStars(key, "sid", remote = remote, before = star)
            assertEquals(1, dao.stars(key).first().size)
            `when`(api.chatRecalls("sid", "pair", 0)).thenReturn(listOf(ChatRecall("mid", 1, 7)))
            sync.reconcileRecalls(member, "sid")
            assertFalse(cache.resolve("small.bin").exists())
            assertFalse(pending.exists())
            assertTrue(dao.stars(key).first().isEmpty())
            sync.saveStars(key, "sid", remote = remote)
            assertTrue(dao.stars(key).first().isEmpty())
            try { sync.saveStars(key, "sid", local = star); fail() } catch (_: IllegalArgumentException) {}
            dao.receive(key, listOf(original.copy(id = "two", seq = 2)))
            `when`(api.scheduledHistory("sid", 1)).thenReturn(listOf(original.copy(id = "two", seq = 2)))
            sync.saveStars(key, "sid", local = star.copy(message = "two", seq = 2))
            sync.refresh()
            assertTrue(dao.stars(key).first().isEmpty())
            try { sync.saveStars(key, "sid", local = star); fail() } catch (_: IllegalArgumentException) {}
        } finally { db.close() }
    }

    /** 先收到撤回、迟到回执、重复漫游均不得恢复原文或关联。 */
    @Test fun recallIsPermanentAndScoped(): Unit = runTest {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), LoomiDatabase::class.java).build()
        try {
            val dao = db.timeline()
            val owner = "me/pair"
            val original = Message("mid", "pair", "other", "client", 9, "quote", "secret",
                mediaId = "file", quoteTxNote = "secret", quotePostExcerpt = "secret",
                quoteQuestionAnswersJson = "secret", botCard = "secret", attachmentsJson = "secret")
            val quote = Message("reply", "pair", "me", "reply", 10, "quote", "reply", quoteMsgId = "mid")
            dao.receive("other/pair", listOf(original))
            dao.enqueue(Outbox("pending", owner, codec.encodeToString(Outgoing("pending", "quote", "draft", quoteMsgId = "mid"))))
            dao.markRecalled(owner, "mid", 3)
            dao.receive(owner, listOf(quote, original))
            dao.receive(owner, listOf(original, quote))
            val pending = codec.decodeFromString<Outgoing>(requireNotNull(dao.next(owner)).payload)
            assertTrue(pending.quoteMsgId.isBlank())
            assertEquals("draft", pending.contentMd)
            assertFalse(dao.storedPayload(owner, 9)!!.contains("secret"))
            assertTrue(dao.storedPayload("other/pair", 9)!!.contains("secret"))
            assertNull(codec.decodeFromString<Message>(dao.storedPayload(owner, 10)!!).quoteMsgId)
            dao.receive(owner, listOf(original.copy(id = "new", seq = 11)))
            dao.receive(owner, listOf(original.copy(id = "new", seq = 11, recalledAt = 4)))
            assertFalse(dao.storedPayload(owner, 11)!!.contains("secret"))
        } finally { db.close() }
    }

    /** 冷静期只读，换配对时清理本人的设置、纪念缓存，不影响其他账号。 */
    @Test fun lifeHomeHonorsPairLockAndOnlyCountsOwnFailures(): Unit = runTest {
        val app = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(app, LoomiDatabase::class.java).build()
        try {
            val api = mock(Api::class.java)
            val storage = mock(Storage::class.java)
            `when`(storage.open()).thenReturn(db)
            `when`(api.sessions).thenReturn(flowOf(Session(User("me", gender = "female"), "sid", "", "", 0)))
            val pair = Couple("pair", status = "active", partnerId = "other")
            `when`(api.couple()).thenReturn(pair, pair.copy(status = "cooling_off"), pair.copy(id = "new"))
            val sync = Sync(api, storage, app, StandardTestDispatcher(testScheduler))
            val owner = sync.refresh().key
            val dao = db.archive()
            dao.put(Snapshot(owner, "device-calendar", "secret"))
            val record = LineRecord(LineKind.Three, listOf(0, 1), LinePhase.Playing)
            try { sync.editLines(owner, "old") { listOf(record) }; fail() } catch (_: IllegalArgumentException) {}
            assertEquals(listOf(record), sync.editLines(owner, "sid") { listOf(record) })
            assertEquals(listOf(record), sync.editLines(owner, "sid") { it })
            try { sync.editLines(owner, "sid") { listOf(record.copy(moves = listOf(1,1))) }; fail() } catch (_: IllegalArgumentException) {}
            dao.put(Snapshot("other/pair", "line-records", "other"))
            dao.put(Snapshot("other/pair", "life-home", "other"))
            val plan = Plan("私有", "2026-01-01", "09:00", "10:00", "UTC")
            val local = PersonalPlan(CalendarItem("one", "me", 0, PlanStatus.Private, plan))
            assertEquals(listOf(local), sync.editCalendar(owner, "sid") { listOf(local) })
            try { sync.editCalendar(owner, "stale") { emptyList() }; fail() } catch (_: IllegalArgumentException) { }
            dao.put(Snapshot("other/pair", "travel", "other"))
            val stop = TravelStop("trip", "公园", TravelKind.Sight, 100, 200, "UTC")
            assertEquals(listOf(stop), sync.editTravel(owner, "sid") { listOf(stop) })
            try { sync.editTravel(owner, "stale") { emptyList() }; fail() } catch (_: IllegalArgumentException) {}
            try { sync.editTravel("other/pair", "sid") { emptyList() }; fail() } catch (_: IllegalArgumentException) {}
            assertEquals(listOf(stop), sync.editTravel(owner, "sid") { it })
            val favorite = Favorite("a", "礼物", url = "https://example.org", tags = "生日", note = "仅本人")
            val extra = Favorite("b", "书")
            val picture = "dGVzdA=="
            val keepPhoto = "favorite-photo/a"
            dao.put(Snapshot("other/pair", keepPhoto, "other"))
            suspend fun edit(action: FavoriteChange): List<Favorite> = sync.editFavorites(owner, "sid", action)
            val source = edit(FavoriteChange.Save(null, favorite, picture)).single()
            assertNotNull(source.photo)
            assertEquals(picture, sync.favoritePhoto(owner, "sid", source))
            try { sync.favoritePhoto("other/pair", "sid", source); fail() } catch (_: IllegalArgumentException) {}
            try { sync.editFavorites(owner, "stale", FavoriteChange.Load); fail() } catch (_: IllegalArgumentException) {}
            try { edit(FavoriteChange.Save(null, extra.copy(url = favorite.url))); fail() } catch (_: IllegalArgumentException) {}
            val linked = edit(FavoriteChange.Trip(source, stop, true)).single()
            assertEquals(stop.id, linked.trip)
            assertEquals(listOf(stop), sync.editTravel(owner, "sid") { it })
            val detached = edit(FavoriteChange.Detach(linked, true)).single()
            assertNull(detached.trip)
            val destination = stop.copy(id = "new", title = favorite.title)
            val added = edit(FavoriteChange.Trip(detached, destination, false)).single()
            assertEquals("new", added.trip)
            try { edit(FavoriteChange.Trip(detached, destination.copy(id = "replay"), false)); fail() } catch (_: IllegalArgumentException) {}
            assertEquals(2, sync.editTravel(owner, "sid") { it }.size)
            sync.editTravel(owner, "sid") { it - destination }
            val pruned = edit(FavoriteChange.Load).single()
            assertNull(pruned.trip)
            val item = Todo("礼物", shopping = Product("购物清单", "1", "件"))
            val bought = edit(FavoriteChange.Shop(pruned, item)).single()
            val draft = sync.editTodos(owner, "sid") { it }.drafts.single()
            assertEquals(TodoItem(bought.product!!, "me", 0, item), draft)
            assertFalse(dao.read(owner, "todos")!!.contains("仅本人"))
            assertFalse(dao.read(owner, "todos")!!.contains("example.org"))
            edit(FavoriteChange.Save(null, extra))
            try { edit(FavoriteChange.Shop(extra, item)); fail() } catch (_: IllegalArgumentException) {}
            val also = edit(FavoriteChange.Shop(extra, item, draft.id)).single { it.id == extra.id }
            assertEquals(draft.id, also.product)
            sync.editTodos(owner, "sid") { it.copy(drafts = emptyList()) }
            assertTrue(edit(FavoriteChange.Load).all { it.product == null })
            val saved = edit(FavoriteChange.Load).single { it.id == source.id }
            edit(FavoriteChange.Delete(saved))
            assertNull(dao.read(owner, keepPhoto))
            edit(FavoriteChange.Save(null, favorite, picture))
            val habit = Habit("id", "me", HabitRule("喝水", "UTC"), "2026-12-18")
            assertEquals(listOf(habit), sync.editHabits(owner, "sid") { listOf(habit) })
            try { sync.editHabits(owner, "stale") { emptyList() }; fail() } catch (_: IllegalArgumentException) {}
            try { sync.editHabits(owner, "sid") { listOf(habit.copy(owner = "other")) }; fail() } catch (_: IllegalArgumentException) {}
            assertEquals(listOf(habit), sync.editHabits(owner, "sid") { it })
            val chore = Chore("id", "me", "洗碗", "UTC", 1, "2026-12-18")
            assertEquals(listOf(chore), sync.editChores(owner, "sid") { listOf(chore) })
            try { sync.editChores(owner, "stale") { emptyList() }; fail() } catch (_: IllegalArgumentException) {}
            try { sync.editChores(owner, "sid") { listOf(chore.copy(points = 10)) }; fail() } catch (_: IllegalArgumentException) {}
            assertEquals(listOf(chore), sync.editChores(owner, "sid") { it })
            val file = Exchange(listOf(Todo("个人"), Todo("个人")), listOf(plan, plan.copy(end = "12:00")))
            val inserted = sync.importExchange(owner, "sid", file)
            assertEquals(2, inserted)
            assertEquals(0, sync.importExchange(owner, "sid", file))
            val copy = sync.editTodos(owner, "sid") { it }.drafts.single()
            assertEquals(TodoItem(copy.id, "me", 0, Todo("个人")), copy)
            assertTrue(sync.editCalendar(owner, "sid") { it }.last().let {
                it.item.owner == "me" && it.item.id != "one" && it.item.status == PlanStatus.Private && it.minutes == 0
            })
            try { sync.importExchange(owner, "stale", file); fail() } catch (_: IllegalArgumentException) {}
            sync.saveLifeHome(owner, "mine")
            sync.saveDates(owner, listOf(Entry("date")))
            db.timeline().enqueue(Outbox("1", owner, "", failed = true))
            db.timeline().enqueue(Outbox("2", owner, ""))
            db.timeline().enqueue(Outbox("3", "other/pair", "", failed = true))
            assertEquals(1, db.timeline().failedCount(owner).first())
            sync.refresh()
            try { sync.saveLifeHome(owner, "denied"); fail() } catch (_: IllegalArgumentException) { }
            try { sync.editCalendar(owner, "sid") { emptyList() }; fail() } catch (_: IllegalArgumentException) { }
            assertTrue(dao.read(owner, "calendar")!!.contains("私有"))
            assertEquals("mine", dao.read(owner, "life-home"))
            sync.refresh()
            try { sync.saveLifeHome(owner, "late"); fail() } catch (_: IllegalArgumentException) { }
            try { sync.saveDates(owner, emptyList()); fail() } catch (_: IllegalArgumentException) { }
            assertNull(dao.read(owner, "calendar"))
            assertNull(dao.read(owner, "todos"))
            assertNull(dao.read(owner, "favorites"))
            assertNull(dao.read(owner, keepPhoto))
            assertEquals("other", dao.read("other/pair", keepPhoto))
            try { sync.editFavorites(owner, "sid", FavoriteChange.Load); fail() } catch (_: IllegalArgumentException) {}
            assertNull(dao.read(owner, "travel"))
            assertEquals("other", dao.read("other/pair", "travel"))
            try { sync.editTravel(owner, "sid") { listOf(stop) }; fail() } catch (_: IllegalArgumentException) {}
            assertNull(dao.read(owner, "habits"))
            assertNull(dao.read(owner, "chores"))
            assertNull(dao.read(owner, "device-calendar"))
            try { sync.editLines(owner, "sid") { listOf(record) }; fail() } catch (_: IllegalArgumentException) {}
            assertNull(dao.read(owner, "line-records"))
            assertEquals("other", dao.read("other/pair", "line-records"))
            assertNull(dao.read(owner, "life-home"))
            assertNull(dao.anniversaries(owner))
            assertEquals("other", dao.read("other/pair", "life-home"))
        } finally {
            db.close()
        }
    }

    /** 两页未读中仅末条在离线期间撤回，没有新消息也必须清除正文、未读和通知。 */
    @Test fun reconnectReconcilesCachedUnreadBeyondFirstPage() = runTest {
        val app = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(app, LoomiDatabase::class.java).build()
        try {
            val api = mock(Api::class.java)
            val storage = mock(Storage::class.java)
            `when`(storage.open()).thenReturn(db)
            `when`(api.sessions).thenReturn(flowOf(Session(User("me", gender = "female"), "sid", "", "", 0)))
            `when`(api.couple()).thenReturn(Couple("pair", status = "active", partnerId = "other"))
            val sync = Sync(api, storage, app, StandardTestDispatcher(testScheduler))
            val member = sync.refresh()
            val rows = (1L..101L).map { n ->
                Message(id = "m$n", clientMsgId = "c$n", senderId = "other", seq = n,
                    coupleId = "pair", msgType = "text", contentMd = "old")
            }
            val dao = db.timeline()
            dao.receive(member.key, rows)
            val removed = rows.last().copy(recalledAt = 42L, contentMd = "")
            `when`(api.history(0)).thenReturn(rows.take(100))
            `when`(api.history(100)).thenReturn(listOf(removed))
            `when`(api.history(101)).thenReturn(emptyList())
            val notices = mutableListOf<ChatNotice>()
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { sync.chatNotices.toList(notices) }
            // 同一配对的在线状态更新不会重建阅读会话。
            `when`(api.couple()).thenReturn(member.pair.copy(partnerOnline = true))
            sync.refresh()
            sync.catchUp(member)
            testScheduler.runCurrent()
            assertEquals((1L..100L).toList(), dao.unreadSequences(member.key, "other", 0).first())
            assertEquals(removed, codec.decodeFromString<Message>(requireNotNull(dao.storedPayload(member.key, 101))))
            assertEquals(listOf(ChatNotice.Recall("pair", "m101")), notices)
            assertEquals(101L, dao.last(member.key))
        } finally {
            db.close()
        }
    }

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
