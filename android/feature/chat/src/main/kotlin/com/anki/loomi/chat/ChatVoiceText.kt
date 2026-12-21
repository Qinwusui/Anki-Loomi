package com.anki.loomi.chat

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.*
import com.anki.loomi.sync.ChatSource
import kotlinx.coroutines.*

/** 只允许已送达的原始语音，拒绝引用、待发及受限卡片。 */
internal fun BubbleItem.voiceId(): String? = mediaId?.takeIf {
    msgType == "voice" && attachmentId.matches(it) && seq > 0 && messageId.isNotBlank() &&
        !recalled && transfer == null && !isCycleCard && chatCard == null &&
        (status == MsgStatus.Sent || status == MsgStatus.Read)
}

/** 本次请求同时绑定账号、配对、消息序号和原件。 */
@Immutable data class ChatVoice(val owner: String, val source: ChatSource, val id: String) {
    /** 通用附件列表只返回图片、视频和文件。语音需核对原始服务端清单，兼容旧消息。 */
    internal fun matches(row: Message, member: Membership): Boolean {
        if (!row.isReadableOriginal(member, owner, source) || row.msgType != "voice" ||
            row.mediaId != id || !attachmentId.matches(id)) return false
        val json = row.attachmentsJson
        if (json.isNullOrBlank()) return true
        val entries = try { codec.decodeFromString<List<ChatAttachment>>(json) }
            catch (_: IllegalArgumentException) { return false }
        if (entries.isEmpty()) return true
        val part = entries.singleOrNull() ?: return false
        return part.mediaId == id && part.kind == "voice" && part.mime == "audio/mp4" &&
            part.sizeBytes in 1..67_108_864L
    }

    /** 只匹配原气泡。 */
    internal fun visible(items: List<ChatListItem>): Boolean = items.any {
        it is BubbleItem && it.seq == source.seq && it.messageId == source.message && it.voiceId() == id
    }
}

/** 一次性转写状态，正文不进入调试输出。 */
@Immutable sealed interface VoiceText {
    data object Checking : VoiceText
    data object NeedsModel : VoiceText
    data object Downloading : VoiceText
    data object DownloadFailed : VoiceText
    data object Recognizing : VoiceText
    sealed interface Failure : VoiceText
    data object Unavailable : Failure
    data object Decode : Failure
    data object Empty : Failure
    data object Engine : Failure
    data class Found(val text: String) : VoiceText {
        override fun toString(): String = "Found"
    }
}

/** 仅当前聊天页内存持有。 */
@Immutable data class VoiceTextView(val target: ChatVoice, val result: VoiceText)

/** 下载和读取分开授权，重试仍由用户点击触发。 */
sealed interface VoiceAction {
    data class Read(val target: ChatVoice) : VoiceAction
    data class Download(val target: ChatVoice) : VoiceAction
    data object Close : VoiceAction
}

/** 页面只持有一条转写任务，下载、读取和输出之间重新核对会话与原件。 */
internal class ChatVoiceText(
    private val state: () -> VoiceTextView?,
    private val reduce: (VoiceTextView?) -> Unit,
    private val allowed: suspend (ChatVoice, String) -> Boolean,
    private val prepare: suspend (Boolean) -> Boolean,
    private val read: suspend (ChatVoice, String, Boolean) -> VoiceText,
    private val launch: (suspend CoroutineScope.() -> Unit) -> Job,
) {
    private var job: Job? = null

    /** 页面关闭、撤回和身份变化都会调用，同步抹掉原文。 */
    fun clear(): Unit {
        job?.cancel()
        reduce(null)
    }

    /** 迟到取消与会话失效都不再发布结果。 */
    private suspend fun valid(target: ChatVoice, session: String): Boolean {
        currentCoroutineContext().ensureActive()
        val live = try {
            allowed(target, session)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // 无法回查原件与权限时，不能继续展示结果或留下转写中的面板。
            false
        }
        currentCoroutineContext().ensureActive()
        if (!live) reduce(null)
        return live
    }

    /** 用户可取消下载、取消转写，或从错误状态对同一原件重试。 */
    fun accept(action: VoiceAction, session: String): Unit {
        val old = state()
        val target = when (action) {
            VoiceAction.Close -> return clear()
            is VoiceAction.Read -> action.target
            is VoiceAction.Download -> {
                if (old?.target != action.target ||
                    old.result != VoiceText.NeedsModel && old.result != VoiceText.DownloadFailed) return
                action.target
            }
        }
        val download = action is VoiceAction.Download
        val retry = old?.target == target && (old.result == VoiceText.Decode || old.result == VoiceText.Unavailable)
        job?.cancel()
        reduce(VoiceTextView(target, if (download) VoiceText.Downloading else VoiceText.Checking))
        job = launch {
            var reading = false
            val result = try {
                if (!valid(target, session)) return@launch
                val ready = prepare(download)
                if (!valid(target, session)) return@launch
                if (!ready) {
                    reduce(VoiceTextView(target, VoiceText.NeedsModel))
                    return@launch
                }
                reading = true
                reduce(VoiceTextView(target, VoiceText.Recognizing))
                read(target, session, retry)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: LinkageError) {
                VoiceText.Engine
            } catch (e: Exception) {
                ensureActive()
                if (e is RequestFailure && e.status in setOf(401, 403, 404, 410)) {
                    reduce(null)
                    return@launch
                }
                if (reading) VoiceText.Unavailable else VoiceText.DownloadFailed
            }
            if (valid(target, session)) reduce(VoiceTextView(target, result))
        }
    }
}
