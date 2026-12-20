package com.anki.loomi.model

import androidx.compose.runtime.Immutable

/** 三种授权互不替代，应用锁优先于内容验证。 */
enum class LockArea(val title: String) { App("恋屿"), Ledger("账本"), Album("相册") }

/** 仅在本设备保存开关和超时，默认不开启任何验证。 */
@Immutable
data class LockOptions(
    val app: Boolean = false,
    val ledger: Boolean = false,
    val album: Boolean = false,
    val delayMs: Long = 0,
    val previews: Boolean = true,
) {
    val protected: Boolean get() = app || ledger || album

    /** [area] 对应的独立开关。 */
    fun enabled(area: LockArea): Boolean = when (area) {
        LockArea.App -> app
        LockArea.Ledger -> ledger
        LockArea.Album -> album
    }
}

/** 只驻留进程内存。所有时间使用 elapsedRealtime，避免调整系统时间延长授权。 */
@Immutable
data class LockSession(
    val options: LockOptions = LockOptions(),
    val grants: Set<LockArea> = emptySet(),
    val epoch: Long = 0,
    val deadline: Long? = null,
) {
    val locked: Boolean get() = options.app && LockArea.App !in grants
    val notifications: Boolean get() = !locked && options.previews
    val widgets: Boolean get() = !locked

    /** 未配置的模块仍受应用锁控制。 */
    fun allowed(area: LockArea): Boolean = !locked && (!options.enabled(area) || area in grants)

    /** 系统选择器返回时只恢复发起操作所需的授权。 */
    fun missing(required: Set<LockArea>): LockArea? =
        if (locked) LockArea.App else required.firstOrNull { !allowed(it) }

    /** 拒绝来自旧身份、锁屏前或重新配置前的成功回调。 */
    fun grant(area: LockArea, challenge: Long): LockSession =
        if (challenge != epoch || !options.enabled(area) || (locked && area != LockArea.App)) this
        else copy(grants = grants + area)

    /** 重新配置时清除改动模块的授权；成功开启应用锁已验证本人。 */
    fun configure(next: LockOptions): LockSession {
        val retained = grants.filterTo(mutableSetOf()) { next.enabled(it) }
        if (next.app && !options.app) retained.add(LockArea.App)
        return LockSession(next, retained, epoch + 1)
    }

    /** 后台重复事件不能推迟原来的截止时刻。 */
    fun leave(now: Long): LockSession = if (!options.protected) this else
        copy(deadline = deadline ?: now + options.delayMs).expire(now)

    /** 切回前台和后台定时器共用同一截止判断。 */
    fun expire(now: Long): LockSession = if (deadline != null && now >= deadline) invalidate() else this

    /** 切回后撤销未到期的后台计时。 */
    fun resume(now: Long): LockSession = expire(now).copy(deadline = null)

    /** 锁屏、退出、重新登录与配对变化立即作废所有授权。 */
    fun invalidate(): LockSession = LockSession(options, epoch = epoch + 1)
}

/** 来自聊天、助手历史和快捷操作的同一来源必须遵循原模块的授权。 */
fun protectedSource(source: String): LockArea? = when (source) {
    "photo", "album", "memoir", "on_day" -> LockArea.Album
    "transaction", "transaction_batch", "receipt" -> LockArea.Ledger
    else -> null
}

/** 小账的旧版回答、流水批次和分析卡片可能没有显式来源字段。 */
fun ChatCard.protection(): LockArea? =
    protectedSource(source) ?: LockArea.Ledger.takeIf { bot == BotIdentity.Zhang }
