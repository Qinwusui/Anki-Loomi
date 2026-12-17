package com.anki.loomi.chat

import android.app.KeyguardManager
import android.os.PowerManager
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.anki.loomi.designsystem.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** time 只接受经过核验的首次已读秒数，空值表示尚未取得服务器记录。 */
@Immutable
data class ReceiptDetail(val sent: Long, val read: Boolean, val time: Long? = null)

internal fun ChatListItem.covers(seq: Long): Boolean = seq > 0 && when (this) {
    is BubbleItem -> this.seq == seq
    is NudgeBannerItem -> seq in oldestSeq..newestSeq
    is DateDividerItem -> false
}

internal fun ChatListItem.readableSequence(): Long = when (this) {
    is BubbleItem -> if (mine || recalled || msgType == "system" || status == MsgStatus.Sending ||
        status == MsgStatus.Failed) 0 else seq
    is NudgeBannerItem -> if (mine) 0 else newestSeq
    is DateDividerItem -> 0
}

/** 只跟踪气泡本身的裁剪范围，留白、日期条和 LazyColumn 预排版均不算曝光。 */
internal class ExposedMessages {
    val visible = mutableStateMapOf<String, Long>()
}

internal val LocalExposure = compositionLocalOf<ExposedMessages?> { null }

@Composable
internal fun Modifier.reportExposure(item: ChatListItem): Modifier {
    val holder = LocalExposure.current ?: return this
    val seq = item.readableSequence()
    if (seq <= 0) return this
    val key = item.stableKey
    DisposableEffect(holder, key, seq) {
        onDispose { holder.visible.remove(key) }
    }
    return onGloballyPositioned { coordinates ->
        if (coordinates.isAttached && !coordinates.boundsInWindow().isEmpty)
            holder.visible[key] = seq
        else holder.visible.remove(key)
    }
}

/** 在布局稳定后对每次曝光取最大值。直接使用 key 关联，分页、过滤和插入不会错位。 */
@Composable
internal fun ObserveReading(
    holder: ExposedMessages, list: LazyListState, enabled: Boolean, onRead: (Long) -> Unit,
) {
    val context = LocalContext.current
    val window = LocalWindowInfo.current
    val callback by rememberUpdatedState(onRead)
    var resumed by remember { mutableStateOf(false) }
    LifecycleResumeEffect(Unit) {
        resumed = true
        onPauseOrDispose { resumed = false }
    }
    LaunchedEffect(holder, list, enabled, resumed, window.isWindowFocused) {
        if (!enabled || !resumed || !window.isWindowFocused) return@LaunchedEffect
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        val power = context.getSystemService(PowerManager::class.java)
        snapshotFlow {
            val layout = list.layoutInfo
            layout.visibleItemsInfo.maxOfOrNull { row ->
                if (row.offset < layout.viewportEndOffset && row.offset + row.size > layout.viewportStartOffset)
                    holder.visible[row.key as? String ?: return@maxOfOrNull 0L] ?: 0L else 0L
            } ?: 0L
        }.collect { seq ->
            if (seq > 0 && window.isWindowFocused && resumed && power.isInteractive && !keyguard.isKeyguardLocked)
                callback(seq)
        }
    }
}

@Composable
internal fun ReceiptSheet(detail: ReceiptDetail, dismiss: () -> Unit) {
    val formatter = remember { DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault()) }
    FluentSheet("消息状态", dismiss, Modifier.testTag("chat.receipt.detail")) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Heading("已发送")
            Text(formatter.format(Instant.ofEpochSecond(detail.sent)))
            if (detail.read) {
                Heading("已读")
                Text(detail.time?.let { formatter.format(Instant.ofEpochSecond(it)) } ?: "已读时间待同步")
            } else Muted("暂未收到已读回执")
            Action("知道了", "chat.receipt.close", onClick = dismiss)
        }
    }
}
