package com.anki.loomi.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** 聊天气泡用缩略图和展示信息，原件仅在点击时读取。 */
@Immutable @Serializable
data class ChatAttachment(
    @SerialName("media_id") val mediaId: String,
    @SerialName("thumb_id") val thumbId: String = "",
    val kind: String,
    val name: String,
    val mime: String,
    @SerialName("size_bytes") val sizeBytes: Long,
    @SerialName("duration_ms") val durationMs: Long = 0,
)

/** 选择结果仅留在发送端，token 用于还原正文中的本地图片位置。 */
@Immutable @Serializable
data class MediaPick(
    val uri: String, val name: String, val mime: String, val kind: String,
    val sizeBytes: Long = -1L, val original: Boolean = false,
    val token: String = "", val mediaId: String = "",
)

/** 本机完成处理后的原件和可选 JPEG 预览。 */
@Immutable @Serializable
data class PreparedMedia(
    val path: String, val thumbPath: String = "", val name: String, val mime: String,
    val kind: String, val sizeBytes: Long, val durationMs: Long = 0,
)

/** 每项独立保存准备及上传结果，重试时可跳过已完成的文件。 */
@Immutable @Serializable
data class MediaPart(
    val pick: MediaPick, val prepared: PreparedMedia? = null, val uploaded: ChatAttachment? = null,
)

@Serializable
enum class TransferPhase { Preparing, Uploading, Sending, Failed }

/** 一项对应一个待发气泡。普通附件逐条显示，Markdown 的全部插图属于同一气泡。 */
@Immutable @Serializable
data class MediaTransfer(
    val owner: String, val message: Outgoing, val parts: List<MediaPart>, val queuedAt: Long,
    val phase: TransferPhase = TransferPhase.Preparing, val progress: Int = 0, val error: String = "",
    val urgent: Boolean = false,
) {
    val id: String get() = message.clientMsgId
    override fun toString(): String = "MediaTransfer($phase, $progress)"
}

private val unsafeNameCharacters = Regex("""[\\/:*?"<>|\p{Cc}\p{Cf}]""")
private val attachmentId = Regex("[A-Za-z0-9_-]{1,128}")

/** 文件名仅用于展示和导出。移除路径、控制及双向字符，按 UTF-8 字节数截断并保留短扩展名。 */
fun safeAttachmentName(raw: String): String {
    val clean = raw.substringAfterLast('/').substringAfterLast('\\')
        .replace(unsafeNameCharacters, "_").trim().trim('.').trim()
    if (clean.isEmpty()) return "attachment.bin"
    if (clean.toByteArray().size <= 255) return clean
    val ext = clean.substringAfterLast('.', "").takeIf { it.isNotEmpty() && it.toByteArray().size <= 24 }
        ?.let { ".$it" }.orEmpty()
    val limit = 255 - ext.toByteArray().size
    var bytes = 0
    var index = 0
    while (index < clean.length) {
        val code = clean.codePointAt(index)
        bytes += when {
            code <= 0x7f -> 1
            code <= 0x7ff -> 2
            code <= 0xffff -> 3
            else -> 4
        }
        if (bytes > limit) break
        index += Character.charCount(code)
    }
    return clean.take(index).trimEnd('.', ' ') + ext
}

/** 兼容历史消息和不带缩略图的文件。拒绝非法路径与超出协议上限的元数据。 */
fun Message.chatAttachments(): List<ChatAttachment> {
    if (recalledAt != null || attachmentsJson.isNullOrBlank()) return emptyList()
    val items = try { codec.decodeFromString<List<ChatAttachment>>(attachmentsJson) }
        catch (_: IllegalArgumentException) { return emptyList() }
    if (items.size !in 1..9) return emptyList()
    return items.filter {
        it.kind in setOf("image", "video", "file") && attachmentId.matches(it.mediaId) &&
            (it.thumbId.isEmpty() || attachmentId.matches(it.thumbId) && it.thumbId != it.mediaId) &&
            it.sizeBytes in 1L..67_108_864L
    }.map { it.copy(name = safeAttachmentName(it.name)) }
}
