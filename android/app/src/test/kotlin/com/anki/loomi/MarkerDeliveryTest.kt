package com.anki.loomi

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import androidx.room.Room
import androidx.work.Configuration
import androidx.work.WorkManager
import com.anki.loomi.database.LoomiDatabase
import com.anki.loomi.database.Snapshot
import com.anki.loomi.database.Storage
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.Sync
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** 实际配对锁、Room、系统通知和下次调度。没有设备交互。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MarkerDeliveryTest {
    @Test fun periodicAndOneTimeWorkDoNotReplayOrCancelNext(): Unit = runTest {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val notifications = app.getSystemService(NotificationManager::class.java)
        WorkManager.initialize(app, Configuration.Builder().build())
        val db = Room.inMemoryDatabaseBuilder(app, LoomiDatabase::class.java).build()
        try {
            val login = Session(User("me", gender = "female"), "sid", "", "", 0)
            val api = mock(Api::class.java)
            val storage = mock(Storage::class.java)
            `when`(storage.open()).thenReturn(db)
            `when`(api.sessions).thenReturn(flowOf(login))
            `when`(api.couple()).thenReturn(Couple("pair", status = "active", partnerId = "other"))
            `when`(api.chatRecalls("sid", "pair", 0)).thenReturn(emptyList())
            val sync = Sync(api, storage, app, StandardTestDispatcher(testScheduler))
            val member = sync.refresh()
            val dao = db.timeline()
            val at = now() - 3
            val first = Marker("private-id", 1, at)
            val future = Marker("other-id", 2, at + 3600)
            val invite = MarkerInvite(first.message, 1, at, "other", MarkerStatus.Accepted)
            val board = MarkerBoard(emptyList(), listOf(invite), false)
            val claimed = board.copy(invites = listOf(invite.copy(state = MarkerStatus.Claimed)))
            val request = MarkerChange("pair", MarkerOp.Claim, first.message)
            `when`(api.chatMarkers("sid", "pair", request)).thenReturn(claimed)
                .thenAnswer { throw RequestFailure(409, "claimed") }
            `when`(api.chatMarkers("sid", "pair")).thenReturn(claimed)
            val original = Message(first.message, "pair", "other", "client", 1, "text", "private text")
            dao.receive(member.key, listOf(original, original.copy(id = future.message, seq = 2)))
            suspend fun save(book: ChatMarkers): Unit =
                dao.index(Snapshot(member.key, "chat.markers", codec.encodeToString(book)))
            save(ChatMarkers(snoozes = listOf(first, future), remote = board))
            val jobs = List(2) { launch { sync.markers.check(login) } }
            jobs.forEach { it.join() }
            val notice = notifications.activeNotifications.single().notification
            assertEquals(Notification.VISIBILITY_SECRET, notice.visibility)
            assertFalse(notice.extras.getString(Notification.EXTRA_TEXT).orEmpty().contains("private"))
            assertTrue(dao.markerBook(member.key).snoozes.first().done)
            assertEquals(claimed, dao.markerBook(member.key).remote)
            assertEquals(future.at, dao.markerBook(member.key).next(member.uid, now()))
            notifications.cancelAll()
            sync.markers.check(login)
            assertEquals(0, notifications.activeNotifications.size)
            shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
            save(ChatMarkers(snoozes = listOf(first)))
            sync.markers.check(login)
            shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            sync.markers.check(login)
            assertTrue(dao.markerBook(member.key).snoozes.single().done)
            assertEquals(0, notifications.activeNotifications.size)
        } finally { db.close() }
    }
}
