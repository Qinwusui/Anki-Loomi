package com.anki.loomi.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.anki.loomi.designsystem.Action
import com.anki.loomi.designsystem.ButtonStyle
import com.anki.loomi.designsystem.FluentButton
import com.anki.loomi.designsystem.FluentGlassTheme
import com.anki.loomi.designsystem.FluentPage
import com.anki.loomi.designsystem.FluentSegmentedControl
import com.anki.loomi.designsystem.FluentTopBar
import com.anki.loomi.designsystem.GlassCard
import com.anki.loomi.designsystem.GradientAvatar
import com.anki.loomi.designsystem.Heading
import com.anki.loomi.designsystem.HeroGlassCard
import com.anki.loomi.designsystem.IconPill
import com.anki.loomi.designsystem.LocalMember
import com.anki.loomi.designsystem.LocalMyAvatarFile
import com.anki.loomi.designsystem.Muted
import com.anki.loomi.designsystem.PillBadge
import com.anki.loomi.designsystem.Tone
import com.anki.loomi.model.CycleBook
import com.anki.loomi.model.CyclePeriod
import com.anki.loomi.model.User
import com.anki.loomi.model.cycleStats
import java.time.LocalDate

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

/** 仅在明确授权的有效关系内接收伴侣日期。撤回时直接移除伴侣页。 */
@Composable
private fun MyContent(
    user: User, s: MyState, onSettings: () -> Unit, back: (() -> Unit)?, send: (MyIntent) -> Unit,
): Unit {
    val owner = user.gender == "female"
    val member = LocalMember.current
    val partner = s.partner?.takeIf { it.authorized && member.writable }
    var showPartner by remember(partner != null, owner) { mutableStateOf(!owner) }
    val shared = partner != null && showPartner
    val book = when {
        shared -> remember(partner) {
            val dates = requireNotNull(partner)
            CycleBook(periods = dates.periods, paused = !dates.predictionAllowed)
        }
        owner -> s.book
        else -> null
    }
    val stats = remember(book, s.today, shared) {
        book?.let {
            val all = cycleStats(it.periods, s.today, it.paused)
            if (shared) all.copy(ovulation = null, fertile = null) else all
        }
    }
    var selected by remember(shared, s.today) { mutableStateOf(s.today) }
    var editor by remember(shared) { mutableStateOf<CycleEdit?>(null) }
    var submitted by remember(shared) { mutableStateOf(false) }
    val enabled = !s.busy && !s.loading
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
            if (back != null) IconPill(Icons.AutoMirrored.Rounded.ArrowBack, "返回", "me.back", onClick = back)
        }, showAvatar = false, trailing = {
            FluentButton("设置", ButtonStyle.Tonal, Modifier.testTag("me.settings"),
                icon = Icons.Rounded.Settings, onClick = onSettings)
        })
    }, master = {
        item { ProfileCard(user) }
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
            FluentSegmentedControl(remember { listOf("我的日历", "伴侣的日历") }, if (shared) 1 else 0,
                Modifier.fillMaxWidth(), tags = remember { listOf("cycle.mine", "cycle.partner") }) {
                showPartner = it == 1
            }
        }
        if (book != null && stats != null) item {
            CycleCalendar(book, stats, s.today, selected, shared, { selected = it }) {
                if (!shared) {
                    CycleActions(book, selected, s.today, enabled, { editor = it }) { send(MyIntent.Save(it)) }
                }
            }
        }
    }, detail = {
        if (shared) {
            item {
                GlassCard("关于共享", if (owner) "cycle.readonly" else "cycle.partner") {
                    Muted("只能查看伴侣共享的日期。对方可以随时停止共享。")
                    CycleText("日期推算只供参考，不能用于避孕。")
                }
            }
        } else if (reminderChoice != null && book != null && stats != null) {
            item { CycleInsights(stats, book.paused, enabled) { send(MyIntent.Save(book.copy(paused = !book.paused))) } }
            item { CyclePreferences(book, s, enabled, reminderChoice, send) }
        }
    })
    if (!shared && owner && book != null) editor?.let { edit ->
        CycleEditor(edit, s, close = { editor = null; submitted = false }) { changed ->
            submitted = true
            send(MyIntent.Save(changed))
        }
    }
}

/** 使用全局头像缓存，缺图时显示昵称首字。 */
@Composable
private fun ProfileCard(user: User): Unit {
    val name = user.nickname.ifBlank { "我" }
    val member = LocalMember.current
    HeroGlassCard("me.profile") {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            GradientAvatar(name, 56.dp, image = LocalMyAvatarFile.current)
            Column(Modifier.weight(1f), Arrangement.spacedBy(5.dp)) {
                Heading(name, Modifier.testTag("me.name"))
                val gender = when (user.gender) {
                    "female" -> "女生"
                    "male" -> "男生"
                    else -> "待补充"
                }
                PillBadge(gender, Tone.Primary, Modifier.testTag("me.gender"))
            }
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
