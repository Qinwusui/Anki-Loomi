package com.anki.loomi.auth

import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.time.LocalDate

enum class AuthMode(val title: String) { Login("登录"), Register("注册"), Reset("重设密码") }

/** 账号性别的协议值 [wire] 与中文选项 [label]。未选用 null 表示。 */
enum class Gender(val wire: String, val label: String) {
    Male("male", "男生"), Female("female", "女生")
}

/** 登录和配对表单。[gender] 只用于注册，[confirming] 只在等待用户核对时为真。 */
data class State(val mode: AuthMode = AuthMode.Login, val email: String = "", val password: String = "",
    val code: String = "", val nickname: String = "", val invite: String = "",
    val date: String = LocalDate.now().toString(), val busy: Boolean = false, val seconds: Int = 0,
    val gender: Gender? = null, val confirming: Boolean = false)

sealed interface Intent {
    data class Edit(val change: State.() -> State) : Intent
    data object SendCode : Intent
    data object Submit : Intent
    /** 必须与上一次提交时展示的性别相同。 */
    data class ConfirmRegistration(val gender: Gender) : Intent
    data object Invite : Intent
    data object Join : Intent
    data object Refresh : Intent
    data object Logout : Intent
}

/** Auth 的单向状态入口。 */
class AuthViewModel(private val api: Api, private val sync: Sync) : ScreenModel<State, Intent>(State()) {
    /** 任何表单编辑都撤销上次核对，重复点击不能越过确认。 */
    override fun accept(intent: Intent): Unit {
        if (state.value.busy) return
        if (intent is Intent.Edit) { reduce { intent.change(this).copy(confirming = false) }; return }
        val s = state.value
        if (intent is Intent.ConfirmRegistration &&
            (!s.confirming || s.mode != AuthMode.Register || intent.gender != s.gender)) return
        reduce { copy(busy = true, confirming = false) }
        perform {
            try {
                when (intent) {
                    is Intent.Edit -> Unit
                    Intent.SendCode -> {
                        require(s.seconds == 0 && '@' in s.email)
                        api.sendCode(s.email.trim(), if (s.mode == AuthMode.Register) "register" else "reset")
                        emit("验证码已发送")
                        launch { for (i in 60 downTo 1) { reduce { copy(seconds = i) }; delay(1000) }
                            reduce { copy(seconds = 0) } }
                    }
                    Intent.Submit -> {
                        require(s.password.toByteArray().size in 8..1024 && '@' in s.email)
                        when (s.mode) {
                            AuthMode.Login -> api.login(s.email.trim(), s.password)
                            AuthMode.Register -> {
                                requireNotNull(s.gender)
                                reduce { copy(confirming = true) }
                                return@perform
                            }
                            AuthMode.Reset -> {
                                api.reset(Credentials(s.email.trim(), s.password, s.code))
                                emit("密码已修改，请重新登录")
                            }
                        }
                        reduce { State(email = s.email) }
                    }
                    is Intent.ConfirmRegistration -> {
                        api.register(Credentials(s.email.trim(), s.password, s.code,
                            nickname = s.nickname, gender = intent.gender.wire))
                        emit("注册成功，请登录")
                        reduce { State(email = s.email) }
                    }
                    Intent.Invite -> { api.invite(LocalDate.parse(s.date).toString()); sync.refresh() }
                    Intent.Join -> { api.join(s.invite.trim()); sync.refresh() }
                    Intent.Refresh -> sync.refresh()
                    Intent.Logout -> api.logout()
                }
            } finally { reduce { copy(busy = false) } }
        }
    }
}
