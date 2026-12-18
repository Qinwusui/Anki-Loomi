package com.anki.loomi.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** 确认必须带回原请求和一次性令牌。 */
@Serializable
enum class BillAction {
    /** 独立动作使旧服务无法将私密生成当作自动发布处理。 */
    @SerialName("private_preview") PrivatePreview,
    @SerialName("private_confirm") PrivateConfirm,
    @SerialName("share") Share,
    @SerialName("preview") Preview,
    @SerialName("status") Status,
    @SerialName("cancel") Cancel,
    @SerialName("ack") Ack,
    @SerialName("confirm") Confirm,
    @SerialName("delete") Delete,
    @SerialName("delete_question") DeleteQuestion,
}

/** 仅携带范围或报告标识。明细每次默认关闭，设备不上传原始流水。 */
@Serializable @Immutable
data class BillRequest(
    val action: BillAction,
    val month: String = "",
    val accounts: List<String> = emptyList(),
    val details: Boolean = false,
    val token: String = "",
    @SerialName("report_id") val reportId: String = "",
    val question: String = "",
    @SerialName("question_id") val questionId: String = "",
    val combined: Boolean = false,
    @SerialName("request_id") val requestId: String = "",
    @SerialName("retry_id") val retryId: String = "",
)

/** 当前可见的报告列表与请求进度。 */
@Serializable @Immutable
data class BillSnapshot(
    val enabled: Boolean = false,
    val testing: Boolean = false,
    @SerialName("request_id") val requestId: String = "",
    val tasks: List<AiTask> = emptyList(),
    val message: String = "",
    val token: String = "",
    val preview: String = "",
    val reports: List<BillReport> = emptyList(),
    @SerialName("auto_chat") val autoChat: Boolean = false,
    @SerialName("private_preview") val privatePreview: Boolean = false,
)

/** 每一份报告具有独立可见性。同批次的个人与共同报告可在本机按币种合计。 */
@Serializable @Immutable
data class BillReport(
    val id: String = "",
    @SerialName("group_id") val groupId: String = "",
    val shared: Boolean = false,
    val owner: Boolean = false,
    val month: String = "",
    @SerialName("created_at") val createdAt: Long = 0,
    val accounts: List<String> = emptyList(),
    val answer: String = "",
    val totals: List<BillTotal> = emptyList(),
    @SerialName("pending_delete") val pendingDelete: Boolean = false,
    @SerialName("requested_by_me") val requestedByMe: Boolean = false,
    val questions: List<BillQuestion> = emptyList(),
    /** 共同账也可以是本人私密报告。分享仅包含答案，不改变历史权限。 */
    @SerialName("private") val privateReview: Boolean = false,
    val published: Boolean = false,
)

/** 分类支出与上月同期比较，金额单位均为分。 */
@Serializable @Immutable
data class BillCategory(
    val category: String = "",
    val count: Long = 0,
    val expense: Long = 0,
    val average: Long = 0,
    @SerialName("previous_count") val previousCount: Long = 0,
    val previous: Long = 0,
    @SerialName("previous_average") val previousAverage: Long = 0,
    val driver: String = "",
    @SerialName("large_count") val largeCount: Int = 0,
    @SerialName("large_cents") val largeCents: Long = 0,
)

/** 金额单位为分。共同分摊以发起人的视角记录，正值为应收。 */
@Serializable @Immutable
data class BillTotal(
    val currency: String = "",
    val income: Long = 0,
    val expense: Long = 0,
    val previous: Long = 0,
    @SerialName("previous_income") val previousIncome: Long = 0,
    val forecast: Long = 0,
    val split: Long = 0,
    val transfer: Long = 0,
    val opening: Long = 0,
    val settlement: Long = 0,
    val categories: List<BillCategory> = emptyList(),
)

/** 追问继承报告可见性，只有提问人可删除。 */
@Serializable @Immutable
data class BillQuestion(
    val id: String = "",
    val mine: Boolean = false,
    val question: String = "",
    val answer: String = "",
)
