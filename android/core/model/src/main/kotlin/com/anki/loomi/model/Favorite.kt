package com.anki.loomi.model

import androidx.compose.runtime.Immutable
import java.net.URI
import java.net.URISyntaxException
import kotlinx.serialization.Serializable

/** 本人生活收藏。图片仅记录本机缩略图摘要，目标仅记录稳定键，均不加入分享协议。 */
@Serializable @Immutable
data class Favorite(
    val id: String, val title: String, val url: String = "", val place: String = "",
    val tags: String = "", val note: String = "", val photo: String? = null,
    val trip: String? = null, val product: String? = null,
) {
    /** 一起决定的候选有独立字数限制，截断时保留完整代理对。 */
    val option: String get() = title.take(24).dropLastWhile { it.isHighSurrogate() }.trim()

    /** 链接只解析语法。没有抓取、解析域名或打开链接的副作用。 */
    private fun address(): URI? = try {
        URI(url).takeIf { it.scheme?.lowercase() in setOf("http", "https") && it.host != null && it.userInfo == null }
    } catch (_: URISyntaxException) { null }

    /** 保存前和落盘前使用同一组限制。 */
    fun valid(): Boolean = id.isNotBlank() && id.length <= 80 && '/' !in id &&
        title.isNotBlank() && title == title.trim() && title.length <= 80 && title.none(Char::isISOControl) &&
        url.length <= 2048 && (url.isEmpty() || address() != null) &&
        place.length <= 100 && place.none(Char::isISOControl) && tags.length <= 160 && note.length <= 2000

    /** 带来源的同名收藏仍可并存。无来源时以标题和备注识别重复。 */
    fun sameSource(other: Favorite): Boolean {
        if (photo != null && photo == other.photo) return true
        if (url.isNotBlank() && address()?.equals(other.address()) == true) return true
        if (place.isNotBlank() && place.equals(other.place, true)) return true
        return photo == null && other.photo == null && url.isEmpty() && other.url.isEmpty() &&
            place.isEmpty() && other.place.isEmpty() && title.equals(other.title, true) && note == other.note
    }
}
