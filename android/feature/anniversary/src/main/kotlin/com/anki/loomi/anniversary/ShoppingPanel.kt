package com.anki.loomi.anniversary

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*
import java.math.BigDecimal

private val price = Regex("""[0-9]{1,12}([.][0-9]{1,2})?""")

/** 创建时先保存本人草稿。每个商品对应一个待办版本，店名或清单名用于分组。 */
@Immutable
internal data class ProductForm(val list: String = "购物清单", val title: String = "",
    val quantity: String = "1", val unit: String = "件", val estimate: String = "") {
    /** 预估价是该商品行的总价，不参与实付计算。 */
    fun task(): Todo? {
        if (estimate.isNotBlank() && !price.matches(estimate.trim())) return null
        val amount = if (estimate.isBlank()) 0 else estimate.trim().toBigDecimal().movePointRight(2).longValueExact()
        return Todo(title.trim(), shopping = Product(list.trim(), quantity.trim(), unit.trim(), amount)).takeIf { it.valid() }
    }
}

/** 不拼接隐藏字段，接受指派与加密交换前展示完整商品信息。 */
internal fun Product.summary(): String = "$list · $quantity $unit" +
    if (estimate > 0) " · 预估 ¥${BigDecimal.valueOf(estimate, 2).toPlainString()}" else ""

/** 只保存核对过的标识和版本，暂停后禁止用已撤回的共享明文继续生成账单。 */
internal fun List<TodoItem>.selection(refs: Set<CartItem>, uid: String): List<TodoItem> {
    val rows = filter { CartItem(it.id, it.revision) in refs && it.purchasable(uid) }
    return rows.takeIf { it.size == refs.size && it.size in 1..50 &&
        it.all { row -> row.task.shopping?.list == rows.first().task.shopping?.list &&
            (row.revision == 0L) == (rows.first().revision == 0L) } }.orEmpty()
}

/** 装配方只接收用户选择的行。账本自行管理核对表单与通知草稿。 */
typealias CheckoutContent = @Composable (List<TodoItem>, () -> Unit) -> Unit

/** 新建、认领、邀请与勾选共用待办的串行写入及撤销权限。 */
@Composable
internal fun ShoppingPanel(s: TodoState, exchange: () -> Unit, checkout: CheckoutContent,
    open: (String) -> Unit, sources: @Composable (String) -> Unit, single: Boolean = false,
    send: (TodoIntent) -> Unit): Unit {
    val member = LocalMember.current
    val enabled = member.writable && s.ready && !s.busy && !s.checking
    val rows = remember(s.rows) { s.rows.filter { it.task.shopping != null } }
    var refs by remember(member.key) { mutableStateOf(emptySet<CartItem>()) }
    var paying by remember(member.key) { mutableStateOf(false) }
    val selected = remember(rows, refs, member.uid, s.publishing) { rows.filterNot { it.id in s.publishing }.selection(refs, member.uid) }
    if (paying) {
        checkout(selected) { paying = false; refs = emptySet(); send(TodoIntent.Refresh) }
        return
    }
    if (s.problem.isNotEmpty()) Muted(s.problem)
    var form by remember(member.key, s.saved) { mutableStateOf<ProductForm?>(null) }
    val draft = form
    if (draft != null) {
        ProductEditor(draft, enabled, { form = it }, { form = null }) { send(TodoIntent.Save(null, it, 0)) }
        return
    }
    val groups = remember(rows) { rows.groupBy { it.task.shopping?.list.orEmpty() } }
    if (!single) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        LifeButton("添加商品", "shop.add", enabled = enabled) { form = ProductForm() }
        LifeButton("加密交换", "shop.exchange", enabled = enabled, click = exchange)
        LifeButton("刷新", "shop.refresh", enabled = !s.busy) { send(TodoIntent.Refresh) }
    }
    Muted(if (s.online && s.shopping) "新商品仅本机。同步后请先认领，再按同一清单一起结账。"
        else "仅本机。联网且服务支持购物后可同步、认领和指派。")
    // 已成交的购物单可能已被删除，核对未决付款不能依赖再次勾选原商品。
    if (!single) LifeButton("核对未决付款", "shop.recover", enabled = enabled) { refs = emptySet(); paying = true }
    if (refs.isNotEmpty() && selected.isEmpty()) {
        Muted("所选商品已变化，请重新勾选")
        LifeButton("清空选择", "shop.clear") { refs = emptySet() }
    }
    if (selected.isNotEmpty()) {
        val estimate = remember(selected) { selected.sumOf { it.task.shopping?.estimate ?: 0 } }
        if (estimate > 0) Muted("已填预估价合计 ¥${BigDecimal.valueOf(estimate, 2).toPlainString()}")
        FluentButton("已购，核对实付 · ${selected.size} 项", ButtonStyle.Love,
            Modifier.heightIn(min = 48.dp).testTag("shop.checkout"), enabled = enabled) { paying = true }
    }
    groups.forEach { (name, items) ->
        Heading(name)
        if (!single) LifeButton("再加一项", "shop.more.${items.first().id}", enabled = enabled, subject = name) {
            form = ProductForm(list = name)
        }
        items.forEach { row ->
            key(row.id) {
                val ref = CartItem(row.id, row.revision)
                val chosen = ref in refs
                val allowed = chosen || refs.isEmpty() || (selected.isNotEmpty() && selected.size < 50 &&
                    selected.first().task.shopping?.list == name &&
                    (selected.first().revision == 0L) == (row.revision == 0L))
                if (row.revision == 0L) sources(row.id)
                ShoppingRow(row, s, chosen, enabled && allowed, { refs = if (chosen) refs - ref else refs + ref }, open, send)
            }
        }
    }
}

/** 共享指派只在对方明确接受后生效。已购项只能查看流水或删除商品。 */
@Composable
private fun ShoppingRow(row: TodoItem, s: TodoState, chosen: Boolean, selectable: Boolean,
    toggle: () -> Unit, open: (String) -> Unit, send: (TodoIntent) -> Unit): Unit {
    val uid = LocalMember.current.uid
    val local = row.revision == 0L
    val enabled = LocalMember.current.writable && !s.busy && s.ready && (local || (s.shopping && s.online))
    val id = row.id
    var deleting by remember(row) { mutableStateOf(false) }
    fun change(action: TodoAction) { send(TodoIntent.Change(row, action)) }
    TodoSummary(row.task)
    Muted(when {
        id in s.publishing -> "待同步 · 请联网刷新或重试同步"
        local -> "仅本机 · 本人"
        row.assignee == uid -> "已同步 · 我负责"
        row.assignee.isNotEmpty() -> "已同步 · 伴侣负责"
        row.requestedBy.isNotEmpty() -> "已同步 · 等待接受"
        else -> "已同步 · 待认领"
    })
    if (row.task.done) {
        if (local) Muted(if (row.order.isEmpty()) "本机副本，不含流水" else "同步结果与撤销请在账本 → 导入 → 本机导入记录核对")
        else if (row.transactions.isEmpty()) Muted("关联流水已撤销")
        row.transactions.forEachIndexed { i, tx ->
            LifeButton("查看流水 ${i + 1}", "shop.tx.$id.$i") { open(tx) }
        }
    } else {
        if (row.purchasable(uid) && id !in s.publishing) LifeButton(if (chosen) "取消选择" else "选为已购", "shop.pick.$id",
            enabled = selectable && enabled, subject = row.task.title, click = toggle)
        when {
            local -> LifeButton("确认同步给双方", "shop.sync.$id", enabled = enabled && s.online && s.shopping) { change(TodoAction.Save) }
            row.requestedBy == uid -> LifeButton("撤销指派", "shop.cancel.$id", enabled = enabled) { change(TodoAction.Cancel) }
            row.requestedBy.isNotEmpty() -> TodoInbox(s.copy(rows = listOf(row)), send)
            row.assignee == uid -> LifeButton("放弃认领", "shop.release.$id", enabled = enabled) { change(TodoAction.Release) }
            row.assignee.isEmpty() -> FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LifeButton("我来认领", "shop.claim.$id", enabled = enabled) { change(TodoAction.Claim) }
                LifeButton("请伴侣接受指派", "shop.assign.$id", enabled = enabled) { change(TodoAction.Assign) }
            }
        }
    }
    if (row.owner == uid) LifeButton(if (!deleting) "删除商品" else "确认删除商品，保留已有流水",
        "shop.delete.$id", enabled = enabled, subject = row.task.title) {
        if (deleting) change(TodoAction.Delete) else deleting = true
    }
}

/** 数量支持三位小数，空预估价不阻塞保存。 */
@Composable
internal fun ProductEditor(form: ProductForm, enabled: Boolean, edit: (ProductForm) -> Unit, back: () -> Unit,
    allowSave: Boolean = true, saveLabel: String = "保存到本机", save: (Todo) -> Unit): Unit {
    val task = remember(form) { form.task() }
    LifeEditorInput(enabled, "商品", form.title, Modifier.testTag("shop.title")) { edit(form.copy(title = it)) }
    LifeEditorInput(enabled, "店铺或清单", form.list, Modifier.testTag("shop.list")) { edit(form.copy(list = it)) }
    LifeEditorInput(enabled, "数量", form.quantity, Modifier.testTag("shop.quantity")) { edit(form.copy(quantity = it)) }
    LifeEditorInput(enabled, "单位", form.unit, Modifier.testTag("shop.unit")) { edit(form.copy(unit = it)) }
    LifeEditorInput(enabled, "预估总价 · 元（选填）", form.estimate, Modifier.testTag("shop.estimate")) { edit(form.copy(estimate = it)) }
    if (task == null) Muted("请填写商品、店铺或清单、正数数量（最多三位小数）和单位，价格精确到分。")
    FluentButton(saveLabel, ButtonStyle.Love, Modifier.heightIn(min = 48.dp).testTag("shop.save"),
        enabled = enabled && allowSave && task != null) { task?.let(save) }
    LifeButton("取消", "shop.cancel", enabled = enabled, click = back)
}

@Preview
@Composable
private fun ShoppingPreview(): Unit {
    FluentGlassTheme { Column { ProductEditor(ProductForm(title = "鲜奶"), true, {}, {}) {} } }
}
