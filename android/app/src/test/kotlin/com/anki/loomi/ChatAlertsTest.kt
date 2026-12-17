package com.anki.loomi

import android.Manifest
import android.app.Application
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.os.Looper
import android.os.Vibrator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.anki.loomi.chat.NUDGE_SENTINEL
import com.anki.loomi.database.LoomiDatabase
import com.anki.loomi.database.Storage
import com.anki.loomi.database.TimelineDao
import com.anki.loomi.designsystem.FluentGlassTheme
import com.anki.loomi.designsystem.LocalMember
import com.anki.loomi.model.Couple
import com.anki.loomi.model.Membership
import com.anki.loomi.model.Message
import com.anki.loomi.model.BotIdentity
import com.anki.loomi.model.ChatCard
import com.anki.loomi.model.codec
import com.anki.loomi.model.Session
import com.anki.loomi.model.User
import com.anki.loomi.model.now
import com.anki.loomi.network.Api
import com.anki.loomi.sync.Sync
import com.anki.loomi.sync.ChatNotice
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 通过系统通知和实际导航验证提醒，不连接设备或真实会话。 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h844dp")
class ChatAlertsTest {
    @get:Rule val ui = createComposeRule()
    private val member = Membership("me", Couple("pair", status = "active", partnerId = "other"))
    private val message = Message(id = "m", coupleId = "pair", senderId = "other", seq = 1,
        msgType = "markdown", contentMd = "下班见\n![照片](loomi://media/private-id)")
    private val app = RuntimeEnvironment.getApplication()
    private val manager = app.getSystemService(NotificationManager::class.java)
    private val alerts = ChatAlerts(app)

    /** 决定及周报各有通知，普通卡在十分钟内合并，通知不泄露卡片正文。 */
    @Test fun automaticCardsGroupAndKeepPrivatePreviews(): Unit {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(false)
        fun notify(seq: Long, kind: String) {
            val card = ChatCard(BotIdentity.Ji, kind, "不应显示的标题", body = "不应显示的详情")
            alerts.receive(member, message.copy(id = "card$seq", seq = seq, botCard = codec.encodeToString(card)))
        }
        notify(1, "life")
        notify(2, "digest")
        val merged = manager.activeNotifications.single().notification
        assertTrue(merged.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        notify(3, "decision")
        alerts.chatVisible(true)
        notify(4, "weekly")
        val all = manager.activeNotifications.map { it.notification }
        assertEquals(3, all.size)
        assertTrue(all.any { it.extras.getString(Notification.EXTRA_TEXT) == "你们有一条新的共同决定" })
        val weekly = all.single { it.channelId == "weekly-reports" }
        assertEquals(NotificationManager.IMPORTANCE_HIGH, manager.getNotificationChannel(weekly.channelId).importance)
        assertTrue(all.none { it.extras.getString(Notification.EXTRA_TEXT).orEmpty().contains("不应显示") })
        alerts.receive(member, ChatNotice.Read("pair", 3))
        assertEquals("weekly-reports", manager.activeNotifications.single().notification.channelId)
    }

    /** 迟到的旧撤回和已读不能清除同槽位的新通知。 */
    @Test fun recallAndReadOnlyClearMatchingNotifications(): Unit {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(true)
        alerts.receive(member, message)
        alerts.receive(member, ChatNotice.Recall("pair", message.id))
        assertTrue(manager.activeNotifications.isEmpty())
        alerts.receive(member, message.copy(id = "later", seq = 3))
        alerts.receive(member, ChatNotice.Recall("pair", message.id))
        alerts.receive(member, ChatNotice.Recall("previous", "later"))
        alerts.receive(member, ChatNotice.Read("pair", 2))
        assertEquals(1, manager.activeNotifications.size)
        alerts.receive(member, ChatNotice.Read("pair", 3))
        assertTrue(manager.activeNotifications.isEmpty())
    }

    /** 首次同步跳过旧记录，再次同步不重复提醒，乱序已落库的消息也排除。 */
    @Test fun syncAlertsOnlyForNewUnreadPartnerMessages(): Unit = runTest {
        val api = mock(Api::class.java)
        val storage = mock(Storage::class.java)
        val database = mock(LoomiDatabase::class.java)
        val dao = mock(TimelineDao::class.java)
        `when`(storage.open()).thenReturn(database)
        `when`(database.timeline()).thenReturn(dao)
        `when`(api.sessions).thenReturn(flowOf(Session(User("me", gender = "female"), "session", "", "", 0)))
        `when`(api.couple()).thenReturn(member.pair)
        val sync = Sync(api, storage, app, StandardTestDispatcher(testScheduler))
        sync.refresh()
        val received = mutableListOf<Message>()
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { sync.incomingMessages.toList(received) }
        val fresh = message.copy(seq = 5, createdAt = now())
        val rows = listOf(
            fresh.copy(seq = 1, createdAt = now() - 600),
            fresh.copy(seq = 2, senderId = member.uid),
            fresh.copy(seq = 3, readAt = now()),
            fresh.copy(seq = 4, recalledAt = now()),
            fresh, fresh.copy(seq = 6),
        )
        `when`(api.history(0)).thenReturn(rows)
        `when`(dao.last(member.key)).thenReturn(null, null, 6L)
        `when`(dao.storedPayload(member.key, 6L)).thenReturn("stored")
        sync.catchUp(member, full = true)
        sync.catchUp(member, full = true)
        testScheduler.runCurrent()
        assertEquals(listOf(fresh), received)
    }

    /** 通知跳转只消费一次，进聊天后等实际阅读再清除。 */
    @Test fun unlockedNotificationWaitsForActualReading(): Unit {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(false)
        alerts.receive(member, message)
        val notification = manager.activeNotifications.single().notification
        assertEquals(NotificationManager.IMPORTANCE_HIGH, manager.getNotificationChannel(notification.channelId).importance)
        assertEquals("下班见 [图片]", notification.extras.getString(Notification.EXTRA_TEXT))
        assertEquals(Notification.VISIBILITY_PRIVATE, notification.visibility)
        assertEquals("收到一条私语", notification.publicVersion.extras.getString(Notification.EXTRA_TEXT))
        notification.contentIntent.send()
        val intent = shadowOf(app).nextStartedActivity
        assertEquals(MainActivity::class.java.name, intent.component?.className)
        var target by mutableStateOf<String?>(null)
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides member) {
                    Dashboard(alerts::chatVisible, target, { target = null }) { tab, _, _, _, _ -> Text(tab.label) }
                }
            }
        }
        ui.onNodeWithTag("nav.Plaza").performClick()
        ui.runOnIdle { target = "another/pair" }
        ui.onNodeWithTag("nav.Plaza").assertIsSelected()
        ui.runOnIdle { target = intent.getStringExtra(CHAT_TARGET) }
        ui.onNodeWithText("聊天").assertIsDisplayed()
        ui.runOnIdle {
            assertNull(target)
            assertEquals(message.seq, intent.getLongExtra(CHAT_SEQ, 0))
            assertEquals(1, manager.activeNotifications.size)
            alerts.receive(member, ChatNotice.Read("pair", message.seq))
            alerts.receive(member, message.copy(seq = 2))
            assertTrue(manager.activeNotifications.isEmpty())
        }
    }

    /** 验证锁屏前已发出的通知也会隐藏摘要，解锁后静默恢复，划掉后不再出现。 */
    @Test fun screenChangesRedactAndRestoreOnlyActiveNotifications(): Unit = runTest {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val keyguard = shadowOf(app.getSystemService(KeyguardManager::class.java))
        keyguard.setKeyguardLocked(false)
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { alerts.observeLockScreen() }
        alerts.receive(member, message)
        fun broadcast(action: String) {
            app.sendBroadcast(Intent(action))
            shadowOf(Looper.getMainLooper()).idle()
        }
        keyguard.setKeyguardLocked(true)
        broadcast(Intent.ACTION_SCREEN_OFF)
        assertEquals("收到一条私语", manager.activeNotifications.single().notification.extras.getString(Notification.EXTRA_TEXT))
        keyguard.setKeyguardLocked(false)
        broadcast(Intent.ACTION_USER_PRESENT)
        val restored = manager.activeNotifications.single().notification
        assertEquals("下班见 [图片]", restored.extras.getString(Notification.EXTRA_TEXT))
        assertTrue(restored.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        manager.cancelAll()
        broadcast(Intent.ACTION_SCREEN_OFF)
        assertTrue(manager.activeNotifications.isEmpty())
    }

    /** 锁屏不包含正文，想念在聊天外用系统振动渠道，在聊天内只振动。 */
    @Suppress("DEPRECATION")
    @Test fun lockScreenRedactsPreviewAndNudgesVibrateInsideAndOutsideChat(): Unit {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(true)
        alerts.receive(member, message)
        val locked = manager.activeNotifications.single().notification
        assertEquals("收到一条私语", locked.extras.getString(Notification.EXTRA_TEXT))
        val nudge = message.copy(contentMd = NUDGE_SENTINEL, msgType = "text", seq = 2)
        shadowOf(app.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(false)
        alerts.receive(member, nudge)
        val notice = manager.activeNotifications.single { it.notification.channelId != locked.channelId }.notification
        assertTrue(manager.getNotificationChannel(notice.channelId).shouldVibrate())
        assertEquals("对方想你了", notice.extras.getString(Notification.EXTRA_TEXT))
        alerts.chatVisible(true)
        alerts.receive(member, nudge.copy(seq = 3))
        assertTrue(shadowOf(app.getSystemService(Vibrator::class.java)).isVibrating)
        assertEquals(2, manager.activeNotifications.size)
        alerts.receive(member, ChatNotice.Read("pair", 2))
        assertTrue(manager.activeNotifications.isEmpty())
        alerts.chatVisible(false)
        alerts.receive(member, message.copy(seq = 4))
        assertEquals(1, manager.activeNotifications.size)
    }
}
