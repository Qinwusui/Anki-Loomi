package com.anki.loomi.chat

import android.content.ClipData
import android.content.Context
import android.content.Intent as AndroidIntent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import com.anki.loomi.sync.chatExportDirectory
import com.anki.loomi.model.LoomiLogger
import com.anki.loomi.model.safeAttachmentName
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import org.koin.compose.koinInject

/** 点击下载完成后的临时交接，仅传应用私有文件，不持久化系统授权。 */
@Immutable
data class OpenedMedia(val file: File, val kind: String, val name: String, val mime: String)

/** 只把常用的被动文档和音频交给外部查看器，其他类型仍可收发与保存。 */
private val viewTypes = mapOf(
    "pdf" to "application/pdf", "txt" to "text/plain", "csv" to "text/csv",
    "md" to "text/markdown", "rtf" to "application/rtf", "epub" to "application/epub+zip",
    "doc" to "application/msword", "xls" to "application/vnd.ms-excel", "ppt" to "application/vnd.ms-powerpoint",
    "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
    "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    "odt" to "application/vnd.oasis.opendocument.text", "ods" to "application/vnd.oasis.opendocument.spreadsheet",
    "odp" to "application/vnd.oasis.opendocument.presentation", "zip" to "application/zip",
    "7z" to "application/x-7z-compressed", "rar" to "application/vnd.rar", "gz" to "application/gzip",
    "tar" to "application/x-tar", "json" to "application/json",
)
private val audioExtensions = setOf("mp3", "aac", "m4a", "flac", "ogg", "wav", "amr", "opus", "wma", "mid", "aiff")

/** 活动内容与类型不明的二进制只允许另存。普通文件仅通过系统只读授权交给所选应用。 */
internal fun saveOnly(name: String, mime: String): Boolean {
    val type = mime.lowercase().substringBefore(';').trim()
    val extension = name.substringAfterLast('.', "").lowercase()
    if (extension in audioExtensions && (type.startsWith("audio/") || type == "application/ogg")) return false
    if (extension == "rar" && type == "application/x-rar-compressed") return false
    if (extension in setOf("md", "csv") && type == "text/plain") return false
    return viewTypes[extension] != type
}

/** 只把选中的一份副本放进 FileProvider 目录，避免暴露聊天缓存和其他消息。 */
private suspend fun exportAttachment(context: Context, request: OpenedMedia, name: String): Uri {
    val base = context.chatExportDirectory(request.file)
    val dir = File(base, UUID.randomUUID().toString())
    check(dir.mkdirs())
    val destination = File(dir, name)
    try {
        request.file.inputStream().use { input -> destination.outputStream().use { output ->
            val buffer = ByteArray(65536)
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = input.read(buffer)
                if (n < 0) break
                output.write(buffer, 0, n)
            }
        } }
        return FileProvider.getUriForFile(context, context.packageName + ".fileprovider", destination)
    } catch (e: Exception) {
        destination.delete()
        dir.delete()
        throw e
    }
}

/** 普通附件下载后立即发起系统打开操作。无可用应用或遇到可执行文件时走系统另存为。 */
@Composable
internal fun OpenAttachment(request: OpenedMedia, onConsumed: () -> Unit): Unit = key(request) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val io = koinInject<CoroutineDispatcher>()
    val done by rememberUpdatedState(onConsumed)
    val name = remember(request.name) { safeAttachmentName(request.name) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri == null) done() else scope.launch {
            val result = try {
                withContext(io) {
                    require(uri.scheme == "content" && uri.authority != context.packageName + ".fileprovider")
                    checkNotNull(context.contentResolver.openOutputStream(uri, "w")).use { output ->
                        request.file.inputStream().use { it.copyTo(output) }
                    }
                }
                "文件已保存"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LoomiLogger.warn(e)
                "保存失败，请重试"
            }
            Toast.makeText(context, result, Toast.LENGTH_SHORT).show()
            done()
        }
    }
    var launched by remember { mutableStateOf(false) }
    LaunchedEffect(request) {
        if (launched) return@LaunchedEffect
        launched = true
        try {
            if (saveOnly(name, request.mime)) {
                save.launch(name)
                return@LaunchedEffect
            }
            val uri = withContext(io) { exportAttachment(context, request, name) }
            val intent = AndroidIntent(AndroidIntent.ACTION_VIEW).apply {
                setDataAndType(uri, request.mime)
                addFlags(AndroidIntent.FLAG_GRANT_READ_URI_PERMISSION)
                clipData = ClipData.newRawUri("attachment", uri)
            }
            if (context.packageManager.queryIntentActivities(intent, 0).isEmpty()) {
                save.launch(name)
                return@LaunchedEffect
            }
            context.startActivity(AndroidIntent.createChooser(intent, "选择打开方式"))
            done()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LoomiLogger.warn(e)
            Toast.makeText(context, "暂时无法打开文件，请稍后重试", Toast.LENGTH_SHORT).show()
            done()
        }
    }
}
