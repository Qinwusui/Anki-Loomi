package com.anki.loomi

import android.Manifest
import android.app.Application
import android.app.Notification
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.pm.ServiceInfo
import android.content.Intent as AndroidIntent
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.anki.loomi.chat.ChatScreen
import com.anki.loomi.chat.Intent
import com.anki.loomi.chat.LocalStartCompanion
import com.anki.loomi.chat.LocalSleepVoice
import com.anki.loomi.chat.State
import com.anki.loomi.chat.WakeMessage
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.Couple
import com.anki.loomi.model.Membership
import com.anki.loomi.sync.ScheduleAction
import com.anki.loomi.sync.ScheduleView
import com.anki.loomi.webrtc.*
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

/** 在离线宿主验证真实聊天入口、独立留言、服务和通知绑定。 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h844dp")
class SleepIntegrationTest {
    @get:Rule val ui = createComposeRule()
    private fun node(tag: String) = ui.onNodeWithTag(tag)

    @Test fun chatEntryDoesNotAutoDialAndWakeRequiresExplicitConfirmation(): Unit {
        val actions = mutableListOf<ScheduleAction>()
        var confirmed = false
        ui.setContent {
            var prompt by remember { mutableStateOf(false) }
            var wake by remember { mutableStateOf(false) }
            FluentGlassTheme {
                CompositionLocalProvider(
                    LocalMember provides Membership("me", Couple("pair", status = "active", partnerId = "other")),
                    LocalStartCompanion provides { mode, _, _ -> prompt = mode == SessionMode.Sleep },
                ) {
                    ChatScreen(State(), draft = "private draft") {
                        assertFalse(it is Intent.Type || it is Intent.Send || it is Intent.Schedule)
                    }
                    if (prompt) SleepSheet(null, { confirmed = true; prompt = false }, { prompt = false },
                        {}, {}, {}, { wake = true })
                    if (wake) WakeMessage({ action ->
                        actions.add(action)
                        ScheduleView(emptyList(), true)
                    }) { wake = false }
                }
            }
        }
        node("chat.more").performClick()
        node("dial").performClick()
        node("dial.sleep").performScrollTo().performClick()
        node("sleep.consent").assertExists()
        ui.runOnIdle { assertFalse(confirmed) }
        node("sleep.wake").performScrollTo().performClick()
        node("wake.submit").assertIsNotEnabled()
        node("wake.text").performTextInput("good morning")
        node("wake.time").performTextReplacement("2000-01-01 00:00")
        node("wake.submit").performScrollTo().performClick()
        ui.runOnIdle { assertTrue(actions.none { it is ScheduleAction.Create }) }
        node("wake.time").performTextReplacement("2099-01-01 07:00")
        node("wake.submit").performScrollTo().performClick()
        ui.runOnIdle {
            val create = actions.filterIsInstance<ScheduleAction.Create>().single()
            assertEquals("good morning", create.text)
            assertTrue(create.remote)
            assertNull(create.uri)
            assertFalse(create.voice)
            assertFalse(confirmed)
        }
        ui.onNode(hasTestTag("sheet.close") and hasAnyAncestor(hasTestTag("wake.sheet")))
            .performScrollTo().performClick()
        node("sleep.consent").performScrollTo().performClick()
        ui.runOnIdle { assertTrue(confirmed) }
    }

    @Test fun incomingRejectAndActiveControlsStayDistinct(): Unit {
        val events = mutableListOf<String>()
        var call by mutableStateOf(Call(Phase.Ringing, SessionMode.Sleep))
        ui.setContent {
            FluentGlassTheme {
                SleepSheet(call, { events.add("accept") }, { events.add("end") }, { events.add("mute") },
                    { events.add("minimize") }, { events.add("timer$it") }, { events.add("wake") })
            }
        }
        node("sleep.mute").assertDoesNotExist()
        node("sleep.end").performScrollTo().performClick()
        ui.runOnIdle { call = call.copy(phase = Phase.Connected) }
        node("sleep.consent").assertDoesNotExist()
        node("sleep.mute").performClick()
        listOf("timer.30", "timer.0").forEach { node("sleep.$it").performScrollTo().performClick() }
        node("sleep.minimize").performClick()
        node("sleep.end").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(listOf("end", "mute", "timer30", "timer0", "minimize", "end"), events) }
    }

    @Test fun foregroundRequiresVisibilityPermissionAndCurrentNotification(): Unit {
        val app = RuntimeEnvironment.getApplication()
        val shadow = shadowOf(app)
        val host = SleepVoiceHost(app)
        val ended = mutableListOf<String>()
        assertFalse(host.start("old", ended::add))
        SleepVoiceHost.visible = true
        try {
            shadow.grantPermissions(Manifest.permission.RECORD_AUDIO)
            shadow.denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
            assertFalse(host.start("old", ended::add))
            shadow.grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            assertTrue(host.start("one", ended::add))
            assertEquals(VoiceStatus.Starting, host.status("one"))
            val start = shadow.nextStartedService
            val service = Robolectric.buildService(SleepVoiceService::class.java).create().get()
            service.onStartCommand(start, 0, 1)
            assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE, service.foregroundServiceType)
            assertEquals(VoiceStatus.Ready, host.status("one"))
            val notice = shadowOf(service).lastForegroundNotification
            assertTrue(notice.flags and Notification.FLAG_ONGOING_EVENT != 0)
            val hang = notice.actions.single { it.actionIntent != null }.actionIntent
            val intent = shadowOf(hang).savedIntent
            assertTrue(hang.isImmutable)
            assertEquals(SleepEndReceiver::class.java.name, intent.component?.className)
            SleepVoiceHost.visible = false
            assertEquals(VoiceStatus.Ready, host.status("one"))
            shadow.denyPermissions(Manifest.permission.RECORD_AUDIO)
            assertEquals(VoiceStatus.Failed, host.status("one"))
            host.stop("one")
            service.onDestroy()
            shadow.grantPermissions(Manifest.permission.RECORD_AUDIO)
            SleepVoiceHost.visible = true
            assertTrue(host.start("two", ended::add))
            SleepEndReceiver().onReceive(app, intent)
            assertTrue(ended.isEmpty())
            service.onStartCommand(shadow.nextStartedService, 0, 2)
            val current = shadowOf(service).lastForegroundNotification.actions.first().actionIntent
            SleepEndReceiver().onReceive(app, shadowOf(current).savedIntent)
            assertEquals(listOf(""), ended)
        } finally {
            host.stop("one")
            host.stop("two")
            SleepVoiceHost.visible = false
        }
    }

    /** 伴睡最小化时保留原先草稿，但不允许录入正在进行的语音。 */
    @Test fun minimizedSleepKeepsDraftAndBlocksRecordingUntilHangup(): Unit {
        var active by mutableStateOf(true)
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(
                    LocalMember provides Membership("me", Couple("pair", status = "active", partnerId = "other")),
                    LocalSleepVoice provides active,
                ) {
                    ChatScreen(State(), draft = "draft") {}
                }
            }
        }
        node("chat.input").assertTextContains("draft")
        node("chat.tools.open").performClick()
        node("cam.photo").assertIsDisplayed()
        node("cam.video").assertDoesNotExist()
        node("chat.more").performClick()
        node("chat.scheduled").performClick()
        node("scheduled.record").assertDoesNotExist()
        node("scheduled.text").performTextInput("second draft")
        ui.runOnIdle { active = false }
        node("scheduled.text").assertTextContains("second draft")
        node("scheduled.text").performTextClearance()
        node("scheduled.record").assertExists()
    }

    /** 请求后立刻撤销、切后台或失权时，即使启动命令已入队也不能继续提升服务。 */
    @Test fun cancellationBeforePromotionDoesNotRequireAForegroundStart(): Unit {
        val app = RuntimeEnvironment.getApplication()
        val shadow = shadowOf(app)
        shadow.grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        val host = SleepVoiceHost(object : ContextWrapper(app) {
            override fun startForegroundService(service: AndroidIntent): ComponentName? =
                error("a pending foreground start could crash after cancellation")
        })
        val ended = mutableListOf<String>()
        val service = Robolectric.buildService(SleepVoiceService::class.java).create().get()
        try {
            SleepVoiceHost.visible = true
            assertTrue(host.start("withdrawn", ended::add))
            val old = shadow.nextStartedService
            host.stop("withdrawn")
            assertTrue(host.start("hidden", ended::add))
            service.onStartCommand(old, 0, 1)
            assertTrue(ended.isEmpty())
            assertEquals(VoiceStatus.Starting, host.status("hidden"))
            SleepVoiceHost.visible = false
            service.onStartCommand(shadow.nextStartedService, 0, 2)
            assertEquals(1, ended.size)
            host.stop("hidden")
            SleepVoiceHost.visible = true
            assertTrue(host.start("denied", ended::add))
            shadow.denyPermissions(Manifest.permission.RECORD_AUDIO)
            service.onStartCommand(shadow.nextStartedService, 0, 3)
            assertEquals(2, ended.size)
            assertNull(shadowOf(service).lastForegroundNotification)
        } finally {
            listOf("withdrawn","hidden","denied").forEach(host::stop)
            service.onDestroy()
            SleepVoiceHost.visible = false
        }
    }
}
