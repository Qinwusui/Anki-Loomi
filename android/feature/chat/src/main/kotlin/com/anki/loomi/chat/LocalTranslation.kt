package com.anki.loomi.chat

import com.google.android.gms.tasks.Task
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.*
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.*

/** ML Kit 只对中文安装远程模型，英文是内置的互译基准。 */
internal class LocalTranslation(private val io: CoroutineDispatcher) {
    /** 未授权时仅查询本机。SDK 报告下载完成后再次确认模型可用。 */
    suspend fun prepare(consent: Boolean): Boolean = withContext(io) {
        val model = TranslateRemoteModel.Builder(TranslateLanguage.CHINESE).build()
        val manager = RemoteModelManager.getInstance()
        if (manager.isModelDownloaded(model).awaitLocal()) return@withContext true
        if (!consent) return@withContext false
        manager.download(model, DownloadConditions.Builder().build()).awaitLocal()
        manager.isModelDownloaded(model).awaitLocal()
    }

    /** 每次仅创建一个端侧翻译器，成功、失败、超时及宿主取消均关闭。 */
    suspend fun translate(direction: TranslateDirection, text: String): String = withContext(io) {
        val english = direction == TranslateDirection.ToEnglish
        val options = TranslatorOptions.Builder()
            .setSourceLanguage(if (english) TranslateLanguage.CHINESE else TranslateLanguage.ENGLISH)
            .setTargetLanguage(if (english) TranslateLanguage.ENGLISH else TranslateLanguage.CHINESE)
            .build()
        Translation.getClient(options).use { it.translate(text).awaitLocal() }
    }
}

/**
 * SDK 不提供下载取消令牌。取消时断开对协程及正文的引用，公共模型可能继续下载。
 * SDK 自身取消或超时可重试，宿主发出的取消仍向上传递。
 */
internal suspend fun <T> Task<T>.awaitLocal(): T {
    // Java 的 Task<Void> 成功时结果为 null，因此以 Result 包装以区分超时。
    val result = withTimeoutOrNull(180_000L) {
        suspendCancellableCoroutine<Result<T>> { waiting ->
            val pending = AtomicReference(waiting)
            waiting.invokeOnCancellation { pending.set(null) }
            addOnCompleteListener({ it.run() }) { done ->
                val receiver = pending.getAndSet(null) ?: return@addOnCompleteListener
                if (done.isSuccessful) receiver.resume(Result.success(done.result))
                else receiver.resumeWithException(IOException())
            }
        }
    }
    return (result ?: throw IOException()).getOrThrow()
}
