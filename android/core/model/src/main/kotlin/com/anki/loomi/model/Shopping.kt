package com.anki.loomi.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable

private val quantityFormat = Regex("""[0-9]{1,6}([.][0-9]{1,3})?""")

/** 每个商品单独认领，预估价为该行合计（分），零代表没有预估。 */
@Immutable @Serializable
data class Product(val list: String, val quantity: String, val unit: String, val estimate: Long = 0) {
    /** 与服务端按 UTF-16 长度及定点数量共同校验。 */
    fun valid(): Boolean {
        fun label(value: String, max: Int): Boolean = value.isNotEmpty() && value.length <= max &&
            value == value.trim() && value.none(Char::isISOControl)
        return label(list, 80) && label(unit, 12) && quantityFormat.matches(quantity) &&
            quantity.any { it in '1'..'9' } && estimate in 0..99_999_999_999_999L
    }
}

/** 仅本人未发布商品和已经明确认领的共享商品可进入付款预览。 */
fun TodoItem.purchasable(uid: String): Boolean = uid.isNotEmpty() && task.shopping != null && task.valid() &&
    !task.done && order.isEmpty() && requestedBy.isEmpty() &&
    if (revision == 0L) owner == uid && assignee.isEmpty() else revision > 0 && assignee == uid

/** 核对时绑定实际看到的版本。 */
@Immutable @Serializable
data class CartItem(val id: String, val revision: Long)

/** 只上传分类和整数分，通知或原图永不进入付款请求。 */
@Immutable @Serializable
data class ExpensePart(val category: String, val amount: Long)

/** 同一操作号与同一组商品绑定，重复响应按这个号核对。 */
@Immutable @Serializable
data class Checkout(val order: String, val items: List<CartItem>, val account: String,
    val seconds: Long, val total: Long, val parts: List<ExpensePart>, val link: String = "")

/** 复用待办接口的独立操作，避免普通保存隐式写账。 */
@Immutable @Serializable
data class CheckoutRequest(val couple: String, val checkout: Checkout, val action: String)
