package com.anki.loomi

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.Sync
import kotlinx.coroutines.CoroutineDispatcher
import org.koin.compose.koinInject

/** 身份或配对改变会同时销毁旧作用域与选择器票据。 */
@Composable
internal fun BackupRoute(member: Membership, sid: String, register: (Set<LockArea>) -> (() -> Unit),
    close: () -> Unit): Unit = key(member.key, sid) {
    val scope = rememberCoroutineScope()
    val io = koinInject<CoroutineDispatcher>()
    val context = LocalContext.current.applicationContext
    val sync = koinInject<Sync>()
    val api = koinInject<Api>()
    val controller = remember { BackupController(scope, io, context, sync, api, member, sid) }
    val state by controller.state.collectAsStateWithLifecycle()
    LifecycleStartEffect(controller) { onStopOrDispose { controller.stop() } }
    val create = rememberLauncherForActivityResult(CreateDocument("application/octet-stream"), controller::selected)
    val open = rememberLauncherForActivityResult(OpenDocument(), controller::selected)
    BackupSheet(state, controller::edit, close) {
        if (state.file != null) controller.confirm()
        else controller.startPicker {
            val release = register(state.areas)
            try {
                if (state.restore) open.launch(arrayOf("*/*"))
                else create.launch("恋屿.loomi")
            } finally { release() }
        }
    }
}

/** 同一个页面完成创建和恢复，预览仅显示各类差异，不展示已经失权的正文。 */
@Composable
internal fun BackupSheet(state: BackupState, edit: (BackupState) -> Unit, close: () -> Unit, proceed: () -> Unit): Unit {
    var expanded by remember(state.restore, state.file) { mutableStateOf(state.file != null && state.preview == null) }
    val lock = LocalLock.current
    FluentSheet("加密备份与恢复", close, Modifier.testTag("backup.sheet")) {
        if (!state.busy) FluentSegmentedControl(listOf("创建备份", "从文件恢复"), if (state.restore) 1 else 0,
            Modifier.fillMaxWidth(), listOf("backup.export", "backup.restore")) {
            if ((it == 1) != state.restore) edit(BackupState(restore = it == 1))
        }
        Muted("仅限原账号和原配对，需联网核实。已同步资料只比较摘要，以服务器为准。")
        if (state.restore) Muted("预览和确认时会将日程、待办、家务、便签的候选编号交给恋屿核对发布历史，不发送草稿正文。无法核实会跳过。")
        if (state.message.isNotEmpty()) Text(state.message, Modifier.testTag("backup.status"))
        if (!state.busy) {
            if (state.file == null) {
                Muted("口令 10 至 128 位，遗失无法找回。文件上限 8 MB，不包含登录信息、密钥或待发操作。")
                FluentInput("备份口令", state.password, Modifier.testTag("backup.password"), secret = true) {
                    edit(state.copy(password = it))
                }
                if (!state.restore) FluentInput("再次输入口令", state.repeat, Modifier.testTag("backup.repeat"), secret = true) {
                    edit(state.copy(repeat = it))
                }
                if (state.password.length > 128 || state.repeat.length > 128) Muted("口令最多 128 位")
                if (!state.restore && state.repeat.isNotEmpty() && state.repeat != state.password) Muted("两次口令不一致")
            }
            if (!state.restore || state.file != null) {
                val title = if (expanded) "收起模块" else "选择模块（已选 ${state.parts.size} 项）"
                Action(title, "backup.modules") { expanded = !expanded }
                if (!expanded) Muted("默认不选媒体和助手个人记忆。可按模块调整。")
                else {
                    for (part in Part.entries) {
                        if (state.file != null && part !in state.file.parts) continue
                        val selected = part in state.parts
                        val enabled = part != Part.Media || Part.Favorites in state.parts || Part.Chat in state.parts
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("backup.part.$part")
                            .toggleable(selected, enabled = enabled, role = Role.Checkbox) { include ->
                                edit(state.copy(parts = if (include) state.parts + part else state.parts - part))
                            }, verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = selected, enabled = enabled, onCheckedChange = null)
                            Text(part.label, Modifier.padding(start = 10.dp))
                        }
                    }
                    Muted("媒体随收藏或聊天选择。手动分享作品不受影响。系统日历、聊天关联与未核实的来源不会带入。")
                }
            }
            val missing = lock.missing(state.areas)
            if (missing != null) {
                Muted(if (state.restore) "读取文件前需验证已保护的模块" else "所选模块需要验证")
                needsUnlock(missing)
            } else {
                state.preview?.let { preview ->
                    Heading("恢复预览 · 将恢复 ${preview.changes} 项")
                    preview.summary.forEach { Muted(it) }
                    Muted("保留现有记录。不会自动发送、开启权限或执行未完成的操作。已删除、撤回或无法核实的共享内容不恢复。")
                }
                val action = when {
                    state.preview != null -> "确认恢复到本机"
                    state.file != null -> "重新预览"
                    state.restore -> "选择文件并预览"
                    else -> "加密并保存"
                }
                FluentButton(action, ButtonStyle.Primary, Modifier.fillMaxWidth().testTag("backup.proceed"),
                    enabled = state.ready, onClick = proceed)
            }
        }
        Action(if (state.busy || state.file != null) "取消" else "关闭", "backup.close", onClick = close)
    }
}

@Preview
@Composable
private fun BackupPreviewScreen(): Unit {
    FluentGlassTheme { BackupSheet(BackupState(), {}, {}, {}) }
}
