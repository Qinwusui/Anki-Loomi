package com.anki.loomi

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.ChatNotice
import com.anki.loomi.sync.SafeImages
import com.anki.loomi.sync.Sync
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.time.LocalDate
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.koin.compose.koinInject

/** 可重复读取 EXIF 和缩略图，不向磁盘写入原图，也不额外复制整幅图片。 */
private class DayImage : ByteArrayOutputStream() {
    fun open(): ByteArrayInputStream = ByteArrayInputStream(buf, 0, count)
    fun erase(): Unit = buf.fill(0)
}

/** 密封的媒体流只在内存中短暂存放。完成下载后再由现有图片保护流程识别和遮挡。 */
private suspend fun Api.dayPhoto(id: String, session: String): String {
    val image = DayImage()
    return try {
        streamAttachment(id, session, { image })
        SafeImages.album(image::open)
    } finally {
        image.erase()
    }
}

/** 账号切换、撤回、在线状态或共享来源变化后必须重新取有权访问的摘要。 */
@Composable
internal fun DayRoute(member: Membership, session: String, close: () -> Unit): Unit {
    val api = koinInject<Api>()
    val sync = koinInject<Sync>()
    val io = koinInject<CoroutineDispatcher>()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current.applicationContext
    val controller = remember(member.key, session, scope) {
        suspend fun checkLogin() {
            val active = api.sessions.first()
            val current = sync.member.value
            if (active?.sessionId != session || active.user.id != member.uid || !current.writable || current.key != member.key)
                throw RequestFailure(403, "访问权限已变化")
        }
        DayController(scope, member, LocalDate.now(dayZone), { day ->
            withContext(io) {
                checkLogin()
                val found = localDay(sync.timeline(), member, day)
                checkLogin()
                found
            }
        }, { id ->
            withContext(io) {
                checkLogin()
                val masked = api.dayPhoto(id, session)
                checkLogin()
                masked
            }
        }, { update -> sync.dayDenied(member, session, update) }) { request ->
            checkLogin()
            val result = api.lifeAI(session, request)
            checkLogin()
            result
        }
    }
    // The one device-wide hint contains no account, couple or source fields.
    var example by remember { mutableStateOf(false) }
    LaunchedEffect(context) {
        example = withContext(io) { !context.getSharedPreferences("day_hint", Context.MODE_PRIVATE).getBoolean("skip", false) }
    }
    var epoch by remember(controller) { mutableIntStateOf(0) }
    val view by key(controller, epoch) { controller.state.collectAsStateWithLifecycle() }
    // 签名有效期最多十分钟。超时移除图片和令牌，确认时服务端仍按签发时间核对。
    LaunchedEffect(controller, view.preview?.remote?.token) {
        if (view.preview != null) {
            delay(600_000)
            controller.invalidate()
        }
    }
    LifecycleStartEffect(controller) {
        val observers = scope.launch {
            launch { api.cardOnline.collect(controller::connect) }
            launch {
                api.events.collect {
                    if (it.type == "plaza.event" || it.type == "link.changed" || it.type == "chat.recall" ||
                        it.type == "couple.meta") controller.invalidate()
                }
            }
            sync.chatNotices.collect {
                if (it is ChatNotice.Recall && it.pair == member.pair.id) controller.invalidate()
            }
        }
        onStopOrDispose {
            observers.cancel()
            controller.stop()
            epoch++
        }
    }
    DaySheet(view, example, {
        example = false
        context.getSharedPreferences("day_hint", Context.MODE_PRIVATE).edit { putBoolean("skip", true) }
    }, controller::send, close)
}

/** 时间线、单张图和确认页互斥；确认按钮与生成入口不共享滚动位置。 */
@Composable
internal fun DaySheet(
    s: DayView, example: Boolean, skip: () -> Unit, send: (DayIntent) -> Unit, close: () -> Unit,
): Unit {
    val detail = s.preview != null || s.photo.isNotEmpty()
    val back = { if (detail) send(DayIntent.Edit) else close() }
    FluentSheet("那年今日", back, Modifier.testTag("day.sheet"), sheetGesturesEnabled = false,
        onBack = back.takeIf { detail }, backTag = if (s.preview != null) "day.edit" else "day.back", headerActions = {
            if (!detail) FluentMoreMenu(tag = "day.menu", items = buildList {
                add(FluentMenuItem(if (s.pending.isEmpty()) "刷新" else "查询生成结果", "day.refresh", enabled = !s.busy) {
                    send(DayIntent.Refresh)
                })
                if (s.pending.isNotEmpty()) add(FluentMenuItem("取消未完成请求", "day.cancel", destructive = true,
                    enabled = !s.busy) { send(DayIntent.Cancel) })
                if (example) add(FluentMenuItem("跳过示例", "day.skip", onClick = skip))
            })
        }) {
        if (detail) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), Arrangement.spacedBy(12.dp)) {
                if (s.preview != null) DayReview(s.preview, send)
                else {
                    Muted("已在本机遮挡敏感区域，点击放大查看")
                    LifePhotos(emptyList(), listOf(s.photo))
                }
            }
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.testTag("day.timeline")) {
                item("filters") { DayFilters(s, send) }
                if (example) item("hint") {
                    GlassCard("示例 · 选择 2024-02-29", "day.example") {
                        Muted("可以看到 2020 年、2016 年等往年 2 月 29 日的记录。")
                    }
                }
                if (s.available && s.groups.isNotEmpty()) item("generate") {
                    Muted("点选素材，最多 12 条、4 张照片。预览时向恋屿服务提交所选编号及已遮挡的图片。")
                    FluentButton("生成回忆录 · 已选 ${s.chosen.size}", ButtonStyle.Primary,
                        Modifier.fillMaxWidth().testTag("day.generate"), enabled = !s.busy && s.chosen.isNotEmpty()) {
                        send(DayIntent.Preview)
                    }
                }
                if (!s.busy && s.groups.isEmpty()) item("empty") {
                    Muted("这一天暂无可回看的记录，试试其他日期或来源", Modifier.testTag("day.empty"))
                }
                s.groups.forEach { (year, group) ->
                    item("year.$year") { Heading("${year} 年", Modifier.testTag("day.year.$year")) }
                    items(group, key = { "item.${it.kind}.${it.id}" }) { row ->
                        val kind = DayKind.entries.firstOrNull { it.key == row.kind }?.label ?: "记录"
                        Column {
                            FluentListRow(kind, tag = "day.item.${row.id}", trailing = {
                                if (s.available) FluentChip("素材", row.id in s.chosen, { send(DayIntent.Toggle(row.id)) },
                                    enabled = !s.busy, tag = "day.choose.${row.id}")
                                if (row.kind == "photo") FluentMoreMenu(tag = "day.item.${row.id}.menu", items = listOf(
                                    FluentMenuItem("查看遮挡图", "day.photo.${row.id}", enabled = !s.busy) {
                                        send(DayIntent.Photo(row.id))
                                    },
                                ))
                            })
                            Text(row.label, Modifier.padding(horizontal = 12.dp))
                        }
                    }
                }
            }
        }
    }
}

/** 日期输入按完整公历校验，不把错误的闰日转换成三月。 */
@Composable
private fun DayFilters(s: DayView, send: (DayIntent) -> Unit): Unit {
    var input by remember(s.day) { mutableStateOf(s.day.toString()) }
    val parsed = remember(input) { lifeDate(input)?.takeIf { it.year <= LocalDate.now(dayZone).year } }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Muted("北京时间 · 只看所选年份之前的同月同日。浏览和筛选不调用云端模型。")
        FluentInput("回看日期 YYYY-MM-DD", input, Modifier.testTag("day.date")) { input = it }
        if (s.pending.isEmpty()) FluentButton("更换日期", ButtonStyle.Ghost, Modifier.testTag("day.apply"),
            enabled = !s.busy && parsed != null) { parsed?.let { send(DayIntent.Date(it)) } }
        if (parsed == null) Muted("请输入有效日期，年份不能晚于今年")
        Heading("${s.day} 的往年记录")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            DayKind.entries.forEach { kind ->
                FluentChip(kind.label, s.filter == kind, { send(DayIntent.Filter(kind)) },
                    enabled = !s.busy, tag = "day.filter.$kind")
            }
        }
        if (s.notice.isNotEmpty()) Muted(s.notice, Modifier.testTag("day.notice"))
        if (s.busy) Muted("正在处理…", Modifier.testTag("day.busy"))
    }
}

/** 预览使用实际签名内容与本次解码成功的图片，测试账号明确提示不发送。 */
@Composable
private fun DayReview(panel: LifePanel, send: (DayIntent) -> Unit): Unit {
    Heading("核对回忆录素材 · 尚未生成")
    Text(panel.remote.preview, Modifier.testTag("day.summary"))
    key(panel.remote.token) {
        LifePhotos(emptyList(), panel.form.albumImages, onStatus = { index, ready ->
            send(DayIntent.Decoded(panel.remote.token, index, ready))
        })
    }
    Muted("确认后将以上文字和已选遮挡图交给云端助手撰写回忆录。请核对遮挡效果。")
    Text("费用按 Gemini 项目实际用量结算，无法提前确定金额。失败、补试或取消也可能计费。", Modifier.testTag("day.cost"))
    Text(if (panel.remote.testing) "隔离测试仅自己可见，不发到聊天。"
        else "生成后成品会自动发到双人聊天，双方可见。", Modifier.testTag("day.audience"))
    FluentButton(if (panel.remote.testing) "确认测试生成" else "确认生成并自动发送",
        ButtonStyle.Primary, Modifier.fillMaxWidth().testTag("day.confirm"), enabled = panel.canConfirm) {
        send(DayIntent.Confirm)
    }
}

/** 预览空状态与日期控件。 */
@Preview
@Composable
private fun DaySheetPreview(): Unit {
    FluentGlassTheme { DaySheet(DayView(LocalDate.of(2024, 2, 29)), true, {}, {}) {} }
}
