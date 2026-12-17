package com.anki.loomi

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import com.anki.loomi.chat.LocalLifeChatDraft
import com.anki.loomi.decision.LocalDateDecision
import com.anki.loomi.designsystem.*
import com.anki.loomi.finance.ReceiptEditor
import com.anki.loomi.finance.ReceiptRow
import com.anki.loomi.finance.money
import com.anki.loomi.finance.parseReceiptCents
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.Sync
import com.anki.loomi.sync.offsets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import org.koin.compose.koinInject
import java.time.DateTimeException
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/** 目标与进度按分保存，不通过修改真实账户余额模拟储蓄。 */
internal fun planRequest(
    id: String, goal: String, saved: String, note: String, dateChoice: Int? = null, monthly: String = "",
): LifeRequest? {
    val target = parseReceiptCents(goal) ?: return null
    val progress = parseReceiptCents(saved.ifBlank { "0" }) ?: return null
    val deposit = parseReceiptCents(monthly.ifBlank { "0" }) ?: return null
    if (dateChoice == null && target == 0L) return null
    val privateNote = if (dateChoice == null) note.trim() else codec.encodeToString(dateChoice to note.trim())
    if (privateNote.codePointCount(0, privateNote.length) > 2000) return null
    return LifeRequest("save", id = id, goalCents = target, savedCents = progress,
        monthlyCents = deposit, note = privateNote)
}

/** 约会草稿在私有备注中保留所选方案及手写内容，兼容未记录编号的旧备注。 */
internal fun readDateNote(note: String): Pair<Int, String> = try {
    codec.decodeFromString<Pair<Int, String>>(note).takeIf { it.first in 0..2 } ?: (0 to note)
} catch (_: SerializationException) {
    0 to note
}

/** 以分计算并向上取整，假定下一笔存款在一个月后，月底自动对齐目标月最后一天。 */
internal fun savingsDate(plan: LifeRequest, today: LocalDate): LocalDate? {
    val remaining = plan.goalCents - plan.savedCents
    if (remaining <= 0) return today
    if (plan.monthlyCents <= 0) return null
    val months = (remaining - 1) / plan.monthlyCents + 1
    if (months > (9999L - today.year) * 12 + 12 - today.monthValue) return null
    return today.plusMonths(months)
}

/** 只有回忆录和回顾报告可流入广场、胶囊，绝不拼入用户的私有备注。 */
internal fun publicStory(draft: LifeDraft): String? {
    if (draft.feature != "review" && draft.feature != "memoir") return null
    val chapters = draft.items.map { listOf(it.title, it.body).filter(String::isNotBlank).joinToString("\n") }
    return (listOf(draft.body) + chapters).filter(String::isNotBlank).joinToString("\n\n").ifBlank { null }
}

/** 与见面日、纪念日和胶囊共用严格的阳历日期校验。 */
internal fun lifeDate(input: String): LocalDate? = try {
    LocalDate.parse(input.trim()).takeIf { it.year in 1..9999 }
} catch (_: DateTimeException) {
    null
}

/** 惊喜任务随本人草稿保存。清单只记录完成项下标，不额外复制任务内容。 */
@Immutable
internal data class SurprisePlan(val date: String = "", val completed: Set<Int> = emptySet()) {
    /** 只保存日期和完成状态，不写共享纪念日。 */
    fun request(id: String): LifeRequest = LifeRequest("save", id = id,
        note = codec.encodeToString(date.trim() to completed.sorted()))

    /** 按本地自然日计算，跨夏令时仍按一天计。 */
    fun remaining(today: LocalDate): Long? = lifeDate(date)?.let { ChronoUnit.DAYS.between(today, it) }
}

/** 读取旧版或损坏备注时忽略不可识别数据，过滤已失效的任务编号。 */
internal fun surprisePlan(note: String, count: Int): SurprisePlan {
    if (note.isBlank()) return SurprisePlan()
    val data = try {
        codec.decodeFromString<Pair<String, List<Int>>>(note)
    } catch (_: SerializationException) {
        return SurprisePlan()
    }
    return SurprisePlan(data.first, data.second.filter { it in 0 until count }.toSet())
}

/** 只在确认后构造具体业务指令，模型文字不能指定执行动作。 */
private sealed interface LifeChange {
    data class Plan(val value: LifeRequest) : LifeChange
    data class Ledger(val id: String, val entries: List<TransactionInput>) : LifeChange
    data class Meeting(val date: String, val note: String) : LifeChange
    data class Question(val title: String) : LifeChange
    data class Wish(val title: String) : LifeChange
    data class Reminder(val value: EntryInput) : LifeChange
    data class Post(val value: PostInput) : LifeChange
    data class Capsule(val value: EntryInput) : LifeChange
}

/** 请求由草稿页面的协程作用域托管，提交前复核会话和配对。 */
private suspend fun applyChange(
    change: LifeChange, api: Api, session: String, sync: Sync, member: Membership,
): Unit {
    check(api.sessions.first()?.sessionId == session && sync.member.value.key == member.key && sync.member.value.writable)
    when (change) {
        is LifeChange.Plan -> check(api.lifeAI(session, change.value).message.isBlank())
        is LifeChange.Ledger -> check(api.lifeEntries(session, change.id, change.entries).ok)
        is LifeChange.Meeting -> {
            val latest = api.couple()
            // 伴侣可能刚改过见面日。不要用旧表单覆盖对方的更新或恋爱起始日。
            check(latest.id == member.pair.id && latest.nextMeetingDate == member.pair.nextMeetingDate &&
                latest.nextMeetingNote == member.pair.nextMeetingNote)
            api.updateCoupleMeta(CoupleMetaInput(latest.loveStartDate, change.date, change.note))
            sync.refresh()
        }
        is LifeChange.Question -> api.daily(EntryInput(title = change.title))
        is LifeChange.Wish -> api.wishes(EntryInput(title = change.title))
        is LifeChange.Reminder -> api.anniversaries(change.value)
        is LifeChange.Post -> api.post(change.value)
        is LifeChange.Capsule -> api.capsules(change.value)
    }
}

/** 页面只保留一次确认，成功后禁用同一操作，避免连点重复发帖、创建任务。 */
@Immutable
private data class ActionState(
    val running: Boolean = false,
    val confirmed: Set<LifeChange> = emptySet(),
    val notice: String = "",
)

/** [onClose] 用于切换聊天或邀请编辑页，[onRefresh] 重新读取已保存的进度和入账标记。 */
@Composable
internal fun LifeDraftActions(
    draft: LifeDraft, session: String, onClose: () -> Unit, reading: Boolean,
    onWriting: (Boolean) -> Unit, payments: List<ScannedPayment>, onRefresh: () -> Unit,
): Unit = key(session, draft.id) {
    val member = LocalMember.current
    val active = draft.owner && member.writable
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf(ActionState()) }
    val api = if (active) koinInject<Api>() else null
    val sync = if (active) koinInject<Sync>() else null
    fun submit(change: LifeChange): Unit {
        if (reading || state.running || api == null || sync == null || change in state.confirmed) return
        state = state.copy(running = true, notice = "")
        onWriting(true)
        scope.launch {
            try {
                applyChange(change, api, session, sync, member)
                val done = if (change is LifeChange.Plan) state.confirmed.filterNot { it is LifeChange.Plan }.toSet()
                    else state.confirmed
                state = ActionState(confirmed = done + change, notice = "已完成")
                if (change is LifeChange.Plan || change is LifeChange.Ledger) onRefresh()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: IllegalStateException) {
                state = state.copy(running = false, notice = "状态已变化，请刷新后再确认。")
            } catch (failure: RequestFailure) {
                val notice = if (change is LifeChange.Ledger && failure.status == 404)
                    "智能入账暂不可用，请刷新草稿或使用普通记账" else failure.reason
                state = state.copy(running = false, notice = notice)
            } catch (_: Exception) {
                state = state.copy(running = false, notice = "未能确认提交结果。请检查网络和目标页面后重试。")
            } finally {
                onWriting(false)
            }
        }
    }

    val chat = LocalLifeChatDraft.current
    val decision = LocalDateDecision.current
    val tool = remember(draft.feature) { LifeTool.entries.find { it.key == draft.feature } }
    when (tool) {
        null -> Unit
        LifeTool.Receipt -> if (api != null) LedgerActions(draft, member, api, state, payments, ::submit)
        LifeTool.Chat, LifeTool.Reflect -> if (active && chat != null) {
            Muted("可另外将文案追加到聊天输入框，以自己的身份编辑并发送。")
            Action("写入聊天输入框", "life.chat.insert", draft.body.isNotBlank()) {
                chat(draft.body)
                onClose()
            }
        }
        LifeTool.Date, LifeTool.Wish, LifeTool.Daily, LifeTool.Surprise -> {
            if (active && decision != null && tool == LifeTool.Date && draft.items.size == 3) {
                Action("用三个方案发起一起决定", "life.decision", !state.running) {
                    decision(draft.items.map { it.title })
                    onClose()
                }
            }
            if (tool == LifeTool.Daily) {
                Muted("已解锁 ${draft.items.size} / 30 · 最新问题在前，发布后双方可各自回答。")
            }
            var surprise by remember(draft.note) { mutableStateOf(surprisePlan(draft.note, draft.items.size)) }
            if (active && tool == LifeTool.Surprise) {
                val days = remember(surprise.date) { surprise.remaining(LocalDate.now()) }
                Heading("私人清单 · 已完成 ${surprise.completed.size} / ${draft.items.size}")
                FluentInput("惊喜日期 YYYY-MM-DD", surprise.date, Modifier.testTag("life.surprise.date")) {
                    surprise = surprise.copy(date = it)
                }
                Muted(when {
                    days == null -> "设置有效日期即可查看倒计时。日期和勾选进度仅自己可见。"
                    days == 0L -> "今天就是惊喜日！"
                    days > 0 -> "距离惊喜日还有 $days 天"
                    else -> "惊喜日已过 ${-days} 天"
                })
            }
            var selected by remember {
                mutableIntStateOf(if (tool == LifeTool.Date) readDateNote(draft.note).first else 0)
            }
            val order = remember(tool, draft.items.size) {
                if (tool == LifeTool.Daily) draft.items.indices.reversed() else draft.items.indices
            }
            order.forEach { i ->
                val item = draft.items[i]
                val title = if (tool == LifeTool.Daily) "第 ${i + 1} 天 · ${item.title}" else item.title
                GlassCard(title, "life.item.$i") {
                    if (item.body.isNotBlank()) Muted(item.body)
                    if (item.cents > 0 || tool == LifeTool.Date) PillBadge("${item.currency.ifBlank { "CNY" }} ${money(item.cents)}", Tone.Primary)
                    if (!active) return@GlassCard
                    when (tool) {
                        LifeTool.Surprise -> {
                            val checked = i in surprise.completed
                            Action(if (checked) "已完成 ✓" else "标记完成", "life.surprise.toggle.$i", !state.running) {
                                val next = if (checked) surprise.completed - i else surprise.completed + i
                                surprise = surprise.copy(completed = next)
                            }
                        }
                        LifeTool.Daily -> ConfirmChange("发布到每日一问", "question.$i", "双方都能看到这道题。",
                            LifeChange.Question(item.title), state, ::submit)
                        LifeTool.Wish -> ConfirmChange(if (i == 0) "添加共同心愿" else "添加为心愿任务", "wish.$i",
                            "将上面的标题加入双方的心愿清单。", LifeChange.Wish(item.title), state, ::submit)
                        LifeTool.Date -> Action(if (i == selected) "已选此方案" else "选作约会计划", "life.date.$i",
                            !state.running && i != selected) { selected = i }
                        LifeTool.Chat, LifeTool.Reflect, LifeTool.Receipt, LifeTool.Review, LifeTool.Memoir -> Unit
                    }
                }
            }
            if (active) {
                when (tool) {
                    LifeTool.Date, LifeTool.Wish -> PlanEditor(draft, selected, state, ::submit)
                    LifeTool.Surprise -> {
                        val save = remember(surprise) { LifeChange.Plan(surprise.request(draft.id)) }
                        val valid = surprise.date.isBlank() || lifeDate(surprise.date) != null
                        Action(if (save in state.confirmed) "清单已保存" else "保存私人清单", "life.surprise.save",
                            valid && !state.running && save !in state.confirmed) { submit(save) }
                        ReminderEditor(state, ::submit)
                    }
                    LifeTool.Daily, LifeTool.Chat, LifeTool.Reflect, LifeTool.Receipt, LifeTool.Review, LifeTool.Memoir -> Unit
                }
            }
        }
        LifeTool.Review, LifeTool.Memoir -> if (active) StoryActions(draft, state, ::submit)
    }
    if (state.running) Muted("提交中…")
    if (state.notice.isNotBlank()) Muted(state.notice)
}

/** 公开给伴侣的操作都在原位置二次确认，改动入参后撤销原确认。 */
@Composable
private fun ConfirmChange(
    label: String, tag: String, hint: String, change: LifeChange?, state: ActionState, submit: (LifeChange) -> Unit,
): Unit {
    var pending by remember(change) { mutableStateOf(false) }
    if (change != null && change in state.confirmed) {
        PillBadge("已完成 · $label", Tone.Success)
    } else if (pending && change != null) {
        Muted(hint)
        Actions {
            Action("取消", "life.$tag.cancel", !state.running) { pending = false }
            FluentButton("确认$label", ButtonStyle.Primary, Modifier.testTag("life.$tag.confirm"), enabled = !state.running) {
                pending = false
                submit(change)
            }
        }
    } else {
        Action(label, "life.$tag", !state.running && change != null) { pending = true }
    }
}

/** 获取当前账户及已入账明细；读取失败时不开放跳过查重的提交路径。 */
@Composable
private fun LedgerActions(
    draft: LifeDraft, member: Membership, api: Api, state: ActionState, payments: List<ScannedPayment>, submit: (LifeChange) -> Unit,
): Unit {
    if (draft.posted || state.confirmed.any { it is LifeChange.Ledger }) {
        PillBadge("已入账 · 请到账本查看", Tone.Success)
        return
    }
    var accounts by remember { mutableStateOf<List<Account>?>(null) }
    var history by remember { mutableStateOf<List<Transaction>>(emptyList()) }
    var retry by remember { mutableIntStateOf(0) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(member.key, retry) {
        failed = false
        try {
            val current = api.accounts()
            history = api.transactions()
            accounts = current
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            failed = true
        }
    }
    val available = accounts
    when {
        failed -> Action("读取账本失败，重试", "life.receipt.retry") { retry++ }
        available == null -> Muted("正在核对已有流水…")
        else -> {
            val rows = remember(draft.items, draft.createdAt, payments) {
                if (payments.isNotEmpty()) draft.receiptRows(payments) else draft.items.map {
                    // 识别结果只有日期，补入生成该份草稿时的本地时分秒。
                    val stamp = it.date.ledgerSeconds(ZoneId.systemDefault(), draft.createdAt)
                    ReceiptRow(money(it.cents), it.currency, it.kind, stamp?.ledgerTime() ?: it.date, it.category,
                        listOf(it.title, it.body).filter(String::isNotBlank).joinToString(" · "))
                }
            }
            Muted("入账后双方均可在账本查看流水。只有共同账户的入账摘要会发到聊天。")
            ReceiptEditor(rows, available, history, member.uid, state.running) { submit(LifeChange.Ledger(draft.id, it)) }
        }
    }
}

/** 一份约会草稿只保留一个计划预算，选择新方案后先预览，再由用户决定覆盖。 */
@Composable
private fun PlanEditor(
    draft: LifeDraft, selected: Int, state: ActionState, submit: (LifeChange) -> Unit,
): Unit {
    val choice = draft.items.getOrNull(selected) ?: return
    val date = draft.feature == "date"
    val today = remember { LocalDate.now() }
    var goal by remember(selected) {
        val existing = if (date) draft.note.isNotBlank() && readDateNote(draft.note).first == selected
            else draft.goalCents > 0
        mutableStateOf(money(if (existing) draft.goalCents else choice.cents))
    }
    var saved by remember { mutableStateOf(money(draft.savedCents)) }
    var monthly by remember { mutableStateOf(if (draft.monthlyCents > 0) money(draft.monthlyCents) else "") }
    var note by remember { mutableStateOf(if (date) readDateNote(draft.note).second else draft.note) }
    Heading(if (date) "约会预算" else "储蓄进度")
    if (date) Muted("当前选择 · ${choice.title}。保存会更新这份草稿的预算。")
    FluentInput(if (date) "预算（元）" else "目标（元）", goal, Modifier.testTag("life.plan.goal")) { goal = it }
    FluentInput("已存（元）", saved, Modifier.testTag("life.plan.saved")) { saved = it }
    if (!date) {
        FluentInput("每月存款（元）", monthly, Modifier.testTag("life.plan.monthly")) { monthly = it }
    }
    FluentInput("私密计划备注", note, Modifier.testTag("life.plan.note"), lines = 2) { note = it }
    val plan = remember(draft.id, goal, saved, monthly, note, selected) {
        planRequest(draft.id, goal, saved, note, if (date) selected else null, monthly)
    }
    if (plan != null) {
        val remaining = (plan.goalCents - plan.savedCents).coerceAtLeast(0)
        val percent = if (remaining == 0L) 100 else (plan.savedCents * 100 / plan.goalCents).toInt()
        Muted("已存 $percent% · 还差 ${money(remaining)} 元。不会产生账本流水。")
        if (!date) {
            val finish = remember(plan, today) { savingsDate(plan, today) }
            Muted(when {
                remaining == 0L -> "储蓄目标已达成"
                plan.monthlyCents == 0L -> "填写每月存款即可查看预计达成日。"
                finish == null -> "预计时间超出可显示范围，请调整每月存款。"
                else -> "预计达成日 $finish · 从下个月开始按月存入"
            })
        }
        val change = LifeChange.Plan(plan)
        Action(if (change in state.confirmed) "计划已保存" else "保存计划", "life.plan.save",
            !state.running && change !in state.confirmed) { submit(change) }
    } else Muted("请检查目标、存款和备注长度。金额最多两位小数，储蓄目标需大于零。")
    if (date) {
        val pair = LocalMember.current.pair
        var whenText by remember { mutableStateOf(pair.nextMeetingDate.ifBlank { today.plusDays(1).toString() }) }
        FluentInput("见面日 YYYY-MM-DD", whenText, Modifier.testTag("life.meeting.date")) { whenText = it }
        val day = remember(whenText) { lifeDate(whenText)?.takeUnless { it < today } }
        val change = day?.let { LifeChange.Meeting(it.toString(), choice.title) }
        if (day == null) Muted("请输入今天或之后的有效日期。")
        ConfirmChange("约定见面", "meeting", "将双方的下次见面更新为 $day · ${choice.title}，覆盖原来的约定。",
            change, state, submit)
    }
}

/** 惊喜筹备进度不直接共享。纪念日只提交用户确认的中性标题与日期，不带任务或计划。 */
@Composable
private fun ReminderEditor(state: ActionState, submit: (LifeChange) -> Unit): Unit {
    Muted("此处的筹备进度仅自己可见，设置共同提醒后双方都能查看提醒。")
    var title by remember { mutableStateOf("重要的日子") }
    var text by remember { mutableStateOf("") }
    FluentInput("双方可见的标题", title, Modifier.testTag("life.reminder.title")) { title = it }
    FluentInput("纪念日 YYYY-MM-DD", text, Modifier.testTag("life.reminder.date")) { text = it }
    val day = remember(text) { lifeDate(text) }
    val change = if (day != null && title.isNotBlank()) LifeChange.Reminder(
        EntryInput(title.trim(), calendarType = "gregorian", dateStr = day.toString(), remindDays = offsets)) else null
    ConfirmChange("添加纪念日提醒", "reminder", "双方可见 $day · $title，将提前 7、3、1 天及当天提醒。",
        change, state, submit)
}

/** 广场带上已选择的照片。现有胶囊仅支持文字，按用户本地日期午夜开启。 */
@Composable
private fun StoryActions(draft: LifeDraft, state: ActionState, submit: (LifeChange) -> Unit): Unit {
    val content = remember(draft) { publicStory(draft) } ?: return
    val post = PostInput(title = draft.title, contentMd = content, mediaIds = draft.photos)
    ConfirmChange("发布到广场", "post", "双方可见完整正文和 ${draft.photos.size} 张照片。",
        LifeChange.Post(post), state, submit)
    val today = remember { LocalDate.now() }
    var text by remember { mutableStateOf(today.plusYears(1).toString()) }
    FluentInput("胶囊开启日 YYYY-MM-DD", text, Modifier.testTag("life.capsule.date")) { text = it }
    val day = remember(text) { lifeDate(text)?.takeIf { it > today } }
    val capsule = day?.let { LifeChange.Capsule(EntryInput(title = draft.title, content = content,
        unlockAt = it.atStartOfDay(ZoneId.systemDefault()).toEpochSecond())) }
    if (day == null) Muted("请选择明天或之后的日期。")
    ConfirmChange("封存时光胶囊", "capsule", "仅封存正文，双方将在 $day 解锁。", capsule, state, submit)
}

/** 预览只展示本地表单，不初始化网络。 */
@Preview
@Composable
private fun LifePlanPreview(): Unit {
    FluentGlassTheme {
        Column {
            PlanEditor(LifeDraft("wish", "wish", items = listOf(LifeItem(cents = 200000))),
                0, ActionState()) {}
        }
    }
}

/** 每笔本机识别结果只与同额的模型建议匹配一次，不把第一行的商户或时间套到其余交易。 */
internal fun LifeDraft.receiptRows(payments: List<ScannedPayment>): List<ReceiptRow> =
    payments.matchSuggestions(items) { it.cents }.map { (row, hint) ->
        ReceiptRow(money(row.cents), hint?.currency?.ifBlank { "CNY" } ?: "CNY", row.kind(hint?.kind),
            row.occurred(createdAt).ledgerTime(), row.category.ifBlank { hint?.category.orEmpty().ifBlank { "其他" } },
            row.merchant.ifBlank { listOfNotNull(hint?.title, hint?.body).filter(String::isNotBlank).joinToString(" · ") })
    }
