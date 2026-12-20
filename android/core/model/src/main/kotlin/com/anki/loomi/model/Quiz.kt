package com.anki.loomi.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable

/** 自建题与预设题共用三个题型，题型只决定提示。 */
@Serializable enum class QuizKind { Match, Truth, Dare }

/** 终态不可逆，只有 Revealed 允许出现答案。 */
@Serializable enum class QuizPhase { Open, Revealed, Skipped }

/** 发起按版本防重，提交和跳过绑定不可复用的题号。 */
@Serializable enum class QuizAction { Read, Invite, Answer, Skip }

/** 仅发当前操作所需字段，不携带另一个人的身份或历史。 */
@Serializable
data class QuizRequest(
    val couple: String, val action: QuizAction, val revision: Long = 0, val id: String = "",
    val kind: QuizKind? = null, val question: String = "", val answer: String = "",
) {
    /** 防止误将私密正文带到另一种操作。 */
    fun valid(): Boolean = couple.isNotBlank() && when (action) {
        QuizAction.Read -> this == QuizRequest(couple, QuizAction.Read)
        QuizAction.Invite -> revision >= 0 && id.isEmpty() && kind != null && question.validQuizText(160) && answer.isEmpty()
        QuizAction.Answer, QuizAction.Skip -> revision == 0L && id.isNotBlank() && question.isEmpty() && kind == null &&
            if (action == QuizAction.Answer) answer.validQuizText(240) else answer.isEmpty()
    }

    override fun toString(): String = "QuizRequest($action)"
}

/** 对齐 Go strings.TrimSpace 的 Unicode White_Space，保留旧合法文本中的 U+001C 至 U+001F。 */
fun String.trimQuizText(): String = trim { c ->
    c in '\u0009'..'\u000D' || c == ' ' || c == '\u0085' || c == '\u00A0' || c == '\u1680' ||
        c in '\u2000'..'\u200A' || c == '\u2028' || c == '\u2029' || c == '\u202F' || c == '\u205F' || c == '\u3000'
}

/** 与服务端相同，先按原文 Unicode 码点限制长度，裁剪后须有内容。 */
fun String.validQuizText(limit: Int): Boolean = codePointCount(0, length) <= limit && trimQuizText().isNotEmpty()

/** 本人的视角。禁止在未解锁时构造或记录单边结果。 */
@Immutable @Serializable
data class QuizAnswers(val mine: String, val partner: String) {
    override fun toString(): String = "QuizAnswers"
}

/** 邀请和提交标志仅描述当前本人。 */
@Immutable @Serializable
data class QuizRound(
    val id: String, val kind: QuizKind, val question: String, val invited: Boolean,
    val submitted: Boolean, val phase: QuizPhase, val answers: QuizAnswers? = null,
) {
    override fun toString(): String = "QuizRound($phase)"
}

/** 只在活跃配对的内存中使用。按最新在前保留三题。 */
@Immutable @Serializable
data class QuizBook(val couple: String, val viewer: String, val revision: Long, val rounds: List<QuizRound>) {
    /** 仅第一题可继续作答。 */
    val open: QuizRound? get() = rounds.firstOrNull()?.takeIf { it.phase == QuizPhase.Open }

    /** 任一题格式或归属不可信时拒绝整个投影。 */
    fun validFor(member: Membership): Boolean {
        if (!member.writable || member.uid != viewer || member.pair.id != couple || couple.isBlank() ||
            member.pair.partnerId.isBlank() || member.pair.partnerId == viewer || revision < 0 ||
            rounds.isEmpty() != (revision == 0L) || rounds.size > 3 || rounds.distinctBy { it.id }.size != rounds.size) return false
        return rounds.all { r ->
            r.id.isNotBlank() && r.question.validQuizText(160) && when (r.phase) {
                QuizPhase.Open -> r == rounds.first() && r.answers == null
                QuizPhase.Skipped -> !r.submitted && r.answers == null
                QuizPhase.Revealed -> r.submitted && r.answers != null &&
                    r.answers.mine.validQuizText(240) && r.answers.partner.validQuizText(240)
            }
        }
    }

    /** 同题对方先交时版本可增加两次，旧回执、跳过和揭晓不能相互替代。 */
    fun acknowledges(before: QuizBook, q: QuizRequest): Boolean {
        if (!q.valid() || couple != q.couple || couple != before.couple || viewer != before.viewer ||
            revision <= before.revision) return false
        val r = rounds.firstOrNull() ?: return false
        return when (q.action) {
            QuizAction.Read -> false
            QuizAction.Invite -> before.open == null && before.revision == q.revision &&
                revision == q.revision + 1 && open != null && !r.invited && !r.submitted &&
                r.kind == q.kind && r.question == q.question.trimQuizText() && before.rounds.none { it.id == r.id }
            QuizAction.Answer, QuizAction.Skip -> before.open?.id == q.id && r.id == q.id &&
                if (q.action == QuizAction.Skip) r.phase == QuizPhase.Skipped
                else before.open?.submitted == false && r.submitted && (r.answers == null || r.answers.mine == q.answer.trimQuizText())
        }
    }
}
