package com.anki.loomi.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** 指令的收件人由客户端建议，跨职责转交由服务端再次校验。 */
@Serializable
enum class BotIdentity(val display: String, val duty: String) {
    @SerialName("yu") Yu("小屿", "关系问答与相处建议"),
    @SerialName("zhang") Zhang("小账", "记账与账本查询"),
    @SerialName("xuan") Xuan("小选", "发起决定与选择建议"),
    @SerialName("ji") Ji("小记", "周报、回忆录和纪念日"),
}

@Serializable
enum class BotAction {
    @SerialName("stage") Stage, @SerialName("read") Read,
    @SerialName("share") Share, @SerialName("consult") Consult,
    @SerialName("ask") Ask, @SerialName("rewrite") Rewrite,
    @SerialName("confirm") Confirm, @SerialName("cancel") Cancel,
}

@Serializable
enum class BotStatus {
    @SerialName("idle") Idle, @SerialName("draft") Draft, @SerialName("answered") Answered,
    @SerialName("cancelled") Cancelled, @SerialName("success") Success, @SerialName("replace") Replace,
}

@Serializable
enum class BotKind { @SerialName("ledger") Ledger, @SerialName("decision") Decision }

/** 私有表单的候选账户来自服务端，只列出本人具有写权限的账户。 */
@Immutable @Serializable
data class BotAccount(
    val id: String, val name: String, @SerialName("pool_type") val poolType: String,
    val currency: String = "CNY",
)

/** 金额用分，时间用秒，禁止浮点数参与记账。 */
@Immutable @Serializable
data class BotEntry(
    @SerialName("account_id") val accountId: String = "",
    @SerialName("amount_cents") val amountCents: Long = 0,
    val type: String, val category: String = "", val note: String = "",
    @SerialName("occurred_at") val occurredAt: Long = 0,
)

/** 服务端生成的草稿编号与版本随确认、取消和重写一并提交。 */
@Immutable @Serializable
data class BotDraft(
    val id: String, val version: Int, val kind: BotKind,
    val entries: List<BotEntry> = emptyList(), val title: String = "",
    val options: List<String> = emptyList(), val replace: Boolean = false,
)

/** 图片仅用于独立票据通道，不进入普通消息或本机发件箱。 */
@Serializable
data class BotRequest(
    val couple: String, val id: String, val action: BotAction, val bot: BotIdentity,
    val text: String = "", val images: List<String> = emptyList(), val draft: BotDraft? = null,
    val filter: LedgerFilter? = null, val consent: Boolean = false, val source: String = "",
)

@Immutable @Serializable
data class BotResult(
    val status: BotStatus, val accounts: List<BotAccount> = emptyList(),
    val draft: BotDraft? = null, val bot: String = "", val answer: String = "",
)

/** 画像条目属于唯一用户，对方只有读取权。 */
@Immutable @Serializable
data class BotTrait(val id: String, val owner: String, val text: String)

@Serializable
data class TraitEdit(val couple: String, val id: String, val text: String)

@Immutable @Serializable
data class BotReport(
    val id: String, val title: String, val body: String,
    @SerialName("created_at") val createdAt: Long,
)

/** 本机按时区解析的左闭右开账本范围，商户仅按备注字面匹配。 */
@Immutable @Serializable
data class LedgerFilter(
    val start: Long, val end: Long, val merchant: String, val scope: String, val zone: String,
)

/** 只在当前宿主的内存里交接表单。业务页自行校验、预览和写入。 */
@Immutable
sealed interface CommandForm {
    data class Calendar(val plan: Plan, val reminder: Boolean = false) : CommandForm
    data class Product(val title: String, val quantity: String = "1", val unit: String = "件") : CommandForm
    data class Budget(val total: String, val shared: Boolean?) : CommandForm
}
