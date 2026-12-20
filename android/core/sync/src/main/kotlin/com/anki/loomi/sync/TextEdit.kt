package com.anki.loomi.sync

import androidx.compose.runtime.Immutable
import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

/** 共享字符只记录引用位置，新增字符以负值编码。摘要核对当前授权原文是否仍一致。 */
@Immutable @Serializable
class TextEdit(
    private val source: ByteArray, private val length: Int, private val positions: IntArray,
) {
    @Transient private val first = positions.indexOfFirst { it >= 0 }
    @Transient private val last = positions.indexOfLast { it >= 0 }
    @Transient private val wrapped = first >= 0 && last - first + 1 == length &&
        (0 until length).all { positions[first + it] == it }

    /** 无法稳定定位的修改只展示本人输入，不向新内容套用旧下标。 */
    fun needsReview(text: String): Boolean = first >= 0 && !wrapped && !source.contentEquals(text.signature())

    fun additions(): String = buildString {
        for (position in positions) if (position < 0) append(position.inv().toChar())
    }

    fun applyTo(text: String): String {
        if (!source.contentEquals(text.signature())) {
            if (first < 0) return additions()
            if (!wrapped) return text
            return buildString {
                for (i in 0 until first) append(positions[i].inv().toChar())
                append(text)
                for (i in last + 1 until positions.size) append(positions[i].inv().toChar())
            }
        }
        return buildString {
            for (position in positions) append(if (position < 0) position.inv().toChar() else text[position])
        }
    }

    /** 只裁剪本次输入事件覆盖的区间，以往键入部分仍保留其来源。 */
    fun references(text: String, displayed: String): IntArray = if (source.contentEquals(text.signature())) positions
        else text.changesTo(displayed)?.positions ?: IntArray(text.length) { it }
}

private fun String.signature(): ByteArray = MessageDigest.getInstance("SHA-256").digest(encodeToByteArray())

/** 单次受控输入的替换范围，优先保留整段原文引用。绝不按子串相似性匹配。 */
fun String.changesTo(edited: String, previous: TextEdit? = null,
    selection: IntRange? = null, cursor: Int? = null): TextEdit? {
    if (edited == this) return null
    val old = previous?.applyTo(this) ?: this
    if (old == edited) return previous
    val refs = previous?.references(this, old) ?: IntArray(length) { it }
    val contains = if (old.isEmpty()) -1 else edited.indexOf(old)
    val kept = old.indexOf(edited)
    val result = IntArray(edited.length) { edited[it].code.inv() }
    // 以系统输入事件的选区和新光标定位本次插入，重复字符也不会套在另一处。
    if (selection != null && cursor != null && selection.first in 0..old.length &&
        selection.last in selection.first..old.length && cursor in selection.first..edited.length &&
        old.substring(0, selection.first) == edited.substring(0, selection.first) &&
        old.substring(selection.last) == edited.substring(cursor)) {
        refs.copyInto(result, endIndex = selection.first)
        refs.copyInto(result, cursor, selection.last)
    } else if (contains >= 0) {
        refs.copyInto(result, destinationOffset = contains)
    } else if (kept >= 0) {
        refs.copyInto(result, startIndex = kept, endIndex = kept + edited.length)
    } else {
        val start = old.commonPrefixWith(edited).length
        val tail = old.drop(start).commonSuffixWith(edited.drop(start)).length
        refs.copyInto(result, endIndex = start)
        refs.copyInto(result, edited.length - tail, old.length - tail)
    }
    return TextEdit(signature(), length, result)
}
