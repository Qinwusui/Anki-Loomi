package com.anki.loomi.sync

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.anki.loomi.database.ArchiveDao
import com.anki.loomi.database.Snapshot
import com.anki.loomi.model.MediaTransfer
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Base64
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private const val GIF_CHUNK = 192 * 1024
private const val GIF_LIMIT = 5_000_000
private const val THUMB_LIMIT = 524_288

/** 沿用既有 gif: 存储键识别加密成品（动图和白板），不因普通图片的 MIME 相同而改变附件流程。 */
internal val MediaTransfer.generatedImage: Boolean
    get() = parts.singleOrNull()?.pick?.uri == "gif:$id"

/** 和加密任务索引同一事务提交。字节不进入任务序列化结果、日志或磁盘暂存目录。 */
internal sealed interface GifChange {
    val id: String

    class Save(override val id: String, val bytes: ByteArray) : GifChange
    class Remove(override val id: String) : GifChange
}

/** 白板 PNG 限制在聊天原图上限内，持久化前另行实际解码。 */
internal fun isBoardPng(bytes: ByteArray): Boolean = bytes.size in 33..GIF_LIMIT &&
    bytes.copyOfRange(0, 8).contentEquals(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10))

/** 只在内存中生成聊天 JPEG 缩略图，白板先按四分之一采样。 */
internal fun gifThumbnail(bytes: ByteArray): ByteArray {
    val board = isBoardPng(bytes)
    require(board || bytes.size in 14..GIF_LIMIT && bytes.decodeToString(0, 6) == "GIF89a" && bytes.last() == 59.toByte())
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (board) require(bounds.outWidth == 1280 && bounds.outHeight == 1280 && bounds.outMimeType == "image/png")
    else require(bounds.outWidth in 1..320 && bounds.outHeight in 1..320)
    val frame = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply {
        inSampleSize = if (board) 4 else 1
    }))
    try {
        val thumb = ByteArrayOutputStream().use {
            require(frame.compress(Bitmap.CompressFormat.JPEG, 80, it) && it.size() in 1..THUMB_LIMIT)
            it.toByteArray()
        }
        return thumb
    } finally { frame.recycle() }
}

/** SQLCipher 负责加密。每个 Snapshot 对应一个独立分块，避免占满 CursorWindow。 */
internal suspend fun ArchiveDao.changeGif(owner: String, change: GifChange, thumbnail: ByteArray?): Unit {
    val id = change.id
    deleteGif(owner, id)
    when (change) {
        is GifChange.Remove -> Unit
        is GifChange.Save -> {
            val prefix = "chat-gif/$id/"
            val encoder = Base64.getEncoder()
            put(Snapshot(owner, prefix + "thumbnail", encoder.encodeToString(requireNotNull(thumbnail))))
            for (offset in change.bytes.indices step GIF_CHUNK) {
                currentCoroutineContext().ensureActive()
                val chunk = change.bytes.copyOfRange(offset, minOf(offset + GIF_CHUNK, change.bytes.size))
                val index = offset / GIF_CHUNK
                put(Snapshot(owner, prefix + index, "$index:" + encoder.encodeToString(chunk)))
            }
        }
    }
}

/** 按选择时的实际字节数逐块校验位置和长度。任何损坏均阻止网络请求。 */
internal suspend fun ArchiveDao.readGif(owner: String, id: String, size: Long): ByteArray {
    require(size in 14..GIF_LIMIT.toLong())
    val output = ByteArray(size.toInt())
    val decoder = Base64.getDecoder()
    for (offset in output.indices step GIF_CHUNK) {
        currentCoroutineContext().ensureActive()
        val index = offset / GIF_CHUNK
        val row = read(owner, "chat-gif/$id/$index") ?: throw IOException()
        require(row.startsWith("$index:") && row.length <= 4 + GIF_CHUNK * 4 / 3)
        val chunk = decoder.decode(row.substringAfter(':'))
        require(chunk.size == minOf(GIF_CHUNK, output.size - offset))
        chunk.copyInto(output, offset)
    }
    return output
}

/** 预览只读一份 JPEG，不拼接原件。 */
internal suspend fun ArchiveDao.gifThumb(owner: String, id: String): ByteArray {
    val row = read(owner, "chat-gif/$id/thumbnail") ?: throw IOException()
    require(row.length <= (THUMB_LIMIT + 2) / 3 * 4)
    return Base64.getDecoder().decode(row).also { require(it.size in 1..THUMB_LIMIT) }
}

/** 气泡使用当前配对已登记的独立任务，校验通过才发布结果。 */
suspend fun Sync.pendingGifThumb(job: MediaTransfer): ByteArray? {
    if (!job.generatedImage || member.value.key != job.owner || !member.value.writable) return null
    val bytes = previewOrNull { archive().gifThumb(job.owner, job.id) } ?: return null
    return bytes.takeIf { member.value.key == job.owner && member.value.writable }
}
