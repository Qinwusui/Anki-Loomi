package com.anki.loomi.update

import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import android.content.Context
import android.os.SystemClock
import com.anki.loomi.BuildConfig
import com.anki.loomi.model.LoomiLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.security.GeneralSecurityException

/** 控制进程内检查的优先级，调试版本自动启动仅恢复本地强更。 */
private enum class Trigger { RESTORE, AUTO, MANUAL }

private class NeedsConsent : IOException()
private class MergeFailed : IOException()

/**
 * 进程级更新协调器。公开入口在主线程调用，scope 为应用主线程作用域。
 * 检查、下载和安装串行执行，只有进度快照和独立统计允许从 IO 写入。
 */
internal class UpdateClient(
    context: Context,
    scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val patches: PatchEngine,
    private val local: Installed = Installed(BuildConfig.VERSION_CODE.toLong(), BuildConfig.TINKER_ID,
        BuildConfig.APPLICATION_ID, if (BuildConfig.DEBUG) "debug" else "release"),
    private val files: UpdateFiles = UpdateFiles(context.applicationContext, local),
    transportFactory: () -> UpdateTransport = { UpdateTransport() },
    private val elapsed: () -> Long = SystemClock::elapsedRealtime,
    private val accessToken: suspend () -> String? = { null },
) {
    private val parent = scope.coroutineContext
    private val owner = CoroutineScope(parent + SupervisorJob(parent[Job]) + LoomiLogger.handler)
    private val store = UpdateStore(context.applicationContext, local)
    private val transport by lazy(transportFactory)
    private val mutable = MutableStateFlow(UpdateState())
    private var operation: Job? = null
    private var pending: Trigger? = null
    private var pendingDownload: Boolean? = null
    private var started = false
    private var lastAttempt: Long? = null
    private var inCall = false
    private var show = false
    private var manual = false
    private var dismissed = false
    private var target: Release? = null
    private var revoked = false

    /** UI 订阅不影响进程级更新的生存期。 */
    val state: StateFlow<UpdateState> = mutable.asStateFlow()
    val installId: String get() = store.installId
    val running: Long get() = patches.running
    val lastCheck: Long get() = store.lastCheck

    /** 冷启动检查一次，热启动使用单调时钟进行半小时节流。 */
    fun foreground(): Unit {
        if (!started) request(if (BuildConfig.DEBUG) Trigger.RESTORE else Trigger.AUTO)
        else if (!BuildConfig.DEBUG && elapsed() - (lastAttempt ?: 0L) >= 30 * 60_000L) {
            request(Trigger.AUTO)
        }
    }

    /** 新的登录态可命中账号灰度，不受普通前台节流限制。 */
    fun login(): Unit {
        if (!BuildConfig.DEBUG) request(Trigger.AUTO)
    }

    /** 用户手动检查可跨过前台节流。 */
    fun check(): Unit = request(Trigger.MANUAL)

    /** 通话开始隐藏弹窗，中止在途下载。通话结束从已有前缀继续。 */
    fun setInCall(active: Boolean): Unit {
        if (!owner.isActive || inCall == active) return
        inCall = active
        mutable.update { it.copy(visible = show && !active) }
        if (active && state.value.phase == UpdatePhase.DOWNLOADING) operation?.cancel()
        if (!active) drain()
    }

    /** 手动确认计费下载或重试。 */
    fun download(): Unit {
        val item = target ?: return
        if (operation != null || inCall || !owner.isActive) return
        if (state.value.phase !in setOf(UpdatePhase.AVAILABLE, UpdatePhase.ERROR)) return
        manual = true
        dismissed = false
        run { transfer(item, approved = true) }
    }

    /** 每次准备交给系统安装器时重新检查整包，禁止后台拉起系统页面。 */
    fun install(activity: ComponentActivity, deferred: () -> Unit): Unit {
        val item = target ?: return
        if (operation != null || !item.full || inCall || !owner.isActive ||
            state.value.phase != UpdatePhase.INSTALL) return
        run {
            publish(snapshot(item, UpdatePhase.VERIFYING), true)
            try {
                withContext(io) { files.verify(item) }
                var message = ""
                if (!inCall && !activity.isDestroyed && !activity.isFinishing &&
                    activity.lifecycle.currentState == Lifecycle.State.RESUMED) {
                    if (files.install(activity, item)) store.requesting(item.version)
                    else message = "请允许安装来自此应用的更新，然后返回"
                } else {
                    // 校验期间切入后台时，交由下一次前台生命周期重试。
                    deferred()
                }
                publish(snapshot(item, UpdatePhase.INSTALL).copy(message = message), true)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                event("install_failed", if (error is SecurityException) "signature" else "installer", item)
                failure(item, "无法启动安装，请检查安装权限或重新下载")
            }
        }
    }

    /** 可选更新、普通检查和已解除强制的失败允许关闭。 */
    fun dismiss(): Unit {
        if (!owner.isActive || state.value.mandatory) return
        show = false
        dismissed = true
        manual = false
        mutable.update { it.copy(visible = false) }
    }

    /** 宿主释放时取消网络、重试和统计任务。 */
    fun close(): Unit {
        owner.cancel()
        pending = null
        pendingDownload = null
        mutable.value = UpdateState()
    }

    /** 忙碌期间合并同类检查请求，保留优先级最高的一次。 */
    private fun request(trigger: Trigger): Unit {
        if (!owner.isActive) return
        if (trigger == Trigger.MANUAL && operation != null && target != null) {
            manual = true
            dismissed = false
            publish(state.value, true)
        }
        pending = maxOf(pending ?: trigger, trigger)
        drain()
    }

    /** 由单一主线程消费延迟意图。配置变更优先于恢复旧文件。 */
    private fun drain(): Unit {
        if (inCall || operation != null || !owner.isActive) return
        val next = pending
        val resume = pendingDownload
        pendingDownload = null
        pending = null
        if (next != null) run { inspect(next) }
        else if (resume != null) target?.let { run { transfer(it, resume) } }
    }

    /** 先登记再启动，避免 Main.immediate 同步完成时留下失效的占位任务。 */
    private fun run(block: suspend () -> Unit): Unit {
        val job = owner.launch(start = CoroutineStart.LAZY) {
            try {
                block()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                LoomiLogger.warn(error)
                failure(target, "更新检查失败，请稍后重试")
            } finally {
                operation = null
                drain()
            }
        }
        operation = job
        job.start()
    }

    /** 先恢复可信本地记录，网络不可用时仍然保留强制整包。 */
    private suspend fun inspect(trigger: Trigger): Unit {
        manual = trigger == Trigger.MANUAL
        dismissed = false
        if (trigger != Trigger.RESTORE) lastAttempt = elapsed()
        if (!started) {
            started = true
            withContext(io) {
                if (store.installed()) event("install", version = local.version)
                if (running > 0) event("load", version = local.version, patch = running)
                if (store.newFailure(patches.failed)) {
                    event("load_failed", "load", version = local.version, patch = patches.failed)
                    event("rollback", "load", version = local.version, patch = patches.failed)
                }
            }
        }
        val cached = try {
            withContext(io) { store.load(files.verifier) }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            // 缓存损坏不能阻断后续联网修复，也不能信任未验签数据。
            LoomiLogger.warn(error)
            emptyMap()
        }
        withContext(io) { patches.recover() }
        val floor = maxOf(running, patches.staged, patches.failed)
        val prior = local.select(cached.keys, floor)
        target = prior.full
        publish(snapshot(target, UpdatePhase.CHECKING), manual || target != null)
        var problem: String? = null
        val fresh = if (trigger == Trigger.RESTORE) emptyMap() else try {
            withContext(io) {
                val token = try {
                    accessToken()
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    null
                }
                val bytes = transport.config(local, installId, token, running, maxOf(patches.staged, patches.merging))
                store.decode(bytes, files.verifier)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            problem = when (error) {
                is UpdateUnavailable -> "服务器暂未提供应用更新，请稍后重新检查"
                is IOException -> "网络不可用，请稍后重试"
                else -> "配置校验失败，请稍后重试"
            }
            emptyMap()
        }
        val records = cached + fresh
        val decision = local.select(records.keys, floor)
        val checked = trigger != Trigger.RESTORE && problem == null
        val item = decision.target?.takeIf {
            it.full || (it.patchVersion > maxOf(running, patches.failed) &&
                (it in fresh || it.patchVersion == patches.staged))
        }
        target = item
        withContext(io) {
            if (checked || cached.keys != decision.retained) {
                store.save(records, decision, if (checked) System.currentTimeMillis() else 0)
            }
            patches.blockWithdrawn(decision.revoked, decision.baseRevoked)
            if (decision.shouldRevoke(running, patches.staged) && !revoked) {
                val version = patches.staged.takeIf { it > 0 } ?: running
                patches.revoke()
                revoked = true
                event("rollback", "withdrawn", version = local.version, patch = version)
            }
            // 已加载的补丁由 Tinker 管理，无需保留下载副本。
            files.cleanup(item?.takeUnless { !it.full && it.patchVersion == patches.staged })
        }
        if (checked) event("check")
        if (item == null) {
            if (problem != null) failure(null, problem)
            else if (trigger == Trigger.RESTORE) publish(UpdateState(), false)
            else publish(UpdateState(phase = UpdatePhase.CURRENT, message = "已是最新版本"), manual)
            return
        }
        if (!item.full && item.patchVersion == patches.staged) {
            restart(item)
            return
        }
        val complete = withContext(io) { files.file(item).length() == item.size }
        if (!complete && (trigger == Trigger.RESTORE || !item.canAutoDownload(files.metered))) {
            confirm(item)
            return
        }
        transfer(item, approved = false)
    }

    /** 两次退避重试后整包继续阻塞，补丁失败允许使用原应用。 */
    private suspend fun transfer(item: Release, approved: Boolean): Unit {
        if (inCall) {
            pendingDownload = approved
            return
        }
        for (attempt in 0..2) {
            try {
                if (attempt > 0) delay(1_000L * attempt)
                if (inCall) {
                    pendingDownload = approved
                    return
                }
                fetch(item, approved)
                if (item.full) {
                    publish(snapshot(item, UpdatePhase.INSTALL), true)
                    return
                }
                if (inCall) {
                    pendingDownload = approved
                    return
                }
                publish(snapshot(item, UpdatePhase.MERGING), present(item))
                if (!withContext(io) { patches.merge(files.file(item), item.patchVersion) }) throw MergeFailed()
                revoked = false
                event("merge", item = item)
                restart(item)
                return
            } catch (error: CancellationException) {
                if (owner.isActive) pendingDownload = approved
                throw error
            } catch (_: NeedsConsent) {
                confirm(item)
                return
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                val merging = state.value.phase == UpdatePhase.MERGING
                if (attempt < 2 && error !is StorageFull) continue
                val reason = when {
                    merging -> "merge"
                    error is StorageFull -> "storage"
                    error is SecurityException || error is GeneralSecurityException -> "signature"
                    else -> "network"
                }
                event(if (merging) "merge_failed" else "download_failed", reason, item)
                val message = when (reason) {
                    "storage" -> "存储空间不足，请清理后重试"
                    "signature" -> "更新文件校验失败，请重试"
                    "merge" -> "补丁合成失败，可继续使用当前版本"
                    else -> "更新下载失败，请检查网络后重试"
                }
                failure(item, message)
                return
            }
        }
    }

    /** 大文件每 250 毫秒刷新一次进度，并在网络切为计费时暂停未确认的传输。 */
    private suspend fun fetch(item: Release, approved: Boolean): Unit {
        publish(snapshot(item, UpdatePhase.DOWNLOADING), present(item))
        withContext(io) {
            val file = files.file(item)
            val complete = file.length() == item.size
            var lastTime = 0L
            var lastSize = file.length()
            transport.download(item, file) { count ->
                ensureActive()
                val now = elapsed()
                if (lastTime == 0L || now - lastTime >= 250 || count == item.size) {
                    if (!approved && !item.canAutoDownload(files.metered)) throw NeedsConsent()
                    val speed = if (lastTime == 0L || now <= lastTime) 0 else
                        (count - lastSize).coerceAtLeast(0) * 1000L / (now - lastTime)
                    mutable.update {
                        it.copy(downloaded = count, bytesPerSecond = speed,
                            remainingSeconds = if (speed > 0) (item.size - count) / speed else -1)
                    }
                    lastTime = now
                    lastSize = count
                }
            }
            ensureActive()
            mutable.update { it.copy(phase = UpdatePhase.VERIFYING, downloaded = item.size) }
            files.verify(item)
            if (!complete) event("download", item = item)
        }
    }

    /** 大补丁需要用户同意流量消耗，即使生效方式是静默。 */
    private fun confirm(item: Release): Unit =
        publish(snapshot(item, UpdatePhase.AVAILABLE).copy(metered = files.metered), true)

    /** 手动触发时也展示静默补丁的执行结果。 */
    private fun present(item: Release): Boolean = manual || item.mode != PatchMode.SILENT

    private fun restart(item: Release): Unit =
        publish(snapshot(item, UpdatePhase.RESTART), present(item))

    private fun failure(item: Release?, message: String): Unit {
        val state = snapshot(item, UpdatePhase.ERROR).copy(message = message, mandatory = item?.full == true)
        publish(state, if (item == null) manual else present(item))
    }

    /** 所有展示决策在主线程合并通话状态。 */
    private fun publish(snapshot: UpdateState, display: Boolean): Unit {
        show = display && (!dismissed || snapshot.mandatory)
        mutable.value = snapshot.copy(visible = show && !inCall)
    }

    private fun snapshot(item: Release?, phase: UpdatePhase): UpdateState {
        if (item == null) return UpdateState(phase)
        return UpdateState(phase, item.version, item.versionName, item.patchVersion, item.mode,
            item.changelog, item.size, mandatory = item.mode == PatchMode.FORCE)
    }

    /** 独立上报，不记录异常原文，失败不干扰主流程。 */
    private fun event(
        name: String, reason: String = "", item: Release? = null,
        version: Long = item?.version ?: 0L, patch: Long = item?.patchVersion ?: 0L,
    ): Unit {
        if (!owner.isActive) return
        owner.launch(io) {
            try {
                transport.event(UpdateEvent(local.channel, installId, local.version, running,
                    name, reason, version, patch))
            } catch (_: IOException) {
                // 事件为尽力上报，离线时不阻塞安装。
            }
        }
    }
}
