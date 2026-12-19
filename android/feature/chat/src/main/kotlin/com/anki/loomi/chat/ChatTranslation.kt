package com.anki.loomi.chat

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.*
import com.anki.loomi.sync.ChatSource
import kotlinx.coroutines.*

// 先跳过行内代码和围栏代码，防止把 handlers[i](x) 识别成 Markdown 链接。
private val codeOrLink = Regex("""((?<!`)`++|(?<!~)~{3,}+)[\s\S]*?\1|(!?)\[([^\[\]\r\n]*)]\(""")
private val webAddress = Regex("""<(?:https?://|loomi://media/)[^\s<>]+>|https?://""", RegexOption.IGNORE_CASE)

/** 从 [content] 删除内嵌图片，普通链接只留下原样的标签。地址可含转义或嵌套括号。 */
private fun withoutLinkDestinations(content: String): String = buildString {
    var cursor = 0
    for (link in codeOrLink.findAll(content)) {
        if (link.range.first < cursor || link.groups[1] != null) continue
        var end = link.range.last + 1
        var depth = 1
        while (end < content.length && depth > 0) {
            when (content[end++]) {
                '\\' -> if (end < content.length) end++
                '(' -> depth++
                ')' -> depth--
            }
        }
        // 未闭合的括号不能导致其余正文被截断。
        if (depth != 0) break
        append(content, cursor, link.range.first)
        if (link.groupValues[2].isEmpty()) append(link.groupValues[3])
        cursor = end
    }
    append(content, cursor, content.length)
}

/** 去掉 [text] 中的自动链接和裸网址。只有地址内部的成对括号属于网址。 */
private fun withoutWebAddresses(text: String): String = buildString {
    var cursor = 0
    for (link in webAddress.findAll(text)) {
        val start = link.range.first
        if (start < cursor) continue
        append(text, cursor, start)
        cursor = link.range.last + 1
        if (text[start] == '<') continue

        val quoted = text.getOrNull(start - 1) == '\''
        var closingQuote = -1
        var round = 0
        var square = 0
        while (cursor < text.length) {
            val c = text[cursor]
            if (c.isWhitespace() || c in """<>"`|{}，。！？；：（）、【】“”‘’「」『』《》""") break
            when (c) {
                // 撇号可出现在 O'Reilly 一类路径里。外层有单引号时才找闭引号，遇到中文正文即停止。
                '\'' -> if (quoted) {
                    closingQuote = cursor
                    if (cursor + 1 == text.length || text[cursor + 1] !in '!'..'~') break
                }
                '(' -> round++
                ')' -> if (round-- == 0) break
                '[' -> square++
                ']' -> if (square-- == 0) break
            }
            cursor++
        }
        if (closingQuote >= 0) cursor = closingQuote
        while (text[cursor - 1] in ".,!?;:*~") cursor--
    }
    append(text, cursor, text.length)
}

/** 只读取气泡自身文字。摘要会丢失算式、代码和空白，翻译输入与原文显示需逐字一致。 */
private fun body(type: String, content: String): String? {
    if (type != "text" && type != "markdown" && type != "quote") return null
    val text = if ("](" in content) withoutLinkDestinations(content) else content
    val body = if ("://" in text) {
        withoutWebAddresses(text).replace(mdMediaRegex, "")
    } else text
    return body.takeIf { it.isNotBlank() }
}

/** 菜单与执行阶段共用同一文字准入规则。 */
internal fun BubbleItem.translationBody(): String? {
    if (seq <= 0 || messageId.isBlank() || recalled || isCycleCard || chatCard != null || unknownCard ||
        transfer != null || status != MsgStatus.Sent && status != MsgStatus.Read) return null
    return body(msgType, contentMd)
}

/** 事件只带消息定位。语音必须另外匹配本面板尚未关闭的转写。 */
@Immutable data class TranslationTarget(val owner: String, val source: ChatSource, val voiceId: String? = null) {
    /** 只接受当前可见、已送达的原件。 */
    internal fun original(items: List<ChatListItem>, voice: VoiceTextView?): String? {
        val item = items.firstOrNull {
            it is BubbleItem && it.messageId == source.message && it.seq == source.seq
        } as? BubbleItem ?: return null
        if (voiceId == null) return item.translationBody()
        if (item.voiceId() != voiceId || voice?.target != ChatVoice(owner, source, voiceId)) return null
        return (voice.result as? VoiceText.Found)?.text?.takeIf { it.isNotBlank() }
    }

    /** 数据库的真实行、发送者与气泡必须一致，不能从引用或过期状态恢复文字。 */
    internal fun matches(row: Message, member: Membership, original: String): Boolean =
        if (voiceId != null) ChatVoice(owner, source, voiceId).matches(row, member)
        else row.isReadableOriginal(member, owner, source) && body(row.msgType, row.contentMd) == original
}

/** 普通话转写优先译成英语，混合文本允许手动换向。 */
enum class TranslateDirection(val source: String, val destination: String) {
    ToEnglish("中文", "英文"), ToChinese("英文", "中文");

    internal fun reversed(): TranslateDirection = if (this == ToEnglish) ToChinese else ToEnglish
}

/** 无须为判断方向再下载语言检测模型。 */
internal fun String.suggestTranslation(): TranslateDirection =
    if (any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }) TranslateDirection.ToEnglish
    else TranslateDirection.ToChinese

/** 独立区分模型不可用与翻译失败，后者不默认重新下载。 */
@Immutable sealed interface TranslationResult {
    data object Checking : TranslationResult
    data object NeedsModel : TranslationResult
    data object Downloading : TranslationResult
    data object DownloadFailed : TranslationResult
    data object Translating : TranslationResult
    data object Failed : TranslationResult
    data class Found(val text: String) : TranslationResult {
        override fun toString(): String = "Found"
    }
}

/** 仅内存持有原文和一次翻译，避免调试输出泄露。 */
@Immutable data class TranslationView(
    val target: TranslationTarget, val original: String, val direction: TranslateDirection,
    val result: TranslationResult, val showOriginal: Boolean = false,
) {
    override fun toString(): String = "TranslationView($direction, $result)"
}

/** 使用模型和下载模型分开授权，所有后续操作绑定当前目标。 */
sealed interface TranslationAction {
    data class Start(val target: TranslationTarget) : TranslationAction
    data class Reverse(val target: TranslationTarget) : TranslationAction
    data class Download(val target: TranslationTarget) : TranslationAction
    data class Retry(val target: TranslationTarget) : TranslationAction
    data class Toggle(val target: TranslationTarget) : TranslationAction
    data object Close : TranslationAction
}

/** 翻译只属于当前聊天宿主，模型准备阶段无法访问原文。 */
internal class ChatTranslation(
    private val state: () -> State,
    private val reduce: (TranslationView?) -> Unit,
    private val allowed: suspend (TranslationTarget, String, String) -> Boolean,
    private val prepare: suspend (Boolean) -> Boolean,
    private val translate: suspend (TranslateDirection, String) -> String,
    private val launch: (suspend CoroutineScope.() -> Unit) -> Job,
) {
    private var job: Job? = null
    private var visible = true

    /** 生命周期失焦后拒绝迟到的点击，恢复时不自动重启旧任务。 */
    fun setVisible(active: Boolean): Unit {
        visible = active
        if (!active) clear()
    }

    /** 关闭、切换用户、撤回或失去前台可见性时丢弃本次任务。 */
    fun clear(): Unit {
        job?.cancel()
        job = null
        reduce(null)
    }

    /** 下载前、翻译前和发布前均核验会话、撤回标记和本机可见内容。 */
    private suspend fun valid(view: TranslationView, session: String): Boolean {
        currentCoroutineContext().ensureActive()
        val active = try {
            allowed(view.target, view.original, session)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
        currentCoroutineContext().ensureActive()
        val page = state()
        if (active && view.target.original(page.items, page.voiceText) == view.original) return true
        reduce(null)
        return false
    }

    /** 拒绝无来源的下载和过期操作，切换原文仅改变显示。 */
    fun accept(action: TranslationAction, session: String): Unit {
        if (!visible) return
        val page = state()
        val old = page.translation
        val next = when (action) {
            TranslationAction.Close -> return clear()
            is TranslationAction.Start -> {
                val target = action.target
                val text = target.original(page.items, page.voiceText) ?: return
                val direction = if (target.voiceId != null) TranslateDirection.ToEnglish else text.suggestTranslation()
                TranslationView(target, text, direction, TranslationResult.Checking)
            }
            is TranslationAction.Toggle -> {
                if (old?.target != action.target || old.result !is TranslationResult.Found) return
                old.copy(showOriginal = !old.showOriginal)
            }
            is TranslationAction.Reverse -> {
                if (old?.target != action.target) return
                old.copy(direction = old.direction.reversed(), result = TranslationResult.Checking, showOriginal = false)
            }
            is TranslationAction.Download -> {
                if (old?.target != action.target || old.result != TranslationResult.NeedsModel &&
                    old.result != TranslationResult.DownloadFailed) return
                old.copy(result = TranslationResult.Downloading)
            }
            is TranslationAction.Retry -> {
                if (old?.target != action.target || old.result != TranslationResult.Failed) return
                old.copy(result = TranslationResult.Checking)
            }
        }
        job?.cancel()
        if (action is TranslationAction.Start) reduce(null)
        job = launch {
            if (!valid(next, session)) return@launch
            reduce(next)
            if (action is TranslationAction.Toggle) return@launch
            val download = action is TranslationAction.Download
            var preparing = true
            val result = try {
                val ready = prepare(download)
                if (!valid(next, session)) return@launch
                if (!ready) {
                    if (download) TranslationResult.DownloadFailed else TranslationResult.NeedsModel
                } else {
                    preparing = false
                    reduce(next.copy(result = TranslationResult.Translating))
                    val text = translate(next.direction, next.original)
                    if (text.isBlank()) TranslationResult.Failed else TranslationResult.Found(text)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: LinkageError) {
                TranslationResult.Failed
            } catch (_: Exception) {
                if (download && preparing) TranslationResult.DownloadFailed else TranslationResult.Failed
            }
            if (valid(next, session)) reduce(next.copy(result = result))
        }
    }
}
