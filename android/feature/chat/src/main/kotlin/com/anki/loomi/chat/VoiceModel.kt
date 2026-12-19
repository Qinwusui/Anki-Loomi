package com.anki.loomi.chat

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request

/** 官方固定版本。目录摘要按相对路径排序，逐个拼接“路径:字节数\n”和文件内容计算。 */
internal data class ModelPackage(
    val name: String, val bytes: Long, val archiveHash: String, val expanded: Long, val treeHash: String,
)

private val chinese = ModelPackage(
    "vosk-model-small-cn-0.22", 43_898_754L,
    "3af8b0e7e0f835ae9d414ce5df580237a3cfb08d586c9fbbb0f7ff29ad5b14ba",
    68_292_271L, "baa538ffefaf9af257612dfd41ba84e45b67b930549100183f8ba51f15877203",
)

/** 离线也能验证已安装模型。全进程串行安装，换页和连续点击复用同一个模型。 */
internal class VoiceModel(
    private val root: File,
    private val pkg: ModelPackage = chinese,
    private val download: suspend (File, Long) -> Unit = ::downloadChinese,
) {
    val directory = root.resolve(pkg.name)

    /** 必须明确同意才取包，校验完成后才原子发布，任何中断均不留半成品。 */
    suspend fun prepare(consent: Boolean): Boolean = installing.withLock {
        val staging = root.resolve("installing")
        // 上次进程意外退出时，锁释放后由下一次操作清理。
        if (staging.exists()) check(staging.deleteRecursively())
        if (verified(directory)) return true
        if (!consent) return false
        if (directory.exists()) check(directory.deleteRecursively())
        check(staging.mkdirs())
        try {
            val archive = staging.resolve("model.zip")
            download(archive, pkg.bytes)
            check(archive.length() == pkg.bytes)
            val digest = MessageDigest.getInstance("SHA-256")
            archive.inputStream().use { input -> copyBounded(input, pkg.bytes, digest::update) }
            check(digest.digest().toHexString() == pkg.archiveHash)
            val unpacked = staging.resolve("unpacked")
            extract(archive, unpacked)
            check(verified(unpacked))
            currentCoroutineContext().ensureActive()
            Files.move(unpacked.toPath(), directory.toPath(), StandardCopyOption.ATOMIC_MOVE)
            true
        } finally {
            staging.deleteRecursively()
        }
    }

    /** 每项都必须落在本次新建目录，拒绝重复文件和超量解压。 */
    private suspend fun extract(archive: File, dest: File): Unit {
        val prefix = pkg.name + "/"
        var left = pkg.expanded
        ZipInputStream(archive.inputStream().buffered()).use { input ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val entry = input.nextEntry ?: break
                require(entry.name.startsWith(prefix))
                if (entry.isDirectory) continue
                val path = entry.name.removePrefix(prefix)
                require(path.split('/').none { it.isEmpty() || it == "." || it == ".." || '\\' in it })
                val file = dest.resolve(path)
                require(file.canonicalPath.startsWith(dest.canonicalPath + File.separator))
                file.parentFile!!.mkdirs()
                check(file.createNewFile())
                file.outputStream().use { left -= copyBounded(input, left, it::write) }
            }
        }
        check(left == 0L)
    }

    /** 防止损坏或被截断的旧文件送进原生识别器。 */
    private suspend fun verified(dir: File): Boolean {
        if (!dir.isDirectory || Files.isSymbolicLink(dir.toPath())) return false
        val digest = MessageDigest.getInstance("SHA-256")
        var left = pkg.expanded
        val files = dir.walkTopDown().onEnter { !Files.isSymbolicLink(it.toPath()) }
            .filter { it.isFile }.sortedBy { it.relativeTo(dir).invariantSeparatorsPath }
        for (file in files) {
            if (Files.isSymbolicLink(file.toPath()) || file.length() > left) return false
            val path = file.relativeTo(dir).invariantSeparatorsPath
            digest.update("$path:${file.length()}\n".encodeToByteArray())
            file.inputStream().use { left -= copyBounded(it, left, digest::update) }
        }
        return left == 0L && digest.digest().toHexString() == pkg.treeHash
    }

    private companion object {
        val installing = Mutex()
    }
}

/** 分块读写，校验和解压阶段同样响应取消。 */
private suspend fun copyBounded(input: InputStream, limit: Long, write: (ByteArray, Int, Int) -> Unit): Long {
    val context = currentCoroutineContext()
    val buffer = ByteArray(64 * 1024)
    var size = 0L
    while (true) {
        context.ensureActive()
        val count = input.read(buffer)
        if (count < 0) return size
        size += count
        check(size <= limit)
        write(buffer, 0, count)
    }
}

/** 独立 HTTPS 请求不共享应用会话、令牌或聊天信息，禁止重定向。 */
private val publicModels by lazy {
    OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.MINUTES).followRedirects(false).build()
}

/** 在调用方 IO 调度器同步写入，取消时直接终止底层请求，关闭响应后才清理目录。 */
private suspend fun downloadChinese(file: File, limit: Long): Unit = suspendCancellableCoroutine { continuation ->
    val request = Request.Builder().url("https://alphacephei.com/vosk/models/${chinese.name}.zip").build()
    val call = publicModels.newCall(request)
    continuation.invokeOnCancellation { call.cancel() }
    try {
        call.execute().use { response ->
            val body = response.body
            check(response.code == 200 && (body.contentLength() == -1L || body.contentLength() == limit))
            file.outputStream().use { out ->
                val input = body.byteStream()
                val buffer = ByteArray(64 * 1024)
                var size = 0L
                while (continuation.isActive) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    size += count
                    check(size <= limit)
                    out.write(buffer, 0, count)
                }
            }
        }
        continuation.resume(Unit)
    } catch (e: IOException) {
        continuation.resumeWithException(e)
    }
}
