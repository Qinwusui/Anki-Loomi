package com.anki.loomi.sync

import android.Manifest
import android.content.ContentProviderOperation
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.CancellationSignal
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars as C
import android.provider.CalendarContract.Events as E
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import java.time.ZoneId
import kotlin.coroutines.resume

/** 仅允许本机专用账号。系统日历显示名可重复，不能用它定位、认领或重建已有日历。 */
internal class LocalCalendarProvider(private val context: Context, private val account: String) {
    private val resolver = context.contentResolver
    private val owner = "${C.ACCOUNT_NAME}=? AND ${C.ACCOUNT_TYPE}=? AND ${C.NAME}=? AND ${C.OWNER_ACCOUNT}=? AND ${C.DELETED}=0"
    private val args = arrayOf(account, CalendarContract.ACCOUNT_TYPE_LOCAL, account, account)
    private fun adapter(uri: Uri): Uri = uri.buildUpon()
        .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
        .appendQueryParameter(C.ACCOUNT_NAME, account)
        .appendQueryParameter(C.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL).build()

    /** 每次访问前及返回后复查双权限，读取失败禁止降级为空列表。 */
    suspend fun checkAccess(): Unit {
        currentCoroutineContext().ensureActive()
        if (context.checkSelfPermission(Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED ||
            context.checkSelfPermission(Manifest.permission.WRITE_CALENDAR) != PackageManager.PERMISSION_GRANTED)
            throw SecurityException()
    }

    private suspend fun <T> read(uri: Uri, columns: Array<String>, where: String, values: Array<String>,
        decode: (Cursor) -> T): List<T> {
        checkAccess()
        val result = suspendCancellableCoroutine<List<T>> { pending ->
            val signal = CancellationSignal()
            pending.invokeOnCancellation { signal.cancel() }
            val cursor = checkNotNull(resolver.query(uri, columns, where, values, null, signal))
            val rows = cursor.use {
                buildList {
                    while (pending.isActive && cursor.moveToNext()) add(decode(cursor))
                }
            }
            pending.resume(rows)
        }
        checkAccess()
        return result
    }

    private suspend fun lookup(): Long? {
        val ids = read(C.CONTENT_URI, arrayOf(C._ID), owner, args) { it.getLong(0) }
        check(ids.size <= 1)
        return ids.singleOrNull()
    }

    /** 首次明确授权后创建空日历。若系统丢失已绑定日历，绝不推导为整批删除。 */
    suspend fun open(expected: Long?): Long {
        val found = lookup()
        if (expected != null) {
            check(expected == found)
            return expected
        }
        if (found != null) return found
        val fields = ContentValues().apply {
            put(C.ACCOUNT_NAME, account)
            put(C.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
            put(C.NAME, account)
            put(C.OWNER_ACCOUNT, account)
            put(C.CALENDAR_DISPLAY_NAME, "恋屿")
            put(C.CALENDAR_ACCESS_LEVEL, C.CAL_ACCESS_OWNER)
            put(C.CALENDAR_TIME_ZONE, ZoneId.systemDefault().id)
            put(C.VISIBLE, 1)
            put(C.SYNC_EVENTS, 1)
        }
        checkAccess()
        val id = ContentUris.parseId(checkNotNull(resolver.insert(adapter(C.CONTENT_URI), fields)))
        check(lookup() == id)
        return id
    }

    /** 仅投影本日历的必要列。未支持的事件仍占用身份，不能当作删除传播。 */
    suspend fun events(id: Long): List<DeviceEvent> {
        check(lookup() == id)
        val columns = arrayOf(E._ID, E._SYNC_ID, E.TITLE, E.DTSTART, E.DTEND, E.EVENT_TIMEZONE,
            E.ALL_DAY, E.RRULE, E.RDATE, E.ORIGINAL_ID, E.STATUS, E.CALENDAR_ID, E.EVENT_END_TIMEZONE)
        val events = read(adapter(E.CONTENT_URI), columns, "${E.CALENDAR_ID}=? AND ${E.DELETED}=0", arrayOf(id.toString())) { c ->
            check(c.getLong(11) == id)
            val zone = c.getString(5)
            val endZone = c.getString(12)
            val timed = (endZone.isNullOrEmpty() || endZone == zone) &&
                !c.isNull(2) && !c.isNull(3) && !c.isNull(4) && zone in ZoneId.getAvailableZoneIds() &&
                c.getInt(6) == 0 && c.getString(7).isNullOrEmpty() && c.getString(8).isNullOrEmpty() &&
                c.isNull(9) && c.getInt(10) != E.STATUS_CANCELED
            val slot = if (timed) DeviceSlot(c.getString(2), c.getLong(3), c.getLong(4), zone) else null
            // 截断到分钟或丢失结束日期会让后续单向改名悄悄改写系统时间。
            val exact = try {
                slot?.plan()
                slot
            } catch (_: IllegalArgumentException) { null }
            DeviceEvent(c.getLong(0), c.getString(1), exact, endZone)
        }
        // 读取期间日历可能被移除，不能将空结果传播为批量删除。
        check(lookup() == id)
        return events
    }

    /** 在同一 Provider 批次中断言归属和旧值，然后只改指定行，保留备注、地点和独立提醒。 */
    suspend fun write(id: Long, change: DeviceChange): DeviceEvent? {
        val old = change.event
        val next = change.app
        val ops = arrayListOf(ContentProviderOperation.newAssertQuery(C.CONTENT_URI)
            .withSelection("$owner AND ${C._ID}=?", args + id.toString())
            .withValue(C._ID, id).withExpectedCount(1).build())
        val uri = adapter(E.CONTENT_URI)
        val fields = ContentValues().apply {
            if (next != null) {
                put(E.TITLE, next.title)
                put(E.DTSTART, next.start)
                put(E.DTEND, next.end)
                put(E.EVENT_TIMEZONE, next.zone)
                if (old == null || old.slot?.zone != next.zone) put(E.EVENT_END_TIMEZONE, next.zone)
            }
        }
        if (old == null) {
            requireNotNull(next)
            ops += ContentProviderOperation.newAssertQuery(E.CONTENT_URI)
                .withSelection("${E.CALENDAR_ID}=? AND ${E._SYNC_ID}=? AND ${E.DELETED}=0",
                    arrayOf(id.toString(), change.token)).withValue(E.CALENDAR_ID, id).withExpectedCount(0).build()
            fields.put(E.CALENDAR_ID, id)
            fields.put(E._SYNC_ID, change.token)
            ops += ContentProviderOperation.newInsert(uri).withValues(fields).build()
        } else {
            val slot = requireNotNull(old.slot)
            val where = "${E.CALENDAR_ID}=? AND ${E._ID}=? AND ${E.DELETED}=0"
            val values = arrayOf(id.toString(), old.id.toString())
            ops += ContentProviderOperation.newAssertQuery(E.CONTENT_URI).withSelection(where, values)
                .withValue(E._SYNC_ID, old.tag).withValue(E.TITLE, slot.title).withValue(E.DTSTART, slot.start)
                .withValue(E.DTEND, slot.end).withValue(E.EVENT_TIMEZONE, slot.zone).withValue(E.ALL_DAY, 0)
                .withValue(E.EVENT_END_TIMEZONE, old.endZone)
                .withValue(E.RRULE, null).withValue(E.RDATE, null).withValue(E.ORIGINAL_ID, null)
                .withExpectedCount(1).build()
            val op = if (next == null) ContentProviderOperation.newDelete(uri)
                else ContentProviderOperation.newUpdate(uri).withValues(fields)
            ops += op.withSelection(where, values).withExpectedCount(1).build()
        }
        checkAccess()
        val result = resolver.applyBatch(CalendarContract.AUTHORITY, ops).last()
        checkAccess()
        if (next == null) return null
        val row = old?.id ?: ContentUris.parseId(checkNotNull(result.uri))
        val endZone = if (old == null || old.slot?.zone != next.zone) next.zone else old.endZone
        return DeviceEvent(row, if (old == null) change.token else old.tag, next, endZone)
    }
}
