package com.anki.loomi.auth

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.anki.loomi.designsystem.ButtonStyle
import com.anki.loomi.designsystem.FluentButton
import com.anki.loomi.designsystem.FluentGlassTheme
import com.anki.loomi.designsystem.FluentSegmentedControl
import com.anki.loomi.designsystem.FluentSheet
import com.anki.loomi.designsystem.GlassCard
import com.anki.loomi.designsystem.Muted
import com.anki.loomi.designsystem.Notices
import org.koin.compose.viewmodel.koinViewModel

/** 绑定当前 [sessionId]，只有宿主观察到有效性别或退出登录后才离开。 */
@Composable
fun GenderGate(sessionId: String): Unit = key(sessionId) {
    val vm = koinViewModel<GenderViewModel>()
    // Activity 可能复用同一 ViewModel，首帧不能展示上一会话的确认单。
    var attached by remember(vm) { mutableStateOf(false) }
    DisposableEffect(vm, sessionId) {
        vm.accept(GenderIntent.Open(sessionId))
        attached = true
        onDispose { vm.accept(GenderIntent.Close(sessionId)) }
    }
    if (attached) {
        val state by vm.state.collectAsStateWithLifecycle()
        Notices(vm.effects)
        GenderScreen(state, vm::accept)
    } else {
        GenderScreen(GenderState.Checking, vm::accept)
    }
}

/** [state] 决定能否选择；返回键仅能收起确认，不能跳过补录。 */
@Composable
fun GenderScreen(state: GenderState, send: (GenderIntent) -> Unit): Unit {
    BackHandler { send(GenderIntent.Cancel) }
    Column(Modifier.fillMaxSize().testTag("auth.gender.gate").verticalScroll(rememberScrollState())
        .padding(18.dp), Arrangement.Center, Alignment.CenterHorizontally) {
        GlassCard("完善个人资料", "auth.gender.card", Modifier.widthIn(max = 420.dp)) {
            when (state) {
                GenderState.Checking -> Muted("正在核对账号资料…")
                GenderState.Saving -> Muted("正在保存…")
                GenderState.Complete -> Muted("正在更新账号状态…")
                GenderState.Failed -> {
                    Muted("暂时无法确认账号资料。请检查网络后重试。")
                    FluentButton("重新核对", ButtonStyle.Primary,
                        Modifier.fillMaxWidth().testTag("auth.gender.retry")) { send(GenderIntent.Retry) }
                }
                is GenderState.Choice -> {
                    GenderPicker(state.selected) { send(GenderIntent.Select(it)) }
                    FluentButton("下一步", ButtonStyle.Primary,
                        Modifier.fillMaxWidth().testTag("auth.gender.submit"), enabled = state.selected != null) {
                        send(GenderIntent.Review)
                    }
                    if (state.confirming && state.selected != null) {
                        GenderConfirmation(state.selected, "确认并保存",
                            onCancel = { send(GenderIntent.Cancel) },
                            onConfirm = { send(GenderIntent.Confirm(state.selected)) })
                    }
                }
            }
            if (state is GenderState.Choice || state == GenderState.Failed) {
                FluentButton("退出登录", ButtonStyle.Ghost, Modifier.fillMaxWidth().testTag("auth.logout")) {
                    send(GenderIntent.Logout)
                }
            }
        }
    }
}

/** 注册与补录共用选项，索引 -1 表示没有默认值。 */
@Composable
internal fun GenderPicker(selected: Gender?, onSelect: (Gender) -> Unit): Unit {
    Muted("请选择性别，确认后无法修改。女生可在「我的」记录每次来例假的日期。")
    FluentSegmentedControl(
        options = remember { Gender.entries.map { it.label } },
        selected = selected?.ordinal ?: -1,
        tags = remember { Gender.entries.map { "auth.gender." + it.wire } }
    ) { onSelect(Gender.entries[it]) }
}

/** 由用户核对 [gender]，关闭或取消时不保存。 */
@Composable
internal fun GenderConfirmation(gender: Gender, action: String, onCancel: () -> Unit,
    onConfirm: () -> Unit): Unit {
    FluentSheet("确认选择「${gender.label}」？", onCancel, Modifier.testTag("auth.gender.review")) {
        Muted("性别确认后无法修改。请核对后再继续。")
        FluentButton(action, ButtonStyle.Primary, Modifier.fillMaxWidth().testTag("auth.gender.confirm"),
            onClick = onConfirm)
        FluentButton("重新选择", ButtonStyle.Ghost, Modifier.fillMaxWidth().testTag("auth.gender.cancel"),
            onClick = onCancel)
    }
}

/** 初次进入时不预选。 */
@Preview
@Composable
private fun GenderPreview(): Unit {
    FluentGlassTheme { GenderScreen(GenderState.Choice()) {} }
}
