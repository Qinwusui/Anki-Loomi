package com.anki.loomi.anniversary

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*

/** 小屋只使用已校验配对和身份的打卡账本。旧服可从本人打卡预览成长，不生成共同记录。 */
@Composable
internal fun CottagePanel(state: HabitState, viewer: String?, drafts: HabitDrafts, close: () -> Unit, send: (HabitIntent) -> Unit): Unit {
    val book = state.book
    val room = if (viewer != null) book?.cottage else null
    val enabled = state.ready && !state.busy && state.issue.isEmpty()
    FluentSheet("小屋", close, Modifier.imePadding().testTag("life.cottage"), headerActions = {
        val label = if (state.issue.isNotBlank() || room == null) "刷新小屋和积分" else "刷新今日记录"
        FluentMoreMenu(listOf(FluentMenuItem(label, "cottage.refresh", enabled = !state.busy) {
            send(HabitIntent.Refresh)
        }), tag = "cottage.menu")
    }) {
        if (state.issue.isNotBlank()) Muted(state.issue)
        if (state.cottageReview && state.failure.isEmpty() && room != null && book != null && viewer != null) {
            FluentButton("已核对最新记录", ButtonStyle.Primary, Modifier.testTag("cottage.reviewed"), enabled = !state.busy) {
                send(HabitIntent.CottageReviewed(book.couple, viewer, book.revision))
            }
        }
        if (room == null || book == null || viewer == null) {
            val uid = LocalMember.current.uid
            val marks = remember(uid, state.local) { state.local.filter { it.privateFor(uid) }.sumOf { it.marks.size } }
            var tending by remember(uid) { mutableStateOf(false) }
            Muted("仅本机预览 · 本人本机打卡 $marks 次。试养不会保存或上传，联网且服务支持后可共养和布置。")
            CottageGarden(marks, marks, emptyList(), tending)
            FluentChip(if (tending) "收起试养" else "试试喂猫和种树", selected = tending, tag = "cottage.demo", onClick = { tending = !tending })
            if (tending) {
                Muted("喂食会让小猫戴上领结，浇水能让树苗长大结果。")
                CottageGarden(marks + 1, marks + 6, emptyList(), true)
            }
            return@FluentSheet
        }
        LaunchedEffect(book) { drafts.reconcile(book) }
        fun visit(order: CottageOrder) {
            if (enabled) send(HabitIntent.Visit(book.couple, viewer, book.revision, messageKey(), order))
        }
        val meals = remember(room) { room.count(CottageAction.Feed) }
        val water = remember(room) { room.count(CottageAction.Water) }
        var playful by remember(viewer, book.couple) { mutableStateOf(false) }
        CottageGarden(meals, water, room.purchases, playful)
        Heading("小猫 · 喂食 $meals 次　果树 · 浇水 $water 次")
        val status = if (state.failure.isNotBlank()) "旧记录 · 请刷新" else "已同步"
        Muted("$status · ${room.today} 北京时间。每人每天各计一次，偶尔忘了也不会失去小猫或成长进度。")
        val partner = remember(room, viewer) {
            room.care.filter { it.actor != viewer }.joinToString("、") { care ->
                val activity = if (care.kind == CottageAction.Feed) "喂食" else "浇水"
                "$activity ${care.count} 次"
            }
        }
        if (partner.isNotEmpty()) Muted("伴侣累计$partner")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(CottageAction.Feed, CottageAction.Water).forEach { kind ->
                val done = room.care.any { it.actor == viewer && it.kind == kind && it.day >= room.today }
                val label = if (kind == CottageAction.Feed) "喂小猫" else if (water == 0) "种树浇水" else "浇水"
                FluentButton(if (done) "$label · 今日已完成" else label, ButtonStyle.Ghost, Modifier.testTag("cottage.$kind"), enabled = enabled && !done) {
                    visit(CottageOrder(kind, room.today))
                }
            }
            FluentChip(if (playful) "陪它歇一会" else "摸摸小猫", selected = playful, tag = "cottage.play", onClick = { playful = !playful })
        }
        Heading("花园装饰")
        Muted("双方都可以用主动投入的共同池积分布置花园，购买后立即摆放。不会扣个人积分，不涉及真钱。")
        Pool(book, enabled, drafts, send)
        // 任意一项报价依据变化时销毁旧确认，避免触发同位置的新报价。
        key(book.couple, viewer, book.revision, book.pool, room.catalog, state.issue) {
            Decorations(room, book.pool, enabled, ::visit)
        }
        val badges = remember(book) { book.achievements() }
        Heading("共同成就 · ${badges.size} / ${CottageBadge.entries.size}")
        CottageBadge.entries.forEach { badge ->
            val status = if (badge in badges) "已解锁" else "待解锁"
            FluentListRow(badge.title, subtitle = "$status · ${badge.goal}", tag = "cottage.badge.$badge")
        }
    }
}

/** 只有明确确认当前报价才会提交，余额不足不提供扣分入口。 */
@Composable
private fun Decorations(room: Cottage, pool: Long, enabled: Boolean, visit: (CottageOrder) -> Unit): Unit {
    var preview by remember { mutableStateOf<Decoration?>(null) }
    room.catalog.forEach { offer ->
        val name = offer.design?.title ?: return@forEach
        val enough = offer.price in 1L..pool
        if (room.purchases.any { it.item == offer.item }) {
            FluentListRow(name, subtitle = "已布置", tag = "cottage.owned.${offer.item}")
        } else if (preview == offer) {
            Heading("购买$name")
            Text("价格 ${offer.price} 分 · 共同池可用 $pool 分 · 购买后剩余 ${pool - offer.price} 分",
                Modifier.testTag("cottage.quote"))
            FluentButton("确认从共同池扣 ${offer.price} 分", ButtonStyle.Primary, Modifier.semantics { contentDescription = "确认从共同池扣 ${offer.price} 分 · ${name}" }.testTag("cottage.confirm"), enabled = enabled && enough) {
                preview = null
                visit(CottageOrder(CottageAction.Buy, item = offer.item, price = offer.price, pool = pool))
            }
            FluentButton("取消购买", ButtonStyle.Ghost, Modifier.testTag("cottage.cancel")) { preview = null }
        } else {
            val hint = if (enough) "查看" else "共同池不足"
            FluentListRow(name, subtitle = "${offer.price} 分 · $hint", showChevron = true,
                tag = "cottage.buy.${offer.item}", enabled = enabled && enough) {
                preview = offer
            }
        }
    }
}

@Preview
@Composable
private fun CottagePreview(): Unit {
    FluentGlassTheme {
        val garden = Cottage("2026-12-20", listOf(Decoration("Pond", 6)),
            care = listOf(CottageCare("id", "me", CottageAction.Water, "2026-12-19", 8)),
            purchases = listOf(DecorationReceipt("op", "me", "Flowers", 4, 1)))
        val book = HabitBook("pair", 3, emptyList(), 0, 7, 0, 0, coupons = CouponWallet("me"), cottage = garden)
        Column { CottagePanel(HabitState(ready = true, book = book), "me", remember { HabitDrafts() }, {}) {} }
    }
}
