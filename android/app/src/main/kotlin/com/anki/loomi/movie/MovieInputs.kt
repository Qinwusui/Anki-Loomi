package com.anki.loomi.movie

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import androidx.compose.runtime.Immutable
import androidx.core.net.toUri
import com.anki.loomi.model.Membership
import com.anki.loomi.network.Api
import com.anki.loomi.sync.Sync
import com.anki.loomi.sync.decodeGifPhoto
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine

/** 列表只保留日期和来源，不保留消息原文。 */
@Immutable
internal data class MoviePage(val items: List<Pair<String, MovieSource.Shared>>, val older: Long? = null,
    val newer: Long? = null)

/** 每次实际打开系统文件都联动取消。拒绝本应用分享 URI，避免把临时分享副本重新当作本机来源。 */
internal suspend fun <T> Context.movieFile(uri: Uri, mode: String, action: (FileDescriptor) -> T): T =
    suspendCancellableCoroutine { pending ->
        val signal = CancellationSignal()
        val active = AtomicReference<ParcelFileDescriptor>()
        pending.invokeOnCancellation {
            signal.cancel()
            try { active.get()?.close() } catch (_: IOException) { /* 已关闭。 */ }
        }
        try {
            require(uri.scheme == "content" && !uri.authority.isNullOrBlank() &&
                uri.authority?.substringAfterLast('@') != "${packageName}.fileprovider")
            val descriptor = contentResolver.openFileDescriptor(uri, mode, signal) ?: throw IOException()
            val result = descriptor.use {
                active.set(it)
                pending.context.ensureActive()
                if (mode == "r") require(it.statSize in 1..536_870_912L)
                try { action(it.fileDescriptor) } finally { active.set(null) }
            }
            pending.context.ensureActive()
            pending.resume(result)
        } catch (e: Exception) { pending.resumeWithException(e) }
    }

/** 仅由窗口作用域在注入的 IO 调度器上调用。每个实例绑定登录和配对。 */
internal class MovieInputs(
    private val context: Context, private val api: Api, private val sync: Sync,
    private val owner: Membership, private val session: String,
) {
    private val pair = owner.pair.id

    /** 系统选择器只接受照片和视频，不申请长期权限。 */
    fun phone(uri: Uri): MovieSource.Phone {
        val type = context.contentResolver.getType(uri).orEmpty()
        require(type.startsWith("image/") || type.startsWith("video/"))
        return MovieSource.Phone(uri.toString(), type.startsWith("video/"))
    }

    /** 重新打开短期授权，拒绝管道及大小未知的输入。 */
    suspend fun <T> local(uri: String, block: (FileDescriptor) -> T): T =
        context.movieFile(uri.toUri(), "r", block)

    private suspend fun checkOwner() {
        val login = api.sessions.first()
        val member = sync.member.value
        if (session.isEmpty() || login?.sessionId != session || login.user.id != owner.uid ||
            member.key != owner.key || !member.writable || !owner.writable || pair.isBlank()) throw MovieAccessDenied()
        currentCoroutineContext().ensureActive()
    }

    /** 手机素材不联网；共享素材连同可写配对状态必须在线复核。 */
    suspend fun verify(draft: MovieDraft): Unit {
        checkOwner()
        draft.music?.let { local(it) {} }
        for (clip in draft.clips) (clip.source as? MovieSource.Phone)?.let { local(it.uri) {} }
        if (draft.shared.isNotEmpty()) {
            // 文件可下载与原出处有效须同时成立，二者均不复用上次的结果。
            for (id in draft.shared.map { it.media }.distinct()) {
                if (!api.sign(id, session).url.startsWith("/api/v1/media/download/$id?")) throw MovieAccessDenied()
            }
            draft.checkShared(pair, { api.scheduledHistory(session, it) }) { api.albumPhotos(it, session) }
            val live = api.activeCouple(session)
            if (live.status != "active" || live.id != pair) throw MovieAccessDenied()
        }
        checkOwner()
    }

    /** 本机游标只作分页起点，所有候选均来自服务端本次响应。 */
    suspend fun chat(after: Long?): MoviePage {
        checkOwner()
        val start = after ?: ((sync.timeline().last(owner.key) ?: 0L) - 100L).coerceAtLeast(0)
        val rows = api.scheduledHistory(session, start)
        val page = rows.asReversed().flatMap { message ->
            message.movieSources(pair).map { date(message.createdAt) to it }
        }
        checkOwner()
        return MoviePage(page, if (start > 0) (start - 100L).coerceAtLeast(0) else null,
            rows.lastOrNull()?.seq?.takeIf { rows.size == 100 && it > start })
    }

    /** 相册不预下载原图。 */
    suspend fun albums(): List<Pair<String, String>> {
        checkOwner()
        val rows = api.travelAlbums(session).filter { it.coupleId == pair }.map { it.id to it.name }
        checkOwner()
        return rows
    }

    /** 按照片行号浏览，点击才下载。 */
    suspend fun photos(album: String): MoviePage {
        checkOwner()
        require(album.matches(Regex("[A-Za-z0-9_-]{1,128}")))
        val rows = api.albumPhotos(album, session).filter { it.albumId == album }.mapNotNull { photo ->
            photo.movieSource(pair)?.let { date(photo.createdAt) to it }
        }
        checkOwner()
        return MoviePage(rows)
    }

    private fun date(time: Long): String = Instant.ofEpochSecond(time).atZone(ZoneId.systemDefault()).toLocalDate().toString()

    /** 每段单独持有原件。共享文件在写入首字节前就移除路径，只保留本次读取用的描述符。 */
    private suspend fun read(source: MovieSource, action: (FileDescriptor) -> Unit): Unit = when (source) {
        is MovieSource.Phone -> local(source.uri, action)
        is MovieSource.Shared -> {
            val one = MovieDraft().add(listOf(source))
            checkOwner()
            one.checkShared(pair, { api.scheduledHistory(session, it) }) { api.albumPhotos(it, session) }
            val path = File.createTempFile("movie", ".part", context.cacheDir)
            try {
                RandomAccessFile(path, "rw").use { file ->
                    check(path.delete())
                    api.streamAttachment(source.media, session, { object : OutputStream() {
                        override fun write(b: Int): Unit = file.write(b)
                        override fun write(b: ByteArray, off: Int, len: Int): Unit = file.write(b, off, len)
                    } })
                    checkOwner()
                    file.seek(0)
                    action(file.fd)
                }
            } finally { path.delete() }
        }
    }

    /** 照片和封面仅解码一次，后续空帧要求编码器复用上次已转换的平面。 */
    suspend fun withFrames(span: MovieSpan, accept: (Int, Bitmap?) -> Unit): Unit {
        val job = currentCoroutineContext()
        val source = span.clip.source
        read(source) { fd ->
            if (source.video) {
                val reader = MediaMetadataRetriever()
                try {
                    reader.setDataSource(fd)
                    val duration = reader.metadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    val width = reader.metadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                    val height = reader.metadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                    val max = if (Build.VERSION.SDK_INT >= 27) 4096L * 2160 else 1920L * 1080
                    require(width in 1..4096 && height in 1..4096 && width * height <= max && duration in 1..86_400_000L)
                    repeat(span.frames) { index ->
                        job.ensureActive()
                        if (span.still && index > 0) accept(index, null) else {
                            val time = span.sourceUs(index, duration * 1000L)
                            // 平台按旋转元数据返回已定向帧，缩放约束为正方形以兼容旋转后的横竖互换。
                            val bitmap = if (Build.VERSION.SDK_INT >= 27)
                                reader.getScaledFrameAtTime(time, MediaMetadataRetriever.OPTION_CLOSEST, 1024, 1024)
                            else reader.getFrameAtTime(time, MediaMetadataRetriever.OPTION_CLOSEST)
                            if (bitmap == null) throw IOException()
                            try { accept(index, bitmap) } finally { bitmap.recycle() }
                        }
                    }
                } finally { reader.release() }
            } else {
                val photo = decodeGifPhoto(fd)
                try { accept(0, photo) } finally { photo.recycle() }
                for (index in 1 until span.frames) {
                    job.ensureActive()
                    accept(index, null)
                }
            }
        }
    }

    private fun MediaMetadataRetriever.metadata(key: Int): Long =
        requireNotNull(extractMetadata(key)?.toLongOrNull())
}
