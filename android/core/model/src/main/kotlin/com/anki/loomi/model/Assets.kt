package com.anki.loomi.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable

/** 分类不改变现有余额的正负号。 */
@Serializable enum class AccountKind { Cash, Bank, Payment, Credit, Debt, Other }
/** 名称与类型在各账户内唯一标识一项持仓。 */
@Serializable enum class Instrument { Stock, Fund }
/** 估值为剩余持仓总市值，买卖为不含手续费的成交总额。 */
@Serializable enum class AssetAction { Classify, Buy, Sell, Dividend, Value }

/** 数量精确至万分之一份，金额及手续费按分。 */
@Immutable @Serializable
data class AssetEntry(
    val id: String, val action: AssetAction, val kind: AccountKind? = null,
    val instrument: Instrument? = null, val name: String = "", val units: Long = 0,
    val amount: Long = 0, val fee: Long = 0, val date: String = "",
)

/** 基于预览时该账户的历史条数追加，重试保持记录标识不变。 */
@Immutable @Serializable
data class AssetChange(val couple: String, val account: String, val revision: Int, val entries: List<AssetEntry>)

/** 配对范围内按账户排列的记录。 */
@Immutable @Serializable
data class AssetBooks(val couple: String, val books: Map<String, List<AssetEntry>>)
