package com.anki.loomi.model

import kotlinx.serialization.Serializable

/** Only the caller receives their submitted form. No other user's free text crosses the wire. */
@Serializable
data class DecisionVote(
    val ratings: List<Int> = emptyList(), val flexible: Boolean = false,
    val note: String = "", val consent: Boolean = false,
)

@Serializable
data class DecisionScore(val index: Int, val score: Int)

/** A negative score denotes a round where both participants defer. */
@Serializable
data class DecisionRound(
    val id: String, val version: Int, val title: String, val options: List<String>,
    val invite: String, val choice: Int, val done: Boolean, val reminded: Boolean,
    val shared: Boolean, val mode: String, val created: Long,
    val ranking: List<DecisionScore>? = null, val mine: DecisionVote? = null,
    val other_submitted: Boolean = false, val confirmed: Boolean = false,
    val partner_confirmed: Boolean = false,
) {
    val selected: String get() = options.getOrNull(choice).orEmpty()
    val ready: Boolean get() = done || (mine != null && other_submitted)
}

/** Revision and pair are bound to the UI which produced the command. */
@Serializable
data class DecisionRequest(
    val couple: String, val action: String, val id: String, val version: Int,
    val title: String = "", val options: List<String> = emptyList(),
    val vote: DecisionVote = DecisionVote(), val index: Int = -1,
)

@Serializable
data class DecisionSnapshot(
    val current: DecisionRound? = null, val history: List<DecisionRound> = emptyList(),
    val available: Boolean = false,
    /** 是否由服务端在双方确认后原子发布结果。旧服缺少该字段。 */
    val auto_card: Boolean = false,
)
