package com.anki.loomi

import android.app.Activity
import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.Bundle
import androidx.annotation.RequiresApi
import android.os.CancellationSignal
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.ui.platform.ComposeView
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.LockArea
import com.anki.loomi.model.LockOptions
import com.anki.loomi.model.LockSession

private const val CREDENTIAL = 6012
private const val REJECTED_PICKERS = "lock.rejectedPickers"

/** 平台认证是唯一能够报告成功的边界，结果须回到原宿主主线程。 */
private typealias Prompt = (String, CancellationSignal, (Boolean) -> Unit) -> Unit

@RequiresApi(29)
@Suppress("DEPRECATION")
private fun ComponentActivity.systemPrompt(title: String, signal: CancellationSignal, complete: (Boolean) -> Unit): Unit {
    val builder = BiometricPrompt.Builder(this).setTitle(title)
    if (Build.VERSION.SDK_INT >= 30) {
        builder.setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG or
            BiometricManager.Authenticators.DEVICE_CREDENTIAL)
    } else builder.setDeviceCredentialAllowed(true)
    builder.build().authenticate(signal, mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult): Unit = complete(true)
        override fun onAuthenticationError(errorCode: Int, errString: CharSequence): Unit = complete(false)
    })
}

/** 一次系统挑战仅可兑现一次，且不得跨越身份切换或系统锁屏。 */
private class Challenge(val before: LockSession, val target: LockArea?, val change: LockOptions?) {
    val epoch: Long get() = before.epoch
    var suspended = false
    var deferred: Boolean? = null
    val cancellation = CancellationSignal()
}

/** 选择器结果仅暂存在发起它的 Activity，不写入 Bundle，也不在锁定期间调用业务回调。 */
private class Picker(val code: Int, val registryCode: Int, val owner: Long, val before: LockSession) {
    var deliver: (() -> Unit)? = null
}

/** 普通请求可并存，只记录发起会话和系统码对应的原注册。 */
private class OrdinaryRequest(val owner: Long, val registryCode: Int)

/** 系统认证、选择器和窗口隐私均绑定同一个宿主。 */
internal class LockHost(
    private val activity: ComponentActivity,
    private val prompt: Prompt? = null,
    private val hang: @Composable () -> Unit,
) {
    private val keyguard: KeyguardManager get() = activity.getSystemService(KeyguardManager::class.java)
    private var challenge: Challenge? = null
    private var credential = false
    private var stopped = false
    private var picker by mutableStateOf<Picker?>(null)
    private var cover: ComponentDialog? = null
    private val ordinary = mutableMapOf<Int, OrdinaryRequest>()
    private val pendingDiscard = mutableSetOf<Int>()
    private val scopes = linkedMapOf<Any, Set<LockArea>>()

    /** 最上层受限页面决定选择器需要的模块，不累积本次使用中其他页面的授权。 */
    fun register(area: LockArea): () -> Unit = registerAreas(setOf(area))

    /** 一次备份可以同时包含账本和相册，返回时逐项重验。 */
    fun registerAreas(areas: Set<LockArea>): () -> Unit {
        val ticket = Any()
        scopes[ticket] = areas
        return { scopes.remove(ticket) }
    }

    /** Android 13 起只禁用最近任务缩略图。旧系统须在系统拍摄快照前置安全标记。 */
    fun window(state: LockSession): Unit {
        if (Build.VERSION.SDK_INT >= 33) activity.setRecentsScreenshotEnabled(!state.options.protected)
        else if (state.options.protected) activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (challenge?.epoch?.let { it != state.epoch } == true) cancel()
        if (picker?.owner?.let { it != DeviceLock.identity } == true) abandon()
    }

    /** BiometricPrompt 也可切换全屏 PIN。挑战仍在时不得取消，后台始终隐藏内容。 */
    fun stop(): Unit {
        stopped = true
        if (activity.isChangingConfigurations) return
        val request = challenge
        if (request == null) DeviceLock.leave()
        else {
            request.suspended = true
            DeviceLock.suspendForPrompt()
        }
    }

    /** 前台先检查锁屏、身份与时限，之后才可兑现系统先行返回的结果。 */
    fun start(): Unit {
        stopped = false
        if (keyguard.isDeviceLocked) DeviceLock.screenOff()
        DeviceLock.resume()
        window(DeviceLock.state.value)
        val request = challenge
        request?.deferred?.let { finish(request, it) }
        updatePicker()
    }

    /** 重建只有请求码可恢复，原宿主身份和用户确认无法证明，故只能拒收。 */
    fun save(out: Bundle): Unit {
        val blocked = pendingDiscard.toMutableSet()
        blocked.addAll(ordinary.keys)
        picker?.let { blocked.add(it.code) }
        out.putIntArray(REJECTED_PICKERS, blocked.toIntArray())
    }

    /** 先拦截旧注册的 URI，再允许新页面显式发起新的选择。 */
    fun restore(saved: Bundle?): Unit {
        saved?.getIntArray(REJECTED_PICKERS)?.forEach { pendingDiscard.add(it) }
    }

    /**
     * ActivityResultRegistry 会复用注册请求码。若旧结果仍在路上，使用独立系统码，
     * 不删除旧拒收标记。未保护且无冲突时完整沿用系统路由，启动失败也不替换原请求。
     */
    fun launch(registryCode: Int, start: (Int) -> Unit): Unit {
        if (registryCode < 0 || registryCode == CREDENTIAL) return start(registryCode)
        val state = DeviceLock.state.value
        fun inUse(code: Int) = code in pendingDiscard || code in ordinary || picker?.code == code
        // AndroidX 的注册从 65536 起，系统凭据码为 6012，映射优先使用两者间的空闲区间。
        var code = if (inUse(registryCode)) 8192 else registryCode
        while (inUse(code)) code++
        if (!state.options.protected) {
            val request = OrdinaryRequest(DeviceLock.identity, registryCode)
            start(code)
            ordinary[code] = request
            return
        }
        val areas = scopes.values.lastOrNull().orEmpty()
        val required = state.grants.filterTo(mutableSetOf()) { it == LockArea.App || it in areas }
        val request = Picker(code, registryCode, DeviceLock.identity, state.copy(grants = required))
        start(code)
        if (state.locked) {
            pendingDiscard.add(code)
            return
        }
        if (picker != null) abandon()
        picker = request
    }

    /** 只有被遮住的选择器页面保留原注册，其他入口实时使用当前策略。 */
    fun display(state: LockSession): LockSession {
        val pending = picker ?: return state
        return if (pending.owner == DeviceLock.identity && state.missing(pending.before.grants) != null)
            pending.before else state
    }

    /** 返回 true 时结果已经接管，不能再次交给原注册。 */
    fun result(code: Int, result: Int, deliver: (Int) -> Unit): Boolean {
        if (code == CREDENTIAL) {
            if (!credential) return true
            credential = false
            challenge?.let { finish(it, result == Activity.RESULT_OK) }
            return true
        }
        if (pendingDiscard.remove(code)) return true
        ordinary.remove(code)?.let { request ->
            // 未保护时发起的请求没有验证范围，换号或开启保护后须重新选择。
            if (request.owner != DeviceLock.identity || DeviceLock.state.value.options.protected) return true
            if (request.registryCode == code) return false
            deliver(request.registryCode)
            return true
        }
        // 系统有时可恢复注册而未能恢复本宿主标记，保护开启时仍拒收来源不明的结果。
        val pending = picker?.takeIf { it.code == code } ?: return DeviceLock.state.value.options.protected
        if (pending.owner != DeviceLock.identity) {
            abandon()
            return true
        }
        pending.deliver = { deliver(pending.registryCode) }
        updatePicker()
        return true
    }

    /** 单独的安全窗口完全覆盖原页面和已打开的弹层，保留系统结果的接收者。 */
    fun updatePicker(): Unit {
        val pending = picker ?: return
        if (pending.owner != DeviceLock.identity) return abandon()
        val missing = DeviceLock.state.value.missing(pending.before.grants)
        if (missing == null) {
            cover?.dismiss()
            cover = null
            val apply = pending.deliver ?: return
            picker = null
            apply()
        } else if (cover == null && !activity.isFinishing && !activity.isDestroyed) {
            val dialog = ComponentDialog(activity, android.R.style.Theme_Material_Light_NoActionBar_Fullscreen)
            dialog.setCancelable(false)
            dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            dialog.setContentView(ComposeView(activity).apply {
                setContent {
                    val state by DeviceLock.state.collectAsStateWithLifecycle()
                    FluentGlassTheme {
                        val area = state.missing(pending.before.grants)
                        if (area != null) LockScreen(area, ::unlock, hang, ::abandon)
                    }
                }
            })
            dialog.show()
            cover = dialog
        }
    }

    /** 放弃时不回放外部数据，随后正常显示当前锁页。 */
    fun abandon(): Unit {
        picker?.takeIf { it.deliver == null }?.let { pendingDiscard.add(it.code) }
        picker = null
        cover?.dismiss()
        cover = null
    }

    fun destroy(): Unit {
        cancel()
        abandon()
        pendingDiscard.addAll(ordinary.keys)
        ordinary.clear()
    }

    private fun cancel(): Unit {
        val former = challenge
        challenge = null
        former?.cancellation?.cancel()
    }

    /** 受保护内容只能由本人主动请求系统认证。 */
    fun unlock(area: LockArea): Unit = authenticate(area, null)

    /** 关闭、切换锁与延长超时也须验证。只隐藏通知预览无需先设置锁屏。 */
    fun configure(next: LockOptions): Unit {
        val old = DeviceLock.state.value.options
        if (old == next) return
        if (old.copy(previews = next.previews) == next && (!next.previews || !old.protected)) {
            DeviceLock.configure(next)
        } else authenticate(null, next)
    }

    @Suppress("DEPRECATION")
    private fun authenticate(area: LockArea?, change: LockOptions?): Unit {
        if (stopped || credential || !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        // 个别系统切换到凭据后不返回取消事件，用户再次主动验证时撤销旧请求。
        if (challenge?.suspended == true) cancel()
        if (challenge != null) return
        if (!keyguard.isDeviceSecure) {
            Toast.makeText(activity, "请先在系统设置中启用锁屏凭据", Toast.LENGTH_LONG).show()
            return
        }
        val request = Challenge(DeviceLock.state.value, area, change)
        challenge = request
        val title = if (area != null) "解锁${area.title}" else "确认更改恋屿隐私设置"
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val complete = { success: Boolean -> finish(request, success) }
                if (prompt != null) prompt.invoke(title, request.cancellation, complete)
                else activity.systemPrompt(title, request.cancellation, complete)
            } else {
                val intent = keyguard.createConfirmDeviceCredentialIntent(title, null)
                if (intent == null) finish(request, false)
                else {
                    credential = true
                    activity.startActivityForResult(intent, CREDENTIAL)
                }
            }
        } catch (_: ActivityNotFoundException) {
            finish(request, false)
        } catch (_: SecurityException) {
            finish(request, false)
        }
    }

    private fun finish(request: Challenge, success: Boolean): Unit {
        if (request !== challenge) return
        if (stopped) {
            if (request.deferred == null) request.deferred = success
            return
        }
        credential = false
        challenge = null
        if (activity.isDestroyed || activity.isFinishing || DeviceLock.state.value.epoch != request.epoch) return
        if (!success || keyguard.isDeviceLocked) {
            Toast.makeText(activity, "验证未完成，可以重新验证", Toast.LENGTH_SHORT).show()
            return
        }
        if (request.suspended) DeviceLock.restoreAfterPrompt(request.before)
        request.target?.let { DeviceLock.grant(it, request.epoch) }
        request.change?.let { DeviceLock.configure(it) }
        window(DeviceLock.state.value)
        updatePicker()
    }
}

/** 锁页不展示身份、消息或通话对象，保留挂断入口。 */
@Composable
internal fun LockScreen(area: LockArea, unlock: (LockArea) -> Unit, hang: @Composable () -> Unit,
    abandon: (() -> Unit)? = null): Unit {
    Surface(Modifier.fillMaxSize().testTag("lock.screen")) {
        Box(Modifier.safeDrawingPadding(), contentAlignment = Alignment.Center) {
            Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Heading("${area.title}已锁定")
                Muted("请用系统生物识别或锁屏凭据验证")
                Action("解锁${area.title}", "lock.unlock.$area") { unlock(area) }
                if (abandon != null) Action("放弃本次选择", "lock.abandon", onClick = abandon)
                hang()
            }
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun LockScreenPreview(): Unit {
    FluentGlassTheme { LockScreen(LockArea.App, {}, {}) }
}
