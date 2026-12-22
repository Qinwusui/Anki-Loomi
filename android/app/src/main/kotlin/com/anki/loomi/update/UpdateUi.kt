package com.anki.loomi.update

import android.os.Build
import android.view.WindowManager
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import com.anki.loomi.BuildConfig
import com.anki.loomi.designsystem.*
import java.text.DateFormat
import java.util.Date
import java.util.Locale

/** 设置页显示实际运行版本。安装标识可长按复制，用于后台指定设备。 */
@Composable
internal fun AboutUpdates(
    patch: Long, installId: String, lastCheck: Long, state: UpdateState, check: () -> Unit,
): Unit {
    GlassCard("关于应用", "update.about") {
        Heading("恋屿  v${BuildConfig.VERSION_NAME}  ·  构建 ${BuildConfig.VERSION_CODE}")
        Muted(if (patch > 0) "当前补丁  P$patch" else "当前使用基础版本")
        val time = remember(lastCheck) {
            if (lastCheck == 0L) "尚未检查" else DateFormat.getDateTimeInstance().format(Date(lastCheck))
        }
        Muted("上次检查  $time")
        if (state.phase == UpdatePhase.CURRENT) Muted("已是最新版本")
        if (state.phase == UpdatePhase.RESTART) Muted("补丁已就绪，下次启动生效")
        if (BuildConfig.DEBUG) Muted("调试版仅手动检查测试渠道")
        SelectionContainer { Muted("安装 ID  $installId") }
        FluentListRow(if (BuildConfig.DEBUG) "检查测试更新" else "检查更新", leadingIcon = Icons.Rounded.SystemUpdate,
            tag = "update.manual", enabled = state.phase != UpdatePhase.CHECKING, onClick = check)
    }
}

private fun size(bytes: Long): String = String.format(Locale.ROOT, "%.2f MB", bytes / 1048576.0)

/** 进度只在弹窗中重组，安装交由系统执行，取消安装仍保留入口。 */
@Composable
internal fun UpdateDialog(
    state: UpdateState, check: () -> Unit, download: () -> Unit, install: () -> Unit,
    restart: () -> Unit, dismiss: () -> Unit,
): Unit {
    if (!state.visible) return
    val optional = !state.mandatory
    Dialog(
        onDismissRequest = { if (optional) dismiss() },
        properties = DialogProperties(dismissOnBackPress = optional, dismissOnClickOutside = optional),
    ) {
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        if (Build.VERSION.SDK_INT >= 31 && window != null) SideEffect {
            window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
            window.attributes = window.attributes.apply { blurBehindRadius = 36 }
        }
        val patch = state.patchVersion > 0
        val title = when (state.phase) {
            UpdatePhase.IDLE, UpdatePhase.CHECKING -> "正在检查更新"
            UpdatePhase.CURRENT -> "已是最新版本"
            UpdatePhase.INSTALL -> "新版本已下载"
            UpdatePhase.MERGING -> "正在合并补丁"
            UpdatePhase.RESTART -> "重启后生效"
            UpdatePhase.ERROR -> "更新未完成"
            UpdatePhase.VERIFYING -> "正在验证签名"
            UpdatePhase.AVAILABLE, UpdatePhase.DOWNLOADING -> if (patch) "发现修复补丁" else "发现新版本"
        }
        GlassSurface(Modifier.widthIn(max = 440.dp).fillMaxWidth().testTag("update.dialog")) {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Icon(Icons.Rounded.SystemUpdate, null, tint = MaterialTheme.colorScheme.primary)
                    Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    if (optional) {
                        FluentIconButton(Icons.Rounded.Close, if (state.phase == UpdatePhase.CURRENT) "知道了" else "稍后",
                            "update.dismiss", onClick = dismiss)
                    } else if (state.phase == UpdatePhase.ERROR) {
                        FluentMoreMenu(listOf(FluentMenuItem("重新检查版本", "update.check", onClick = check)), tag = "update.menu")
                    }
                }
                if (state.version > 0L) {
                    val dest = if (patch) "补丁 P${state.patchVersion}" else "v${state.versionName}"
                    Heading("恋屿  v${BuildConfig.VERSION_NAME}  →  $dest")
                    if (state.changelog.isNotBlank()) Text(state.changelog, style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.heightIn(max = 164.dp).verticalScroll(rememberScrollState()))
                    Muted(if (patch) "补丁大小  ${size(state.total)}" else "安装包大小  ${size(state.total)}")
                }
                if (state.metered) Muted("当前网络可能产生流量费用，确认后继续下载。")
                if (state.message.isNotEmpty() && state.message != title) Text(state.message)
                val action = Modifier.fillMaxWidth().testTag("update.primary")
                when (state.phase) {
                    UpdatePhase.DOWNLOADING -> {
                        val percent = (state.downloaded.toFloat() / state.total.coerceAtLeast(1)).coerceIn(0f, 1f)
                        LinearProgressIndicator({ percent }, Modifier.fillMaxWidth().testTag("update.progress"))
                        Muted("${(percent * 100).toInt()}%  ·  ${size(state.bytesPerSecond)}/s  ·  剩余 ${size(state.total - state.downloaded)}")
                    }
                    UpdatePhase.CHECKING, UpdatePhase.VERIFYING, UpdatePhase.MERGING ->
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    UpdatePhase.AVAILABLE -> FluentButton("立即更新", ButtonStyle.Primary, action, onClick = download)
                    UpdatePhase.INSTALL -> FluentButton("继续安装", ButtonStyle.Primary, action, onClick = install)
                    UpdatePhase.RESTART -> FluentButton("立即重启", ButtonStyle.Primary, action, onClick = restart)
                    UpdatePhase.ERROR -> FluentButton("重试", ButtonStyle.Primary, action,
                        onClick = if (state.version > 0) download else check)
                    UpdatePhase.CURRENT, UpdatePhase.IDLE -> Unit
                }
            }
        }
    }
}

/** 以静态版本状态预览设置中的检查入口。 */
@Preview
@Composable
private fun AboutUpdatesPreview(): Unit {
    FluentGlassTheme { AboutUpdates(0, "preview", 0, UpdateState()) {} }
}
