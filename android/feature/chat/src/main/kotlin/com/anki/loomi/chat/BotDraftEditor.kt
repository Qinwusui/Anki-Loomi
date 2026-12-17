package com.anki.loomi.chat

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*

/** 表单在当前抽屉内编辑，保存只替换本机草稿，必须回到聊天卡片点击确认。 */
@Composable
internal fun DraftEditor(source: BotDraft, accounts: List<BotAccount>, send: (BotEvent) -> Unit): Unit {
    var draft by remember(source) { mutableStateOf(source) }
    var skip by remember(source) { mutableStateOf(emptySet<Int>()) }
    val entries = draft.entries
    val options = draft.options
    val accountIds = remember(accounts) { accounts.map { it.id }.toSet() }
    val values = remember(source) { source.entries.map { EditRow(it.amountCents.botMoney(), it.occurredAt.ledgerTime()) }.toMutableStateList() }
    when (draft.kind) {
        BotKind.Ledger -> {
            if (accounts.isEmpty()) Muted("暂无可写账户，请先在账本创建账户。")
            if (entries.isEmpty()) Muted("没有识别到明细，请重写并补充金额。")
            entries.forEachIndexed { i, entry ->
                key(i) {
                    val change: (BotEntry) -> Unit = {
                        draft = draft.copy(entries = draft.entries.toMutableList().apply { set(i, it) })
                    }
                    val item = values[i]
                    Heading("第 ${i + 1} 笔 · 账户")
                    if (entries.size > 1) Action(if (i in skip) "恢复这笔" else "跳过这笔", "bot.skip.$i") {
                        skip = if (i in skip) skip - i else skip + i
                    }
                    // 显式控制字段可见性，避免内联 key 的提前返回在 Release 中留下非法字节码。
                    if (i !in skip) {
                        Actions {
                            accounts.forEach { account ->
                                val active = account.id == entry.accountId
                                val label = if (account.poolType == "personal") "个人" else "共同"
                                FluentButton("${account.name} · $label · ${account.currency}",
                                    if (active) ButtonStyle.Primary else ButtonStyle.Ghost,
                                    Modifier.testTag("bot.account.$i.${account.id}")) {
                                    change(entry.copy(accountId = account.id))
                                }
                            }
                        }
                        FluentSegmentedControl(listOf("支出", "收入"), if (entry.type == "income") 1 else 0,
                            Modifier.fillMaxWidth(), listOf("bot.expense.$i", "bot.income.$i")) {
                            change(entry.copy(type = if (it == 0) "expense" else "income"))
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FluentInput("金额", item.amount, Modifier.weight(1f).testTag("bot.amount.$i")) { raw ->
                                values[i] = item.copy(amount = raw)
                                change(entry.copy(amountCents = raw.botCents() ?: 0))
                            }
                            FluentInput("分类", entry.category, Modifier.weight(1f).testTag("bot.category.$i")) { raw ->
                                change(entry.copy(category = raw.take(32)))
                            }
                        }
                        if (entry.amountCents <= 0) Muted("请填写大于 0 的金额，最多两位小数。")
                        FluentInput("交易时间 YYYY-MM-DD HH:mm:ss", item.day, Modifier.testTag("bot.date.$i")) { raw ->
                            values[i] = item.copy(day = raw)
                            change(entry.copy(occurredAt = source.entries[i].occurredAt.withBotDate(raw) ?: 0))
                        }
                        if (entry.occurredAt == 0L) Muted("请填写有效日期和时间，精确到秒。")
                        FluentInput("商户或用途 / 备注（可选）", entry.note, Modifier.testTag("bot.note.$i"), lines = 3) {
                            change(entry.copy(note = it.take(200)))
                        }
                    }
                }
            }
        }
        BotKind.Decision -> {
            FluentInput("决定名称", draft.title, Modifier.testTag("bot.title")) {
                if (it.codePointCount(0, it.length) <= 48) draft = draft.copy(title = it)
            }
            Text("候选项 · 2 至 8 个，每项至多 24 字")
            options.forEachIndexed { i, item ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FluentInput("选项 ${i + 1}", item, Modifier.weight(1f).testTag("bot.option.$i")) { raw ->
                        if (raw.codePointCount(0, raw.length) <= 24)
                            draft = draft.copy(options = options.toMutableList().apply { set(i, raw) })
                    }
                    if (options.size > 2) Action("移除", "bot.remove.$i") {
                        draft = draft.copy(options = options.filterIndexed { j, _ -> i != j })
                    }
                }
            }
            if (options.size < 8) Action("添加选项", "bot.add") { draft = draft.copy(options = options + "") }
        }
    }
    val selected = remember(draft, skip) { draft.copy(entries = entries.filterIndexed { i, _ -> i !in skip }) }
    Action("更新草稿", "bot.update", selected.validForConfirm(accountIds)) { send(BotEvent.Update(selected)) }
}

private data class EditRow(val amount: String, val day: String)

@Preview
@Composable
private fun DraftEditorPreview() {
    FluentGlassTheme {
        Column { DraftEditor(BotDraft("demo", 1, BotKind.Decision, title = "晚餐", options = listOf("烤鱼", "椰子鸡")), emptyList()) {} }
    }
}
