package com.anki.loomi.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable

/** 小屋养护免费，只有购买会动用共同池。 */
@Serializable
enum class CottageAction { Feed, Water, Buy }

/** 每件装饰只布置一次，价格从本次服务端报价读取。 */
enum class GardenItem(val title: String) { Lantern("暖光庭灯"), Flowers("雏菊花圃"), Pond("月牙池") }

/** 按稳定标识匹配。旧版遇到未知装饰仍能读取打卡和积分。 */
@Serializable @Immutable
data class Decoration(val item: String, val price: Long) {
    val design: GardenItem? get() = GardenItem.entries.find { it.name == item }
}

/** 已成交价格固定，双方看到相同的购买人与扣分记录。 */
@Serializable @Immutable
data class DecorationReceipt(val id: String, val actor: String, val item: String, val price: Long, val at: Long) {
    /** 未识别的装饰也要显示实际扣分。 */
    fun detail(uid: String): String {
        val who = if (actor == uid) "我" else "伴侣"
        val name = GardenItem.entries.find { it.name == item }?.title ?: "花园装饰"
        return "$who 购买$name · 共同池 −$price 分"
    }
}

/** 最近养护日期只限制重复计数，历史天数不会因中断而减少。 */
@Serializable @Immutable
data class CottageCare(val id: String, val actor: String, val kind: CottageAction, val day: String, val count: Int)

/** 以服务端北京时间为准，客户端不自行推进日期。 */
@Serializable @Immutable
data class Cottage(val today: String, val catalog: List<Decoration>, val care: List<CottageCare> = emptyList(),
    val purchases: List<DecorationReceipt> = emptyList()) {
    /** 两人对同一活动的历史贡献总和。 */
    fun count(kind: CottageAction): Int = care.sumOf { if (it.kind == kind) it.count else 0 }
}

/** 仅发送养护日或所见价格和池余额，不携带操作者或发货记录。 */
@Serializable @Immutable
data class CottageOrder(val kind: CottageAction, val day: String = "", val item: String = "",
    val price: Long = 0, val pool: Long = 0)

/** 以当前身份、最新积分和目录复核意图。 */
fun HabitBook.permitsCottage(id: String, order: CottageOrder): Boolean {
    val room = cottage ?: return false
    val uid = coupons?.viewer ?: return false
    if (id.isBlank() || room.care.any { it.id == id } || room.purchases.any { it.id == id }) return false
    return when (order.kind) {
        CottageAction.Buy -> order.pool == pool && order.price in 1L..pool && order.day.isEmpty() &&
            room.catalog.any { it.item == order.item && it.price == order.price && it.design != null } &&
            room.purchases.none { it.item == order.item }
        CottageAction.Feed, CottageAction.Water -> order == CottageOrder(order.kind, room.today) &&
            room.care.none { it.actor == uid && it.kind == order.kind && it.day >= room.today }
    }
}

/** 成功须同时看到本人的操作记录及对应余额，不能用伙伴的同件购买代替。 */
fun HabitBook.confirmsCottage(change: HabitChange): Boolean {
    val room = cottage ?: return false
    val uid = coupons?.viewer ?: return false
    val op = change.cottage ?: return false
    if (couple != change.couple || revision != change.revision + 1) return false
    return when (op.kind) {
        CottageAction.Buy -> pool == op.pool - op.price && room.purchases.any {
            it.id == change.id && it.actor == uid && it.item == op.item && it.price == op.price
        }
        CottageAction.Feed, CottageAction.Water -> room.care.any {
            it.id == change.id && it.actor == uid && it.kind == op.kind && it.day == op.day && it.count > 0
        }
    }
}

/** 同一成就只有一个标识，无额外发奖请求，重开时从不可撤回的事实还原。 */
enum class CottageBadge(val title: String, val goal: String) {
    Feed("小猫的朋友", "两人都喂过小猫"), Water("双人园丁", "两人都浇过树"),
    Mark("同一天", "两人同日完成同一打卡"), Pool("一起添砖", "两人都投入过共同池"),
}

/** 只认已加入的共享计划，同一天多次共同打卡也只解锁一个成就。 */
fun HabitBook.achievements(): Set<CottageBadge> {
    val room = cottage ?: return emptySet()
    fun together(kind: CottageAction): Boolean =
        room.care.filter { it.kind == kind && it.count > 0 }.map { it.actor }.distinct().size >= 2
    return buildSet {
        if (together(CottageAction.Feed)) add(CottageBadge.Feed)
        if (together(CottageAction.Water)) add(CottageBadge.Water)
        if (gifts.any { it.actor != gifts.first().actor }) add(CottageBadge.Pool)
        if (items.any { plan ->
                val days = mutableMapOf<String, String>()
                !plan.local && plan.start.isNotEmpty() && plan.marks.any { mark ->
                    days.getOrPut(mark.date) { mark.actor } != mark.actor
                }
            }) add(CottageBadge.Mark)
    }
}
