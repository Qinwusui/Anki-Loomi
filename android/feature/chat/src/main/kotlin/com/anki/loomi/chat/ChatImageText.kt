package com.anki.loomi.chat

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.*
import com.anki.loomi.sync.ChatSource
import com.anki.loomi.sync.ImageText
import kotlinx.coroutines.*

/** 图片与语音均要求本人仍有权限，且消息、配对、发送人和序号仍匹配。 */
internal fun Message.isReadableOriginal(member: Membership, owner: String, source: ChatSource): Boolean =
    member.writable && member.key == owner && coupleId == member.pair.id &&
        senderId.isNotBlank() && (senderId == member.uid || senderId == member.pair.partnerId) &&
        id == source.message && seq == source.seq && recalledAt == null &&
        cycleCard != 1 && botCard == null

/** 原件定位只含已送达消息和媒体编号。引用、缩略图与待发送文件均不参与。 */
@Immutable data class ChatImage(val owner: String, val source: ChatSource, val id: String) {
    /** 每次读取或使用结果前回查数据库，不能只依赖屏幕上的旧气泡。 */
    internal fun matches(row: Message, member: Membership): Boolean =
        row.isReadableOriginal(member, owner, source) &&
            imageChoices(row.msgType, row.mediaId, row.contentMd, row.chatAttachments()).any { it.value == id }
}

/** 仅匹配真实图片语法，带附件清单时还需核对类型。兼容旧版本独立图片和图文。 */
private fun imageChoices(type: String, media: String?, content: String, attachments: List<ChatAttachment>): List<IndexedValue<String>> {
    val ids = when (type) {
        "image" -> listOfNotNull(media)
        "markdown", "quote", "text" -> QUOTE_MD_IMG_REGEX.findAll(content).map { it.groupValues[1] }.toList()
        else -> emptyList()
    }
    // 先按渲染位置编号，重复出现的同一张图片也要占用自己的序号。
    return ids.withIndex().filter { (_, id) -> attachmentId.matches(id) &&
        (attachments.isEmpty() || attachments.any { it.mediaId == id && it.kind == "image" }) }
}

/** 菜单和读取前校验共享相同的目标列表。 */
internal fun BubbleItem.imageChoices(): List<IndexedValue<String>> =
    if (seq <= 0 || messageId.isBlank() || recalled || transfer != null || isCycleCard || chatCard != null ||
        status != MsgStatus.Sent && status != MsgStatus.Read) emptyList()
    else imageChoices(msgType, mediaId, contentMd, attachments)

/** 只属于聊天宿主的短时状态，不保存到草稿、全局对象或系统恢复包。 */
@Immutable data class ImageTextView(val target: ChatImage, val result: ImageText? = null, val note: String = "")

/** 仅显式操作可读取全文、复制或选取单笔。 */
sealed interface ImageAction {
    data class Read(val target: ChatImage) : ImageAction
    data class Copy(val target: ChatImage) : ImageAction
    data class Bill(val target: ChatImage, val index: Int?) : ImageAction
    data object Close : ImageAction
}

/** 每次只允许一张原件。在途任务绑定原会话，关闭、撤回、换号时立即清空。 */
internal class ChatImageText(
    private val state: () -> ImageTextView?,
    private val reduce: (ImageTextView?) -> Unit,
    private val allowed: suspend (ChatImage, String) -> Boolean,
    private val read: suspend (ChatImage, String, Boolean) -> ImageText,
    private val copy: (String) -> Unit,
    private val bill: (ChatSource, ScannedPayment?, String) -> Unit,
    private val launch: (suspend CoroutineScope.() -> Unit) -> Job,
) {
    private var job: Job? = null

    /** 同步清空预览，迟到的 SDK 回调不得再次发布。 */
    fun clear(): Unit {
        job?.cancel()
        reduce(null)
    }

    /** 校验发生在挂起操作之后，防止旧账号、旧原件及迟到副作用。 */
    private suspend fun valid(target: ChatImage, session: String): Boolean {
        val live = allowed(target, session)
        currentCoroutineContext().ensureActive()
        if (!live) reduce(null)
        return live
    }

    /** 只向 C04 移交选中字段，永远不直接提交账单。 */
    fun accept(action: ImageAction, session: String): Unit {
        if (action == ImageAction.Close) return clear()
        val view = state()
        if (action is ImageAction.Read) {
            job?.cancel()
            reduce(ImageTextView(action.target))
        } else if (view == null || job?.isActive == true) return
        job = launch {
            try {
                val target = if (action is ImageAction.Read) action.target else requireNotNull(view).target
                if (!valid(target, session)) return@launch
                when (action) {
                    is ImageAction.Read -> {
                        // 原件损坏只在用户主动重试时重新下载。失败后继续绕过损坏缓存。
                        val retry = view?.target == target && (view.result == ImageText.Decode ||
                            view.result == null && view.note.isNotEmpty())
                        val result = read(target, session, retry)
                        if (valid(target, session)) reduce(ImageTextView(target, result))
                    }
                    is ImageAction.Copy -> {
                        val result = view?.result as? ImageText.Found ?: return@launch
                        if (target != action.target) return@launch
                        copy(result.text)
                        reduce(view.copy(note = "已复制"))
                    }
                    is ImageAction.Bill -> {
                        if (target != action.target) return@launch
                        val selected = action.index?.let { index ->
                            (view?.result as? ImageText.Found)?.payments?.getOrNull(index) ?: return@launch
                        }
                        reduce(null)
                        bill(target.source, selected, session)
                    }
                    ImageAction.Close -> Unit
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                ensureActive()
                if (e is RequestFailure && e.status in setOf(401, 403, 404, 410)) reduce(null)
                else if (action is ImageAction.Read) {
                    reduce(ImageTextView(action.target, note = "无法读取原图，请检查网络后重试"))
                } else reduce(null)
            }
        }
    }
}
