package com.anki.loomi.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** 那年今日使用北京时间的公历日期；旧版助手不携带此字段。 */
@Immutable @Serializable
data class LifeDay(val date: String, val pair: String, val testing: Boolean = false)

/** 一次明确的操作。预览和确认共用来源与输入，只有确认携带一次性 [token]。 */
@Immutable @Serializable
data class LifeRequest(
    val action: String,
    val feature: String = "",
    val period: String = "",
    val text: String = "",
    val style: String = "",
    val ids: List<String> = emptyList(),
    val images: List<String> = emptyList(),
    val token: String = "",
    val id: String = "",
    val agree: Boolean = false,
    @SerialName("goal_cents") val goalCents: Long = 0,
    @SerialName("saved_cents") val savedCents: Long = 0,
    @SerialName("monthly_cents") val monthlyCents: Long = 0,
    val note: String = "",
    @SerialName("request_id") val requestId: String = "",
    /** 共享相册引用的脱敏图，预览和提交使用同一份处理结果。 */
    @SerialName("album_images") val albumImages: List<String> = emptyList(),
    @SerialName("on_day") val onDay: LifeDay? = null,
)

/** 票据入账以草稿 [id] 去重，所有明细一并提交。 */
@Serializable
data class LifeEntries(val id: String, val entries: List<TransactionInput>)

/** 当前配对与用户可见的服务端快照，未返回的授权和开关默认关闭。 */
@Immutable @Serializable
data class LifeState(
    val enabled: Boolean = false,
    val testing: Boolean = false,
    @SerialName("auto_chat") val autoChat: Boolean = false,
    val features: List<LifeFeature> = emptyList(),
    @SerialName("request_id") val requestId: String = "",
    val tasks: List<AiTask> = emptyList(),
    val preview: String = "",
    val token: String = "",
    val message: String = "",
    val drafts: List<LifeDraft> = emptyList(),
    val sources: List<LifeSource> = emptyList(),
    @SerialName("on_day") val onDay: LifeDay? = null,
    /** 确认已回滚或服务端已阻止迟到确认时为 true。网络故障不能据此重新提交。 */
    val rejected: Boolean = false,
)

/** 单功能开关以服务端为准。 */
@Immutable @Serializable
data class LifeFeature(
    val feature: String, val label: String = "", val enabled: Boolean = false,
)

/** 仅返回用户可选的来源索引，聊天正文由服务端过滤后预览。 */
@Immutable @Serializable
data class LifeSource(val id: String, val kind: String, val label: String = "", val at: Long = 0L)

/** 已生成的草稿，时间为 Unix 秒。仅 [owner] 可以删除或主动共享。 */
@Immutable @Serializable
data class LifeDraft(
    val id: String, val feature: String, val title: String = "", val body: String = "",
    @SerialName("created_at") val createdAt: Long = 0,
    val period: String = "",
    val items: List<LifeItem> = emptyList(),
    val photos: List<String> = emptyList(),
    val shared: Boolean = false,
    val owner: Boolean = false,
    @SerialName("goal_cents") val goalCents: Long = 0,
    @SerialName("saved_cents") val savedCents: Long = 0,
    @SerialName("monthly_cents") val monthlyCents: Long = 0,
    val note: String = "",
    val posted: Boolean = false,
    val favorite: Boolean = false,
)

/** 结构化明细可以表示方案、章节、问题或记账候选项，金额单位为分。 */
@Immutable @Serializable
data class LifeItem(
    val title: String = "", val body: String = "", val category: String = "",
    val kind: String = "", val date: String = "", val currency: String = "", val cents: Long = 0,
)
