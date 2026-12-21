package com.anki.loomi.anniversary

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.Sync
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.distinctUntilChanged

/** 同意与打卡携带所见计划，投入带有唯一操作 ID 和账本版本。 */
sealed interface HabitIntent {
    data object Refresh : HabitIntent
    data object Reviewed : HabitIntent
    /** 仅能在本人实际看到该版小屋后确认。 */
    data class CottageReviewed(val couple: String, val viewer: String, val revision: Long) : HabitIntent
    data class Add(val rule: HabitRule) : HabitIntent
    data class Invite(val id: String, val row: Habit, val points: Int) : HabitIntent
    data class Change(val row: Habit, val action: HabitAction, val date: LocalDate? = null) : HabitIntent
    /** 绑定当前确认页的双方身份、积分版本和唯一操作号。 */
    data class Exchange(val couple: String, val viewer: String, val revision: Long, val id: String, val order: CouponOrder) : HabitIntent
    /** 锁定养护日或购买报价，切换登录或配对后不能提交。 */
    data class Visit(val couple: String, val viewer: String, val revision: Long, val id: String, val order: CottageOrder) : HabitIntent
    data class Give(val id: String, val revision: Long, val amount: Long) : HabitIntent
}

/** 只有已联网并核对会话时才有共享账本。 */
@Immutable
data class HabitState(
    val ready: Boolean = false, val busy: Boolean = false, val local: List<Habit> = emptyList(),
    val book: HabitBook? = null, val problem: String = "", val now: Instant = Instant.now(),
    val saved: Long = 0, val failure: String = "", val cottageReview: Boolean = false,
) {
    /** 冲突等待本人核对，网络错误可在重新读取后单独消除。 */
    val issue: String get() = problem.ifEmpty { failure }

    /** 只展示发给本人的邀请。 */
    fun inbox(uid: String): List<Habit> = book?.items.orEmpty().filter { it.start.isEmpty() && it.owner != uid }

    /** 首页只展示今天仍可签的数量。 */
    fun due(uid: String): Int = (local + book?.items.orEmpty()).count { row ->
        val day = row.day(now)
        day != null && row.canMark(uid, day, day)
    }
}

/** 归属生活页 MVI 生命周期。断线后不保留共享内容，也不排队重试。 */
internal class HabitController(
    private val api: Api, private val sync: Sync, private val state: () -> HabitState,
    private val update: (HabitState.() -> HabitState) -> Unit, private val notice: (String) -> Unit,
    private val task: (suspend CoroutineScope.() -> Unit) -> Job,
    private val clock: () -> Instant = Instant::now,
) {
    private val member = sync.member.value
    private var session = ""
    private var watcher: Job? = null
    private var work: Job? = null
    private var connected = false
    private var remote = false
    private var pending = false
    // 前台切换只保留同一登录下的待核对标记，不保留积分或共享内容。
    private data class Review(val session: String, val cottage: Boolean)
    private var review: Review? = null

    /** 回执不明时从待处理回原页核对，不自动重发或重新确认。 */
    private fun requireReview(cottage: Boolean): Unit {
        // 打卡或投入的冲突也不能覆盖仍待本人核对的小屋回执。
        val needsCottage = cottage || review == Review(session, true)
        review = Review(session, needsCottage)
        update {
            copy(cottageReview = needsCottage, problem = if (needsCottage) "请刷新并核对养护和购买明细，变更后需重新确认"
                else "记录或积分已变化，请核对最新明细")
        }
    }

    private fun active(): Boolean = session.isNotBlank() && sync.member.value.key == member.key && sync.member.value.writable

    /** 共享家务也可能改变可用积分。 */
    fun start(id: String): Unit {
        stop()
        session = id
        if (!active()) return
        val previous = review
        if (previous?.session == id) requireReview(previous.cottage) else review = null
        watcher = task {
            launch {
                api.events.collect {
                    if ((it.type == "habits.changed" || it.type == "chores.changed") &&
                        (it.couple_id.isBlank() || it.couple_id == member.pair.id)) dispatch(HabitIntent.Refresh)
                }
            }
            launch {
                while (isActive) {
                    delay(60_000)
                    update { copy(now = clock()) }
                }
            }
            api.cardOnline.distinctUntilChanged().collect {
                connected = it
                if (!it) {
                    if (remote) {
                        work?.cancel()
                        if (review == Review(session, true)) requireReview(true)
                        remote = false
                        pending = false
                        update { copy(busy = false) }
                    }
                    update { copy(book = null) }
                }
                dispatch(HabitIntent.Refresh)
            }
        }
    }

    /** 前台退出后清理会话快照。 */
    fun stop(): Unit {
        watcher?.cancel()
        work?.cancel()
        session = ""
        connected = false
        remote = false
        pending = false
        update { HabitState(saved = saved) }
    }

    /** 私人目标、历史与奖励文本不经网络。 */
    private suspend fun local(intent: HabitIntent): Unit {
        val now = clock()
        val rows = sync.editHabits(member.key, session) { old ->
            when (intent) {
                HabitIntent.Refresh -> old
                is HabitIntent.Add -> {
                    val today = now.atZone(ZoneId.of(intent.rule.zone)).toLocalDate()
                    require(intent.rule.valid(today))
                    old + Habit(messageKey(), member.uid, intent.rule, today.toString())
                }
                is HabitIntent.Change -> {
                    require(intent.row in old)
                    val today = requireNotNull(intent.row.day(now))
                    val next = intent.row.localChange(intent.action, intent.date ?: today, today, now.epochSecond)
                    old.map { if (it == intent.row) next else it }
                }
                HabitIntent.Reviewed, is HabitIntent.CottageReviewed, is HabitIntent.Visit, is HabitIntent.Exchange, is HabitIntent.Give, is HabitIntent.Invite -> error("不支持本机写入")
            }
        }
        currentCoroutineContext().ensureActive()
        if (!active()) return
        update { copy(ready = true, local = rows, now = now, saved = if (intent == HabitIntent.Refresh) saved else saved + 1) }
        if (intent != HabitIntent.Refresh) notice("已存本机，可查看记录")
    }

    /** 版本冲突只重读，保持原确认失效。 */
    private suspend fun read(change: HabitChange?): Unit {
        remote = true
        // 发送后可能在任意挂起点失去回执。先记待核对，退出前台时只保留会话标记。
        if (change?.action == HabitAction.Cottage) review = Review(session, true)
        var conflict = false
        val result = try {
            if (change == null) api.habits(session) else api.changeHabit(change, session)
        } catch (e: RequestFailure) {
            if (change == null || e.status != 409) throw e
            currentCoroutineContext().ensureActive()
            conflict = true
            requireReview(change.action == HabitAction.Cottage)
            api.habits(session)
        }
        currentCoroutineContext().ensureActive()
        require(active() && connected && result.couple == member.pair.id && result.items.none { it.local })
        val wallet = result.coupons
        require(wallet == null || wallet.viewer == member.uid)
        require(result.cottage == null || wallet != null)
        if (!conflict && change?.action == HabitAction.Cottage) {
            require(result.confirmsCottage(change))
        }
        if (!conflict && change?.action == HabitAction.Coupon) {
            require(result.revision == change.revision + 1 && wallet != null && wallet.confirms(change))
        }
        result.items.forEach { if (it.start.isNotEmpty()) LocalDate.parse(it.start) }
        val savedChange = change != null && !conflict
        if (savedChange && change.action == HabitAction.Cottage) review = null
        update {
            copy(book = result, now = clock(), saved = if (savedChange) saved + 1 else saved,
                failure = "")
        }
        if (savedChange) notice("已同步，可查看记录")
    }

    /** 拒绝过期确认，刷新事件合并为一次重读。 */
    fun dispatch(intent: HabitIntent): Unit {
        if (!active()) return
        val s = state()
        if (s.busy) {
            if (intent == HabitIntent.Refresh) pending = true
            return
        }
        if (!s.ready && intent != HabitIntent.Refresh) return
        val pair = member.pair.id
        val cmd = when (intent) {
            HabitIntent.Reviewed, is HabitIntent.CottageReviewed -> {
                val book = s.book ?: return
                if (!connected || s.failure.isNotEmpty() || review?.session != session) return
                if (intent is HabitIntent.CottageReviewed) {
                    if (!s.cottageReview || book.cottage == null || book.coupons?.viewer != member.uid ||
                        book.couple != pair || intent.couple != pair || intent.viewer != member.uid ||
                        intent.revision != book.revision) return
                } else if (s.cottageReview) return
                review = null
                update { copy(problem = "", cottageReview = false) }
                return
            }
            HabitIntent.Refresh, is HabitIntent.Add -> null
            is HabitIntent.Visit -> {
                val book = s.book ?: return
                if (s.issue.isNotEmpty() || intent.couple != pair || intent.viewer != member.uid ||
                    book.coupons?.viewer != member.uid || intent.revision != book.revision ||
                    !book.permitsCottage(intent.id, intent.order)) return
                HabitChange(pair, intent.id, intent.revision, HabitAction.Cottage, cottage = intent.order)
            }
            is HabitIntent.Exchange -> {
                val book = s.book ?: return
                val wallet = book.coupons ?: return
                if (s.issue.isNotEmpty() || intent.couple != pair || intent.viewer != member.uid ||
                    wallet.viewer != member.uid || intent.revision != book.revision ||
                    !wallet.permits(intent.id, intent.order, book.available)) return
                HabitChange(pair, intent.id, intent.revision, HabitAction.Coupon, coupon = intent.order)
            }
            is HabitIntent.Give -> {
                if (s.book?.revision != intent.revision || intent.amount !in 1L..s.book.available) return
                HabitChange(pair, intent.id, intent.revision, HabitAction.Give, amount = intent.amount)
            }
            is HabitIntent.Invite -> {
                if (intent.row !in s.local || intent.points !in 0..100) return
                HabitChange(pair, intent.id, 0, HabitAction.Invite, rule = intent.row.rule.copy(points = intent.points))
            }
            is HabitIntent.Change -> {
                val row = intent.row
                if (row.local) {
                    if (row !in s.local) return
                    null
                } else {
                    if (row !in s.book?.items.orEmpty()) return
                    HabitChange(pair, row.id, row.revision, intent.action, intent.date?.toString().orEmpty())
                }
            }
        }
        if (cmd != null && (s.book == null || !connected)) return
        // 本机刷新可能失败并留下旧账本。必须等服务端新快照到达后才清除其过期提示。
        update { copy(busy = true, failure = if (book == null) "" else failure) }
        remote = cmd != null
        work = task {
            try {
                if (cmd == null) local(intent)
                if (connected && (cmd != null || intent == HabitIntent.Refresh)) read(cmd)
            } catch (e: CancellationException) {
                // 请求自身先取消时也不能以写入前的快照确认。宿主取消由断线或重启分支恢复。
                if (isActive && intent is HabitIntent.Visit) {
                    update { copy(book = null) }
                    requireReview(true)
                }
                throw e
            }
            catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (intent is HabitIntent.Visit) requireReview(true)
                val missing = e is RequestFailure && e.status == 404 && intent == HabitIntent.Refresh
                update {
                    copy(book = if (remote) null else book, failure = if (missing) "" else "未能核对打卡和积分，请刷新并查看记录")
                }
            } finally {
                if (isActive) {
                    remote = false
                    update { copy(busy = false) }
                    if (pending) {
                        pending = false
                        dispatch(HabitIntent.Refresh)
                    }
                }
            }
        }
    }
}
