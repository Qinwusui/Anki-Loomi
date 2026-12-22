package com.anki.loomi.anniversary

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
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
    open: (String) -> Unit, sources: @Composable (String) -> Unit, close: () -> Unit, single: Boolean = false,
    send: (TodoIntent) -> Unit): Unit {
    val member = LocalMember.current
    val enabled = member.writable && s.ready && !s.busy && !s.checking
    val rows = remember(s.rows) { s.rows.filter { it.task.shopping != null } }
    var refs by remember(member.key) { mutableStateOf(emptySet<CartItem>()) }
    var paying by remember(member.key) { mutableStateOf(false) }
    val selected = remember(rows, refs, member.uid, s.publishing) { rows.filterNot { it.id in s.publishing }.selection(refs, member.uid) }
    val tag = if (single) "life.link" else "life.shopping"
    var form by remember(member.key, s.saved) { mutableStateOf<ProductForm?>(null) }
    val draft = form
    if (draft != null) {
        FluentSheet("添加商品", close, Modifier.imePadding().testTag(tag), onBack = { form = null },
            backTag = "shop.cancel", backEnabled = enabled) {
            ProductEditor(draft, enabled, { form = it }) { send(TodoIntent.Save(null, it, 0)) }
        }
        return
    }
    val groups = remember(rows) { rows.groupBy { it.task.shopping?.list.orEmpty() } }
    val finishCheckout = { paying = false; refs = emptySet(); send(TodoIntent.Refresh) }
    FluentSheet("购物", close, Modifier.imePadding().testTag(tag),
        onBack = finishCheckout.takeIf { paying }, headerActions = {
            if (!single && !paying) FluentMoreMenu(buildList {
                if (selected.isNotEmpty()) {
                    add(FluentMenuItem("添加商品", "shop.add", enabled = enabled) { form = ProductForm() })
                }
                add(FluentMenuItem("加密交换", "shop.exchange", enabled = enabled, onClick = exchange))
                add(FluentMenuItem("刷新", "shop.refresh", enabled = !s.busy) { send(TodoIntent.Refresh) })
                add(FluentMenuItem("核对未决付款", "shop.recover", enabled = enabled) { refs = emptySet(); paying = true })
            }, tag = "shop.menu")
        }) {
        if (paying) {
            checkout(selected, finishCheckout)
            return@FluentSheet
        }
        if (s.problem.isNotEmpty()) Muted(s.problem)
        if (!single && selected.isEmpty()) {
            FluentButton("添加商品", ButtonStyle.Primary, Modifier.testTag("shop.add"), enabled = enabled) { form = ProductForm() }
        }
        Muted(if (s.online && s.shopping) "新商品仅本机。同步后请先认领，再按同一清单一起结账。"
            else "仅本机。联网且服务支持购物后可同步、认领和指派。")
        if (refs.isNotEmpty() && selected.isEmpty()) {
            Muted("所选商品已变化，请重新勾选")
            FluentButton("清空选择", ButtonStyle.Ghost, Modifier.testTag("shop.clear")) { refs = emptySet() }
        }
        if (selected.isNotEmpty()) {
            val estimate = remember(selected) { selected.sumOf { it.task.shopping?.estimate ?: 0 } }
            if (estimate > 0) Muted("已填预估价合计 ¥${BigDecimal.valueOf(estimate, 2).toPlainString()}")
            FluentButton("已购，核对实付 · ${selected.size} 项", ButtonStyle.Love,
                Modifier.heightIn(min = 48.dp).testTag("shop.checkout"), enabled = enabled) { paying = true }
        }
        groups.forEach { (name, items) ->
            Heading(name)
            if (!single) FluentListRow("再加一项", tag = "shop.more.${items.first().id}", modifier = Modifier.semantics { contentDescription = "再加一项 · ${name}" }, enabled = enabled) {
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
    val status = when {
        id in s.publishing -> "待同步 · 请联网刷新或重试同步"
        local -> "仅本机 · 本人"
        row.assignee == uid -> "已同步 · 我负责"
        row.assignee.isNotEmpty() -> "已同步 · 伴侣负责"
        row.requestedBy.isNotEmpty() -> "已同步 · 等待接受"
        else -> "已同步 · 待认领"
    }
    val purchasable = !row.task.done && row.purchasable(uid) && id !in s.publishing
    val menu = buildList {
        if (row.task.done) {
            row.transactions.forEachIndexed { i, tx ->
                add(FluentMenuItem("查看流水 ${i + 1}", "shop.tx.$id.$i") { open(tx) })
            }
        } else when {
            local -> add(FluentMenuItem("确认同步给双方", "shop.sync.$id", enabled = enabled && s.online && s.shopping) {
                change(TodoAction.Save)
            })
            row.requestedBy == uid -> add(FluentMenuItem("撤销指派", "shop.cancel.$id", enabled = enabled) { change(TodoAction.Cancel) })
            row.requestedBy.isNotEmpty() -> Unit
            row.assignee == uid -> add(FluentMenuItem("放弃认领", "shop.release.$id", enabled = enabled) { change(TodoAction.Release) })
            row.assignee.isEmpty() -> {
                add(FluentMenuItem("我来认领", "shop.claim.$id", enabled = enabled) { change(TodoAction.Claim) })
                add(FluentMenuItem("请伴侣接受指派", "shop.assign.$id", enabled = enabled) { change(TodoAction.Assign) })
            }
        }
        if (row.owner == uid && !deleting) {
            add(FluentMenuItem("删除商品", "shop.delete.$id", destructive = true, enabled = enabled) { deleting = true })
        }
    }
    val selectionSemantics = if (purchasable) Modifier.semantics {
        stateDescription = if (chosen) "已选为已购，可取消选择" else "可选为已购"
    } else Modifier
    FluentListRow(row.task.title, selectionSemantics, subtitle = "${row.task.shopping?.summary().orEmpty()} · $status",
        badgeText = when { chosen -> "已选择"; row.task.done -> "已购"; else -> null },
        badgeTone = Tone.Success, enabled = !purchasable || selectable && enabled,
        tag = if (purchasable) "shop.pick.$id" else "shop.row.$id",
        trailing = if (menu.isEmpty()) null else ({ FluentMoreMenu(menu, tag = "shop.item.menu.$id", label = "${row.task.title}的更多操作") }),
        onClick = toggle.takeIf { purchasable })
    if (row.task.done) {
        if (local) Muted(if (row.order.isEmpty()) "本机副本，不含流水" else "同步结果与撤销请在账本 → 导入 → 本机导入记录核对")
        else if (row.transactions.isEmpty()) Muted("关联流水已撤销")
    } else if (!local && row.requestedBy.isNotEmpty() && row.requestedBy != uid) {
        TodoInbox(s.copy(rows = listOf(row)), send)
    }
    if (deleting && row.owner == uid) {
        FluentButton("确认删除商品，保留已有流水", ButtonStyle.Danger, Modifier.testTag("shop.delete.$id"),
            enabled = enabled) { change(TodoAction.Delete) }
    }
}

/** 数量支持三位小数，空预估价不阻塞保存。 */
@Composable
internal fun ProductEditor(form: ProductForm, enabled: Boolean, edit: (ProductForm) -> Unit,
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
}

@Preview
@Composable
private fun ShoppingPreview(): Unit {
    FluentGlassTheme { Column { ProductEditor(ProductForm(title = "鲜奶"), true, {}) {} } }
}
