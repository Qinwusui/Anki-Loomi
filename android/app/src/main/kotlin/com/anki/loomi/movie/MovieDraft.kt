package com.anki.loomi.movie

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.Message
import com.anki.loomi.model.PlazaAlbumPhoto
import com.anki.loomi.model.chatAttachments
import java.io.File
import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Shared 保留原出处。seq 为零时 row 为相册照片行，否则为消息编号。 */
@Immutable
internal sealed interface MovieSource {
    val video: Boolean
    data class Phone(val uri: String, override val video: Boolean) : MovieSource
    data class Shared(val media: String, override val video: Boolean, val row: String,
        val seq: Long = 0L, val album: String = "") : MovieSource
}

private val token = Regex("[A-Za-z0-9_-]{1,128}")

/** 聊天只选明确发送的照片与视频，兼容旧单图。拒绝引用快照、卡片及不完整的附件。 */
internal fun Message.movieSources(pair: String): List<MovieSource.Shared> {
    if (pair.isBlank() || coupleId != pair || seq <= 0 || !token.matches(id) || recalledAt != null ||
        !botCard.isNullOrBlank() || cycleCard != 0) return emptyList()
    val parts = chatAttachments()
    if (msgType == "markdown" || msgType == "quote") return parts.filter { it.kind == "image" }.map {
        MovieSource.Shared(it.mediaId, false, id, seq)
    }.distinct()
    val media = mediaId ?: return emptyList()
    if (msgType != "image" && msgType != "video" || !token.matches(media)) return emptyList()
    if (!attachmentsJson.isNullOrBlank() && parts.singleOrNull()?.let {
        it.mediaId == media && it.kind == msgType
    } != true) return emptyList()
    return listOf(MovieSource.Shared(media, msgType == "video", id, seq))
}

/** 照片与相册都要匹配，不能只凭文件号。 */
internal fun PlazaAlbumPhoto.movieSource(pair: String): MovieSource.Shared? =
    if (pair.isNotBlank() && coupleId == pair && token.matches(albumId) && token.matches(mediaId) && token.matches(id))
        MovieSource.Shared(mediaId, false, id, album = albumId) else null

/** 草稿不进入持久化、日志或异步队列。 */
@Immutable
internal data class MovieClip(val source: MovieSource, val caption: String = "")

/** 封面按原件关联，调整顺序不改变封面。 */
@Immutable
internal data class MovieDraft(
    val clips: List<MovieClip> = emptyList(),
    val cover: MovieSource? = null,
    val music: String? = null,
    val seconds: Int = 30,
) {
    val shared: List<MovieSource.Shared> get() = clips.mapNotNull { it.source as? MovieSource.Shared }

    /** 去掉重复选择，最多三十段。 */
    fun add(items: List<MovieSource>): MovieDraft {
        val next = (clips + items.map { MovieClip(it) }).distinctBy { it.source }
        require(next.size <= 30)
        return copy(clips = next)
    }

    /** 字幕随同原片移动。 */
    fun move(from: Int, to: Int): MovieDraft =
        copy(clips = clips.toMutableList().apply { add(to, removeAt(from)) })

    /** 删除封面原件时恢复默认首帧。 */
    fun remove(index: Int): MovieDraft = copy(cover = cover?.takeUnless { it == clips[index].source },
        clips = clips.filterIndexed { i, _ -> i != index })

    /** 字幕长度按码点限制，避免截断代理对。 */
    fun caption(index: Int, value: String): MovieDraft = if (value.codePointCount(0, value.length) > 32) this
        else copy(clips = clips.mapIndexed { i, clip -> if (index == i) clip.copy(caption = value) else clip })

    /** 封面占第一秒，其余按帧均分，最后一段吸收取整误差。 */
    fun timeline(): List<MovieSpan> = buildList {
        require(seconds == 30 || seconds == 90)
        require(clips.size in 1..30)
        if (cover != null) add(MovieSpan(clips.single { it.source == cover }, 0, FPS, true))
        val start = if (cover == null) 0 else FPS
        fun boundary(i: Int): Int = start + i * (seconds * FPS - start) / clips.size
        clips.forEachIndexed { i, clip -> add(MovieSpan(clip, boundary(i), boundary(i + 1) - boundary(i))) }
    }

    /** 按原消息序号定点读取，同页复用本轮快照。任何请求失败均中断，不回落到附件缓存。 */
    suspend fun checkShared(pair: String, history: suspend (Long) -> List<Message>,
        photos: suspend (String) -> List<PlazaAlbumPhoto>): Unit {
        val requested = shared
        for ((album, refs) in requested.filter { it.album.isNotEmpty() }.groupBy { it.album }) {
            val current = photos(album).mapNotNull { it.movieSource(pair) }.toSet()
            if (!current.containsAll(refs)) throw MovieAccessDenied()
        }
        var page = emptySet<MovieSource.Shared>()
        for (ref in requested.filter { it.seq > 0 }.sortedBy { it.seq }) {
            if (ref !in page) page = history(ref.seq - 1).flatMap { it.movieSources(pair) }.toSet()
            if (ref !in page) throw MovieAccessDenied()
        }
    }
}

/** 视频时钟从累计帧序号直接求得，避免长片逐帧取整漂移。 */
internal const val FPS = 15

/** 短片循环，长片截取开头，封面固定首帧。 */
internal data class MovieSpan(val clip: MovieClip, val start: Int, val frames: Int, val still: Boolean = false) {
    fun timeUs(index: Int): Long = (start + index) * 1_000_000L / FPS
    fun sourceUs(index: Int, durationUs: Long): Long = if (still) 0L else index * 1_000_000L / FPS % durationUs
}

/** 禁止权限失效的成片继续在本窗口使用。 */
internal class MovieAccessDenied : IOException()

/** 文件直到合成后复核通过才移交界面。取消、编码、空间不足和失权走相同清理路径。 */
internal suspend fun produceMovie(target: File, write: suspend (File) -> Unit,
    verify: suspend () -> Unit, publish: (File) -> Unit): Unit {
    var handedOff = false
    try {
        write(target)
        currentCoroutineContext().ensureActive()
        verify()
        currentCoroutineContext().ensureActive()
        publish(target)
        handedOff = true
    } finally { if (!handedOff) target.delete() }
}
