package com.anki.loomi

import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.Membership
import com.anki.loomi.model.Moment
import com.anki.loomi.network.Api
import com.anki.loomi.sync.Sync
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** 配对、登录或投屏变化时由宿主销毁控制器及编辑器，不写入页面恢复数据。 */
@Composable
internal fun rememberMoments(sync: Sync, api: Api, who: Membership, session: String): MomentActions {
    val scope = rememberCoroutineScope()
    val controller = remember { MomentController(scope, api, who, session, { sync.member.value }, SystemClock::elapsedRealtime) }
    val view by controller.state.collectAsStateWithLifecycle()
    var open by remember { mutableStateOf(false) }
    LifecycleResumeEffect(controller) {
        val observation = scope.launch { controller.observe() }
        onPauseOrDispose {
            observation.cancel()
            controller.pause()
        }
    }
    Notices(controller.notices)
    if (open) MomentSheet(view, { open = false }, controller::accept)
    return remember(view.partner) {
        MomentActions(view.partner?.summary().orEmpty(), { controller.accept(MomentAction.Pat) }, { open = true })
    }
}

private fun Moment.summary(): String = listOf(mood, company).filter { it.isNotBlank() }.joinToString(" · ")

/** 展示有效期的本地时间，实际清除使用服务器剩余秒数。 */
private fun Moment.until(): String = Instant.ofEpochSecond(expires).atZone(ZoneId.systemDefault())
    .format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))

/** 输入只在弹层内保留，提交成功后清空。可单发心情或陪伴方式。 */
@Composable
internal fun MomentSheet(view: MomentView, close: () -> Unit, send: (MomentAction) -> Unit): Unit {
    var mood by remember(view.shared) { mutableStateOf("") }
    var company by remember(view.shared) { mutableStateOf("") }
    var hours by remember(view.shared) { mutableIntStateOf(4) }
    val enabled = view.online && !view.busy
    FluentSheet("此刻的心情", close, Modifier.testTag("moment.sheet"), headerActions = {
        if (view.mine != null || view.receiving == null) FluentMoreMenu(tag = "moment.menu", items = buildList {
            if (view.mine != null) add(FluentMenuItem("提前清除", "moment.clear", destructive = true, enabled = enabled) {
                send(MomentAction.Clear)
            })
            if (view.receiving == null) add(FluentMenuItem("重新同步", "moment.retry", enabled = !view.busy) {
                send(MomentAction.Refresh)
            })
        })
    }) {
        Column(Modifier.fillMaxWidth().imePadding(),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Muted(view.status)
            view.partner?.let {
                FluentListRow("对方", subtitle = it.summary(), trailingText = "至 ${it.until()}", tag = "moment.partner")
            }
            view.mine?.let {
                FluentListRow("我", subtitle = it.summary(), trailingText = "至 ${it.until()}", tag = "moment.mine")
            }
            FluentInput("我的心情 · 选填", mood, Modifier.testTag("moment.mood")) {
                if (!view.busy && it.codePointCount(0, it.length) <= 32) mood = it
            }
            FluentInput("希望的陪伴 · 选填，如想聊聊天", company, Modifier.testTag("moment.company")) {
                if (!view.busy && it.codePointCount(0, it.length) <= 60) company = it
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                listOf(1, 4, 12, 24).forEach { value ->
                    FluentChip("$value 小时", hours == value, { hours = value }, enabled = !view.busy, tag = "moment.hours.$value")
                }
            }
            Muted("仅你们两人可见，到期自动消失。关闭后不保留未分享的输入。")
            FluentButton("分享给对方", ButtonStyle.Love, Modifier.testTag("moment.share"),
                enabled = enabled && (mood.isNotBlank() || company.isNotBlank())) {
                send(MomentAction.Share(mood.trim(), company.trim(), hours))
            }
            val receive = view.receiving
            if (receive != null) {
                Muted("点头像可发送摸摸头，在线时轻振，遵守静音和勿扰，不进入聊天。")
                FluentListRow(if (receive) "关闭摸摸头接收" else "开启摸摸头接收",
                    tag = "moment.receive", enabled = enabled) { send(MomentAction.Receive(!receive)) }
            }
        }
    }
}

/** 预览不连接账户或网络。 */
@Preview
@Composable
private fun MomentPreview(): Unit {
    FluentGlassTheme { MomentSheet(MomentView(online = true, receiving = true), {}) {} }
}
