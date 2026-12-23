package com.anki.loomi.finance

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.tooling.preview.Preview
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.anki.loomi.designsystem.*
import org.koin.compose.viewmodel.koinViewModel
import java.time.YearMonth

/** 只有点击本笔定位才请求权限。授权弹窗返回后等前台恢复，退出或换单丢弃回调。 */
@Composable
internal fun HeatRoute(ledger: State, close: () -> Unit): Unit {
    val model = koinViewModel<HeatModel>()
    val state by model.state.collectAsStateWithLifecycle()
    val member = LocalMember.current
    val context = LocalContext.current
    DisposableEffect(model, member.key) { onDispose { model.accept(HeatIntent.Close) } }
    LaunchedEffect(model, member.key, ledger.ledgerKey, ledger.loaded, ledger.month, ledger.transactions, ledger.accounts) {
        model.accept(HeatIntent.Open(member, ledger))
    }
    var resumed by remember { mutableStateOf(false) }
    LifecycleResumeEffect(model, member.key) {
        resumed = true
        model.accept(HeatIntent.Visible(true))
        onPauseOrDispose {
            resumed = false
            model.accept(HeatIntent.Visible(false))
        }
    }
    Notices(model.effects)
    if (state.key != member.key || ledger.ledgerKey != member.key) {
        FluentSheet("消费热力图", close) { Muted("请重新打开当前账本") }
        return
    }
    val id = state.editor?.row?.id
    var requested by remember(member.key, id) { mutableStateOf(false) }
    var granted by remember(member.key, id) { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (requested) {
            requested = false
            if (ok) granted = true else model.accept(HeatIntent.Denied)
        }
    }
    LaunchedEffect(granted, resumed, id) {
        if (granted && resumed && id != null) {
            granted = false
            model.accept(HeatIntent.Locate(id))
        }
    }
    HeatSheet(state, close, model::accept) {
        val coarse = Manifest.permission.ACCESS_COARSE_LOCATION
        if (resumed && id != null && !requested) {
            if (context.checkSelfPermission(coarse) == PackageManager.PERMISSION_GRANTED) model.accept(HeatIntent.Locate(id))
            else {
                requested = true
                permission.launch(coarse)
            }
        }
    }
}

/** 正常日期栏显示日号和热度级数，读屏可直接听到金额。 */
@Composable
private fun HeatDays(chart: HeatChart, state: HeatState, send: (HeatIntent) -> Unit): Unit {
    val accent = LocalFluentPalette.current.primary
    val shape = remember { RoundedCornerShape(12.dp) }
    Muted("点日期查看流水 · 0–4 级表示当天消费相对本月峰值的高低")
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)) {
        chart.days.forEachIndexed { index, cents ->
            val day = index + 1
            val level = if (cents == 0L) 0 else (cents.toDouble() / chart.peak * 4).toInt().coerceAtMost(3) + 1
            val selected = state.day == day
            val description = "${state.month} ${day}日 ${state.unit} ${money(cents)}" + if (selected) " 已选择" else ""
            FluentChip("$day · $level 级", selected, onClick = { send(HeatIntent.Day(if (selected) null else day)) },
                Modifier.background(accent.copy(alpha = level * .10f), shape).semantics { contentDescription = description },
                tag = "heat.day.$day")
        }
    }
}

/** 选中原单后才允许记录地点，定位只为本笔提供预览。 */
@Composable
private fun PlaceForm(editor: PlaceEditor, state: HeatState, send: (HeatIntent) -> Unit, locate: () -> Unit): Unit {
    val row = editor.row
    val wallet = state.wallet ?: return
    val local = wallet.pending[row.id]
    val migrating = wallet.remote != null && local != null
    Text("${state.month} ${row.day}日 ${row.time} · ${row.account} · ${row.category} · 净消费 ${state.unit} ${money(row.net)}")
    Text(if (wallet.remote == null) "仅本机 · 升级后由你逐笔确认共享" else "确认后地点随本笔流水双方可见")
    if (migrating) Text("本机 · ${local.label}\n线上 · ${row.place ?: "未标注"}")
    else if (row.place != null) Text("当前地点 · ${row.place}")
    val idle = !state.busy && !state.locating
    when (editor.mode) {
        PlaceMode.Edit -> {
            if (editor.draft.sampled) Text("大致位置 · ${editor.draft.label}")
            else FluentInput("手填地点", editor.draft.label, Modifier.testTag("heat.label")) { send(HeatIntent.Label(it)) }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("家附近", "公司附近", "商场").forEachIndexed { i, label ->
                    FluentChip(label, editor.draft.label == label, onClick = { send(HeatIntent.Label(label)) }, enabled = idle, tag = "heat.pick.$i")
                }
                if (editor.draft.sampled) FluentChip("改为手填", false, onClick = { send(HeatIntent.Label("")) }, enabled = idle, tag = "heat.manual")
            }
            Muted("仅为本笔获取一次当前大致位置，坐标保留两位小数。不会开启实时共享。")
            FluentListRow(if (state.locating) "正在定位…" else "本次定位", tag = "heat.locate", enabled = idle, onClick = locate)
            Text("将保存 · ${editor.draft.label.trim().ifBlank { "请选择或输入地点" }}")
        }
        PlaceMode.Discard -> Text("只清除本机副本，线上地点保持原样。")
        PlaceMode.Remove -> Text("解除这笔流水的地点，保留原流水。")
    }
    val confirm = when (editor.mode) {
        PlaceMode.Edit -> if (wallet.remote == null) "确认保存到本机" else "确认双方可见"
        PlaceMode.Remove -> "确认解除"
        PlaceMode.Discard -> "确认清除本机副本"
    }
    FluentButton(confirm, ButtonStyle.Primary, Modifier.testTag("heat.save"),
        enabled = idle && (editor.mode != PlaceMode.Edit || editor.draft.label.isNotBlank())) { send(HeatIntent.Save) }

}

/** 同一面板选择日期、查看所有分类环比、分地点统计和预览地点。 */
@Composable
internal fun HeatSheet(state: HeatState, close: () -> Unit, send: (HeatIntent) -> Unit, locate: () -> Unit): Unit {
    val editor = state.editor
    val onBack: (() -> Unit)? = if (editor != null && !state.busy) {
        { send(HeatIntent.Back) }
    } else null
    // 地点保存和本机清理完成后才关闭编辑页，避免中途取消回执。
    val dismiss: () -> Unit = { if (editor == null || !state.busy) close() }
    key(editor?.row?.id) {
        FluentSheet(if (editor == null) "消费热力图" else "核对地点", dismiss, Modifier.testTag("heat.sheet"),
            onBack = onBack, headerActions = {
                if (editor == null && state.wallet != null) {
                    FluentIconButton(Icons.Rounded.Refresh, "刷新地点", "heat.refresh", enabled = !state.busy) {
                        send(HeatIntent.Refresh)
                    }
                } else if (editor?.mode == PlaceMode.Edit && !state.busy && !state.locating) {
                    val wallet = state.wallet
                    val item = when {
                        wallet?.remote != null && editor.row.id in wallet.pending ->
                            FluentMenuItem("保留线上，清除本机副本", "heat.discard", destructive = true) {
                                send(HeatIntent.Mode(PlaceMode.Discard))
                            }
                        editor.row.place != null -> FluentMenuItem("解除地点", "heat.remove", destructive = true) {
                            send(HeatIntent.Mode(PlaceMode.Remove))
                        }
                        else -> null
                    }
                    if (item != null) FluentMoreMenu(listOf(item), tag = "heat.place.menu", label = "地点操作")
                }
            }) {
            if (state.error.isNotBlank()) {
                Text(state.error, Modifier.testTag("heat.error"))
                Action("重新加载", "heat.retry") { send(HeatIntent.Refresh) }
            }
            if (editor != null) {
                PlaceForm(editor, state, send, locate)
                return@FluentSheet
            }
            val wallet = state.wallet
            if (state.busy) Muted("正在读取…")
            val chart = state.chart
            if (chart == null) {
                if (!state.busy && state.error.isBlank()) Muted("添加账户和消费后可查看本月分布")
                return@FluentSheet
            }
            Heading("${state.month} · ${state.unit} ${money(chart.total)}")
            Muted("按账本选中月份统计，已扣除本机确认的退款和差额。返回账本可切换月份。")
            if (state.charts.size > 1) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                state.charts.keys.forEach { unit ->
                    FluentChip(unit, state.unit == unit, onClick = { send(HeatIntent.Currency(unit)) }, tag = "heat.currency.$unit")
                }
            }
            if (wallet != null) {
                val status = when {
                    wallet.offline || !wallet.ledger.loaded -> "缓存只读 · 断网仅显示本机地点"
                    wallet.remote == null -> "仅本机 · 升级后由你确认同步"
                    wallet.pending.isNotEmpty() -> "待同步 · 地点分布只计线上标签"
                    else -> "地点已同步 · 双方可见"
                }
                Muted(status)
                if (wallet.remote != null) chart.rows.filter { it.id in wallet.pending }.forEach { row ->
                    FluentListRow("核对 ${row.day}日 ${row.category} ${money(row.net)}", tag = "heat.review.${row.id}",
                        enabled = wallet.editable(row.id), showChevron = true) { send(HeatIntent.Edit(row.id)) }
                }
            }
            HeatDays(chart, state, send)
            val day = state.day
            if (day != null) {
                Heading("${day}日 · ${state.unit} ${money(chart.days[day - 1])}")
                val rows = chart.byDay[day].orEmpty()
                if (rows.isEmpty()) Muted("当天暂无消费")
                rows.forEach { row ->
                    val canEdit = wallet?.editable(row.id) == true
                    FluentListRow("${row.category} · ${money(row.net)}",
                        subtitle = "${row.time} · ${row.account} · ${row.place ?: "未标注"}",
                        tag = "heat.edit.${row.id}", showChevron = canEdit,
                        onClick = if (!canEdit) null else { { send(HeatIntent.Edit(row.id)) } })
                }
            }
            Heading("分类趋势 · ${state.unit}")
            val names = remember(chart) { (chart.categories.keys + chart.previous.keys).sortedByDescending { chart.categories[it] ?: 0L } }
            if (names.isEmpty()) Muted("近两月暂无消费")
            names.forEach { name ->
                val amount = chart.categories[name] ?: 0L
                val last = chart.previous[name] ?: 0L
                Text("$name  ${money(amount)} · 上月 ${money(last)} · ${if (amount > last) "+" else ""}${money(amount - last)}")
            }
            if (wallet != null) {
                Heading("地点分布 · ${state.unit}")
                if (chart.places.isEmpty()) Muted("本月暂无消费")
                chart.places.forEach { (label, amount) -> Text("${label ?: "未标注"}  ${money(amount)}") }
            }
        }
    }
}

/** 日期和趋势在窄屏的预览。 */
@Preview
@Composable
private fun HeatPreview(): Unit {
    val chart = HeatChart(listOf(100L, 200L, 0L), mapOf("餐饮" to 300L), emptyMap(), emptyMap(), emptyList())
    FluentGlassTheme { HeatSheet(HeatState(month = YearMonth.of(2026, 3), charts = mapOf("CNY" to chart),
        unit = "CNY"), {}, {}) {} }
}
