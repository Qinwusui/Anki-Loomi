package com.anki.loomi.auth

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.graphics.Brush
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*
import org.koin.compose.viewmodel.koinViewModel
import androidx.compose.foundation.text.selection.SelectionContainer

/** 仅路由层依赖 ViewModel，未配对时可通过 [onOpenMe] 进入个人页。 */
@Composable
fun AuthRoute(onOpenMe: () -> Unit): Unit {
    val vm = koinViewModel<AuthViewModel>()
    val state by vm.state.collectAsStateWithLifecycle()
    Notices(vm.effects)
    AuthScreen(state, onOpenMe, vm::accept)
}

/** 登录与配对互斥，凭据只由原有 MVI 状态持有。 */
@Composable
fun AuthScreen(s: State, onOpenMe: () -> Unit, send: (Intent) -> Unit): Unit {
    val member = LocalMember.current
    val palette = LocalFluentPalette.current
    fun edit(change: State.() -> State) = send(Intent.Edit(change))
    Column(Modifier.fillMaxSize().testTag("auth").verticalScroll(rememberScrollState()).padding(18.dp),
        Arrangement.spacedBy(14.dp, Alignment.CenterVertically), Alignment.CenterHorizontally) {
        Box(Modifier.size(56.dp).background(Brush.linearGradient(listOf(palette.primary, palette.loveAccent)),
            RoundedCornerShape(18.dp)), contentAlignment = Alignment.Center) {
            Icon(Icons.Rounded.Favorite, null, Modifier.size(30.dp), tint = Color.White)
        }
        Text("恋屿 / Loomi", fontSize = 26.sp, fontWeight = FontWeight.Bold)
        Muted("从今天起，把日常写给彼此")
        Box(Modifier.widthIn(max = 420.dp)) {
            if (member.uid.isBlank()) GlassCard("", "auth.form") {
                FluentSegmentedControl(listOf("登录", "注册", "找回"), s.mode.ordinal,
                    tags = AuthMode.entries.map { "auth." + it.name }) { index ->
                    val choice = AuthMode.entries[index]
                    if (choice != s.mode) edit {
                        copy(mode = choice, code = "", password = "", gender = null, confirming = false)
                    }
                }
                FluentInput("电子邮箱", s.email, Modifier.testTag("email")) { edit { copy(email = it) } }
                FluentInput("密码 · 至少 8 字节", s.password, Modifier.testTag("password"), secret = true) {
                    edit { copy(password = it) }
                }
                if (s.mode == AuthMode.Register)
                    FluentInput("昵称", s.nickname, Modifier.testTag("nickname")) { edit { copy(nickname = it) } }
                if (s.mode != AuthMode.Login) {
                    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                        FluentInput("六位验证码", s.code, Modifier.weight(1f).testTag("code")) {
                            edit { copy(code = it.filter(Char::isDigit).take(6)) }
                        }
                        FluentButton(if (s.seconds > 0) "${s.seconds} 秒后再发" else "发送验证码",
                            ButtonStyle.Tonal, Modifier.testTag("auth.sendCode"), enabled = !s.busy && s.seconds == 0) {
                            send(Intent.SendCode)
                        }
                    }
                }
                if (s.mode == AuthMode.Register) {
                    GenderPicker(s.gender) { edit { copy(gender = it) } }
                    if (s.confirming && s.gender != null) {
                        GenderConfirmation(s.gender, "确认并注册",
                            onCancel = { edit { copy(confirming = false) } },
                            onConfirm = { send(Intent.ConfirmRegistration(s.gender)) })
                    }
                }
                FluentButton(if (s.busy) "正在处理…" else s.mode.title, ButtonStyle.Primary,
                    enabled = !s.busy && (s.mode != AuthMode.Register || s.gender != null),
                    modifier = Modifier.fillMaxWidth().testTag("auth.submit")) { send(Intent.Submit) }
                PillBadge("JWT 15m + Refresh 30d 旋转", Tone.Success, Modifier.align(Alignment.CenterHorizontally),
                    Icons.Rounded.Lock)
            } else GlassCard("只属于两个人的岛", "pair") {
                if (member.pair.inviteCode.isNotBlank()) {
                    Muted("长按复制邀请码")
                    SelectionContainer { BigMetric(member.pair.inviteCode) }
                } else {
                    FluentInput("恋爱开始日 · YYYY-MM-DD", s.date, Modifier.testTag("pair.date")) { edit { copy(date = it) } }
                    Action("创建邀请码", "pair.invite", !s.busy) { send(Intent.Invite) }
                }
                FluentInput("对方的邀请码", s.invite, Modifier.testTag("pair.code")) { edit { copy(invite = it) } }
                Actions {
                    FluentButton("确认配对", ButtonStyle.Primary, modifier = Modifier.testTag("pair.join"),
                        enabled = s.invite.isNotBlank() && !s.busy) { send(Intent.Join) }
                    Action("刷新", "pair.refresh") { send(Intent.Refresh) }
                    Action("退出", "auth.logout") { send(Intent.Logout) }
                }
                FluentButton("我的", ButtonStyle.Tonal, Modifier.fillMaxWidth().testTag("pair.me"),
                    icon = Icons.Rounded.Person, enabled = !s.busy, onClick = onOpenMe)
            }
        }
    }
}

@Preview @Composable
private fun AuthPreview() {
    FluentGlassTheme { AuthScreen(State(mode = AuthMode.Register), {}) {} }
}
