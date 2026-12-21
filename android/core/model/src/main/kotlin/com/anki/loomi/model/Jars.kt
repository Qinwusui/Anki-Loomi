package com.anki.loomi.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable

/** 开罐、关联转账、解除转账或解除目标来源。 */
@Serializable enum class JarKind { Open, Deposit, Withdraw, Unlink, Detach }

/** 只分享用户核对过的快照、来源标识和流水引用。金额按分，币种由开罐记录固定。 */
@Immutable @Serializable
data class JarItem(
    val id: String, val user: String, val kind: JarKind, val jar: String = "",
    val name: String = "", val currency: String = "", val amount: Long = 0, val monthly: Long = 0,
    val wish: String = "", val goal: String = "", val transfer: String = "",
)

/** 基于预览版本一次性追加，跨罐的转账唯一性由同一事务维护。 */
@Immutable @Serializable
data class JarPatch(val couple: String, val revision: Int, val items: List<JarItem>)

/** 历史只保留操作标识，已解绑的数据不再下发。 */
@Immutable @Serializable
data class JarBook(val couple: String, val history: List<String>, val items: List<JarItem>)
