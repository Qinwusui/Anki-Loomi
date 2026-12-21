package com.anki.loomi.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable

/** 申请和同意为不同意图，重试申请不得当作第二人确认。 */
@Serializable
enum class CouponAction {
    Propose, Approve, Close, Buy, Gift, Use, ConfirmUse, Refund, AskRefund, ConfirmRefund, Dismiss
}

/** 仅提议时填写标题与积分。兑换时只引用已共同确认的规则。 */
@Serializable @Immutable
data class CouponOrder(val kind: CouponAction, val ruleId: String = "", val title: String = "", val cost: Long = 0)

/** 规则关闭后仍可用于查阅和兑现既有券。 */
@Serializable @Immutable
data class CouponRule(
    val id: String, val author: String, val title: String, val cost: Long,
    val approved: Boolean = false, val closed: Boolean = false,
)

/** 两种终态都不再接受任何操作。 */
@Serializable
enum class CouponState { Ready, Using, Refunding, Used, Refunded }

/** 个人扣分、赠送、双方决定和退款共用一张券。 */
@Serializable @Immutable
data class Coupon(
    val id: String, val ruleId: String, val buyer: String, val cost: Long, val at: Long,
    val gifted: Boolean, val state: CouponState, val requestedBy: String = "", val endedAt: Long = 0,
) {
    /** 每张券只能赠送一次，赠送后只有收券人能发起兑现。 */
    fun heldBy(uid: String): Boolean = (buyer == uid) != gifted

    /** 只有另一方能确认。未赠送时原兑换人可直接撤销尚未兑现的券。 */
    fun actions(uid: String): List<CouponAction> = buildList {
        when (state) {
            CouponState.Ready -> {
                if (heldBy(uid)) {
                    add(CouponAction.Use)
                    if (!gifted) add(CouponAction.Gift)
                }
                if (gifted) add(CouponAction.AskRefund)
            }
            CouponState.Using, CouponState.Refunding -> {
                if (uid != requestedBy) {
                    add(if (state == CouponState.Using) CouponAction.ConfirmUse else CouponAction.ConfirmRefund)
                }
                add(CouponAction.Dismiss)
            }
            CouponState.Used, CouponState.Refunded -> return@buildList
        }
        if (!gifted && buyer == uid) add(CouponAction.Refund)
    }

    /** 仅投影本人扣分和唯一退款明细，不改变共同池或重新计算余额。 */
    fun entries(uid: String): List<Pair<Long, Long>> = buildList {
        if (uid == buyer) {
            add(at to -cost)
            if (state == CouponState.Refunded) add(endedAt to cost)
        }
    }
}

/** 缺少整个字段表示旧服务。本人标识用于拒绝同配对另一账号的快照。 */
@Serializable @Immutable
data class CouponWallet(
    val viewer: String, val rules: List<CouponRule> = emptyList(), val tickets: List<Coupon> = emptyList(),
) {
    /** 仅对方提议、等待本人答复的申请进入待处理。 */
    val pending: Int get() = rules.count { !it.closed && !it.approved && it.author != viewer } +
        tickets.count { (it.state == CouponState.Using || it.state == CouponState.Refunding) && it.requestedBy != viewer }
}
