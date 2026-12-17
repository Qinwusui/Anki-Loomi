package com.anki.loomi.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

/** 仅信任服务端专有字段。普通文字即使恰好等于摘要也不能伪造卡片。 */
@Immutable
@Serializable
data class ChatCard(
    val bot: BotIdentity,
    val kind: String,
    val title: String,
    val body: String = "",
    val selected: String = "",
    val unselected: List<String> = emptyList(),
    val pending: Boolean = false,
    val source: String = "",
    @SerialName("source_id") val sourceId: String = "",
) {
    /** 受限来源只索引公开标题，详情在可见时单独向服务端核验。 */
    fun searchText(): String = if (kind == "reference") title else
        listOf(title, selected, unselected.joinToString(" "), body, bot.display).joinToString(" ")
}

/** 未知版本按服务端提供的文字摘要降级展示。 */
fun Message.chatCard(): ChatCard? {
    if (recalledAt != null || botCard == null) return null
    return try {
        codec.decodeFromString<ChatCard>(botCard)
    } catch (_: SerializationException) {
        null
    }
}
