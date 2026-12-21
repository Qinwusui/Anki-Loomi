package com.anki.loomi.sync

import com.anki.loomi.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 一个会话只有一个白板收发器。界面退出后继续提交已落笔的编辑，投票由界面协程单独管理。 */
class BoardRoom internal constructor(
    private val host: CoroutineScope,
    private val who: Membership,
    private val session: String,
    initial: BoardBook,
    private val guard: suspend () -> Unit,
    private val persist: suspend (BoardBook, BoardBook) -> Unit,
    private val request: suspend (BoardRequest) -> BoardPage,
) {
    private val content = MutableStateFlow(initial)
    private val writable = MutableStateFlow(false)
    private val feedback = MutableStateFlow("")
    private val signal = Channel<Unit>(Channel.CONFLATED)
    private val edits = Channel<(BoardBook) -> BoardBook>(Channel.UNLIMITED)
    private val disk = Mutex()
    private var saved = initial
    private val relay = BoardRelay(who, { q ->
        checkActive()
        val reply = request(q)
        checkActive()
        reply
    }, { content.value }, ::save)
    val book: StateFlow<BoardBook> = content.asStateFlow()
    val online: StateFlow<Boolean> = writable.asStateFlow()
    val notice: StateFlow<String> = feedback.asStateFlow()

    /** 组合键和令牌同时约束，阻止旧弹窗复用已退出的账号。 */
    fun matches(member: Membership, sid: String): Boolean =
        host.isActive && who.key == member.key && session == sid && member.writable

    /** 外发、保存等可挂起边界都重新核对授权。 */
    suspend fun checkActive(): Unit {
        host.ensureActive()
        guard()
    }

    /** 不在网络请求期间持有数据库锁，持久化失败保留输入供原样重试。 */
    private suspend fun save(change: (BoardBook) -> BoardBook): Unit = disk.withLock {
        checkActive()
        val before = content.value
        val next = change(before)
        if (next != saved) {
            try {
                persist(saved, next)
                saved = next
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (before.rows == next.rows) content.value = next
                feedback.value = "本机保存失败，请检查空间并重试，暂勿退出"
                throw e
            }
        }
        checkActive()
        content.value = next
        val appended = next.rows.drop(before.rows.size)
        for (row in appended) {
            if (row.op.kind !in setOf(BoardKind.Draw, BoardKind.Undo, BoardKind.Erase)) continue
            if (next.rows.lastOrNull { it.seq < row.seq && it.op.board == row.op.board }?.op?.kind == BoardKind.Ask) {
                feedback.value = "画面已变化，原清空请求已失效"
                break
            }
        }
    }

    /** 只接收应用内确定性变换，不在回调里发网络请求。 */
    fun edit(change: (BoardBook) -> BoardBook): Unit {
        if (host.isActive) edits.trySend(change)
    }

    /** 即时投票不写入发件箱，也不替用户确认重连后的新版本。 */
    suspend fun vote(op: BoardOp): Unit {
        if (!online.value) return
        try { relay.exchange(op) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            feedback.value = "未能确认，画面或连接可能已变化，请核对后重试"
            refresh()
        }
    }

    /** 合并失效事件。 */
    fun refresh(): Unit { signal.trySend(Unit) }

    /** 软件键盘关闭、切后台不影响已保存草稿。连接丢失立即终止本轮补传。 */
    internal suspend fun run(connected: Flow<Boolean>): Unit = coroutineScope {
        launch {
            for (change in edits) {
                try {
                    feedback.value = ""
                    save(change)
                    refresh()
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) {
                    if (feedback.value.isEmpty()) feedback.value = "画面已变化，请核对后重试"
                }
            }
        }
        connected.collectLatest { online ->
            writable.value = false
            if (!online) return@collectLatest
            if (book.value.drafts.isEmpty() && book.value.rows.isEmpty()) signal.receive()
            while (isActive) {
                try {
                    save { it }
                    relay.exchange()
                    writable.value = true
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    writable.value = false
                    if (e is RequestFailure && e.status == 404) {
                        try { save { it.copy(supported = false) } }
                        catch (cancel: CancellationException) { throw cancel }
                        catch (_: Exception) { /* 保留本机输入和保存失败提示。 */ }
                    }
                }
                withTimeoutOrNull(if (writable.value) 60_000L else 10_000L) { signal.receive() }
            }
        }
    }
}
