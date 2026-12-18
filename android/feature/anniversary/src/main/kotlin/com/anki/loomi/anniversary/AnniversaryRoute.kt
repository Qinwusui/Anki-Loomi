package com.anki.loomi.anniversary

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.runtime.saveable.rememberSaveable
import java.time.LocalDate
import java.time.DateTimeException
import java.time.temporal.ChronoUnit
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
import android.Manifest
import android.content.pm.PackageManager
import com.anki.loomi.sync.offsets
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.NotificationManagerCompat

/** 仅路由层依赖 ViewModel。 */
@Composable
fun AnniversaryRoute(onBack: (() -> Unit)? = null): Unit {
    val vm = koinViewModel<AnniversaryViewModel>()
    val state by vm.state.collectAsStateWithLifecycle()
    Notices(vm.effects)
    AnniversaryScreen(state, onBack, vm::accept)
}

/** 与首页相同，起始日计作第一天。 */
internal fun loveDays(start: String, today: LocalDate): Long? = try {
    ChronoUnit.DAYS.between(LocalDate.parse(start), today) + 1
} catch (_: DateTimeException) { null }

/** 同步提醒任务的默认规则，显式空列表代表关闭。 */
internal fun reminderLabel(json: String): String {
    val days = if (json.isBlank() || json == "null") offsets else try {
        codec.decodeFromString<List<Int>>(json)
    } catch (_: IllegalArgumentException) { return "提醒待核对" }
    return days.joinToString(" / ") { if (it == 0) "当天" else "提前 $it 天" }.ifBlank { "未开启提醒" }
}

@Composable
fun AnniversaryScreen(s: State, send: (Intent) -> Unit): Unit = AnniversaryScreen(s, null, send)

/** 保留原展示入口，生活导航额外提供显式返回键。 */
@Composable
private fun AnniversaryScreen(s: State, onBack: (() -> Unit)?, send: (Intent) -> Unit): Unit {
    val member = LocalMember.current
    val start = member.pair.loveStartDate
    val context = LocalContext.current
    var hasNotifyPerm by remember {
        mutableStateOf(
            NotificationManagerCompat.from(context).areNotificationsEnabled() &&
                (Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
        )
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasNotifyPerm = granted
    }
    var adding by rememberSaveable { mutableStateOf(false) }
    var editingLoveStart by rememberSaveable { mutableStateOf<String?>(null) }
    fun edit(value: State) = send(Intent.Edit(value))
    FluentPage("dates", top = {
        FluentTopBar("纪念日", "公历与农历提醒", leading = {
            if (onBack != null) IconPill(Icons.Rounded.ArrowBack, "返回生活", "dates.back", onClick = onBack)
        }) {
            IconPill(Icons.Rounded.Refresh, "刷新", "dates.refresh") { send(Intent.Refresh) }
            if (member.writable) FluentButton("新增", ButtonStyle.Primary, modifier = Modifier.testTag("dates.open"), icon = Icons.Rounded.Add) {
                edit(s.copy(editingId = "", title = "", lunar = false, date = "", selected = offsets))
                adding = true
            }
        }
    }, master = {
        item {
            HeroGlassCard("love.start") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Heading("恋爱起始时间", Modifier.weight(1f))
                    if (member.writable) IconPill(Icons.Rounded.Edit, "修改起始日", "love.edit") {
                        editingLoveStart = start
                    }
                }
                Text(start.ifBlank { "尚未设置" })
                BigMetric(loveDays(start, LocalDate.now())?.let { "已相恋 $it 天" } ?: "日期待核对",
                    color = LocalFluentPalette.current.loveAccent)
                PillBadge("纪念日提醒 · 提前 7 / 3 / 1 天及当天", Tone.Love, icon = Icons.Rounded.Notifications)
                if (!hasNotifyPerm && Build.VERSION.SDK_INT >= 33) Action("允许提醒", "dates.notify") {
                    permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
        }
    }, detail = {
        if (s.cards.isEmpty()) item { Muted("还没有纪念日") }
        items(s.cards, key = { it.row.id }) { (row, days) ->
            val canEdit = member.writable && row.id != "love"
            GlassCard("", "date." + row.id, if (canEdit) Modifier.clickable {
                val isLunar = row.calendarType == "lunar"
                val remind = runCatching { codec.decodeFromString<List<Int>>(row.remindDaysJson) }.getOrDefault(offsets)
                edit(s.copy(
                    editingId = row.id,
                    title = row.title,
                    lunar = isLunar,
                    date = if (isLunar) "${row.lunarMonth}-${row.lunarDay}" else row.dateStr,
                    selected = remind,
                ))
                adding = true
            } else Modifier) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f), Arrangement.spacedBy(5.dp)) {
                        val lunar = row.calendarType == "lunar"
                        Heading(row.title)
                        Muted(if (lunar) "${row.lunarMonth} 月 ${row.lunarDay} 日" else row.dateStr)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            PillBadge(if (lunar) "农历" else "公历", if (lunar) Tone.Love else Tone.Primary)
                            PillBadge(remember(row.remindDaysJson) { reminderLabel(row.remindDaysJson) }, Tone.Success)
                        }
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        BigMetric(when (days) { null -> "—"; 0L -> "今天"; else -> days.toString() })
                        if (days != 0L) Muted(if (days == null) "日期待核对" else "天后")
                    }
                }
                if (member.writable) LocalChatLinks.current?.let { links ->
                    Action("引用到聊天", "reference.anniversary." + row.id) { links.quote("anniversary", row.id) }
                }
                val assistant = LocalLifeAI.current
                if (assistant != null && member.writable) Actions {
                    val sources = if (row.id == "love") emptyList() else listOf(row.id)
                    val hint = if (row.id == "love") "恋爱起始日 $start" else ""
                    Action("一起策划惊喜", "life.surprise." + row.id) { assistant.open("surprise", hint, sources) }
                    if (days != null && days in 0L..7L) Action("写周年回忆", "life.anniversary." + row.id) {
                        assistant.open("memoir", hint, sources)
                    }
                }
            }
        }
    })
    editingLoveStart?.let { draft ->
        if (member.writable) FluentSheet("修改恋爱起始日", { editingLoveStart = null }) {
            FluentInput("YYYY-MM-DD", draft, Modifier.testTag("love.date")) { editingLoveStart = it }
            FluentButton("保存", ButtonStyle.Primary, Modifier.fillMaxWidth().testTag("love.save"),
                enabled = draft.isNotBlank()) {
                send(Intent.UpdateLoveStart(draft))
                editingLoveStart = null
            }
        }
    }
    if (adding && member.writable) FluentSheet(if (s.editingId.isNotBlank()) "编辑纪念日" else "添加纪念日",
        { adding = false }, Modifier.testTag("date.form")) {
        if (s.editingId.isBlank()) {
            Muted("常用模板")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(
                    Triple("恋爱周年", false, start),
                    Triple("结婚周年", false, ""),
                    Triple("TA的生日", false, ""),
                    Triple("七夕情人节", true, "7-7"),
                    Triple("百日纪念", false, ""),
                ).forEach { (tplTitle, tplLunar, tplDate) ->
                    FluentButton(tplTitle, ButtonStyle.Ghost) {
                        edit(s.copy(title = tplTitle, lunar = tplLunar, date = tplDate))
                    }
                }
            }
        }
        FluentInput("名称", s.title, Modifier.testTag("date.title")) { edit(s.copy(title = it)) }
        FluentSegmentedControl(listOf("公历", "农历"), if (s.lunar) 1 else 0, tags = listOf("solar", "lunar")) {
            if (s.lunar != (it == 1)) edit(s.copy(lunar = it == 1, date = ""))
        }
        FluentInput(if (s.lunar) "农历月-日 · 8-15" else "YYYY-MM-DD", s.date, Modifier.testTag("date.input")) {
            edit(s.copy(date = it))
        }
        Muted("提醒时间")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            offsets.forEach { day ->
                val active = day in s.selected
                FluentButton(if (day == 0) "当天" else "提前 $day 天",
                    if (active) ButtonStyle.Primary else ButtonStyle.Ghost, Modifier.testTag("offset.$day")) {
                    edit(s.copy(selected = if (active) s.selected - day else s.selected + day))
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (s.editingId.isNotBlank()) {
                FluentButton("删除", ButtonStyle.Danger, Modifier.testTag("date.delete")) {
                    send(Intent.Delete(s.editingId))
                    adding = false
                }
            }
            FluentButton("保存", ButtonStyle.Primary, modifier = Modifier.weight(1f).testTag("date.save"),
                enabled = s.date.isNotBlank() && s.title.isNotBlank()) { send(Intent.Save); adding = false }
        }
    }
}

@Preview @Composable
private fun AnniversaryPreview() {
    FluentGlassTheme { AnniversaryScreen(State()) {} }
}
