package com.anki.loomi.sync

import android.os.SystemClock
import androidx.compose.runtime.Immutable
import com.anki.loomi.model.*
import com.anki.loomi.model.now as wallClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 倒计时使用服务器时间和单调时钟，断线不重置，也不依据本地到点发放打卡凭证。 */
@Immutable
data class FocusView(
    val state: DuoState? = null, val online: Boolean = false, val missing: Boolean = false, val stamp: Long = 0,
) {
    /** 秒级估计只用于显示和到点重查。 */
    fun now(elapsed: Long = SystemClock.elapsedRealtime() / 1000): Long =
        state?.let { it.now + (elapsed - stamp).coerceAtLeast(0) } ?: wallClock()
}

/** 与配对连接同生共死。网络命令串行，换号或断线可以立即废弃在途回执。 */
internal class FocusRelay(
    private val fetch: suspend (String, DuoRequest) -> DuoState,
    private val valid: suspend (Membership, String) -> Boolean,
    private val elapsed: () -> Long = { SystemClock.elapsedRealtime() / 1000 },
) {
    private class Owner(val who: Membership, val session: String)
    @Volatile private var owner: Owner? = null
    private val gate = Mutex()
    private val active = MutableStateFlow<List<Entry>>(emptyList())
    val focus = active.asStateFlow()
    private val current = MutableStateFlow(FocusView())
    val view = current.asStateFlow()

    /** 隔离新登录和旧连接，不在离线状态排队重放。 */
    @Synchronized fun reset(who: Membership?, session: String): Unit {
        owner = who?.takeIf { it.writable && session.isNotBlank() }?.let { Owner(it, session) }
        current.value = FocusView()
        active.value = emptyList()
    }

    /** 保留计时到原终点，撤销未确认操作入口。 */
    @Synchronized fun offline(): Unit {
        owner = owner?.let { Owner(it.who, it.session) }
        current.value = current.value.copy(online = false)
    }

    /** 旧服事件仅兼容个人计时，不能写入双人状态。 */
    @Synchronized fun legacy(rows: List<Entry>): Unit {
        val person = owner?.who ?: return
        if (current.value.missing) active.value = rows.filter {
            (it.userId == person.uid || it.userId == person.pair.partnerId) && it.endsAt > wallClock()
        }
    }

    /** 过期立即撤下；仅发起只读查询，不提交打卡。 */
    @Synchronized fun tick(): Boolean {
        val v = current.value
        val now = v.now(elapsed())
        val remaining = active.value.filter { it.endsAt > now }
        active.value = remaining
        val r = v.state ?: return false
        val invite = r.invite?.takeIf { it.expires > now }
        if (remaining == r.active && invite == r.invite) return false
        val mine = remaining.firstOrNull { it.id == r.mine }
        current.value = v.copy(state = r.copy(active = remaining, invite = invite,
            mine = mine?.id.orEmpty(), mode = if (mine == null) DuoMode.Idle else r.mode))
        return true
    }

    /** 接口缺失只在只读探测时确认，写入失败绝不改投旧接口。 */
    suspend fun submit(session: String, command: DuoRequest): DuoState? =
        exchange(session, command, false)

    /** 仅连接作用域的首次读取和持续轮询能恢复在线写入。单次 HTTP 刷新只核对快照。 */
    suspend fun refreshLive(session: String, pair: String): DuoState? =
        exchange(session, DuoRequest(pair, DuoAction.Read), true)

    private suspend fun exchange(session: String, command: DuoRequest, live: Boolean): DuoState? {
        val expected = owner ?: throw CancellationException()
        return gate.withLock {
            checkOwner(expected, session, command.couple)
            if (command.action != DuoAction.Read) check(current.value.online && !current.value.missing)
            val result = try {
                fetch(session, command)
            } catch (e: RequestFailure) {
                if (command.action != DuoAction.Read || e.status != 404) throw e
                null
            }
            checkOwner(expected, session, command.couple)
            synchronized(this) {
                if (owner !== expected) throw CancellationException()
                val online = live || current.value.online
                if (result == null) {
                    if (!current.value.missing) active.value = emptyList()
                    current.value = FocusView(online = online, missing = true)
                } else {
                    require(result.couple == command.couple)
                    val mine = result.active.singleOrNull { it.userId == expected.who.uid }
                    require(result.mine == mine?.id.orEmpty() && (mine == null) == (result.mode == DuoMode.Idle))
                    active.value = result.active
                    current.value = FocusView(result, online = online, stamp = elapsed())
                }
            }
            result
        }
    }

    private suspend fun checkOwner(expected: Owner, session: String, pair: String): Unit {
        currentCoroutineContext().ensureActive()
        if (expected.who.pair.id != pair || session != expected.session ||
            !valid(expected.who, session) || owner !== expected) throw CancellationException()
    }
}
