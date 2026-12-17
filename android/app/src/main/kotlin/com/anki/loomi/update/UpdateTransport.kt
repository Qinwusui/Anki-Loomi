package com.anki.loomi.update

import com.anki.loomi.network.BASE
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** 仅含独立安装标识、发布版本和固定结果码，不携带会话、用户内容或异常文本。 */
@Serializable
internal data class UpdateEvent(
    val channel: String,
    val installId: String,
    val version: Long,
    val patchVersion: Long,
    val event: String,
    val reason: String,
    val targetVersion: Long,
    val targetPatch: Long,
)

/** 空间预检失败，交给用户释放空间后再手动重试。 */
internal class StorageFull : IOException()

/** 配置入口不可用，已有强制更新仍须按签名记录执行。 */
internal class UpdateUnavailable : IOException()

/** 私有更新通道，不复用业务认证拦截器，不允许任何跳转。调用者注入 IO 调度器。 */
internal class UpdateTransport(client: OkHttpClient = OkHttpClient()) {
    private val origin = BASE.toHttpUrl().also { require(it.isHttps) }
    private val http = client.newBuilder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS).build()

    /** 同步读写全部发生在 IO 协程内，取消直接中断 socket，返回前确定性关闭响应。 */
    private suspend fun <T> execute(request: Request, stream: Boolean = false, read: (Response) -> T): T =
        suspendCancellableCoroutine { continuation ->
            val call = http.newCall(request)
            if (!stream) call.timeout().timeout(30, TimeUnit.SECONDS)
            continuation.invokeOnCancellation { call.cancel() }
            try {
                val result = call.execute().use(read)
                continuation.resume(result)
            } catch (error: Exception) {
                continuation.resumeWithException(error)
            }
        }

    /** 仅配置请求可携带可选登录态，失效凭据不能阻断公开检查。 */
    suspend fun config(local: Installed, id: String, token: String?, running: Long, staged: Long): ByteArray {
        val url = origin.newBuilder().encodedPath("/api/config")
            .addQueryParameter("channel", local.channel)
            .addQueryParameter("installId", id)
            .addQueryParameter("version", local.version.toString())
            .addQueryParameter("runningPatch", running.toString())
            .addQueryParameter("stagedPatch", staged.toString())
            .addQueryParameter("baseId", local.baseId).build()
        val request = Request.Builder().url(url)
        if (!token.isNullOrBlank()) request.header("Authorization", "Bearer $token")
        val bytes = execute(request.build()) { response ->
            if (response.code == 401 || response.code == 403) return@execute null
            if (response.code == 404) throw UpdateUnavailable()
            if (response.code != 200) throw IOException()
            val source = response.body.source()
            if (source.request(2 * 1024 * 1024 + 1L)) throw IOException()
            source.readByteArray()
        }
        if (bytes != null) return bytes
        if (!token.isNullOrBlank()) return config(local, id, null, running, staged)
        throw IOException()
    }

    /** 事件与检查独立，事件传输失败不能改变更新决策。 */
    suspend fun event(event: UpdateEvent): Unit {
        val body = Json.encodeToString(UpdateEvent.serializer(), event)
            .toRequestBody("application/json".toMediaType())
        val request = Request.Builder().url(origin.newBuilder().encodedPath("/api/updates/events").build())
            .post(body).build()
        execute(request) { if (!it.isSuccessful) throw IOException() }
    }

    /** 使用实际文件长度恢复进度。只追加严格匹配签名大小和起点的分段。 */
    suspend fun download(item: Release, file: File, progress: (Long) -> Unit): Unit {
        val directory = file.parentFile ?: throw IOException()
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException()
        if (file.length() > item.size && !file.delete()) throw IOException()
        val offset = file.length()
        if (offset == item.size) return
        if (directory.usableSpace - 8L * 1024 * 1024 < item.size - offset) throw StorageFull()
        val request = Request.Builder().url(origin.newBuilder().encodedPath(item.url).build())
            .header("Accept-Encoding", "identity")
        if (offset > 0) request.header("Range", "bytes=$offset-")
        execute(request.build(), stream = true) { response ->
            val append = when (response.code) {
                200 -> false
                206 -> {
                    if (response.header("Content-Range") != "bytes $offset-${item.size - 1}/${item.size}") {
                        file.delete()
                        throw IOException()
                    }
                    true
                }
                416 -> {
                    file.delete()
                    throw IOException()
                }
                else -> throw IOException()
            }
            var written = if (append) offset else 0L
            progress(written)
            val input = response.body.byteStream()
            val buffer = ByteArray(64 * 1024)
            FileOutputStream(file, append).use { output ->
                while (true) {
                    val count = input.read(buffer)
                    if (count == -1) break
                    if (count > item.size - written) throw IOException()
                    output.write(buffer, 0, count)
                    written += count
                    progress(written)
                }
            }
            if (written != item.size) throw IOException()
        }
    }
}
