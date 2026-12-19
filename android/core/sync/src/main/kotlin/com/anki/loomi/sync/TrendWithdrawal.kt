package com.anki.loomi.sync

import com.anki.loomi.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** 未收到可验证回执时不宣称已关闭。 */
enum class WithdrawalPhase { Sending, Unconfirmed }

/** 仅保留这次操作的作用域，不持有精确地点或距离样本。 */
class WithdrawalStatus internal constructor(
    internal val key: String,
    internal val login: String,
    internal val round: String,
    val phase: WithdrawalPhase,
) {
    /** 切号、会话替换与冷静期均不能继承原操作。 */
    fun matches(member: Membership, session: Session?): Boolean =
        member.writable && member.key == key && session?.user?.id == member.uid && session.sessionId == login
}

/** 用户确认的撤回属于应用登录会话，离开地图或首页只停止读取，不撤销已提交的决定。 */
class TrendWithdrawal internal constructor(
    private val scope: CoroutineScope,
    private val member: StateFlow<Membership>,
    private val sessions: Flow<Session?>,
    private val remote: suspend (String, Membership, MeetingRequest?) -> MeetingState,
) {
    private val current = MutableStateFlow<WithdrawalStatus?>(null)
    val status: StateFlow<WithdrawalStatus?> = current.asStateFlow()

    /** 仅发送一次。丢失回执时重新读取，禁止自动重放清除指令。 */
    fun stop(login: String, command: MeetingRequest): Job? {
        val owner = member.value
        if (!scope.isActive || !owner.writable || owner.uid != command.userId || owner.pair.id != command.coupleId ||
            command.action != MeetingAction.Disable || command.round.isBlank() || login.isBlank()) return null
        val ticket = WithdrawalStatus(owner.key, login, command.round, WithdrawalPhase.Sending)
        val previous = current.value
        if (previous?.phase == WithdrawalPhase.Sending && previous.login == login && previous.key == owner.key) return null
        if (!current.compareAndSet(previous, ticket)) return null
        return scope.launch withdrawal@{
            try {
                if (!ticket.matches(member.value, sessions.first())) return@withdrawal
                // 离开页面不取消 I/O，退出当前登录或配对则立即联动取消。
                val guard = launch {
                    combine(member, sessions, ticket::matches).first { !it }
                    this@withdrawal.cancel()
                }
                try {
                    val receipt = try {
                        remote(login, owner, command)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        remote(login, owner, null)
                    }
                    ensureActive()
                    if (ticket.matches(member.value, sessions.first()) && receipt.trendMine && receipt.round == ticket.round) {
                        uncertain(ticket)
                    }
                } finally {
                    guard.cancel()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                ensureActive()
                uncertain(ticket)
            } finally {
                current.compareAndSet(ticket, null)
            }
        }
    }

    /** 仅当前登录读到已撤回或已换轮次，才清除未确认提示。 */
    fun checked(login: String, result: MeetingState): Unit {
        val pending = current.value ?: return
        if (pending.phase == WithdrawalPhase.Unconfirmed && login == pending.login &&
            result.userId + "/" + result.coupleId == pending.key && (!result.trendMine || result.round != pending.round)) {
            current.compareAndSet(pending, null)
        }
    }

    private fun uncertain(ticket: WithdrawalStatus) {
        current.compareAndSet(ticket, WithdrawalStatus(ticket.key, ticket.login, ticket.round, WithdrawalPhase.Unconfirmed))
    }
}
