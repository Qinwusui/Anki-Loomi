package com.anki.loomi.chat

import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*
import com.anki.loomi.sync.FocusView
import kotlinx.coroutines.delay

/** 每秒只刷新当前倒计时文本。离线时继续显示原终点，到点等待服务器确认。 */
@Composable
internal fun FocusCountdown(view: FocusView, end: Long): Unit {
    var left by remember(view, end) { mutableLongStateOf((end - view.now()).coerceAtLeast(0)) }
    LaunchedEffect(view, end) {
        while (left > 0) {
            delay(1000)
            left = (end - view.now()).coerceAtLeast(0)
        }
    }
    val status = if (view.online) "剩余" else "已断线 · 预计剩余"
    Muted("$status ${left / 60} 分 ${left % 60} 秒", Modifier.testTag("duo.clock"))
}

/** 退出选择保持可见直到本人处理或原计时到期。 */
@Composable
internal fun DuoCard(panel: DuoPanel, uid: String, send: (Intent) -> Unit): Unit {
    val state = panel.view.state ?: return
    val enabled = panel.view.online && !panel.busy
    val invite = state.invite
    val done = state.finished
    fun act(action: FocusAction): Unit = send(Intent.Duo(action))
    if (state.mode != DuoMode.Choice && invite == null && state.mine.isNotBlank()) return
    val mine = invite?.sender == uid
    val title = when {
        invite != null -> if (mine) "等待对方接受" else "一起专注吗？"
        state.mode == DuoMode.Choice -> "对方已退出专注"
        done != null -> "专注完成"
        else -> "一起专注"
    }
    val actions = buildList {
        when {
            invite != null && mine -> add(FluentMenuItem("撤回邀请", "duo.cancel", enabled = enabled) {
                act(FocusAction.Act(DuoAction.Cancel, state.key))
            })
            invite != null -> add(FluentMenuItem("拒绝", "duo.decline", enabled = enabled) {
                act(FocusAction.Act(DuoAction.Decline, state.key))
            })
            state.mode == DuoMode.Choice -> add(FluentMenuItem("结束", "duo.end", enabled = enabled) {
                act(FocusAction.Act(DuoAction.Stop, state.mine))
            })
            done != null -> add(FluentMenuItem("收起", "duo.hide") { act(FocusAction.Hide) })
        }
        if (!panel.view.online || panel.error.isNotEmpty()) {
            add(FluentMenuItem("刷新", "duo.refresh", enabled = !panel.busy) { act(FocusAction.Refresh) })
        }
    }
    GlassCard("", "duo.card") {
        FluentListRow(title, subtitle = when {
            invite != null -> "${invite.title} · ${invite.minutes} 分钟 · 接受后同步开始"
            state.mode == DuoMode.Choice -> "继续将保留原结束时间"
            else -> null
        }, trailing = if (actions.isEmpty()) null else { { FluentMoreMenu(actions, tag = "duo.menu") } })
        when {
            invite != null -> {
                FocusCountdown(panel.view, invite.expires)
                if (!mine) FluentListRow("接受并开始", tag = "duo.accept", enabled = enabled) {
                    act(FocusAction.Act(DuoAction.Accept, state.key))
                }
            }
            state.mode == DuoMode.Choice -> FluentListRow("继续个人专注", tag = "duo.continue", enabled = enabled) {
                act(FocusAction.Act(DuoAction.Continue, state.mine))
            }
            done != null -> FluentListRow(if (done.local.isEmpty()) "记入习惯" else "核对本机打卡",
                tag = "duo.preview", showChevron = true, enabled = enabled) { act(FocusAction.Preview(done.id)) }
        }
        if (panel.error.isNotEmpty()) Muted(panel.error)
    }
}

/** 只有点击明确目标才会打卡，完成日和可见范围均在确认前展示。 */
@Composable
internal fun FocusTargets(panel: DuoPanel, send: (Intent) -> Unit): Unit {
    val rows = panel.targets ?: return
    FluentSheet("记入一次习惯", { send(Intent.Duo(FocusAction.Close)) }) {
        Muted("按专注结束日打卡，只记录本人。个人目标仅存本机，联网锁定一次选择。")
        if (rows.isEmpty()) Muted(if (panel.view.state?.finished?.local.isNullOrEmpty())
            "暂无可选目标，请先在生活页添加习惯" else "已选择本机目标，请回到原设备核对")
        rows.forEach { target ->
            val scope = if (target.habit.local) "仅本机" else "双方可见"
            val status = when {
                target.done -> "已打卡"
                target.enabled -> "确认打卡"
                else -> "不可打卡"
            }
            FluentListRow("${target.habit.rule.title} · $status",
                subtitle = "$scope · ${target.date} · ${target.habit.rule.zone}",
                tag = "duo.target.${target.habit.id}",
                enabled = target.enabled && panel.view.online && !panel.busy) {
                send(Intent.Duo(FocusAction.Mark(target)))
            }
        }
    }
}

@Preview
@Composable
private fun PreviewDuo(): Unit {
    FluentGlassTheme {
        val snapshot = DuoState("pair", 100, "offer", emptyList(), DuoMode.Idle, "",
            FocusOffer("peer", 25, "一起读书", 400))
        DuoCard(DuoPanel(FocusView(snapshot, online = true)), "me") {}
    }
}
