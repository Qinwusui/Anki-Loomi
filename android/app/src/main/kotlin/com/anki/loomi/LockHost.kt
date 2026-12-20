package com.anki.loomi

import android.app.Activity
import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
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

/** 一次系统挑战仅可兑现一次，且不得跨越身份切换或系统锁屏。 */
private class Challenge(val epoch: Long, val target: LockArea?, val change: LockOptions?) {
    val cancellation = CancellationSignal()
}

/** 选择器结果仅暂存在发起它的 Activity，不写入 Bundle，也不在锁定期间调用业务回调。 */
private class Picker(val code: Int, val owner: Long, val before: LockSession) {
    var deliver: (() -> Unit)? = null
}

/** 系统认证、选择器和窗口隐私均绑定同一个宿主。 */
internal class LockHost(private val activity: ComponentActivity, private val hang: @Composable () -> Unit) {
    private val keyguard: KeyguardManager get() = activity.getSystemService(KeyguardManager::class.java)
    private var challenge: Challenge? = null
    private var credential = false
    private var picker by mutableStateOf<Picker?>(null)
    private var cover: ComponentDialog? = null
    private val pendingDiscard = mutableSetOf<Int>()
    private val scopes = linkedMapOf<Any, LockArea>()

    /** 最上层受限页面决定选择器需要的模块，不累积本次使用中其他页面的授权。 */
    fun register(area: LockArea): () -> Unit {
        val ticket = Any()
        scopes[ticket] = area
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

    /** 设备凭据本身是系统 Activity，其暂停不能使发起挑战立即过期。 */
    fun stop(): Unit {
        if (!credential && !activity.isChangingConfigurations) {
            cancel()
            DeviceLock.leave()
        }
    }

    /** 在内容重新可见之前复核后台时限和锁屏。 */
    fun start(): Unit {
        if (keyguard.isDeviceLocked && !credential) DeviceLock.screenOff()
        DeviceLock.resume()
        window(DeviceLock.state.value)
        updatePicker()
    }

    /** ActivityResultRegistry 的系统选择器使用非负请求码。 */
    fun launching(code: Int): Unit {
        val state = DeviceLock.state.value
        if (code >= 0 && code != CREDENTIAL && state.options.protected && !state.locked) {
            val area = scopes.values.lastOrNull()
            val required = state.grants.filterTo(mutableSetOf()) { it == LockArea.App || it == area }
            pendingDiscard.remove(code)
            picker = Picker(code, DeviceLock.identity, state.copy(grants = required))
        }
    }

    /** 只有被遮住的选择器页面保留原注册，其他入口实时使用当前策略。 */
    fun display(state: LockSession): LockSession {
        val pending = picker ?: return state
        return if (pending.owner == DeviceLock.identity && state.missing(pending.before.grants) != null)
            pending.before else state
    }

    /** 返回 true 时结果已经接管，不能再次交给原注册。 */
    fun result(code: Int, result: Int, deliver: () -> Unit): Boolean {
        if (code == CREDENTIAL) {
            credential = false
            challenge?.let { finish(it, result == Activity.RESULT_OK) }
            return true
        }
        if (pendingDiscard.remove(code)) return true
        val pending = picker?.takeIf { it.code == code } ?: return false
        if (pending.owner != DeviceLock.identity) {
            abandon()
            return true
        }
        pending.deliver = deliver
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
        if (challenge != null || credential || !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        if (!keyguard.isDeviceSecure) {
            Toast.makeText(activity, "请先在系统设置中启用锁屏凭据", Toast.LENGTH_LONG).show()
            return
        }
        val request = Challenge(DeviceLock.state.value.epoch, area, change)
        challenge = request
        val title = if (area != null) "解锁${area.title}" else "确认更改恋屿隐私设置"
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val builder = BiometricPrompt.Builder(activity).setTitle(title)
                if (Build.VERSION.SDK_INT >= 30) {
                    builder.setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG or
                        BiometricManager.Authenticators.DEVICE_CREDENTIAL)
                } else builder.setDeviceCredentialAllowed(true)
                builder.build().authenticate(request.cancellation, activity.mainExecutor,
                    object : BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult): Unit =
                            finish(request, true)
                        override fun onAuthenticationError(errorCode: Int, errString: CharSequence): Unit =
                            finish(request, false)
                    })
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
        credential = false
        challenge = null
        if (activity.isDestroyed || activity.isFinishing || DeviceLock.state.value.epoch != request.epoch) return
        if (!success || keyguard.isDeviceLocked) {
            Toast.makeText(activity, "验证未完成，可以重新验证", Toast.LENGTH_SHORT).show()
            return
        }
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
