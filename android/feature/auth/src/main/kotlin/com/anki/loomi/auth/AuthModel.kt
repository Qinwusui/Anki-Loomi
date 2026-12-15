package com.anki.loomi.auth

import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.time.LocalDate

enum class AuthMode(val title: String) { Login("登录"), Register("注册"), Reset("重设密码") }
data class State(val mode: AuthMode = AuthMode.Login, val email: String = "", val password: String = "",
    val code: String = "", val nickname: String = "", val invite: String = "",
    val date: String = LocalDate.now().toString(), val busy: Boolean = false, val seconds: Int = 0)

sealed interface Intent {
    data class Edit(val change: State.() -> State) : Intent
    data object SendCode : Intent
    data object Submit : Intent
    data object Invite : Intent
    data object Join : Intent
    data object Refresh : Intent
    data object Logout : Intent
}

/** Auth 的单向状态入口。 */
class AuthViewModel(private val api: Api, private val sync: Sync) : ScreenModel<State, Intent>(State()) {
    override fun accept(intent: Intent) {
        if (state.value.busy) return
        if (intent is Intent.Edit) { reduce(intent.change); return }
        val s = state.value
        reduce { copy(busy = true) }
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
                        val value = Credentials(s.email.trim(), s.password, s.code, nickname = s.nickname)
                        when (s.mode) {
                            AuthMode.Login -> api.login(value.email, value.password)
                            AuthMode.Register -> { api.register(value); emit("注册成功，请登录") }
                            AuthMode.Reset -> { api.reset(value); emit("密码已修改，请重新登录") }
                        }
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
