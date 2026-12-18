package com.anki.loomi

import android.Manifest
import android.app.Application
import android.content.*
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import androidx.room.Room
import com.anki.loomi.database.LoomiDatabase
import com.anki.loomi.database.Storage
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.*
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import org.robolectric.shadows.ShadowContentResolver
import java.time.LocalDate

/** 使用真实筛选条件测试 Provider 边界；机主同名日历始终存在。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class DeviceCalendarProviderTest {
    private class Provider(val db: SQLiteDatabase) : ContentProvider() {
        var failRead = false
        var reads = 0
        var onRead: (() -> Unit)? = null
        override fun getType(uri: Uri): String? = null
        override fun onCreate(): Boolean = true
        private fun table(uri: Uri): String = if (uri.pathSegments.first() == "calendars") "calendars" else "events"
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
            selectionArgs: Array<out String>?, sortOrder: String?): Cursor? {
            reads++
            onRead?.invoke()
            if (failRead) return null
            return db.query(table(uri), projection, selection, selectionArgs, null, null, sortOrder)
        }
        override fun insert(uri: Uri, values: ContentValues?): Uri =
            ContentUris.withAppendedId(uri, db.insertOrThrow(table(uri), null, values))
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
            db.update(table(uri), values, selection, selectionArgs)
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
            db.delete(table(uri), selection, selectionArgs)
    }

    /** 重试、并发更改、拒绝和失权均不能覆盖或重建同名日历。 */
    @Test fun twoWayCalendarRespectsPermissionPairAndStalePreview(): Unit = runTest {
        val app = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(app, LoomiDatabase::class.java).build()
        val system = SQLiteDatabase.create(null as SQLiteDatabase.CursorFactory?)
        try {
            system.execSQL("""CREATE TABLE calendars (_id INTEGER PRIMARY KEY, account_name, account_type,
                name, ownerAccount, calendar_displayName, calendar_access_level, calendar_color,
                calendar_timezone, visible, sync_events, deleted INTEGER DEFAULT 0)""")
            system.execSQL("""CREATE TABLE events (_id INTEGER PRIMARY KEY, calendar_id INTEGER, _sync_id,
                title TEXT, dtstart INTEGER, dtend INTEGER, eventTimezone, eventEndTimezone,
                deleted INTEGER DEFAULT 0, allDay INTEGER DEFAULT 0, rrule, rdate, original_id, eventStatus)""")
            system.execSQL("INSERT INTO calendars VALUES(1,'other','LOCAL','loomi','other','恋屿',0,0,'UTC',1,1,0)")
            system.execSQL("INSERT INTO events (_id,calendar_id,title,dtstart,dtend,eventTimezone) VALUES(1,1,'其他',1797584400000,1797588000000,'UTC')")
            val provider = Provider(system)
            provider.attachInfo(app, ProviderInfo().apply { authority = CalendarContract.AUTHORITY })
            ShadowContentResolver.registerProviderInternal(CalendarContract.AUTHORITY, provider)
            val api = mock(Api::class.java)
            val storage = mock(Storage::class.java)
            `when`(storage.open()).thenReturn(db)
            `when`(api.sessions).thenReturn(flowOf(Session(User("me", gender = "female"), "sid", "", "", 0)))
            val pair = Couple("pair", status = "active", partnerId = "other")
            `when`(api.couple()).thenReturn(pair, pair.copy(id = "new"))
            val sync = Sync(api, storage, app, StandardTestDispatcher(testScheduler))
            val key = sync.refresh().key
            val date = LocalDate.of(2026, 12, 18)
            val plan = Plan("夜班", date.toString(), "22:00", "07:00", "UTC")
            val item = CalendarItem("one", "me", 0, PlanStatus.Private, plan)
            sync.editCalendar(key, "sid") { listOf(PersonalPlan(item, 30)) }
            suspend fun scan(choice: DeviceChoice? = null) = sync.deviceCalendar(key, "sid", date, choice)
            val permissions = arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
            shadowOf(app).denyPermissions(*permissions)
            try { scan(); fail() } catch (_: SecurityException) { }
            assertEquals(0, provider.reads)
            shadowOf(app).grantPermissions(*permissions)
            val export = DeviceChoice(scan().single(), DeviceDirection.ToSystem)
            assertTrue(scan(export).isEmpty())
            assertTrue(scan().isEmpty())
            // 模拟系统重建成功，收到结果后撤权，关联尚未更新。
            system.execSQL("UPDATE events SET _id=8 WHERE calendar_id=2")
            val rebind = scan().single()
            assertEquals(DeviceDifference.Recover, rebind.difference)
            assertTrue(scan(DeviceChoice(rebind, DeviceDirection.ToSystem)).isEmpty())
            assertTrue(scan().isEmpty())
            // 结束时区单独变化时不能覆盖系统内容，全天和系统系列同样计入提示。
            val changed = item.copy(plan = plan.copy(title = "本机改名"))
            sync.editCalendar(key, "sid") { listOf(PersonalPlan(changed, 30)) }
            val unsafe = DeviceChoice(scan().single(), DeviceDirection.ToSystem)
            system.execSQL("UPDATE events SET eventEndTimezone='Asia/Tokyo' WHERE calendar_id=2")
            try { scan(unsafe); fail() } catch (_: IllegalArgumentException) { }
            system.execSQL("INSERT INTO events (calendar_id,title,dtstart,dtend,eventTimezone,allDay) VALUES(2,'全天',1797584400000,1797588000000,'UTC',1)")
            system.execSQL("INSERT INTO events (calendar_id,title,dtstart,dtend,eventTimezone,rrule) VALUES(2,'定期',1797584400000,1797588000000,'UTC','FREQ=DAILY')")
            val skipped = sync.devicePreview(key, "sid", date)
            assertEquals(3, skipped.unsupported)
            assertTrue(skipped.changes.isEmpty())
            system.rawQuery("SELECT title,eventEndTimezone FROM events WHERE calendar_id=2 ORDER BY _id", null).use {
                assertTrue(it.moveToNext())
                assertEquals("夜班", it.getString(0))
                assertEquals("Asia/Tokyo", it.getString(1))
            }
            system.execSQL("DELETE FROM events WHERE calendar_id=2 AND (allDay=1 OR rrule IS NOT NULL)")
            sync.editCalendar(key, "sid") { listOf(PersonalPlan(item, 30)) }
            system.execSQL("UPDATE events SET title='改期',eventEndTimezone='UTC' WHERE calendar_id=2")
            val stale = DeviceChoice(scan().single(), DeviceDirection.ToApp)
            system.execSQL("UPDATE events SET title='再次改期' WHERE calendar_id=2")
            try { scan(stale); fail() } catch (_: IllegalArgumentException) { }
            assertEquals(item, sync.editCalendar(key, "sid") { it }.single().item)
            assertTrue(scan(DeviceChoice(scan().single(), DeviceDirection.ToApp)).isEmpty())
            val read = sync.editCalendar(key, "sid") { it }.single()
            assertEquals("再次改期", read.item.plan.title)
            assertEquals(30, read.minutes)
            provider.failRead = true
            try { scan(); fail() } catch (_: IllegalStateException) { }
            provider.failRead = false
            provider.onRead = { shadowOf(app).denyPermissions(Manifest.permission.WRITE_CALENDAR) }
            val previous = provider.reads
            try { scan(); fail() } catch (_: SecurityException) { }
            assertEquals(previous + 1, provider.reads)
            provider.onRead = null
            val count = provider.reads
            shadowOf(app).denyPermissions(Manifest.permission.WRITE_CALENDAR)
            try { scan(); fail() } catch (_: SecurityException) { }
            assertEquals(count, provider.reads)
            shadowOf(app).grantPermissions(*permissions)
            system.execSQL("INSERT INTO events (calendar_id,title,dtstart,dtend,eventTimezone) VALUES(2,'新建',1797584400000,1797588000000,'UTC')")
            assertTrue(scan(DeviceChoice(scan().single(), DeviceDirection.ToApp)).isEmpty())
            assertEquals(2, sync.editCalendar(key, "sid") { it }.size)
            sync.editCalendar(key, "sid") { it.filterNot { row -> row.item.id == "one" } }
            val delete = scan().single()
            assertEquals(DeviceDifference.Delete, delete.difference)
            assertTrue(scan(DeviceChoice(delete, DeviceDirection.ToSystem)).isEmpty())
            system.rawQuery("SELECT title FROM events ORDER BY _id", null).use {
                assertEquals(2, it.count)
                assertTrue(it.moveToNext())
                assertEquals("其他", it.getString(0))
            }
            // 系统端改动已上传日程必须沿用 L02 的版本校验，冲突不能擦除本地内容。
            val cloud = item.copy(id = "cloud", revision = 2L)
            sync.editCalendar(key, "sid") { it + PersonalPlan(cloud) }
            assertTrue(scan(DeviceChoice(scan().single(), DeviceDirection.ToSystem)).isEmpty())
            system.execSQL("UPDATE events SET title='上云' WHERE title='夜班' AND calendar_id=2")
            val incoming = DeviceChoice(scan().single(), DeviceDirection.ToApp)
            val updated = plan.copy(title = "上云")
            val request = CalendarChange("pair", cloud.id, 2, PlanAction.Save, updated)
            `when`(api.changeCalendar(request, "sid")).thenReturn(CalendarBook("pair", listOf(cloud)),
                CalendarBook("pair", listOf(cloud.copy(plan = updated, revision = 3L))))
            try { scan(incoming); fail() } catch (_: IllegalArgumentException) { }
            assertEquals(cloud, sync.editCalendar(key, "sid") { it }.last().item)
            assertTrue(scan(incoming).isEmpty())
            assertEquals(3L, sync.editCalendar(key, "sid") { it }.last().item.revision)
            // 被第三方替换的日历即使保留原行号，也必须拒绝再次读取事件。
            system.execSQL("UPDATE calendars SET ownerAccount='changed' WHERE _id=2")
            val before = provider.reads
            try { scan(); fail() } catch (_: IllegalStateException) { }
            assertEquals(before + 1, provider.reads)
            val next = sync.refresh().key
            assertTrue(sync.deviceCalendar(next, "sid", date).isEmpty())
            try { scan(); fail() } catch (_: IllegalArgumentException) { }
        } finally {
            system.close()
            db.close()
        }
    }
}
