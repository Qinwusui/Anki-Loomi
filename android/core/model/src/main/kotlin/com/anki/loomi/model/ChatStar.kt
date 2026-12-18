package com.anki.loomi.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** 收藏只引用原消息。本机副本 revision 为空，冲突时与线上条目共存。 */
@Immutable @Serializable
data class ChatStar(
    val message: String, val seq: Long, val shared: Boolean, val tags: String, val revision: String = "",
) {
    val local: Boolean get() = revision.isEmpty()
    val key: String get() = "$message/$shared/$local"
}

/** 每次只提交一个用户刚核对过的范围和标签，所属账号由服务端确定。 */
@Serializable
data class StarChange(
    val couple: String, val message: String, val shared: Boolean, val tags: String,
    val revision: String = "", val remove: Boolean = false,
)

/** 断线期间的撤回记录，不传输原文。 */
@Serializable
data class ChatRecall(val id: String, val seq: Long, @SerialName("recalled_at") val at: Long)

/** 以允许列表构造不可逆占位，避免新增加的卡片、引用和媒体字段被意外保留。 */
fun Message.tombstone(at: Long): Message = Message(
    id, coupleId, senderId, clientMsgId, seq, msgType, recalledAt = at, readAt = readAt, createdAt = createdAt,
)
