package com.anki.loomi.designsystem

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.compositionLocalOf
import com.anki.loomi.model.LockArea
import com.anki.loomi.model.LockOptions
import com.anki.loomi.model.LockSession

/** 只读授权快照；系统认证与设置写入都由宿主执行。 */
val LocalLock: ProvidableCompositionLocal<LockSession> = compositionLocalOf { LockSession() }
val LocalUnlock: ProvidableCompositionLocal<(LockArea) -> Unit> = compositionLocalOf { {} }
val LocalConfigureLock: ProvidableCompositionLocal<(LockOptions) -> Unit> = compositionLocalOf { {} }

/** 只有当前实际使用系统选择器的模块参与返回验证，其他模块的历史授权不恢复。 */
val LocalPickerScope: ProvidableCompositionLocal<(LockArea) -> (() -> Unit)> = compositionLocalOf { { {} } }

/** 当前页面离开组合时移除登记，未受保护的页面不登记。 */
@Composable
fun PickerScope(area: LockArea?): Unit {
    if (area == null || !LocalLock.current.options.enabled(area)) return
    val register = LocalPickerScope.current
    DisposableEffect(register, area) {
        val release = register(area)
        onDispose(release)
    }
}

/** 拒绝时不组合受限内容，不加载明细、创建导出器或注册预览回调。 */
@Composable
fun needsUnlock(area: LockArea?): Boolean {
    if (area == null || LocalLock.current.allowed(area)) return false
    val request = LocalUnlock.current
    Action("验证后查看${area.title}", "lock.unlock.$area") { request(area) }
    return true
}

/** 跨页面的弹层入口必须提供取消出口，避免验证失败后卡在原页面。 */
@Composable
fun ProtectedSheet(area: LockArea?, close: () -> Unit, content: @Composable () -> Unit): Unit {
    if (area == null || LocalLock.current.allowed(area)) {
        PickerScope(area)
        content()
    }
    else FluentSheet(area.title, close) {
        Column {
            needsUnlock(area)
            Action("返回", "lock.cancel.$area", onClick = close)
        }
    }
}
