package com.anki.loomi

import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*
import com.anki.loomi.sync.BoardRoom
import com.anki.loomi.sync.MediaTransfers
import kotlinx.coroutines.*
import org.koin.compose.koinInject

/** 确认前冻结可见版本。对方继续绘图时仍只分享此预览，返回即销毁内存快照。 */
@Composable
internal fun BoardExport(ink: List<BoardRow>, member: Membership, session: String, room: BoardRoom,
    close: () -> Unit): Unit {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val io = koinInject<CoroutineDispatcher>()
    val transfers = koinInject<MediaTransfers>()
    var running by remember { mutableStateOf(false) }
    var posted by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    fun render(action: suspend (ByteArray) -> String) {
        running = true
        scope.launch {
            try {
                message = withContext(io) {
                    room.checkActive()
                    val png = boardPng(ink)
                    ensureActive()
                    room.checkActive()
                    action(png)
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { message = "未完成，请检查配对和存储空间后重试" }
            finally { running = false }
        }
    }
    val picker = rememberLauncherForActivityResult(CreateDocument("image/png")) { uri ->
        if (uri == null) running = false
        else render { bytes ->
            requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { output ->
                room.checkActive()
                output.write(bytes)
            }
            "已保存到所选位置"
        }
    }
    FluentSheet("画面预览", close, Modifier.testTag("board.preview"), sheetGesturesEnabled = false) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
            BoardPad(ink)
            Muted("仅导出这张图，不含笔画历史。发送后双方都能在聊天中查看。")
            Actions {
                Action("保存 PNG", "board.save", !running) {
                    running = true
                    try { picker.launch("恋屿白板.png") }
                    catch (_: ActivityNotFoundException) {
                        running = false
                        message = "系统没有可用的文档应用，可发到聊天"
                    }
                }
                Action("发到聊天", "board.send", !running && !posted) {
                    render { bytes ->
                        transfers.enqueueBoard(member, session, bytes)
                        posted = true
                        "已加入聊天待发，可在聊天中查看、重试或取消"
                    }
                }
            }
            if (message.isNotBlank()) Muted(message)
        }
    }
}
