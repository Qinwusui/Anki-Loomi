package com.anki.loomi.chat

import com.anki.loomi.model.QuotedPost
import com.anki.loomi.model.QuotedQuestion
import com.anki.loomi.model.QuotedTransaction

/**
 * 同一会话和配对的标签页之间保留普通引用。显式列出允许携带的字段，
 * 不保留聊天历史、待发日历卡片、预览令牌或卡片详情。
 */
class ChatQuoteMemory {
    private class Reference(
        val owner: String,
        val message: BubbleItem?,
        val question: QuotedQuestion?,
        val post: QuotedPost?,
        val transaction: QuotedTransaction?,
    )

    private var previous: Reference? = null

    internal fun capture(owner: String, state: State) {
        previous = Reference(owner, state.quote, state.quoteQuestion, state.quotePost, state.quoteTx)
    }

    /** 交给新聊天页后清除引用，不跨身份或配对恢复。 */
    internal fun restore(owner: String, state: State): State {
        val source = previous ?: return state
        previous = null
        if (source.owner != owner || state.pendingCycle != null || state.quote != null ||
            state.quoteQuestion != null || state.quotePost != null || state.quoteTx != null) return state
        return state.copy(quote = source.message, quoteQuestion = source.question,
            quotePost = source.post, quoteTx = source.transaction)
    }
}
