package com.anki.loomi.chat

import com.anki.loomi.sync.ImageText
import com.anki.loomi.model.MediaUse
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * 首次读取可复用已有预览缓存。本人要求重取时绕过旧文件，不能影响预览下载。
 * 新原件写入前先移除目录项，保留进程私有句柄。移除失败就中止，不能回退到明文文件。
 * 下载、EXIF、尺寸探测、采样解码串行借用同一个句柄，由最外层统一关闭，进程终止也会回收。
 */
internal suspend fun readImageSource(
    cache: File,
    id: String,
    retry: Boolean,
    fetch: suspend (() -> OutputStream) -> Unit,
    read: suspend (() -> InputStream) -> ImageText,
): ImageText = readPrivateAttachment(cache, id, retry, fetch) { handle ->
    read {
        handle.seek(0)
        object : InputStream() {
            override fun read(): Int = handle.read()
            override fun read(bytes: ByteArray, offset: Int, count: Int): Int = handle.read(bytes, offset, count)
            override fun available(): Int = (handle.length() - handle.filePointer).toInt()
            override fun skip(count: Long): Long = handle.skipBytes(count.coerceIn(0L, available().toLong()).toInt()).toLong()
        }
    }
}

/** 图片流与音频解码器共用匿名下载。句柄仅在 [read] 期间有效，不得交给异步任务保留。 */
internal suspend fun <T> readPrivateAttachment(
    cache: File,
    id: String,
    retry: Boolean,
    fetch: suspend (() -> OutputStream) -> Unit,
    read: suspend (RandomAccessFile) -> T,
): T {
    require(attachmentId.matches(id))
    if (!retry) cachedAttachment(cache, id, null)?.let { file ->
        return MediaUse.pin(file).use {
            RandomAccessFile(file, "r").use { handle ->
                check(handle.length() in 1L..67_108_864L)
                read(handle)
            }
        }
    }
    cache.mkdirs()
    val empty = File.createTempFile("image-text-", ".part", cache)
    try {
        RandomAccessFile(empty, "rw").use { handle ->
            check(empty.delete())
            fetch {
                object : OutputStream() {
                    override fun write(value: Int): Unit = handle.write(value)
                    override fun write(bytes: ByteArray, offset: Int, count: Int): Unit = handle.write(bytes, offset, count)
                }
            }
            currentCoroutineContext().ensureActive()
            check(handle.length() in 1L..67_108_864L)
            handle.seek(0)
            return read(handle)
        }
    } finally {
        // 仅在打开或首次移除目录项失败时可能还有空文件。
        if (empty.exists()) empty.delete()
    }
}
