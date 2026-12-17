package com.anki.loomi.model

import kotlinx.serialization.Serializable

/** 来源编号随卡片持久化。正文和图片标识仅在查看时在线取得。 */
@Serializable
data class ChatLink(
    val id: String, val label: String, val detail: String, val media: String, val stamp: Long,
)

/** 发送附言和来源标识，服务器自行核对可见性并生成卡片标题。 */
@Serializable
data class SendLink(
    val couple: String, val source: String, val id: String, val request: String, val caption: String,
)
