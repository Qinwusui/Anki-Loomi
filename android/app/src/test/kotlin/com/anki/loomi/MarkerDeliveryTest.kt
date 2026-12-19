package com.anki.loomi

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.NotificationChannel
import java.io.IOException
import java.time.ZoneId
import java.time.Instant
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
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
    /** 正式调度依赖真实的 WorkManager，测试只读取本地队列。 */
    private class Scenario(scope: TestScope) {
        val app: Application = RuntimeEnvironment.getApplication()
        val notifications = app.getSystemService(NotificationManager::class.java)
        val db = Room.inMemoryDatabaseBuilder(app, LoomiDatabase::class.java).build()
        val dao = db.timeline()
        val login = Session(User("me", gender = "female"), "sid", "", "", 0)
        val api = mock(Api::class.java)
        val storage = mock(Storage::class.java)
        val io = StandardTestDispatcher(scope.testScheduler)
        val pair = Couple("pair", status = "active", partnerId = "other")
        val member = Membership("me", pair)
        val sync = Sync(api, storage, app, io)
        val at = now() - 3
        val first = Marker("private-id", 1, at)
        val future = Marker("other-id", 2, at + 3600)
        val invite = MarkerInvite(first.message, 1, at, "other", MarkerStatus.Accepted)
        val board = MarkerBoard(emptyList(), listOf(invite), false)
        val claimed = board.copy(invites = listOf(invite.copy(state = MarkerStatus.Claimed)))
        val request = MarkerChange("pair", MarkerOp.Claim, first.message)

        suspend fun save(book: ChatMarkers): Unit =
            dao.index(Snapshot(member.key, "chat.markers", codec.encodeToString(book)))

        suspend fun prepare(): Unit {
            shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            if (!WorkManager.isInitialized()) WorkManager.initialize(app, Configuration.Builder().build())
            notifications.cancelAll()
            `when`(storage.open()).thenReturn(db)
            `when`(api.sessions).thenReturn(flowOf(login))
            `when`(api.couple()).thenReturn(pair)
            `when`(api.chatRecalls("sid", "pair", 0)).thenReturn(emptyList())
            sync.refresh()
            val original = Message(first.message, "pair", "other", "client", 1, "text", "private text")
            dao.receive(member.key, listOf(original, original.copy(id = future.message, seq = 2)))
        }
    }

    private suspend fun TestScope.exercise(block: suspend Scenario.() -> Unit): Unit {
        val scenario = Scenario(this)
        try {
            scenario.prepare()
            scenario.block()
        } finally { scenario.db.close() }
    }

    @Test fun nextWorkSurvivesFirstRecall(): Unit = runTest {
        exercise {
            val work = WorkManager.getInstance(app)
            val future = future.copy(at = at + 2800)
            val before = first.copy(at = future.at - 120)
            sync.markers.local(member, "sid", before, pin = false, remove = false)
            sync.markers.local(member, "sid", future, pin = false, remove = false)
            sync.recalled(member, first.message, 10)
            sync.markers.check(login)
            val queued = work.getWorkInfosForUniqueWorkFlow("loomi.markers.${future.at}").first()
            assertEquals(1, queued.size)
            assertEquals(0, notifications.activeNotifications.size)
        }
    }

    @Test fun deniedWhileOfflineNeverReplays(): Unit = runTest {
        exercise {
            save(ChatMarkers(remote = board))
            `when`(api.chatMarkers("sid", "pair", request)).thenAnswer { throw IOException() }.thenReturn(claimed)
            shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
            sync.markers.check(login)
            shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            sync.markers.check(login)
            assertEquals(0, notifications.activeNotifications.size)
            assertEquals(claimed, dao.markerBook(member.key).remote)
        }
    }

    @Test fun blockedChannelWhileOfflineRemainsSilent(): Unit = runTest {
        exercise {
            save(ChatMarkers(remote = board))
            `when`(api.chatMarkers("sid", "pair", request)).thenAnswer { throw IOException() }
            notifications.createNotificationChannel(NotificationChannel("chat.markers", "test", NotificationManager.IMPORTANCE_NONE))
            sync.markers.check(login)
            assertTrue(first.message in dao.markerBook(member.key).silent)
        }
    }

    @Test fun unavailableRecallsStillAllowLocalButAuthFailureDoesNot(): Unit = runTest {
        exercise {
            save(ChatMarkers(snoozes = listOf(first)))
            `when`(api.chatRecalls("sid", "pair", 0)).thenAnswer { throw RequestFailure(503, "offline") }
                .thenAnswer { throw RequestFailure(403, "forbidden") }
            sync.markers.check(login)
            assertEquals(1, notifications.activeNotifications.size)
            notifications.cancelAll()
            save(ChatMarkers(snoozes = listOf(first)))
            sync.markers.check(login)
            assertEquals(0, notifications.activeNotifications.size)
        }
    }

    @Test fun onlyRelatedRecallOrAnotherPairClearsNoticeAfterRestart(): Unit = runTest {
        exercise {
            save(ChatMarkers(snoozes = listOf(first)))
            sync.markers.check(login)
            val restarted = Sync(api, storage, app, io)
            restarted.refresh()
            restarted.recalled(member, future.message, 10)
            assertEquals(1, notifications.activeNotifications.size)
            restarted.recalled(member, first.message, 11)
            assertEquals(0, notifications.activeNotifications.size)
        }
    }

    @Test fun mergedNoticeRetainsOnlyRemainingIdsAndNeverCrossesLogin(): Unit = runTest {
        exercise {
            save(ChatMarkers(snoozes = listOf(first, future.copy(at = at))))
            sync.markers.check(login)
            val notice = notifications.activeNotifications.single().notification
            assertFalse(notice.extras.toString().contains(first.message))
            assertFalse(notice.extras.toString().contains(member.key))
            sync.recalled(member, first.message, 10)
            assertEquals(1, notifications.activeNotifications.size)
            val retained = requireNotNull(dao.markerNotice())
            assertEquals(setOf(future.message), codec.decodeFromString<Set<String>>(retained.payload))
            val other = Session(User("another", gender = "female"), "sid2", "", "", 0)
            `when`(api.sessions).thenReturn(flowOf(other))
            `when`(api.couple()).thenReturn(pair.copy(id = "second"))
            Sync(api, storage, app, io).refresh()
            assertEquals(0, notifications.activeNotifications.size)
            assertNull(dao.markerNotice())
        }
    }

    @Test fun changedPairClearsPreviousNotice(): Unit = runTest {
        exercise {
            save(ChatMarkers(snoozes = listOf(first)))
            sync.markers.check(login)
            assertEquals(1, notifications.activeNotifications.size)
            `when`(api.couple()).thenReturn(pair.copy(id = "new"))
            Sync(api, storage, app, io).refresh()
            assertEquals(0, notifications.activeNotifications.size)
        }
    }

    @Test fun settingsPreserveEligibleDueRowsAndConsumeSilentOnes(): Unit = runTest {
        exercise {
            val hour = Instant.ofEpochSecond(at).atZone(ZoneId.systemDefault()).hour
            val quiet = MarkerSettings(quiet = true, start = (hour + 3) % 24, end = (hour + 4) % 24)
            save(ChatMarkers(snoozes = listOf(first)))
            sync.markers.settings(member, "sid", quiet)
            sync.markers.check(login)
            assertEquals(1, notifications.activeNotifications.size)
            notifications.cancelAll()
            save(ChatMarkers(snoozes = listOf(first)))
            sync.markers.settings(member, "sid", MarkerSettings(enabled = false))
            sync.markers.settings(member, "sid", MarkerSettings())
            sync.markers.check(login)
            assertEquals(0, notifications.activeNotifications.size)
        }
    }

    @Test fun periodicAndOneTimeWorkDoNotReplayOrCancelNext(): Unit = runTest {
        exercise {
            `when`(api.chatMarkers("sid", "pair", request)).thenReturn(claimed)
                .thenAnswer { throw RequestFailure(409, "claimed") }
            `when`(api.chatMarkers("sid", "pair")).thenReturn(claimed)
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
        }
    }
}
