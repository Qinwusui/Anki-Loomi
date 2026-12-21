package com.anki.loomi.movie

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.os.StatFs
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.content.FileProvider
import com.anki.loomi.model.Membership
import com.anki.loomi.sync.chatExportDirectory
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.UUID
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** 文件分区沿用登出、归档和解绑清理路径。进程标记只用于跳过本次启动的新作品。 */
private val generation = "annual-" + UUID.randomUUID().toString()

/** 启动时清除进程被杀遗留的未交接成片。 */
internal fun Context.clearOldMovies(scope: CoroutineScope): Unit {
    val root = File(cacheDir, "session-media")
    root.walkTopDown().maxDepth(3).filter {
        it.name.startsWith("annual-") && !it.name.startsWith(generation) && it.extension == "mp4"
    }.forEach { it.delete() }
    val now = System.currentTimeMillis()
    val sharePartition = chatExportDirectory(File(root, "x/x/annual.bin")).name
    File(cacheDir, "chat-exports").walkTopDown().maxDepth(4).filter {
        it.parentFile?.name == sharePartition && !it.name.startsWith(generation)
    }.forEach {
        if (it.extension == "mp4") it.resumeMovieExpiry(scope, now)
        if (it.extension == "selected" && !File(it.parentFile, it.nameWithoutExtension).exists()) it.delete()
    }
}

/** 预览在分享供应商目录之外，只有本人点分享才创建临时只读副本。 */
internal class MovieFiles(private val app: Context, owner: Membership) {
    private val folder = File(app.cacheDir, "session-media/" + owner.key)
    private val exports = app.chatExportDirectory(File(folder, "annual.bin"))

    /** 只分配路径；打开文件前再检查空间。 */
    fun target(): File = File(folder, generation + "-" + UUID.randomUUID() + ".mp4")

    /** 给编码器、单个共享原件和封装预留空间，运行中实际写入错误仍会中止。 */
    fun prepare(seconds: Int): Unit {
        require(folder.isDirectory || folder.mkdirs())
        if (StatFs(folder.path).availableBytes < seconds * 450_000L + 8_000_000L) throw IOException()
    }

    /** 写入系统刚创建的文件。原件失效或用户取消时尽量撤掉未完成的文档。 */
    suspend fun export(source: File, uri: Uri, verify: suspend () -> Unit): Unit {
        val job = currentCoroutineContext()
        var completed = false
        var created = false
        try {
            require(uri.scheme == "content" && uri.authority?.substringAfterLast('@') != app.packageName + ".fileprovider")
            created = true
            verify()
            app.movieFile(uri, "wt") { fd ->
                FileOutputStream(fd).use { copyMovie(source, it, job) }
            }
            verify()
            job.ensureActive()
            completed = true
        } finally {
            if (created && !completed) {
                try {
                    if (DocumentsContract.isDocumentUri(app, uri)) DocumentsContract.deleteDocument(app.contentResolver, uri)
                    else app.contentResolver.delete(uri, null, null)
                } catch (_: IOException) { /* 文件提供方不再可用。 */ }
                catch (_: SecurityException) { /* 部分文档提供方禁止删除。 */ }
                catch (_: UnsupportedOperationException) { /* 文档提供方不支持删除。 */ }
                catch (_: IllegalArgumentException) { /* 已被移除。 */ }
            }
        }
    }

    /** 独立路径防止旧 URI 获得下一份成片。 */
    fun shareTarget(): File = File(exports, generation + "-" + UUID.randomUUID() + ".mp4")

    /** 复制阶段不授予外部权限，只有再次复核成功后才打开选择器。 */
    suspend fun copyForShare(source: File, target: File): Unit {
        val job = currentCoroutineContext()
        check(exports.isDirectory || exports.mkdirs())
        target.outputStream().use { copyMovie(source, it, job) }
    }

    /** 交接监听器的有效期与一次分享绑定。 */
    fun handoff(target: File, process: CoroutineScope, io: CoroutineDispatcher): MovieShare =
        MovieShare(app, target, process, io)

    /** 仅分享单份视频，不附带源文件、字幕原稿、账号、地点或会话标识。 */
    fun chooser(target: File, onChosen: IntentSender): Intent {
        val uri = FileProvider.getUriForFile(app, app.packageName + ".fileprovider", target)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri("video", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(intent, "选择年度视频的接收方", onChosen)
    }
}

/** 每块联动取消，拒绝空文件和复制中被删除或截断的预览。 */
internal fun copyMovie(source: File, output: OutputStream, job: CoroutineContext): Unit {
    val expected = source.length()
    require(expected > 0)
    source.inputStream().use { input ->
        val buffer = ByteArray(65_536)
        var total = 0L
        while (true) {
            job.ensureActive()
            val n = input.read(buffer)
            if (n < 0) break
            output.write(buffer, 0, n)
            total += n
        }
        output.flush()
        check(total == expected && source.length() == expected)
    }
}
