package com.anki.loomi

import android.Manifest
import android.app.Application
import android.app.KeyguardManager
import android.os.Bundle
import android.os.CancellationSignal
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

    /** 捕获宿主真正交给系统而非注册表的请求码。 */
    private fun LockHost.launching(registryCode: Int): Int {
        var systemCode: Int? = null
        launch(registryCode) { systemCode = it }
        return requireNotNull(systemCode)
    }

    /** 默认允许预览时，换号和登出仍须撤下旧纪念日，保留通话通知。 */
    @Test fun dateTitlesLeaveWithSession(): Unit = runTest {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        DeviceLock.install(app, backgroundScope)
        DeviceLock.bind("a", "me/pair/active")
        fun post(channel: String, id: Int): Unit {
            PrivateNotices.post(app, id, Notification.Builder(app, channel)
                .setSmallIcon(android.R.drawable.ic_menu_today).setContentTitle("私人标题").build())
        }
        post("dates", 101)
        post("calls", 102)
        val manager = app.getSystemService(NotificationManager::class.java)
        assertEquals(2, manager.activeNotifications.size)
        DeviceLock.bind("b", "other/pair/active")
        assertEquals(listOf(102), manager.activeNotifications.map { it.id })
        val late = Notification.Builder(app, "dates").setSmallIcon(android.R.drawable.ic_menu_today).build()
        assertFalse(PrivateNotices.postDate(app, "a", "me/pair/active", 103, late))
        assertTrue(PrivateNotices.postDate(app, "b", "other/pair/active", 103, late))
        DeviceLock.bind("", "")
        assertEquals(listOf(102), manager.activeNotifications.map { it.id })
    }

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

    /** 备份同时含账本和相册时，任意单项通过都不能提前交付选择器结果。 */
    @Test fun backupPickerNeedsEverySelectedArea(): Unit = runTest {
        DeviceLock.install(app, backgroundScope)
        DeviceLock.bind("sid", "me/pair")
        DeviceLock.configure(LockOptions(ledger = true, album = true))
        DeviceLock.grant(LockArea.Ledger, DeviceLock.state.value.epoch)
        DeviceLock.grant(LockArea.Album, DeviceLock.state.value.epoch)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val host = LockHost(controller.get()) {}
        try {
            val release = host.registerAreas(backupAreas(setOf(Part.Media, Part.Ledger)))
            host.launching(81000)
            release()
            host.stop()
            host.start()
            var received = 0
            assertTrue(host.result(81000, -1) { received++ })
            DeviceLock.grant(LockArea.Album, DeviceLock.state.value.epoch)
            host.updatePicker()
            assertEquals(0, received)
            DeviceLock.grant(LockArea.Ledger, DeviceLock.state.value.epoch)
            host.updatePicker()
            assertEquals(1, received)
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
        ui.onNodeWithTag("settings.list").performScrollToNode(hasTestTag("settings.security"))
        ui.onNodeWithTag("settings.lock").performScrollTo().performClick()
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

    /** 系统 PIN 可先停止宿主，结果既可能在恢复前也可能在恢复后投递。 */
    @Test fun systemCredentialStopWaitsForReturnAndNeverSurvivesScreenOffOrRebind(): Unit = runTest {
        DeviceLock.install(app, backgroundScope)
        DeviceLock.bind("me", "pair")
        DeviceLock.configure(options)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        shadowOf(controller.get().getSystemService(KeyguardManager::class.java)).setIsDeviceSecure(true)
        lateinit var complete: (Boolean) -> Unit
        lateinit var signal: CancellationSignal
        val host = LockHost(controller.get(), { _, cancel, finish -> signal = cancel; complete = finish }) {}
        try {
            host.unlock(LockArea.Ledger)
            host.stop()
            assertFalse(signal.isCanceled)
            assertTrue(DeviceLock.state.value.locked)
            complete(true)
            assertTrue(DeviceLock.state.value.locked)
            host.start()
            assertTrue(DeviceLock.state.value.allowed(LockArea.Ledger))
            host.unlock(LockArea.Album)
            host.stop()
            host.start()
            complete(true)
            assertTrue(DeviceLock.state.value.allowed(LockArea.Album))
            host.stop()
            host.start()
            assertTrue(DeviceLock.state.value.locked)
            host.unlock(LockArea.App)
            host.stop()
            DeviceLock.screenOff()
            host.start()
            complete(true)
            assertTrue(DeviceLock.state.value.locked)
            host.unlock(LockArea.App)
            host.stop()
            DeviceLock.bind("other", "new")
            complete(true)
            host.start()
            assertTrue(DeviceLock.state.value.locked)
            host.unlock(LockArea.App)
            host.stop()
            complete(false)
            host.start()
            assertTrue(DeviceLock.state.value.locked)
        } finally {
            host.destroy()
            controller.pause().stop().destroy()
        }
    }

    /** ActivityResultRegistry 恢复后不得向另一身份或无原始注册的宿主回放旧 URI。 */
    @Test fun recreatedHostRejectsUnverifiedPickerEvenAfterFreshUnlock(): Unit = runTest {
        DeviceLock.install(app, backgroundScope)
        DeviceLock.bind("me", "pair")
        DeviceLock.configure(options)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val before = LockHost(controller.get()) {}
        before.launching(91001)
        before.abandon()
        before.launching(91002)
        val saved = Bundle()
        before.save(saved)
        before.destroy()
        DeviceLock.bind("other", "new")
        DeviceLock.grant(LockArea.App, DeviceLock.state.value.epoch)
        val after = LockHost(controller.get()) {}
        try {
            after.restore(saved)
            for (code in listOf(91001, 91002)) {
                assertTrue(after.result(code, -1) { fail("旧结果已交付") })
            }
            after.launching(91002)
            var delivered = false
            assertTrue(after.result(91002, -1) { delivered = true })
            assertTrue(delivered)
        } finally {
            after.destroy()
            controller.pause().stop().destroy()
        }
    }

    /** 重建时旧选择器仍未返回，新身份再次启动同一注册不能覆盖旧结果的拒收标记。 */
    @Test fun reusedRegistryCodeDoesNotAcceptPreviousOwnersLateResult(): Unit = runTest {
        DeviceLock.install(app, backgroundScope)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val code = 91006
        try {
            val protections = listOf(options, LockOptions())
            for (previous in protections) for (next in protections) {
                for (oldFirst in listOf(true, false)) {
                    DeviceLock.bind("me", "pair")
                    DeviceLock.configure(previous)
                    DeviceLock.grant(LockArea.App, DeviceLock.state.value.epoch)
                    val old = LockHost(controller.get()) {}
                    val staleCode = old.launching(code)
                    val saved = Bundle()
                    old.save(saved)
                    old.destroy()
                    DeviceLock.bind("other", "new")
                    DeviceLock.configure(next)
                    DeviceLock.grant(LockArea.App, DeviceLock.state.value.epoch)
                    val current = LockHost(controller.get()) {}
                    current.restore(saved)
                    val freshCode = current.launching(code)
                    assertNotEquals(staleCode, freshCode)
                    val received = mutableListOf<Int>()
                    fun stale() = assertTrue(current.result(staleCode, -1) { fail("旧选择器的数据交给了新身份") })
                    if (oldFirst) stale()
                    assertTrue(current.result(freshCode, -1) { received.add(it) })
                    if (!oldFirst) stale()
                    assertEquals(listOf(code), received)
                    current.destroy()
                }
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }

    /** 未启用保护也要区分发起者，且同一身份并行选择时各注册独立返回。 */
    @Test fun unprotectedRequestsKeepTheirOwnerAndRouteIndependently(): Unit = runTest {
        DeviceLock.install(app, backgroundScope)
        DeviceLock.bind("me", "pair")
        DeviceLock.configure(LockOptions())
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val host = LockHost(controller.get()) {}
        try {
            val first = host.launching(91001)
            val second = host.launching(91002)
            assertFalse(host.result(second, -1) { fail("第二个普通请求未走系统注册") })
            assertFalse(host.result(first, -1) { fail("第一个普通请求未走系统注册") })
            val stale = host.launching(91001)
            val another = host.launching(91002)
            DeviceLock.bind("other", "new")
            assertTrue(host.result(another, -1) { fail("换号后交付旧结果") })
            val fresh = host.launching(91001)
            assertNotEquals(stale, fresh)
            assertTrue(host.result(stale, -1) { fail("旧结果交付给新注册") })
            var received: Int? = null
            assertTrue(host.result(fresh, -1) { received = it })
            assertEquals(91001, received)
            host.launching(91002)
            DeviceLock.configure(options)
            DeviceLock.screenOff()
            assertTrue(host.result(91002, -1) { fail("锁定后交付未受保护的选择") })
        } finally {
            host.destroy()
            controller.pause().stop().destroy()
        }
    }

    /** 无保护重建后无法证明旧请求的发起者，显式重新选择仍使用系统注册。 */
    @Test fun unprotectedRecreationRejectsUnverifiedResultsAndAllowsRetry(): Unit = runTest {
        DeviceLock.install(app, backgroundScope)
        DeviceLock.bind("me", "pair")
        DeviceLock.configure(LockOptions())
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val before = LockHost(controller.get()) {}
        val code = before.launching(91001)
        val saved = Bundle()
        before.save(saved)
        before.destroy()
        val after = LockHost(controller.get()) {}
        try {
            after.restore(saved)
            assertTrue(after.result(code, -1) { fail("宿主重建后回放未确认的结果") })
            assertEquals(code, after.launching(code))
            assertFalse(after.result(code, -1) { fail("重新选择后未走系统注册") })
        } finally {
            after.destroy()
            controller.pause().stop().destroy()
        }
    }

    /** 无保护时普通请求直接交回注册表。停用保护前遗留的旧系统码仍隔离到原结果返回。 */
    @Test fun unprotectedPickerBypassesMappingExceptForRestoredConflict(): Unit = runTest {
        DeviceLock.install(app, backgroundScope)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val host = LockHost(controller.get()) {}
        val code = 91007
        try {
            DeviceLock.configure(LockOptions())
            assertEquals(code, host.launching(code))
            assertFalse(host.result(code, -1) { fail("普通选择被拦截") })
            DeviceLock.configure(options)
            val stale = host.launching(code)
            host.abandon()
            DeviceLock.configure(LockOptions())
            val fresh = host.launching(code)
            assertNotEquals(stale, fresh)
            assertTrue(host.result(stale, -1) { fail("旧结果不应回放") })
            var registry: Int? = null
            assertTrue(host.result(fresh, -1) { registry = it })
            assertEquals(code, registry)
            assertEquals(code, host.launching(code))
            assertFalse(host.result(code, -1) { fail("后续普通请求被拦截") })
        } finally {
            host.destroy()
            controller.pause().stop().destroy()
        }
    }
}
