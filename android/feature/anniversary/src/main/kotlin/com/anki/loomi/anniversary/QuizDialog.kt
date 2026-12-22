package com.anki.loomi.anniversary

import android.view.inputmethod.EditorInfo
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*

/** 同机体验仅限本弹窗。交接不保留上一位的编辑器，也没有返回上一题的导航栈。 */
private sealed interface Turn {
    data object First : Turn
    class Handoff(val first: String) : Turn
    class Second(val first: String) : Turn
    class Shown(val result: QuizAnswers) : Turn
    data object Skipped : Turn
}

/** 每类默认给出可直接玩的样题。 */
private val QuizKind.label: String get() = when (this) {
    QuizKind.Match -> "默契"
    QuizKind.Truth -> "真心话"
    QuizKind.Dare -> "大冒险"
}

private val QuizKind.examples: List<String> get() = when (this) {
    QuizKind.Match -> listOf("如果现在一起去旅行，我们会选哪座城市？", "谁会先在电影中途睡着？", "用一种颜色代表我们，你选什么？")
    QuizKind.Truth -> listOf("最近哪件小事让你感到被爱？", "初见时，你最先注意到什么？", "你想一起学会什么新本领？")
    QuizKind.Dare -> listOf("用三个表情演一出我们的相遇，写下你的表情。", "即兴哼一首歌，写下歌名。", "想一个有趣的新昵称，写下来给对方。")
}

/** 用安全窗口阻止系统截图和最近任务预览。输入与同机答案均不进入可恢复状态。 */
@Composable
internal fun QuizDialog(state: QuizState, close: () -> Unit, send: (QuizIntent) -> Unit): Unit {
    val member = LocalMember.current
    Dialog(close, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn,
        usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        // 安全窗口不跨窗口采样生活页的毛玻璃背景，交接时遮住下层内容。
        val theme = LocalTheme.current
        CompositionLocalProvider(LocalTheme provides remember(theme) { theme.copy(blur = 0f, tint = 1f) }) {
            Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding().padding(16.dp), Alignment.Center) {
                GlassSurface(Modifier.widthIn(max = 520.dp).fillMaxWidth().testTag("life.quiz")) {
                    Column(Modifier.verticalScroll(rememberScrollState()).padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (member.writable && member.pair.id.isNotBlank() && member.pair.partnerId.isNotBlank() &&
                            member.uid != member.pair.partnerId) {
                            QuizPanel(state, close, send)
                        } else {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Heading("双人答题", Modifier.weight(1f))
                                FluentIconButton(Icons.Rounded.Close, "关闭", "quiz.close", onClick = close)
                            }
                            Muted("请先完成配对，只有双方可以一起玩。")
                        }
                    }
                }
            }
        }
    }
}

/** 同机期间隐藏所有异步内容，收到对方的邀请也不会打断交接。 */
@Composable
private fun QuizPanel(state: QuizState, close: () -> Unit, send: (QuizIntent) -> Unit): Unit {
    var kind by remember { mutableStateOf(QuizKind.Match) }
    var sample by remember { mutableIntStateOf(0) }
    var custom by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf("") }
    var turn by remember { mutableStateOf<Turn?>(null) }
    val focus = LocalFocusManager.current
    // 编辑与点击可能在同一帧内发生。题目在开局或发邀请时按最新编辑状态读取。
    val question by remember { derivedStateOf { if (custom) draft.trimQuizText() else kind.examples[sample] } }
    fun checkedQuestion(): String? {
        focus.clearFocus(force = true)
        return question.takeIf { it.validQuizText(160) }
    }
    val step = turn
    val localInProgress = step != null && step !is Turn.Shown && step !is Turn.Skipped
    val book = state.book
    val open = book?.open
    val finished = book?.rounds.orEmpty().filter { it.phase != QuizPhase.Open }
    var more by remember(book?.revision) { mutableStateOf(false) }
    val history = if (open == null && step == null) finished.drop(1) else finished
    val valid = question.validQuizText(160)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Heading("双人答题", Modifier.weight(1f))
        if (!localInProgress) FluentMoreMenu(buildList {
            if (book != null && open == null) {
                add(FluentMenuItem("邀请对方稍后答题", "quiz.invite", enabled = valid && !state.busy) {
                    val latest = checkedQuestion() ?: return@FluentMenuItem
                    turn = null
                    send(QuizIntent.Send(book, QuizRequest(book.couple, QuizAction.Invite, book.revision, kind = kind, question = latest)))
                })
            }
            add(FluentMenuItem("换一题", "quiz.next") {
                sample = (sample + 1) % kind.examples.size
                custom = false
                turn = null
            })
            add(FluentMenuItem("刷新邀请和结果", "quiz.refresh", enabled = !state.busy) { send(QuizIntent.Refresh) })
            if (history.isNotEmpty()) {
                add(FluentMenuItem(if (more) "收起之前的题" else "查看之前的题", "quiz.history") { more = !more })
            }
        }, tag = "quiz.menu")
        FluentIconButton(Icons.Rounded.Close, "关闭", "quiz.close", onClick = close)
    }
    if (localInProgress) {
        LocalTurn(step, question) { turn = it }
        return
    }
    if (step is Turn.Shown) Result(step.result, local = true)
    if (step is Turn.Skipped) Muted("本题已跳过，答案已清除", Modifier.testTag("quiz.skipped"))
    // 上层由会话、配对、可写状态分隔。临时失败只保留同题文本，重新核权前不挂载编辑器。
    // 进入同机步骤会从上方提前返回，此处的异步草稿随之销毁。
    var remoteAnswer by remember(LocalMember.current.key, state.draftRound) { mutableStateOf("") }
    if (open != null) {
        key(open.id) {
            Heading("${open.kind.label} · " + if (open.invited) "对方邀请你" else "已邀请对方")
            Text(open.question)
            if (open.submitted) Muted("已提交，等对方答完再一起揭晓。")
            else Answer(state.busy, "提交我的答案", { remoteAnswer }, { remoteAnswer = it }) { answer ->
                send(QuizIntent.Send(book, QuizRequest(book.couple, QuizAction.Answer, id = open.id, answer = answer)))
            }
            Skip(state.busy) {
                send(QuizIntent.Send(book, QuizRequest(book.couple, QuizAction.Skip, id = open.id)))
            }
        }
    }
    if (state.review) Muted("提交结果未确认，请刷新核对。不会自动重发。")
    if (state.failed) Muted(if (book == null) "无法读取邀请，可刷新重试或先同机玩。" else "变更未确认，请核对后重试。")
    if (book == null) Muted(if (state.busy) "正在核对邀请…" else "仅本机 · 异步邀请需要联网并由服务端支持。")
    else Muted("已同步 · 仅配对双方可见，保留最近三题。")
    if (open == null && step == null) finished.firstOrNull()?.let { Previous(it) }
    if (more) history.forEach { Previous(it) }

    Heading(if (open == null) "选一道题" else "也可以同机轮流玩")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        QuizKind.entries.forEach { option ->
            FluentChip(option.label, selected = kind == option, tag = "quiz.$option", onClick = {
                kind = option
                sample = 0
                turn = null
            })
        }
    }
    // 编辑器固定在原位，推荐题可以直接改，换题仍能找回本人写的题目。
    QuizInput("自建题目（最多 160 字）", if (custom) draft else question, "quiz.prompt") {
        draft = it
        custom = true
        turn = null
    }
    FluentChip(if (custom) "用推荐题" else "自建题", selected = custom, tag = "quiz.custom", onClick = {
        custom = !custom
        turn = null
    })
    Muted("独立作答，两人都提交后揭晓。揭晓前任何一人都能跳过整题并清除答案。")
    FluentButton("本机轮流玩", ButtonStyle.Primary, Modifier.fillMaxWidth().testTag("quiz.local"),
        enabled = valid, onClick = { if (checkedQuestion() != null) turn = Turn.First })
}

/** 第一位交卷后只保留内存值；交接时销毁输入法连接，下一位使用新的安全编辑器。 */
@Composable
private fun LocalTurn(turn: Turn, question: String, next: (Turn) -> Unit): Unit {
    var localAnswer by remember(turn) { mutableStateOf("") }
    Muted("仅本机 · 关闭后清除本轮，答案不会上传。")
    when (turn) {
        Turn.First -> {
            Heading("第一位作答")
            Text(question)
            Answer(false, "提交并隐藏", { localAnswer }, { localAnswer = it }) { next(Turn.Handoff(it)) }
        }
        is Turn.Handoff -> {
            Heading("答案已隐藏，请把手机交给对方")
            FluentButton("我已接过手机", ButtonStyle.Primary, Modifier.testTag("quiz.handoff")) { next(Turn.Second(turn.first)) }
        }
        is Turn.Second -> {
            Heading("第二位作答")
            Text(question)
            Answer(false, "提交并揭晓", { localAnswer }, { localAnswer = it }) { next(Turn.Shown(QuizAnswers(turn.first, it))) }
        }
        Turn.Skipped, is Turn.Shown -> return
    }
    Skip(false) { next(Turn.Skipped) }
}

/** 普通中文键盘让本人核对文字；局部禁止个性化学习和编辑器状态恢复。 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun QuizInput(label: String, value: String, tag: String, edit: (String) -> Unit): Unit {
    val privacy = remember {
        PlatformTextInputInterceptor { request, next ->
            next.startInputMethod { info ->
                val connection = request.createInputConnection(info)
                info.imeOptions = info.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                connection
            }
        }
    }
    CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
        InterceptPlatformTextInput(privacy) {
            FluentInput(label, value, Modifier.testTag(tag), lines = 4, onChange = edit)
        }
    }
}

/** 每次交接独立创建编辑器，直接读取最新输入，交卷同步解除焦点。 */
@Composable
private fun Answer(busy: Boolean, label: String, current: () -> String, edit: (String) -> Unit, submit: (String) -> Unit): Unit {
    val focus = LocalFocusManager.current
    val value = current()
    QuizInput("独立作答（最多 240 字）", value, "quiz.answer", edit)
    FluentButton(label, ButtonStyle.Love, Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("quiz.submit"),
        enabled = !busy && value.validQuizText(240), onClick = {
            focus.clearFocus(force = true)
            // 显示值和按钮状态可能仍是上一帧，清焦后重新读取与校验本题编辑器。
            val latest = current()
            if (!busy && latest.validQuizText(240)) submit(latest.trimQuizText())
        })
}

/** 两种玩法均明确跳过的影响范围。 */
@Composable
private fun Skip(busy: Boolean, skip: () -> Unit): Unit {
    FluentButton("跳过整题并清除双方答案", ButtonStyle.Ghost, Modifier.testTag("quiz.skip"), enabled = !busy, onClick = skip)
}

/** 只有揭晓结果才能进入历史展示。 */
@Composable
private fun Previous(round: QuizRound): Unit {
    FluentListRow(round.question, subtitle = round.kind.label)
    when (round.phase) {
        QuizPhase.Skipped -> Muted("整题已跳过，答案已清除")
        QuizPhase.Revealed -> round.answers?.let { Result(it, false) }
        QuizPhase.Open -> Unit
    }
}

@Composable
private fun Result(answers: QuizAnswers, local: Boolean): Unit {
    Heading("一起揭晓")
    val first = if (local) "第一位" else "我"
    val second = if (local) "第二位" else "对方"
    Text("$first · ${answers.mine}\n$second · ${answers.partner}", Modifier.testTag("quiz.result"))
}

@Preview
@Composable
private fun QuizPreview(): Unit {
    FluentGlassTheme { Column { QuizPanel(QuizState(), {}) {} } }
}
