package com.anki.loomi

import com.anki.loomi.auth.AuthMode
import com.anki.loomi.auth.AuthViewModel
import com.anki.loomi.auth.Gender
import com.anki.loomi.auth.GenderIntent
import com.anki.loomi.auth.GenderState
import com.anki.loomi.auth.GenderViewModel
import com.anki.loomi.auth.Intent
import com.anki.loomi.model.Accepted
import com.anki.loomi.model.Credentials
import com.anki.loomi.model.RequestFailure
import com.anki.loomi.model.Session
import com.anki.loomi.model.User
import com.anki.loomi.model.codec
import com.anki.loomi.network.Api
import com.anki.loomi.sync.Sync
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`

/** 仅使用可控调度器和模拟接口，验证一次性设置与旧账号兼容。 */
@OptIn(ExperimentalCoroutinesApi::class)
class GenderAuthModelTest {
    private val main = StandardTestDispatcher()
    private val api = mock(Api::class.java)
    private val user = User(id = "user")
    private val open = GenderIntent.Open("current")

    @Before fun setup(): Unit = Dispatchers.setMain(main)
    @After fun tearDown(): Unit = Dispatchers.resetMain()

    /** 未选择、未确认、已撤销、确认与当前选项不符时都不能发出请求。 */
    @Test fun registerRequiresExplicitMatchingConfirmation(): Unit = runTest(main) {
        val vm = AuthViewModel(api, mock(Sync::class.java))
        val form = Credentials("a@example.test", "test-password", "123456", nickname = "A", gender = "female")
        vm.accept(Intent.Edit { copy(mode = AuthMode.Register, email = form.email, password = form.password,
            code = form.code, nickname = form.nickname) })
        vm.accept(Intent.Submit)
        runCurrent()
        assertFalse(vm.state.value.confirming)
        vm.accept(Intent.Edit { copy(gender = Gender.Female) })
        val confirm = Intent.ConfirmRegistration(Gender.Female)
        vm.accept(confirm)
        vm.accept(Intent.Submit)
        runCurrent()
        assertTrue(vm.state.value.confirming)
        vm.accept(Intent.Edit { copy(confirming = false) })
        vm.accept(confirm)
        vm.accept(Intent.Submit)
        runCurrent()
        vm.accept(Intent.ConfirmRegistration(Gender.Male))
        verifyNoInteractions(api)
        `when`(api.register(form)).thenReturn(Accepted(ok = true))
        repeat(2) { vm.accept(confirm) }
        runCurrent()
        verify(api, times(1)).register(form)
        assertEquals(AuthMode.Login, vm.state.value.mode)
        assertEquals(null, vm.state.value.gender)
        assertEquals("", vm.state.value.password)
    }

    /** 即使持有旧表单，重设密码的请求体也不含性别。 */
    @Test fun resetOmitsGender(): Unit = runTest(main) {
        val vm = AuthViewModel(api, mock(Sync::class.java))
        val form = Credentials("a@example.test", "test-password", "123456")
        vm.accept(Intent.Edit { copy(mode = AuthMode.Reset, email = form.email, password = form.password,
            code = form.code, gender = Gender.Male) })
        vm.accept(Intent.Submit)
        runCurrent()
        verify(api).reset(form)
        assertFalse(codec.parseToJsonElement(codec.encodeToString(form)).jsonObject.containsKey("gender"))
    }

    /** 旧版会话缺字段，另一台设备已补录时不再进入选项页。 */
    @Test fun coldSessionUsesFreshProfileAndNeverOverwrites(): Unit = runTest(main) {
        assertEquals("", codec.decodeFromString<User>("""{"id":"user"}""").gender)
        `when`(api.refreshProfile("current")).thenReturn(user.copy(gender = "male"))
        val vm = GenderViewModel(api)
        vm.accept(open)
        runCurrent()
        assertEquals(GenderState.Complete, vm.state.value)
        vm.accept(GenderIntent.Select(Gender.Female))
        vm.accept(GenderIntent.Review)
        vm.accept(GenderIntent.Confirm(Gender.Female))
        runCurrent()
        verify(api, never()).setGender("female", "current")
    }

    /** 未经核对不提交，冲突时只取回最新锁定结果。 */
    @Test fun conflictRefreshesLockedProfileOnlyOnce(): Unit = runTest(main) {
        `when`(api.refreshProfile("current")).thenReturn(user, user.copy(gender = "male"))
        `when`(api.setGender("female", "current")).thenAnswer { throw RequestFailure(409, "冲突") }
        val vm = GenderViewModel(api)
        vm.accept(open)
        runCurrent()
        val confirm = GenderIntent.Confirm(Gender.Female)
        vm.accept(GenderIntent.Select(Gender.Female))
        vm.accept(confirm)
        vm.accept(GenderIntent.Review)
        vm.accept(GenderIntent.Cancel)
        vm.accept(confirm)
        runCurrent()
        verify(api, never()).setGender("female", "current")
        vm.accept(GenderIntent.Review)
        repeat(2) { vm.accept(confirm) }
        runCurrent()
        verify(api).setGender("female", "current")
        verify(api, times(2)).refreshProfile("current")
        assertEquals(GenderState.Complete, vm.state.value)
    }

    /** 保存响应丢失后重试只读资料，不回放写入。 */
    @Test fun lostResponseRetriesReadBeforeAnyNewWrite(): Unit = runTest(main) {
        `when`(api.refreshProfile("current")).thenReturn(user, user.copy(gender = "female"))
        `when`(api.setGender("female", "current")).thenAnswer { throw RequestFailure(503, "网络异常") }
        val vm = GenderViewModel(api)
        vm.accept(open)
        runCurrent()
        vm.accept(GenderIntent.Select(Gender.Female))
        vm.accept(GenderIntent.Review)
        vm.accept(GenderIntent.Confirm(Gender.Female))
        runCurrent()
        assertEquals(GenderState.Failed, vm.state.value)
        vm.accept(GenderIntent.Retry)
        runCurrent()
        verify(api).setGender("female", "current")
        assertEquals(GenderState.Complete, vm.state.value)
    }

    /** 切换账号会取消排队中的写入，下一账号必须重新选择。 */
    @Test fun switchedSessionCancelsPendingSaveAndClearsSelection(): Unit = runTest(main) {
        `when`(api.refreshProfile("current")).thenReturn(user)
        `when`(api.refreshProfile("new")).thenReturn(User(id = "another"))
        `when`(api.setGender("male", "new")).thenReturn(User(id = "another", gender = "male"))
        val vm = GenderViewModel(api)
        vm.accept(open)
        runCurrent()
        vm.accept(GenderIntent.Select(Gender.Male))
        vm.accept(GenderIntent.Review)
        val confirm = GenderIntent.Confirm(Gender.Male)
        vm.accept(confirm)
        vm.accept(GenderIntent.Open("new"))
        vm.accept(GenderIntent.Close("current"))
        runCurrent()
        assertEquals(GenderState.Choice(), vm.state.value)
        verify(api, never()).setGender("male", "current")
        vm.accept(GenderIntent.Select(Gender.Male))
        vm.accept(GenderIntent.Review)
        vm.accept(confirm)
        runCurrent()
        verify(api).setGender("male", "new")
        assertEquals(GenderState.Complete, vm.state.value)
    }

    /** 断网无法核对时仍可退出当前账号。 */
    @Test fun failedColdStartAllowsLogout(): Unit = runTest(main) {
        `when`(api.sessions).thenReturn(flowOf(Session(user, "current", "", "", 0)))
        `when`(api.refreshProfile("current")).thenAnswer { throw RequestFailure(503, "网络异常") }
        val vm = GenderViewModel(api)
        vm.accept(open)
        runCurrent()
        assertEquals(GenderState.Failed, vm.state.value)
        vm.accept(GenderIntent.Logout)
        runCurrent()
        verify(api).logout()
    }
}
