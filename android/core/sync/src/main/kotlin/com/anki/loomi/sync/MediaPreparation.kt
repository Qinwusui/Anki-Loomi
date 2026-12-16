package com.anki.loomi.sync

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.provider.OpenableColumns
import android.util.Size
import android.webkit.MimeTypeMap
import com.anki.loomi.model.MediaPick
import com.anki.loomi.model.PreparedMedia
import com.anki.loomi.model.safeAttachmentName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** 仅包含可向用户展示的固定提示，不带提供方异常、文件路径或内容。 */
class MediaPreparationException internal constructor(message: String) : IOException(message)

internal const val MAX_ATTACHMENT_BYTES = 64L * 1024 * 1024
internal const val PREVIEW_EDGE = 384
private const val UNKNOWN_TYPE = "application/octet-stream"
private val safeMime = Regex("""[a-z0-9][a-z0-9.+_-]*/[a-z0-9][a-z0-9.+_-]*""")

/** 和服务端元数据约束一致，提供方缺少有效类型时才采用扩展名推断。 */
internal fun attachmentMime(declared: String?, byExtension: String?): String {
    for (value in listOfNotNull(declared, byExtension)) {
        val type = value.substringBefore(';').trim().lowercase()
        if (type == UNKNOWN_TYPE || type.length > 127 || !safeMime.matches(type)) continue
        return when (type) {
            "image/jpg", "image/pjpeg" -> "image/jpeg"
            "image/x-png" -> "image/png"
            "video/x-m4v" -> "video/mp4"
            else -> type
        }
    }
    return UNKNOWN_TYPE
}
/** 仅对服务端和客户端都支持的媒体启用专用查看器，录音以外的音频按文件处理。 */
internal fun attachmentKind(mime: String): String = when (mime) {
    "image/jpeg", "image/png", "image/gif", "image/webp", "image/bmp",
    "image/heic", "image/heif", "image/avif", "image/apng",
    "image/heif-sequence", "image/heic-sequence", "image/avif-sequence" -> "image"
    "video/mp4", "video/quicktime", "video/webm", "video/x-matroska",
    "video/3gpp", "video/3gpp2", "video/x-msvideo", "video/avi" -> "video"
    else -> "file"
}

/** 在调用方 IO 调度器读取系统选择器的可选字段，未知大小在复制时按实际字节校验。 */
fun inspectMedia(context: Context, uri: Uri, forcedKind: String? = null): MediaPick {
    val resolver = context.contentResolver
    var name = ""
    var size = -1L
    previewOrNull {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
            if (it.moveToFirst()) {
                val title = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val bytes = it.getColumnIndex(OpenableColumns.SIZE)
                if (title >= 0) name = it.getString(title).orEmpty()
                if (bytes >= 0 && !it.isNull(bytes)) size = it.getLong(bytes).coerceAtLeast(-1)
            }
        }
    }
    val display = safeAttachmentName(name)
    val type = previewOrNull { resolver.getType(uri) }
    val extension = display.substringAfterLast('.', "").lowercase()
    val mime = attachmentMime(type, MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension))
    return MediaPick(uri.toString(), display, mime, forcedKind ?: attachmentKind(mime), size)
}

/** 可选元数据或解码器不受支持时允许降级，协程取消始终传给上层。 */
internal inline fun <T> previewOrNull(action: () -> T): T? = try {
    action()
} catch (cancel: CancellationException) {
    throw cancel
} catch (_: IOException) {
    null
} catch (_: RuntimeException) {
    null
}

/** 在调用方 IO 线程请求系统缩略图；返回的位图由调用者管理。 */
suspend fun loadPickerThumbnail(context: Context, uri: Uri): Bitmap? {
    if (Build.VERSION.SDK_INT < 29 || uri.scheme != "content") return null
    return suspendCancellableCoroutine { pending ->
        val signal = CancellationSignal()
        pending.invokeOnCancellation { signal.cancel() }
        val bitmap = previewOrNull {
            context.contentResolver.loadThumbnail(uri, Size(PREVIEW_EDGE, PREVIEW_EDGE), signal)
        }
        pending.resume(bitmap) { _, unused, _ -> unused?.recycle() }
    }
}

/** 由上传队列在注入的 IO 调度器运行。每个分片独占 [dir]，先生成预览再返回上传描述。 */
suspend fun prepareMedia(context: Context, pick: MediaPick, dir: File): PreparedMedia {
    val uri = Uri.parse(pick.uri)
    if (!dir.isDirectory && !dir.mkdirs()) throw IOException()
    val source = File(dir, "source.bin")
    if (!source.exists()) stageSource(context, uri, source)
    currentCoroutineContext().ensureActive()
    val thumb = File(dir, "thumb.jpg")
    thumb.delete()
    val input = pick.copy(name = safeAttachmentName(pick.name))
    val result = when (input.kind) {
        "image" -> prepareImage(input, source, thumb)
        "video", "file" -> prepareDocument(context, uri, input, source, thumb)
        else -> throw MediaPreparationException("不支持的附件类型")
    }
    currentCoroutineContext().ensureActive()
    if (input.kind != "file" && !thumb.exists()) writeThumbnail(loadPickerThumbnail(context, uri), thumb)
    return result.copy(thumbPath = if (thumb.exists()) thumb.absolutePath else "")
}

/** 在调用方 IO 调度器把系统选择或本地草稿复制到独立的私有 [target]，原子改名前始终视为未完成。 */
suspend fun stageSource(context: Context, uri: Uri, target: File): Unit =
    suspendCancellableCoroutine { pending ->
        val signal = CancellationSignal()
        val stream = AtomicReference<InputStream>()
        pending.invokeOnCancellation {
            signal.cancel()
            previewOrNull { stream.get()?.close() }
        }
        val partial = File(target.parentFile, target.name + ".part")
        try {
            val input = when (uri.scheme) {
                "content" -> context.contentResolver.openAssetFileDescriptor(uri, "r", signal)?.let { fd ->
                    try {
                        fd.createInputStream()
                    } catch (failure: Exception) {
                        fd.close()
                        throw failure
                    }
                }
                "file" -> {
                    val root = File(context.filesDir, "chat-drafts").canonicalFile
                    val file = File(uri.path.orEmpty()).canonicalFile
                    val legacy = file.parentFile == context.cacheDir.canonicalFile &&
                        (file.name.startsWith("upload") && file.extension == "bin" ||
                            file.name.startsWith("chat_opt") && file.extension == "jpg")
                    if ((file.toPath().startsWith(root.toPath()) || legacy) && file.isFile) file.inputStream() else null
                }
                else -> null
            } ?: throw MediaPreparationException("无法读取附件，请重新选择")
            input.use {
                stream.set(it)
                partial.outputStream().use { output ->
                    copyAttachment(it, output) { pending.context.ensureActive() }
                }
            }
            pending.context.ensureActive()
            if (!partial.renameTo(target)) throw IOException()
            pending.resume(Unit)
        } catch (failure: Exception) {
            pending.resumeWithException(failure)
        } finally {
            partial.delete()
        }
    }

/** 不信任提供方报出的大小，分段复制并在写入超限字节前中止。 */
internal fun copyAttachment(input: InputStream, output: OutputStream, checkActive: () -> Unit): Unit {
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    while (true) {
        checkActive()
        val read = input.read(buffer)
        if (read < 0) break
        if (read == 0) throw IOException()
        total += read
        if (total > MAX_ATTACHMENT_BYTES) throw MediaPreparationException("单个附件不能超过 64 MiB")
        output.write(buffer, 0, read)
    }
    if (total == 0L) throw MediaPreparationException("不能发送空文件")
}
