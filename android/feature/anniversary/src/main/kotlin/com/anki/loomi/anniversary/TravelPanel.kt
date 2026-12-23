package com.anki.loomi.anniversary

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*
import com.anki.loomi.network.DriveService
import java.time.LocalDate

/** 只有本人输入的草稿和行程标识，不在弹层状态复制相册或预算预览。 */
internal sealed interface TravelPage {
    data object List : TravelPage
    data class Edit(val before: TravelStop?, val draft: TravelDraft) : TravelPage
    data class Remove(val row: TravelStop) : TravelPage
    data class Links(val id: String) : TravelPage
    data class Ride(val from: TravelStop, val to: TravelStop) : TravelPage
}

/** 本机预览允许手动修改顺序和跨夜时长。 */
@Composable
internal fun TravelEditor(page: TravelPage.Edit, enabled: Boolean, change: (TravelPage.Edit) -> Unit,
    allowSave: Boolean = true, send: (TravelIntent) -> Unit): Unit {
    val value = page.draft
    fun edit(next: TravelDraft) {
        if (enabled) change(page.copy(draft = next))
    }
    var more by remember { mutableStateOf(value.until.isNotBlank() || value.point.isNotBlank()) }
    LifeEditorInput(enabled, "名称 · 1 到 100 字", value.title, Modifier.testTag("travel.title")) { edit(value.copy(title = it)) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TravelKind.entries.forEach { type ->
            FluentChip(type.label, selected = type == value.kind, enabled = enabled, tag = "travel.kind.$type", onClick = {
                edit(value.copy(kind = type))
            })
        }
    }
    LifeEditorInput(enabled, "日期 · 年-月-日", value.date, Modifier.testTag("travel.date")) { edit(value.copy(date = it)) }
    LifeEditorInput(enabled, "开始 · 时:分", value.start, Modifier.testTag("travel.start")) { edit(value.copy(start = it)) }
    LifeEditorInput(enabled, "结束 · 时:分（更早表示次日）", value.end, Modifier.testTag("travel.end")) { edit(value.copy(end = it)) }
    FluentChip("结束日期、时区和地点", selected = more, tag = "travel.more", enabled = enabled, onClick = { more = !more })
    if (more) {
        LifeEditorInput(enabled, "结束日期 · 选填", value.until, Modifier.testTag("travel.until")) { edit(value.copy(until = it)) }
        LifeEditorInput(enabled, "时区 · 如 Asia/Shanghai 或 +08:00", value.zone, Modifier.testTag("travel.zone")) { edit(value.copy(zone = it)) }
        LifeEditorInput(enabled, "WGS84 经度,纬度 · 选填", value.point, Modifier.testTag("travel.point")) { edit(value.copy(point = it)) }
        Muted("地点仅存本机。选择相邻两站并另行授权后才会联网估时。")
    }
    val row = remember(value) { value.stop() }
    if (row != null) {
        Text("${row.localStart} 至 ${row.localEnd} · ${row.zone}")
        if (page.before != null) Muted("改开始日需重新关联预算。地点或相邻站变化后，请重新核对通勤。")
    } else Muted("请填写名称，检查日期、24 小时时间和经纬度。夏令时重叠或缺失时请指定偏移。")
    FluentButton("保存到本机", ButtonStyle.Love, Modifier.heightIn(min = 48.dp).testTag("travel.save"),
        enabled = enabled && allowSave && row != null) { send(TravelIntent.Save(page.before, value)) }
}

/** 每次估时都重新说明接收方和字段，拒绝或失败不会清除手填值。 */
@Composable
private fun Journey(page: TravelPage.Ride, state: TravelState, send: (TravelIntent) -> Unit): Unit {
    val a = page.from
    val b = page.to
    var text by remember(page) { mutableStateOf(b.ride?.minutes?.toString().orEmpty()) }
    var consent by remember(page) { mutableStateOf(false) }
    Heading("${a.title} → ${b.title}")
    Muted("间隔 ${(b.start - a.end) / 60} 分钟 · 负数表示时间重叠")
    FluentInput("手填通勤分钟 · 0 表示清除", text, Modifier.testTag("travel.minutes")) { text = it }
    val minutes = text.toIntOrNull()
    FluentButton("应用到本机", ButtonStyle.Primary, Modifier.testTag("travel.apply"), enabled = !state.busy && minutes != null && minutes in 0..10080) {
        send(TravelIntent.Ride(a, b, requireNotNull(minutes)))
    }
    val start = a.point
    val end = b.point
    if (DriveService.configured == DriveService.Offline) {
        Muted("当前版本未开启联网估时，可手动填写分钟。")
        return
    }
    if (start == null || end == null) {
        Muted("在两站的「调整」里填入地点后，才可选择联网估时。")
        return
    }
    val estimate = state.estimate
    if (estimate != null && estimate.from == a.id && estimate.to == b.id) {
        FluentButton("用驾车估值 ${estimate.minutes} 分钟填入", ButtonStyle.Ghost, Modifier.testTag("travel.adopt")) { text = estimate.minutes.toString() }
    }
    if (consent) {
        Text("仅本次发送经纬度 ${start.coordinates} → ${end.coordinates} 给 OSRM 公共服务 " +
            "router.project-osrm.org。服务可见 IP 地址。不会发送名称、预算或登录信息。", Modifier.testTag("travel.privacy"))
        Muted("公共服务可能不可用。仅估算驾车时间，无实时路况。OSRM · © OpenStreetMap contributors · openstreetmap.org/copyright")
        FluentButton("仅同意这一次", ButtonStyle.Primary, Modifier.testTag("travel.allow"), enabled = !state.busy) {
            consent = false
            send(TravelIntent.Estimate(a, b))
        }
        FluentButton("不发送，继续手填", ButtonStyle.Ghost, Modifier.testTag("travel.deny")) { consent = false }
    } else FluentButton("联网估算驾车时间", ButtonStyle.Ghost, Modifier.testTag("travel.disclose"), enabled = !state.busy) { consent = true }
}

/** 预览和确认分开。未联网也能解除已有引用，绝不展示旧内容。 */
@Composable
private fun Links(row: TravelStop, state: TravelState, budgets: TravelBudgets?,
    openBill: (String) -> Unit, send: (TravelIntent) -> Unit): Unit {
    Heading("${row.title} · 本机关联")
    Muted("选择来源预览后再关联。仅在本机保存引用，不改原记录。个人与共同预算仅本人本机可见。")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val ledgerHidden = needsUnlock(LockArea.Ledger)
        val albumHidden = needsUnlock(LockArea.Album)
        TravelSource.entries.forEach { source ->
            if (if (source == TravelSource.Album) albumHidden else ledgerHidden) return@forEach
            FluentChip("${source.label} · ${row.links.count { it.source == source }}", selected = state.source == source,
                tag = "travel.browse.$source", enabled = !state.busy && (source != TravelSource.Budget || budgets != null),
                onClick = { send(TravelIntent.Browse(row, source, budgets)) })
        }
    }
    val visible = state.preview == row.id
    val choices = if (visible) state.choices else emptyList()
    val byRef = remember(choices) { choices.associateBy { it.ref } }
    row.links.forEach { ref ->
        val choice = byRef[ref]
        val tag = "${ref.source}.${ref.id}"
        val menu = buildList {
            if (choice != null && ref.source == TravelSource.Bill) {
                add(FluentMenuItem("查看原流水", "travel.open.$tag") { openBill(ref.id) })
            }
            add(FluentMenuItem("解除关联", "travel.unlink.$tag", enabled = !state.busy) {
                send(TravelIntent.Unlink(row, ref))
            })
        }
        FluentListRow(choice?.label ?: "已关联${ref.source.label} · 尾号 ${ref.id.takeLast(6)}",
            trailing = { FluentMoreMenu(menu, tag = "travel.ref.menu.$tag") })
    }
    if (!visible) return
    if (choices.isEmpty()) Muted("暂无可用${state.source?.label.orEmpty()}")
    if (state.source == TravelSource.Budget) Muted("按开始日所属发薪期关联。选择其他预算会替换原关联。")
    var query by remember(state.source) { mutableStateOf("") }
    var count by remember(state.source, query) { mutableIntStateOf(12) }
    if (choices.size > 12) FluentInput("搜索预览", query, Modifier.testTag("travel.search")) { query = it }
    val matches = remember(choices, row.links, query) {
        choices.filter { it.ref !in row.links && it.label.contains(query, ignoreCase = true) }
    }
    matches.take(count).forEach { choice ->
        FluentListRow(choice.label, subtitle = "确认关联 · 尾号 ${choice.ref.id.takeLast(6)}",
            tag = "travel.link.${choice.ref.source}.${choice.ref.id}", enabled = !state.busy) {
            send(TravelIntent.Link(row, choice))
        }
    }
    if (matches.size > count) FluentButton("更多", ButtonStyle.Ghost, Modifier.testTag("travel.next")) { count += 12 }
}

/** 按开始日显示，先按实际时间排序，同一天不重复渲染日期标题。 */
@Composable
private fun Stops(state: TravelState, sources: @Composable (String) -> Unit, go: (TravelPage) -> Unit): Unit {
    FluentButton("添加行程", ButtonStyle.Love, Modifier.heightIn(min = 48.dp).testTag("travel.add"),
        enabled = !state.busy) { go(TravelPage.Edit(null, travelPreview("", LocalDate.now()))) }
    if (state.rows.isEmpty()) Muted("先添加交通、住宿或景点。行程按实际时间排序，调整时间即可改序。")
    state.rows.forEachIndexed { index, row ->
        val previous = state.rows.getOrNull(index - 1)
        val day = row.localStart.toLocalDate()
        if (previous?.localStart?.toLocalDate() != day) Heading(day.toString())
        val end = if (row.localEnd.toLocalDate() == day) row.localEnd.toLocalTime().toString() else row.localEnd.toString()
        val id = row.id
        val menu = buildList {
            add(FluentMenuItem("调整", "travel.edit.$id") { go(TravelPage.Edit(row, row.draft())) })
            if (previous != null) {
                val label = row.ride?.let { "通勤 ${it.minutes} 分钟" } ?: "上一站通勤"
                add(FluentMenuItem(label, "travel.ride.$id") { go(TravelPage.Ride(previous, row)) })
            }
            add(FluentMenuItem("关联 · ${row.links.size}", "travel.links.$id") { go(TravelPage.Links(id)) })
            add(FluentMenuItem("删除", "travel.delete.$id", destructive = true) { go(TravelPage.Remove(row)) })
        }
        FluentListRow("${row.kind.label} · ${row.title}",
            subtitle = "${row.localStart.toLocalTime()} → $end · ${row.zone}", tag = "travel.stop.$id",
            trailing = { FluentMoreMenu(menu, tag = "travel.stop.menu.$id", label = "${row.title}的更多操作") })
        sources(id)
        if (id in state.clashes) Text("时间冲突 · 检查重叠或通勤间隔", Modifier.testTag("travel.conflict.$id"))
    }
}

/** 保留失败输入，只有成功写入时切回列表。 */
@Composable
internal fun TravelPanel(state: TravelState, budgets: TravelBudgets?, openBill: (String) -> Unit,
    sources: @Composable (String) -> Unit, close: () -> Unit, send: (TravelIntent) -> Unit): Unit {
    var page by remember(state.saved) { mutableStateOf<TravelPage>(TravelPage.List) }
    val title = when (page) {
        TravelPage.List -> "旅行"
        is TravelPage.Edit -> "编辑行程"
        is TravelPage.Links -> "行程关联"
        is TravelPage.Ride -> "通勤时间"
        is TravelPage.Remove -> "删除行程"
    }
    val back: (() -> Unit)? = if (page == TravelPage.List) null else ({
        send(TravelIntent.Close)
        page = TravelPage.List
    })
    FluentSheet(title, close, Modifier.imePadding().testTag("life.travel"), onBack = back, backTag = "travel.back",
        headerActions = {
            if (state.problem.isNotEmpty()) {
                FluentMoreMenu(listOf(FluentMenuItem("重新读取", "travel.reload", enabled = !state.busy) {
                    send(TravelIntent.Reload)
                }), tag = "travel.menu")
            }
        }) {
        Muted("仅本人本机 · 按账号和配对加密保存，解除配对后清除。")
        if (state.problem.isNotEmpty()) Text(state.problem)
        if (state.error.isNotEmpty()) Text(state.error)
        if (state.busy) Muted("处理中…")
        if (!state.ready) return@FluentSheet
        when (val show = page) {
            TravelPage.List -> Stops(state, sources) { page = it }
            is TravelPage.Edit -> TravelEditor(show, !state.busy, { page = it }, send = send)
            is TravelPage.Links -> state.rows.find { it.id == show.id }?.let { Links(it, state.visibleFor(LocalLock.current), budgets, openBill, send) }
            is TravelPage.Ride -> Journey(show, state, send)
            is TravelPage.Remove -> {
                Text("删除「${show.row.title}」及本机关联？原预算、流水、相册均会保留。")
                FluentButton("确认删除", ButtonStyle.Danger, Modifier.testTag("travel.remove"), enabled = !state.busy) { send(TravelIntent.Delete(show.row)) }
            }
        }
    }
}

@Preview
@Composable
private fun TravelPreview(): Unit {
    FluentGlassTheme {
        Column { TravelPanel(TravelState(ready = true), null, {}, {}, {}) {} }
    }
}
