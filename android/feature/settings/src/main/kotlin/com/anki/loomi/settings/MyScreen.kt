package com.anki.loomi.settings

import com.anki.loomi.designsystem.FluentIconButton
import com.anki.loomi.designsystem.FluentMenuItem
import com.anki.loomi.designsystem.FluentMoreMenu
import com.anki.loomi.designsystem.LocalDecisions

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.material3.Text
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.anki.loomi.designsystem.Action
import com.anki.loomi.designsystem.ChristmasIcons
import com.anki.loomi.designsystem.FluentGlassTheme
import com.anki.loomi.designsystem.FluentPage
import com.anki.loomi.designsystem.FluentSegmentedControl
import com.anki.loomi.designsystem.FluentTopBar
import com.anki.loomi.designsystem.GlassCard
import com.anki.loomi.designsystem.GlassSurface
import com.anki.loomi.designsystem.GradientAvatar
import com.anki.loomi.designsystem.Heading
import com.anki.loomi.designsystem.HeroGlassCard
import com.anki.loomi.designsystem.LocalFestival
import com.anki.loomi.designsystem.LocalMember
import com.anki.loomi.designsystem.LocalMyAvatarFile
import com.anki.loomi.designsystem.Muted
import com.anki.loomi.designsystem.PillBadge
import com.anki.loomi.designsystem.Tone
import com.anki.loomi.model.CycleBook
import com.anki.loomi.model.CycleField
import com.anki.loomi.model.CyclePeriod
import com.anki.loomi.model.CycleStats
import com.anki.loomi.model.FestivalId
import com.anki.loomi.model.User
import com.anki.loomi.model.cycleStats
import com.anki.loomi.model.hasGender
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * 个人页只接收账号 [user] 与只读快照 [s]，通过 [send] 派发意图。
 * [onSettings] 进入设置，未配对时 [back] 返回配对页。
 */
@Composable
fun MyScreen(
    user: User, s: MyState, onSettings: () -> Unit, back: (() -> Unit)?, send: (MyIntent) -> Unit,
): Unit {
    val member = LocalMember.current
    // 账号或关系变化时销毁内存草稿与当前授权确认，避免跨用户沿用。
    key(user.id, member.key, member.writable) {
        CycleGlossary { MyContent(user, s, onSettings, back, send) }
    }
}

/** 仅在当前配对获授权时展示伴侣视图，禁止从对方的实际日期重新推算敏感窗口。 */
@Composable
private fun MyContent(
    user: User, s: MyState, onSettings: () -> Unit, back: (() -> Unit)?, send: (MyIntent) -> Unit,
): Unit {
    val owner = user.gender == "female"
    val member = LocalMember.current
    val partner = s.partner?.takeIf { it.authorized && member.writable }
    var showPartner by remember(partner != null, owner) { mutableStateOf(!owner) }
    val shared = partner != null && showPartner
    val book = s.book.takeIf { owner && !shared }
    val stats = remember(book?.periods, s.today, book?.paused) {
        book?.let { cycleStats(it.periods, s.today, it.paused) }
    }
    var selected by remember(shared, s.today) { mutableStateOf(s.today) }
    var editor by remember(shared) { mutableStateOf<CycleEdit?>(null) }
    var submitted by remember(shared) { mutableStateOf(false) }
    val enabled = !s.busy && !s.loading && !s.preparingCard
    // 只允许在当前有效配对中选择卡片。本人的单次发送独立于长期共享设置。
    val cards = remember(member, user.id, user.gender, shared, enabled, s.cardOnline, send) {
        if (user.hasGender && member.writable && member.uid == user.id && member.pair.id.isNotBlank()) {
            val ownerId = if (shared) member.pair.partnerId.takeUnless { it == user.id }.orEmpty() else user.id
            CycleCardTarget(member.pair.id, ownerId, shared, enabled && s.cardOnline) {
                send(MyIntent.PrepareCard(it))
            }
        } else null
    }
    val reminderChoice = if (owner) rememberReminderChoice(enabled && s.book != null) {
        send(MyIntent.Reminder(it))
    } else null
    // 只有服务端确认新版本后收起表单，网络失败时允许直接重试。
    LaunchedEffect(book?.revision, s.error, s.busy, submitted) {
        val edit = editor
        if (submitted && edit != null && !s.busy) {
            if (s.error.isNotBlank()) submitted = false
            else if (book != null && book.revision != edit.original.revision) {
                submitted = false
                editor = null
            }
        }
    }
    FluentPage("me", top = {
        FluentTopBar("我的", "", leading = {
            if (back != null) FluentIconButton(Icons.AutoMirrored.Rounded.ArrowBack, "返回", "me.back", onClick = back)
        }, showAvatar = false, trailing = {
            val settingsIcon = if (LocalFestival.current?.id == FestivalId.Christmas) {
                ChristmasIcons.SnowflakeGear
            } else {
                Icons.Rounded.Settings
            }
            FluentIconButton(settingsIcon, "设置", "me.settings", onClick = onSettings)
        })
    }, master = {
        item { ProfileCard(user) }
        if (cards != null && !s.cardOnline) item {
            Muted("联网后可以发送日历卡片", Modifier.testTag("cycle.card.offline"))
        }
        if (cards != null && (s.preparingCard || s.cardError.isNotBlank())) item {
            GlassCard("", "cycle.card.status") {
                Muted(if (s.preparingCard) "正在核对日历卡片…" else s.cardError)
                if (!s.preparingCard) Action("刷新日历", "cycle.card.refresh", enabled) { send(MyIntent.Refresh) }
            }
        }
        if (s.loading || s.busy || s.error.isNotBlank()) item {
            GlassCard("", "cycle.status") {
                when {
                    s.busy -> Muted("正在保存…")
                    s.loading -> Muted("正在加载…")
                    else -> {
                        CycleText(s.error)
                        Action("重试", "cycle.retry") { send(MyIntent.Refresh) }
                    }
                }
            }
        }
        if (owner && partner != null) item {
            GlassSurface(pill = true) {
                FluentSegmentedControl(remember { listOf("我的日历", "伴侣的日历") }, if (shared) 1 else 0,
                    Modifier.fillMaxWidth(), tags = remember { listOf("cycle.mine", "cycle.partner") }) {
                    showPartner = it == 1
                }
            }
        }
        if (shared) item(key = "shared") {
            PartnerCalendar(partner, s.today, preview = false, cards = cards)
        }
        if (book != null && stats != null) item(key = "today") {
            TodayCard(book, stats, s.today, enabled, cards, s.sharingUnknown,
                stopSharing = { send(MyIntent.Share(false)) }, edit = { editor = it }) {
                selected = s.today
                send(MyIntent.Save(it))
            }
        }
        if (book != null && stats != null) item(key = "calendar") {
            CycleCalendar(book, stats, s.today, selected, false, { selected = it }, cards = cards) { card ->
                CycleActions(book, selected, s.today, enabled, { editor = it }, card)
            }
        }
    }, detail = {
        if (shared) {
            item {
                GlassCard("关于共享", if (owner) "cycle.readonly" else "cycle.partner") {
                    Muted("只能查看伴侣选定的内容，不能修改。对方可以随时调整或停止共享。")
                    CycleText("日期推算只供参考，不能用于避孕。")
                }
            }
        }
        item(key = "cycle.management") {
            val decisions = LocalDecisions.current?.profile?.takeIf { member.writable }
            if (reminderChoice != null && book != null && stats != null) {
                CyclePreferences(book, stats, s, enabled, reminderChoice, cards, decisions, send)
            } else if (decisions != null) {
                GlassCard("更多与管理", "cycle.preferences") { decisions() }
            }
        }
    })
    if (!shared && owner && book != null) editor?.let { edit ->
        CycleEditor(edit, s, close = { editor = null; submitted = false }) { changed ->
            submitted = true
            send(MyIntent.Save(changed))
        }
    }
}

/** 今天的操作和 [cards] 入口固定使用本地当天，与月历选中的历史日期无关。 */
@Composable
private fun TodayCard(
    book: CycleBook, stats: CycleStats, today: LocalDate, enabled: Boolean,
    cards: CycleCardTarget?, sharingUnknown: Boolean, stopSharing: () -> Unit,
    edit: (CycleEdit) -> Unit, save: (CycleBook) -> Unit,
) {
    val current = remember(book, today) { book.periodAt(today, today) }
    val status = remember(current, today, stats, book.paused) {
        val expected = stats.expected
        when {
            current?.end == today.toString() -> "已记录今天结束"
            current != null -> "经期第 ${ChronoUnit.DAYS.between(LocalDate.parse(current.start), today) + 1} 天"
            book.paused -> "已暂停推算，仍可记录"
            expected == null -> "连续记录 4 次开始日期后可推算下次月经"
            today > expected.end -> "已过预计日期，记得核对记录"
            today >= expected.start -> "今天在预计开始范围内"
            else -> "下次月经可能开始于 ${expected.label()}"
        }
    }
    val canStop = LocalMember.current.writable && (book.sharing || sharingUnknown || book.scope != null)
    HeroGlassCard("cycle.quick") {
        DayCardEntry(cards, book, today, today, null, quick = true) { card ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Heading("今天", Modifier.weight(1f))
                Muted("${today.monthValue} 月 ${today.dayOfMonth} 日")
                FluentMoreMenu(tag = "cycle.today.menu", items = buildList {
                    add(FluentMenuItem("记录今天", "cycle.log.today", enabled = enabled) { edit(CycleEdit.Day(book, today)) })
                    if (current != null && current.end.isBlank() && current.start < today.toString()) {
                        add(FluentMenuItem("补填结束日期", "cycle.finish.edit", enabled = enabled) {
                            edit(CycleEdit.Period(book, today, current, fillEnd = true))
                        })
                    }
                    if (card != null) add(card)
                    if (canStop) add(FluentMenuItem("停止共享", "cycle.quick.stop", destructive = true,
                        enabled = enabled, onClick = stopSharing))
                })
            }
            CycleText(status)
            TodayActions(book, today, enabled, save)
            if (canStop) {
                val scope = book.scope
                val label = when {
                    sharingUnknown || scope == null || !book.sharing -> "共享状态待核实"
                    CycleField.Note in scope.fields -> "已共享 ${scope.fields.size} 项，含私人备注"
                    else -> "已共享 ${scope.fields.size} 项"
                }
                Muted(label, Modifier.testTag("cycle.quick.summary"))
            }
        }
    }
}

/** 紧凑的单行个人资料，长昵称截断，给当日记录留出空间。 */
@Composable
private fun ProfileCard(user: User): Unit {
    val name = user.nickname.ifBlank { "我" }
    val member = LocalMember.current
    GlassCard("", "me.profile") {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            GradientAvatar(name, 38.dp, image = LocalMyAvatarFile.current)
            Text(name, Modifier.weight(1f).testTag("me.name"), maxLines = 1,
                overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
            val gender = when (user.gender) {
                "female" -> "女生"
                "male" -> "男生"
                else -> "待补充"
            }
            PillBadge(gender, Tone.Primary, Modifier.testTag("me.gender"))
            Muted(when {
                member.writable -> "已配对"
                member.paired -> "冷静期"
                else -> "未配对"
            })
        }
    }
}

/** 手机和宽屏预览共用一套示例数据。 */
@Preview
@Preview(widthDp = 900, heightDp = 760)
@Composable
private fun MyScreenPreview(): Unit {
    val today = LocalDate.of(2026, 12, 16)
    val periods = (0L..3L).map {
        val date = today.minusDays(it * 28L + 8L)
        CyclePeriod(date.toString(), date.plusDays(4).toString())
    }
    FluentGlassTheme {
        MyScreen(User(nickname = "小满", gender = "female"),
            MyState(book = CycleBook(periods = periods), today = today, loading = false), {}, null) {}
    }
}
