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
import com.anki.loomi.sync.*

/** 从长按菜单直达原事项。目标详情与新建表单互斥，解绑不修改目标。 */
@Composable
internal fun CreationSheet(view: CreationView, batch: ((String) -> Unit)?, transaction: (String) -> Unit,
    life: ((ChatLifeTarget) -> Unit)?, send: (Intent) -> Unit): Unit {
    fun close(): Unit = send(Intent.Create(CreationAction.Close))
    fun edit(value: CreationForm): Unit = send(Intent.Create(CreationAction.Edit(value)))
    fun submit(change: CreationChange): Unit = send(Intent.Create(CreationAction.Apply(change)))
    val form = view.form
    val book = view.book
    val locked = form.kind == CreationKind.Bill && !LocalLock.current.allowed(LockArea.Ledger)
    val linked = remember(book, form.kind, locked) { if (locked) null else book?.linked(form.kind) }
    var show by remember(form.kind) { mutableStateOf(false) }
    FluentSheet("创建或查看事项", ::close, Modifier.testTag("chat.creation"), sheetGesturesEnabled = !view.busy,
        onBack = if (show && !view.busy && linked == null && !locked) { { show = false } } else null,
        headerActions = {
            if (linked != null && !view.busy) FluentMoreMenu(tag = "create.menu", items = listOf(
                FluentMenuItem("解绑，保留原事项", "create.unlink", destructive = true) {
                    submit(CreationChange.Unlink(linked))
                },
            ))
        },
    ) {
        if (view.busy) {
            Muted("正在核对…")
            return@FluentSheet
        }
        if (view.note.isNotEmpty()) Text(view.note)
        if (view.failed) FluentListRow("刷新并保留输入", tag = "create.refresh") {
            submit(CreationChange.Load)
        }
        if (book == null) return@FluentSheet
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            for (kind in CreationKind.entries) {
                val label = kind.label + if (kind in book.links) " ✓" else ""
                FluentChip(label, kind == form.kind, onClick = { edit(form.copy(kind = kind)) }, tag = "create.$kind")
            }
        }
        if (form.kind == CreationKind.Bill && needsUnlock(LockArea.Ledger)) return@FluentSheet
        if (linked != null) {
            Heading("已关联${linked.kind.label} · 仅本机引用")
            Text(linked.details(), Modifier.testTag("create.detail"))
            if (life != null && linked.kind != CreationKind.Bill) {
                val owner = LocalMember.current.key
                FluentListRow("打开${linked.kind.label}详情", tag = "create.life", showChevron = true) {
                    close()
                    life(ChatLifeTarget(owner, linked.kind, linked.id))
                }
            }
            if (linked is CreationTarget.Bill) {
                linked.transaction?.let { id ->
                    FluentListRow("打开流水", tag = "create.transaction", showChevron = true) {
                        close()
                        transaction(id)
                    }
                }
                linked.batch?.let { id ->
                    if (batch != null) FluentListRow("打开账本导入批次", tag = "create.batch", showChevron = true) {
                        close()
                        batch(id)
                    }
                }
            }
        } else {
            Fields(form, book, ::edit)
            val draft = remember(form) { form.draft() }
            val duplicates = remember(book, draft) { draft?.let(book::duplicates).orEmpty() }
            val choices = remember(book, form.kind) { book.choices(form.kind) }
            if (duplicates.isNotEmpty()) Heading("发现相似记录，请核对后关联")
            if (choices.isNotEmpty()) {
                if (!show) FluentListRow("查找已有${form.kind.label}", tag = "create.browse", showChevron = true) {
                    show = true
                }
                var filter by remember(form.kind) { mutableStateOf("") }
                if (show) FluentInput("筛选标题或备注", filter, Modifier.testTag("create.filter")) { filter = it }
                val options = remember(choices, show, filter, duplicates) {
                    if (show) choices.filter { it.title.contains(filter.trim(), true) } else duplicates
                }
                var limit by remember(show, filter, form.kind) { mutableIntStateOf(5) }
                for (row in options.take(limit)) {
                    Text(row.details())
                    if (row is CreationTarget.Bill && !row.mine) {
                        Muted("伴侣已记入共同账户，只能核对，不能关联为本人流水")
                    } else FluentListRow("关联这一项", tag = "create.link.${row.id}", showChevron = true) {
                        submit(CreationChange.Link(row))
                    }
                }
                if (options.size > limit) FluentButton("查看更多", ButtonStyle.Ghost,
                    Modifier.testTag("create.more")) { limit += 5 }
            }
            if (duplicates.isEmpty()) {
                FluentButton(if (form.kind == CreationKind.Bill) "保存待同步账单" else "保存到本机并关联",
                    ButtonStyle.Primary, Modifier.fillMaxWidth().testTag("create.save"),
                    enabled = draft != null && (draft !is CreationDraft.Bill || draft.account in book.accounts)) {
                    if (draft != null) submit(CreationChange.Add(draft))
                }
            }
        }
    }
}

/** 不展示原始引用、附件、聊天标签、发送者或系统卡片内容。 */
@Composable
private fun Fields(form: CreationForm, book: CreationBook, edit: (CreationForm) -> Unit): Unit {
    FluentInput(if (form.kind == CreationKind.Bill) "账单备注（同步后双方可见）" else "名称",
        form.title, Modifier.testTag("create.title")) { edit(form.copy(title = it.take(80))) }
    when (form.kind) {
        CreationKind.Event -> {
            Muted("本人日历 · 仅本机 · 不邀请对方、不写系统日历")
            FluentInput("日期 YYYY-MM-DD", form.day, Modifier.testTag("create.day")) { edit(form.copy(day = it)) }
            FluentInput("开始 HH:mm", form.start, Modifier.testTag("create.start")) { edit(form.copy(start = it)) }
            FluentInput("结束 HH:mm", form.end, Modifier.testTag("create.end")) { edit(form.copy(end = it)) }
            Muted("${form.zone} · 结束不晚于开始时跨天")
        }
        CreationKind.Task -> Muted("待办 · 本人草稿，仅本机，无指派或提醒")
        CreationKind.Shop -> {
            Muted("购物 · 本人草稿，仅本机，不指派、不扣款")
            FluentInput("店铺或清单", form.list, Modifier.testTag("create.list")) { edit(form.copy(list = it)) }
            FluentInput("数量", form.quantity, Modifier.testTag("create.quantity")) { edit(form.copy(quantity = it)) }
            FluentInput("单位", form.unit, Modifier.testTag("create.unit")) { edit(form.copy(unit = it)) }
        }
        CreationKind.Bill -> {
            Muted("仅本机待同步，余额不变。到账本导入批次核对并同步后，双方可见。")
            if (book.accounts.isEmpty()) Text("请先在账本创建或刷新可写的人民币账户")
            for (account in book.accounts) {
                FluentChip(account.label(), form.account == account, onClick = { edit(form.copy(account = account)) },
                    tag = "create.account.${account.id}")
            }
            FluentListRow(if (form.income) "收入 · 改为支出" else "支出 · 改为收入", tag = "create.direction") { edit(form.copy(income = !form.income)) }
            FluentInput("金额（元）", form.amount, Modifier.testTag("create.amount")) { edit(form.copy(amount = it)) }
            FluentInput("分类", form.category, Modifier.testTag("create.category")) { edit(form.copy(category = it)) }
            FluentInput("时间 YYYY-MM-DD HH:mm:ss", form.time, Modifier.testTag("create.time")) { edit(form.copy(time = it)) }
            val bill = remember(form) { form.draft() as? CreationDraft.Bill }
            if (bill != null && bill.account in book.accounts) {
                Heading("${bill.account.label()} · ${bill.type.direction()} ¥${formatMoneyCents(bill.amount)} · 同步后双方可见")
            }
        }
    }
}

private fun Account.label(): String = name + if (poolType == "shared") "（共同账）" else "（个人账）"
private fun String.direction(): String = if (this == "income") "收入" else "支出"

/** 直接展示依据编号读取的当前记录，日期与金额保留原精度。 */
private fun CreationTarget.details(): String = when (this) {
    is CreationTarget.Event -> with(row.item.plan) {
        val visibility = if (row.item.revision == 0L) "仅本机" else row.item.status.label
        "$title · $visibility\n$date $start–$end · $zone · ${rhythm.label}"
    }
    is CreationTarget.Task -> with(row.task) {
        val status = if (done) "已完成" else "未完成"
        val detail = shopping?.let { "${it.list} · ${it.quantity}${it.unit}" }
            ?: listOf(date, time, zone, repeat.label).joinToString(" ").trim()
        val parts = steps.joinToString("") { "\n" + (if (it.done) "✓ " else "○ ") + it.title }
        "$title · $status · 仅本机\n$detail$parts"
    }
    is CreationTarget.Bill -> "$title · $category · $status\n${account.label()} · ${type.direction()} " +
        "¥${formatMoneyCents(amount)} · ${seconds.ledgerTime()}"
}

@Preview
@Composable
private fun CreationPreview(): Unit {
    FluentGlassTheme {
        CreationSheet(CreationView(book = CreationBook("牛奶", 0, emptyList(), emptyList(), emptyMap()),
            form = CreationForm(title = "牛奶")), null, {}, {}, {})
    }
}
