package com.anki.loomi.update

import android.app.Activity
import android.app.ActivityManager
import android.content.ComponentName
import kotlinx.coroutines.CancellationException
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Process
import com.anki.loomi.MainActivity
import com.anki.loomi.model.LoomiLogger
import com.tencent.tinker.entry.ApplicationLike
import com.tencent.tinker.lib.listener.DefaultPatchListener
import com.tencent.tinker.lib.patch.UpgradePatch
import com.tencent.tinker.lib.reporter.DefaultLoadReporter
import com.tencent.tinker.lib.reporter.DefaultPatchReporter
import com.tencent.tinker.lib.service.AbstractResultService
import com.tencent.tinker.lib.service.PatchResult
import com.tencent.tinker.lib.tinker.Tinker
import com.tencent.tinker.lib.tinker.TinkerInstaller
import com.tencent.tinker.lib.util.TinkerServiceInternals
import com.tencent.tinker.loader.shareutil.ShareConstants
import com.tencent.tinker.loader.shareutil.SharePatchFileUtil
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** 每个进程注册 Tinker 的处理器，主进程之外不装配 Koin 及业务服务。 */
internal fun ApplicationLike.installPatches(): Tinker = TinkerInstaller.install(
    this, DefaultLoadReporter(application), DefaultPatchReporter(application),
    DefaultPatchListener(application), PatchResultService::class.java, UpgradePatch(),
)

private val results = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

/** 使用独立结果回调，避免默认服务在合并成功后直接杀死正在通话的主进程。 */
class PatchResultService : AbstractResultService() {
    override fun onPatchResult(result: PatchResult?): Unit {
        val path = result?.rawPatchFilePath ?: return
        TinkerServiceInternals.killTinkerPatchServiceProcess(applicationContext)
        results[path]?.complete(result.isSuccess)
    }
}

/** 已签名发布编号和 Tinker 实际加载文件之间的持久对应关系。 */
internal class PatchBridge(
    private val context: Context,
    private val tinker: Tinker,
    scope: CoroutineScope,
) : PatchEngine {
    private val prefs = PatchBoot.store(context)
    private val loaded = tinker.tinkerLoadResultIfPresent?.currentVersion.takeIf { tinker.isTinkerLoaded }
    override val running: Long = loaded?.let { prefs.getLong(it, 0) } ?: 0
    override val staged: Long get() = prefs.getLong("staged", 0)
    override val failed: Long get() = prefs.getLong("failed", 0)

    override val merging: Long get() = prefs.getLong("merging", 0)

    /** 只认可 Tinker 已持锁提交的补丁，不能把下载完成视为合成成功。 */
    override suspend fun recover(): Unit {
        val pending = merging
        if (pending == 0L) return
        val id = PatchBoot.committedId(context)
        if (id.isNotEmpty() && prefs.getLong(id, 0L) == pending) {
            val edit = prefs.edit().remove("merging")
            if (pending > running && !prefs.getBoolean("withdrawn:$pending", false)) {
                edit.putLong("staged", pending)
            }
            edit.commit()
        }
    }

    /** 在任何清理之前持久记录撤回，避免迟到的异步合成结果再次被加载。 */
    override suspend fun blockWithdrawn(numbers: Set<Long>, baseRemoved: Boolean): Unit {
        if (numbers.isEmpty() && !baseRemoved) return
        val edit = prefs.edit()
        if (baseRemoved) edit.putBoolean("baseRemoved", true)
        numbers.forEach { edit.putBoolean("withdrawn:$it", true) }
        edit.commit()
    }

    init {
        val attempted = prefs.getString("attempt", null)
        val candidate = attempted?.let { prefs.getLong(it, 0) } ?: staged
        if (candidate > 0 && running != candidate) {
            prefs.edit().putLong("failed", maxOf(candidate, failed)).remove("attempt").remove("staged").apply()
            TinkerInstaller.cleanPatch(context)
        } else if (running > 0) {
            prefs.edit().remove("staged").apply()
            scope.launch {
                // 连续加载同一补丁且进程在启动窗口内退出两次，下一次由加载前保护恢复。
                delay(15_000L)
                prefs.edit().remove("attempt").remove("count").apply()
            }
        }
    }

    override suspend fun merge(file: File, version: Long): Boolean {
        if (version <= maxOf(running, staged, failed, prefs.getLong("revoked", 0))) return false
        val id = SharePatchFileUtil.getMD5(file) ?: return false
        val path = file.absolutePath
        val result = CompletableDeferred<Boolean>()
        if (results.putIfAbsent(path, result) != null) return false
        try {
            // 即便合成后遇到系统回收，下次冷启动仍能识别 Tinker 已经原子提交的补丁。
            if (prefs.getBoolean("withdrawn:$version", false) || prefs.getBoolean("baseRemoved", false)) return false
            if (PatchBoot.committedId(context) == id && prefs.getLong(id, 0) == version) {
                return prefs.edit().putLong("staged", version).remove("merging").commit()
            }
            if (!prefs.edit().putLong(id, version).putLong("merging", version).commit()) return false
            if (tinker.patchListener.onPatchReceived(path) != ShareConstants.ERROR_PATCH_OK) return false
            // 某些系统禁止后台启动结果服务，合成进程已提交时仍可安全完成。
            repeat(60) {
                val reported = withTimeoutOrNull(5_000L) { result.await() }
                if (PatchBoot.committedId(context) == id) {
                    return prefs.edit().putLong("staged", version).remove("merging").commit()
                }
                if (reported == false) return false
                if (reported == true) delay(250L)
            }
            return false
        } catch (error: RuntimeException) {
            if (error is CancellationException) throw error
            LoomiLogger.warn(error)
            return false
        } finally {
            results.remove(path, result)
        }
    }

    override suspend fun revoke(): Unit {
        prefs.edit().putLong("revoked", maxOf(staged, running, prefs.getLong("revoked", 0)))
            .remove("staged").remove("attempt").commit()
        TinkerInstaller.cleanPatch(context)
    }
}

/** 仅在用户确认后从独立前台进程重建主进程，不依赖后台拉起或精确闹钟权限。 */
class RestartActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?): Unit {
        super.onCreate(savedInstanceState)
        val previous = intent.getIntExtra("previous", -1)
        val processes = getSystemService(ActivityManager::class.java).runningAppProcesses.orEmpty()
        if (processes.any { it.pid == previous && it.uid == Process.myUid() && it.processName == packageName }) {
            Process.killProcess(previous)
        }
        startActivity(Intent.makeRestartActivityTask(ComponentName(this, MainActivity::class.java)))
        finish()
    }
}
