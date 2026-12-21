package com.anki.loomi.chat

import com.anki.loomi.model.ChatAttachment
import com.anki.loomi.model.MediaPart
import com.anki.loomi.model.MediaPick
import com.anki.loomi.model.MediaTransfer
import com.anki.loomi.model.Outgoing
import com.anki.loomi.model.TransferPhase
import com.anki.loomi.model.messageKey
import java.io.File

/** 只有服务端给出的缩略图可用于网络预览，旧 ID 仅查本地缓存。 */
internal fun List<ChatAttachment>.previewId(id: String?): String? =
    firstOrNull { it.mediaId == id }?.thumbId?.takeIf { it.isNotBlank() } ?: id

/** 独立附件必须各自持有幂等键，取消和重试互不影响。 */
internal fun standaloneTransfers(owner: String, picks: List<MediaPick>, nowMs: Long): List<MediaTransfer> {
    require(picks.size in 1..9)
    return picks.map { pick ->
        require(pick.kind in setOf("image", "video", "file") && pick.token.isEmpty() && pick.mediaId.isEmpty())
        require(pick.uri.isNotBlank() && pick.sizeBytes <= 67_108_864L)
        MediaTransfer(owner, Outgoing(messageKey(nowMs), pick.kind), listOf(MediaPart(pick)), nowMs)
    }
}

/** 已上传的旧草稿链接已在展开正文时恢复。其余占位块一并移交，保留引用字段。 */
internal fun inlineTransfer(
    owner: String,
    message: Outgoing,
    blocks: List<DraftInlineImage>,
    nowMs: Long,
): MediaTransfer? {
    val parts = blocks.filter { it.mediaId.isNullOrBlank() }.map { block ->
        val pick = requireNotNull(block.pick)
        require(pick.kind == "image" && pick.mediaId.isEmpty() && pick.token == block.token)
        require(block.token.isNotBlank() && block.token in message.contentMd)
        MediaPart(pick)
    }
    if (parts.isEmpty()) return null
    require(blocks.size <= 9 && parts.distinctBy { it.pick.token }.size == parts.size)
    return MediaTransfer(owner, message, parts, nowMs)
}

/** Room 和应用级上传队列共用一个按时间升序的待发列表，排除其他账号和配对。 */
internal fun mergePending(
    owner: String,
    outbox: List<Pending>,
    tasks: List<MediaTransfer>,
): List<Pending> {
    val local = tasks.filter { it.owner == owner }.map { task ->
        Pending(task.message, task.phase == TransferPhase.Failed, task.queuedAt / 1000L, task, task.queuedAt)
    }
    return (local + outbox).distinctBy { it.value.clientMsgId }.sortedBy { it.queuedAtMs }
}

/** 待发气泡按 URI 查找本地预览，避免同时发送多条 [图片1] 时串图。 */
internal fun pendingPreviews(items: List<ChatListItem>): Map<String, File> = buildMap {
    for (item in items) {
        if (item !is BubbleItem) continue
        for (part in item.transfer?.parts.orEmpty()) {
            val prepared = part.prepared
            val uri = part.pick.uri
            if (uri == "gif:${item.transfer?.id}") continue
            val path = when {
                prepared != null && prepared.thumbPath.isNotBlank() -> prepared.thumbPath
                part.pick.kind != "image" -> continue
                prepared != null -> prepared.path
                uri.startsWith("file://") -> uri.removePrefix("file://")
                else -> continue
            }
            put(uri, File(path))
        }
    }
}

/** 仅在进度变化时替换对应气泡，避免每个百分比重新反序列化整页消息。 */
internal fun List<ChatListItem>.withProgress(tasks: List<MediaTransfer>): List<ChatListItem> {
    val latest = tasks.associateBy { it.message.clientMsgId }
    return map { item ->
        val task = (item as? BubbleItem)?.transfer
        val progress = latest[item.stableKey]?.progress
        if (item is BubbleItem && task != null && progress != null && task.progress != progress) {
            item.copy(transfer = task.copy(progress = progress))
        } else item
    }
}
