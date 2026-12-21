package com.anki.loomi.movie

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.IntentSender
import androidx.core.content.ContextCompat
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 只给已选的接收方留出短暂读取期。标记不保存接收方、用户或素材信息。 */
private const val READ_WINDOW_MS = 300_000L

private fun File.deliveryMark(): File = File(parentFile, "$name.selected")

/** 应用启动时收回未选择的副本，保留已交接文件尚未用完的读取期。 */
internal fun File.resumeMovieExpiry(scope: CoroutineScope, now: Long): Unit {
    val marker = deliveryMark()
    val elapsed = now - marker.lastModified()
    if (marker.isFile && elapsed in 0 until READ_WINDOW_MS) {
        scope.launch {
            delay(READ_WINDOW_MS - elapsed)
            delete()
            marker.delete()
        }
    } else {
        delete()
        marker.delete()
    }
}

/** 系统选择器的返回码可能来自接收应用。仅一次性、不可更改的选择回调代表已交接。 */
internal class MovieShare(
    private val app: Context, private val file: File,
    private val process: CoroutineScope, private val io: CoroutineDispatcher,
) : BroadcastReceiver() {
    private val action = app.packageName + ".MOVIE." + UUID.randomUUID()
    private var callback: PendingIntent? = null
    private var timeout: Job? = null

    /** 系统只需触发信号，不接收选择器填入的组件信息。 */
    fun bind(): IntentSender {
        val token = PendingIntent.getBroadcast(app, 0, Intent(action).setPackage(app.packageName),
            PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE)
        ContextCompat.registerReceiver(app, this, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
        callback = token
        timeout = process.launch {
            delay(READ_WINDOW_MS)
            close()
        }
        return token.intentSender
    }

    /** 与主线程上的关闭操作互斥。只让已选副本的清理跨窗口，避免接收方还没打开文件就丢失。 */
    override fun onReceive(context: Context, intent: Intent): Unit {
        if (intent.action != action || !detach()) return
        process.launch(io) {
            val marker = file.deliveryMark()
            try {
                try { marker.createNewFile() } catch (_: IOException) { /* 重启后立即清理。 */ }
                delay(READ_WINDOW_MS)
            } finally {
                file.delete()
                marker.delete()
            }
        }
    }

    /** 允许选择广播比 Activity 结果稍迟到达；没有选择即收回。 */
    fun returned(): Unit {
        if (callback == null) return
        timeout?.cancel()
        timeout = process.launch {
            delay(1_000)
            close()
        }
    }

    /** 关窗、撤回、启动失败和未选择超时都立即收回未交接副本。 */
    fun close(): Unit {
        if (detach()) file.delete()
    }

    private fun detach(): Boolean {
        val token = callback ?: return false
        callback = null
        timeout?.cancel()
        app.unregisterReceiver(this)
        token.cancel()
        return true
    }
}
