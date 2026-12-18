package com.anki.loomi.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable

/** 只有 revision 为 0 的本机任务持有加密附件。delegating 表示本人已同意移交，回执可能丢失。 */
@Immutable @Serializable
data class ScheduledChat(
    val id: String,
    val due: Long,
    val kind: String,
    val body: String,
    val revision: Long = 0,
    val media: String = "",
    val delegating: Boolean = false,
    val prepared: PreparedMedia? = null,
    val attempted: Boolean = false,
    /** 已发起最终提交而尚未取得可靠回执。旧记录保守视为未决。 */
    val awaitingReceipt: Boolean = attempted,
    /** 首次发起时已连续漫游到的位置，仅用于按原会话补查后续消息。 */
    val after: Long = 0,
) {
    override fun toString(): String = "ScheduledChat(revision=$revision)"
}

/** 服务端只返回当前账号、当前配对的待处理消息。 */
@Immutable @Serializable
data class ScheduledBook(val couple: String, val items: List<ScheduledChat>)

/** 请求不包含设备路径或其他本机信息。 */
@Serializable
data class ScheduleChange(
    val couple: String, val id: String, val action: String,
    val revision: Long = 0, val due: Long = 0,
    val kind: String = "", val body: String = "", val media: String = "",
) {
    override fun toString(): String = "ScheduleChange($action)"
}
