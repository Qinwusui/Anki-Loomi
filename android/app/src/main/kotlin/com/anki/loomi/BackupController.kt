package com.anki.loomi

import android.content.Context
import android.net.Uri
import com.anki.loomi.model.*
import com.anki.loomi.chat.DraftImagesTooLarge
import com.anki.loomi.network.Api
import com.anki.loomi.sync.Sync
import java.io.IOException
import javax.crypto.BadPaddingException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 页面关闭即释放。所有口令、解密内容和 URI 都只留在当前宿主内存。 */
internal data class BackupState(
    val restore: Boolean = false, val parts: Set<Part> = defaultParts, val password: String = "",
    val repeat: String = "", val busy: Boolean = false, val message: String = "",
    val file: BackupFile? = null, val preview: BackupPreview? = null,
) {
    val areas: Set<LockArea> get() = backupAreas(if (restore) Part.entries.toSet() else parts)
    val ready: Boolean get() = !busy && when {
        preview != null -> preview.changes > 0
        file != null -> parts.isNotEmpty()
        else -> password.length in 10..128 && password.isNotBlank() && (restore || password == repeat && parts.isNotEmpty())
    }
    override fun toString(): String = "BackupState(***)"
}

/** 密文文件只有选定目标后才创建。任何阶段失败都不能自动继续写入。 */
internal class BackupController(
    private val scope: CoroutineScope, private val io: CoroutineDispatcher, private val context: Context,
    private val sync: Sync, private val api: Api, private val who: Membership, private val sid: String,
    private val identity: Long = DeviceLock.identity,
) {
    private val view = MutableStateFlow(BackupState())
    val state: StateFlow<BackupState> = view.asStateFlow()
    private var work: Job? = null
    private var waiting: BackupState? = null

    /** 模块或口令改变即作废旧预览。 */
    fun edit(next: BackupState): Unit {
        if (view.value.busy || next == view.value) return
        waiting = null
        val parts = if (Part.Chat in next.parts || Part.Favorites in next.parts) next.parts else next.parts - Part.Media
        view.value = next.copy(parts = parts, preview = null, message = "")
    }

    /** 只有原始请求可兑现，系统重建后无票据拒收回调。 */
    fun startPicker(launch: () -> Unit): Unit {
        val current = view.value
        if (!current.ready || !allowed(current)) return
        waiting = current
        try { launch() } catch (e: CancellationException) {
            waiting = null
            throw e
        } catch (_: RuntimeException) {
            waiting = null
            view.value = current.copy(message = "无法打开文档选择器，请检查文件应用后重试")
        }
    }

    /** 系统返回后必须以真实授权重新验证，不使用遮罩下的页面快照。 */
    fun selected(uri: Uri?): Unit {
        val before = waiting ?: return
        waiting = null
        if (uri == null || before != view.value || !allowed(before)) return
        run(before) { repo, guard ->
            require(uri.scheme == "content")
            val password = before.password.toCharArray()
            try {
                val resolver = context.contentResolver
                if (before.restore) {
                    repo.verify()
                    context.checkBackupSpace(0)
                    val file = runInterruptible {
                        requireNotNull(resolver.openInputStream(uri)).use { openBackup(it, password, who, guard) }
                    }
                    guard()
                    val selected = file.parts.intersect(defaultParts)
                    val decoded = BackupState(true, selected, file = file)
                    // 文件已经通过认证。某个分区合并后超限时，允许在当前文件重新选择其余模块。
                    try {
                        if (selected.isEmpty()) decoded else decoded.copy(preview = repo.preview(file, selected))
                    } catch (e: BackupSectionFull) {
                        decoded.copy(message = e.hint)
                    }
                } else {
                    val file = repo.capture(before.parts)
                    val bytes = file.seal(password)
                    context.checkBackupSpace(bytes.size)
                    repo.verifyExport(file)
                    runInterruptible {
                        guard()
                        requireNotNull(resolver.openOutputStream(uri, "wt")).use { output ->
                            var offset = 0
                            while (offset < bytes.size) {
                                guard()
                                val count = minOf(32768, bytes.size - offset)
                                output.write(bytes, offset, count)
                                offset += count
                            }
                            output.flush()
                        }
                    }
                    val skipped = file.omitted.joinToString("、") { it.label }
                    BackupState(message = if (skipped.isEmpty()) "已保存加密备份"
                        else "已保存加密备份。$skipped 有无法核实或已过期的内容，已跳过")
                }
            } finally { password.fill(0.toChar()) }
        }
    }

    /** 预览和写入各自获取一次最新服务器投影。 */
    fun confirm(): Unit {
        val before = view.value
        val file = before.file ?: return
        if (!before.ready || !allowed(before)) return
        run(before) { repo, _ ->
            val preview = before.preview
            if (preview == null) before.copy(preview = repo.preview(file, before.parts))
            else {
                repo.apply(preview)
                BackupState(restore = true, message = "已恢复 ${preview.changes} 项。仅本机，重新进入对应页面查看")
            }
        }
    }

    private fun allowed(current: BackupState): Boolean = DeviceLock.identity == identity &&
        DeviceLock.state.value.missing(current.areas) == null && sync.member.value.writable && sync.member.value.key == who.key

    /** 慢 I/O、派生和数据库工作不占用主线程。提交前校验实际锁代次及协程存活。 */
    private fun run(before: BackupState, block: suspend (BackupRepository, () -> Unit) -> BackupState): Unit {
        val epoch = DeviceLock.state.value.epoch
        view.value = before.copy(busy = true, message = "正在核对，请稍候…")
        work = scope.launch {
            try {
                val result = withContext(io) {
                    val job = currentCoroutineContext().job
                    val guard = {
                        job.ensureActive()
                        check(DeviceLock.state.value.epoch == epoch && allowed(before))
                    }
                    guard()
                    val repo = BackupRepository(context, sync, api, who, sid, guard)
                    val next = block(repo, guard)
                    guard()
                    next
                }
                if (allowed(before)) view.value = result else view.value = BackupState()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                val message = when (e) {
                    is StaleBackup -> if (before.restore) "内容或权限有变化，请重新预览" else "内容或权限有变化，请重新备份"
                    is BackupSectionFull -> e.hint
                    is DraftImagesTooLarge -> "聊天插图过大，未保存。请取消选择媒体后备份文字草稿"
                    is InsufficientSpace -> "空间不足，请清理存储后重试"
                    is BadPaddingException -> "口令不正确或文件已损坏，请检查后重试"
                    is RequestFailure -> "无法核对账号和配对，请联网并确认登录后重试"
                    is IOException -> "无法读写文件，请检查网络、空间及文件权限后重试"
                    else -> "未完成。请检查原账号、配对、文件版本、体积和解锁状态后重试"
                }
                view.value = if (allowed(before)) before.copy(preview = null, message = message) else BackupState()
            }
        }
    }

    /** 选择器以外的离开立即终止正在进行的工作，也释放已解密内容。 */
    fun stop(): Unit {
        if (waiting != null) return
        work?.cancel()
        val previous = view.value
        // 系统凭据可能暂时停止 Activity，保留本人已选模块，清除预览和口令。
        view.value = BackupState(restore = previous.restore,
            parts = if (previous.restore) defaultParts else previous.parts)
    }
}
