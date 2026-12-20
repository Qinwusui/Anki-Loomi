package com.anki.loomi

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*
import com.anki.loomi.sync.PrivateNotices
import com.anki.loomi.plaza.PlazaScreen
import com.anki.loomi.plaza.PlazaTab
import com.anki.loomi.plaza.State as Plaza
import com.anki.loomi.settings.SettingsScreen
import com.anki.loomi.settings.State as Settings
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 本地系统通知栏、Activity 结果注册和 Compose 内容入口联测。 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DeviceLockTest {
    @get:Rule val ui = createComposeRule()
    private val app: Application = RuntimeEnvironment.getApplication()
    private val options = LockOptions(app = true, ledger = true, album = true)

    @Test fun postedAndIncomingNoticesStayRedactedAfterUserPresent(): Unit = runTest {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        DeviceLock.install(app, backgroundScope)
        val alerts = ChatAlerts(app)
        val manager = app.getSystemService(NotificationManager::class.java)
        val member = Membership("me", Couple("pair", status = "active", partnerId = "other"))
        val message = Message("m", "pair", "other", "c", 12, "text", "正文")
        DeviceLock.configure(options)
        alerts.receive(member, message)
        val posted = manager.activeNotifications.single().notification
        assertEquals("正文", posted.extras.getString(Notification.EXTRA_TEXT))
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(DeviceLock.state.value.locked)
        fun hidden() {
            val notice = manager.activeNotifications.single().notification
            assertTrue(notice.extras.getString(Notification.EXTRA_TEXT).isNullOrEmpty())
            assertEquals("恋屿", notice.extras.getString(Notification.EXTRA_TITLE))
            assertNotNull(notice.contentIntent)
        }
        hidden()
        alerts.receive(member, message.copy(id = "m2", seq = 13))
        app.sendBroadcast(Intent(Intent.ACTION_USER_PRESENT))
        shadowOf(Looper.getMainLooper()).idle()
        hidden()
        DeviceLock.grant(LockArea.App, DeviceLock.state.value.epoch)
        DeviceLock.configure(options.copy(previews = false))
        PrivateNotices.post(app, 9201, posted)
        hidden()
    }

    @Test fun lockedResultWaitsForBothGrantsAndRejectsAccountChange(): Unit = runTest {
        DeviceLock.install(app, backgroundScope)
        DeviceLock.bind("s", "me/pair")
        DeviceLock.configure(options)
        DeviceLock.grant(LockArea.Album, DeviceLock.state.value.epoch)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val host = LockHost(controller.get()) {}
        var received = 0
        try {
            val leaveAlbum = host.register(LockArea.Album)
            host.launching(80000)
            host.stop()
            host.start()
            assertTrue(host.result(80000, -1) { received++ })
            assertEquals(0, received)
            DeviceLock.grant(LockArea.App, DeviceLock.state.value.epoch)
            host.updatePicker()
            assertEquals(0, received)
            DeviceLock.grant(LockArea.Album, DeviceLock.state.value.epoch)
            host.updatePicker()
            assertEquals(1, received)
            leaveAlbum()
            // 普通聊天选择文件，只重验应用，不恢复历史相册授权。
            host.launching(80002)
            host.stop()
            host.start()
            assertTrue(host.result(80002, -1) { received++ })
            DeviceLock.grant(LockArea.App, DeviceLock.state.value.epoch)
            host.updatePicker()
            assertEquals(2, received)
            assertFalse(DeviceLock.state.value.allowed(LockArea.Album))
            host.launching(80001)
            DeviceLock.bind("s2", "me/new")
            host.window(DeviceLock.state.value)
            assertTrue(host.result(80001, -1) { received++ })
            assertEquals(2, received)
            DeviceLock.grant(LockArea.App, DeviceLock.state.value.epoch)
            host.launching(80003)
            host.stop()
            host.start()
            assertTrue(host.result(80003, -1) { received++ })
            DeviceLock.bind("s3", "me/new")
            DeviceLock.grant(LockArea.App, DeviceLock.state.value.epoch)
            host.updatePicker()
            assertEquals(2, received)
        } finally {
            host.destroy()
            controller.pause().stop().destroy()
        }
    }

    @Test fun protectedSheetNeverComposesDetailsUntilMatchingGrant() {
        var state by mutableStateOf(LockSession(options.copy(app = false)))
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalLock provides state, LocalUnlock provides {
                    state = state.grant(it, state.epoch)
                }) {
                    ProtectedSheet(LockArea.Ledger, {}) { Text("流水详情") }
                }
            }
        }
        ui.onNodeWithText("流水详情").assertDoesNotExist()
        ui.onNodeWithTag("lock.unlock.Ledger").performClick()
        ui.onNodeWithText("流水详情").assertIsDisplayed()
        ui.runOnIdle { state = state.leave(0) }
        ui.onNodeWithText("流水详情").assertDoesNotExist()
    }

    @Test fun settingsStartOffAndSendChangesOnlyThroughTheSystemGate() {
        val requests = mutableListOf<LockOptions>()
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalConfigureLock provides { requests.add(it) }) {
                    SettingsScreen(Settings(), {}) {}
                }
            }
        }
        ui.onNodeWithTag("settings.lock").performClick()
        ui.onNodeWithTag("privacy.appLock").assertIsOff().performClick()
        ui.onNodeWithTag("privacy.appLock").assertIsOff()
        ui.onNodeWithTag("privacy.albumLock").performClick()
        ui.onNodeWithTag("privacy.previews").performScrollTo().assertIsOn().performClick()
        ui.runOnIdle {
            assertEquals(listOf(LockOptions(app = true), LockOptions(album = true),
                LockOptions(previews = false)), requests)
        }
    }

    @Test fun albumDetailFollowsTheCurrentGrantEvenWhenAlreadyLoaded() {
        val row = PlazaAlbum("a", "pair", "私人相册")
        val model = Plaza(tab = PlazaTab.Albums, albums = listOf(row), selectedAlbumId = row.id)
        var state by mutableStateOf(LockSession(LockOptions(album = true)))
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalLock provides state, LocalUnlock provides {
                    state = state.grant(it, state.epoch)
                }) { PlazaScreen(model) {} }
            }
        }
        ui.onNodeWithText(row.name).assertDoesNotExist()
        ui.onNodeWithTag("lock.unlock.Album").performClick()
        ui.onNode(hasTestTag("plaza.list") or hasTestTag("plaza.master")).performScrollToNode(hasTestTag("album.detail"))
        ui.onNodeWithText(row.name).assertIsDisplayed()
        ui.runOnIdle { state = state.invalidate() }
        ui.onNodeWithText(row.name).assertDoesNotExist()
    }

    @Test fun historyAndExportsAreHiddenBeforeAuthorizingTheSource() {
        val draft = LifeDraft("a", "memoir", "私人回忆", photos = listOf("p"))
        val panel = LifePanel(remote = LifeState(drafts = listOf(draft)))
        var selected by mutableStateOf("")
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalLock provides LockSession(LockOptions(album = true))) {
                    LifeSheet(panel.copy(selected = selected), {}) {}
                }
            }
        }
        ui.onNodeWithTag("lock.unlock.Album").assertExists()
        ui.onNodeWithText(draft.title).assertDoesNotExist()
        ui.runOnIdle { selected = draft.id }
        ui.onNodeWithTag("lock.unlock.Album").assertExists()
        ui.onNodeWithText(draft.title).assertDoesNotExist()
        ui.onNodeWithTag("life.export.pdf").assertDoesNotExist()
    }
}
