package com.anki.loomi.finance

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.*
import java.time.Clock
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext

/** 选流水和预览分开，返回时保留用户原先选择。 */
@Immutable
internal sealed interface JarPage {
    data object Overview : JarPage
    data class Create(val form: JarForm, val sources: JarSources? = null) : JarPage
    data class Choose(val jar: Jar, val kind: JarKind, val choices: List<Transaction>) : JarPage
    data class Check(val item: JarItem, val previous: JarPage) : JarPage
    data class History(val jar: Jar) : JarPage
    data class Review(val discarding: Boolean = false, val repair: JarItem? = null) : JarPage
}

/** 面板状态不跨账号保存。 */
@Immutable
internal data class JarState(
    val key: String = "", val wallet: JarWallet? = null, val jars: List<Jar> = emptyList(),
    val page: JarPage = JarPage.Overview, val busy: Boolean = false, val error: String = "",
)

/** 编辑与提交分离，只有 Save 和 Confirm 才可能发送变更。 */
internal sealed interface JarIntent {
    data class Open(val member: Membership, val ledger: State) : JarIntent
    data class Navigate(val page: JarPage) : JarIntent
    data class Pick(val jar: Jar, val kind: JarKind) : JarIntent
    data class Preview(val jar: Jar, val kind: JarKind, val tx: String = "") : JarIntent
    data object Sources : JarIntent
    data object Refresh : JarIntent
    data object Save : JarIntent
    data object Repair : JarIntent
    data object Confirm : JarIntent
    data object Discard : JarIntent
    data object Back : JarIntent
    data object Close : JarIntent
}

/** 宿主释放时取消请求。账本更新在退出预览后再加载，避免替换已核对的金额。 */
internal class JarModel(private val repo: JarRepository, private val worker: CoroutineDispatcher,
    private val clock: Clock) : ScreenModel<JarState, JarIntent>(JarState()) {
    private var task: Job? = null
    private var source: JarIntent.Open? = null
    private var pendingRefresh = false

    override fun accept(intent: JarIntent): Unit {
        if (intent == JarIntent.Close) {
            task?.cancel()
            source = null
            pendingRefresh = false
            reduce { JarState() }
            return
        }
        if (intent is JarIntent.Open) {
            if (intent.member.key != state.value.key) accept(JarIntent.Close)
            if (!intent.member.writable || intent.member.key != intent.ledger.ledgerKey) return accept(JarIntent.Close)
            source = intent
            reduce { copy(key = intent.member.key) }
            if (state.value.busy || state.value.page != JarPage.Overview) {
                pendingRefresh = true
                return
            }
        }
        val input = source ?: return
        val current = state.value
        if (current.busy) return
        val page = current.page
        val wallet = current.wallet
        when (intent) {
            JarIntent.Close -> return
            JarIntent.Back -> {
                val next = when (page) {
                    is JarPage.Check -> page.previous
                    is JarPage.Create -> if (page.sources != null) page.copy(sources = null) else JarPage.Overview
                    is JarPage.Review -> if (page.discarding || page.repair != null) JarPage.Review() else JarPage.Overview
                    JarPage.Overview, is JarPage.History, is JarPage.Choose -> JarPage.Overview
                }
                reduce { copy(page = next, error = "") }
                if (next == JarPage.Overview && pendingRefresh) accept(JarIntent.Refresh)
                return
            }
            is JarIntent.Navigate -> { reduce { copy(page = intent.page, error = "") }; return }
            is JarIntent.Pick -> {
                val rows = wallet?.available(intent.jar.info.currency) ?: return
                reduce { copy(page = JarPage.Choose(intent.jar, intent.kind, rows), error = "") }
                return
            }
            is JarIntent.Preview -> {
                if (wallet == null) return
                val amount = if (intent.kind == JarKind.Deposit || intent.kind == JarKind.Withdraw)
                    wallet.transfers[intent.tx]?.amountCents ?: return else 0
                val item = JarItem(UUID.randomUUID().toString(), wallet.uid, intent.kind, intent.jar.info.id,
                    amount = amount, transfer = intent.tx)
                reduce { copy(page = JarPage.Check(item, page), error = "") }
                return
            }
            is JarIntent.Open, JarIntent.Refresh -> pendingRefresh = false
            JarIntent.Save, JarIntent.Confirm, JarIntent.Repair -> {
                // 账本新快照在预览期间延后渲染，但必须立即使旧确认失效。
                val ledger = input.ledger
                if (wallet == null || !ledger.loaded || !wallet.ledger.loaded ||
                    ledger.transactions != wallet.ledger.transactions || ledger.accounts != wallet.ledger.accounts ||
                    (intent != JarIntent.Save && pendingRefresh)) {
                    reduce { copy(error = "账本已变化或尚未加载完成，请返回刷新后重新核对。") }
                    return
                }
            }
            JarIntent.Sources, JarIntent.Discard -> Unit
        }
        reduce { copy(busy = true, error = "") }
        task = perform {
            try {
                if (intent == JarIntent.Sources && page is JarPage.Create && wallet != null) {
                    val rows = withContext(worker) { repo.sources(wallet.owner) }
                    reduce { copy(page = page.copy(sources = rows), busy = false) }
                    return@perform
                }
                val next = withContext(worker) {
                    val updated = when (intent) {
                        is JarIntent.Open, JarIntent.Refresh -> repo.load(input.member, input.ledger)
                        JarIntent.Save -> {
                            requireNotNull(wallet)
                            val item = if (page is JarPage.Create) page.form.entry(wallet.uid)
                                else (page as JarPage.Check).item
                            repo.save(wallet, item)
                        }
                        JarIntent.Repair -> repo.repair(requireNotNull(wallet), requireNotNull((page as JarPage.Review).repair))
                        JarIntent.Confirm -> {
                            require(page is JarPage.Review && page.repair == null && !page.discarding)
                            repo.confirm(requireNotNull(wallet))
                        }
                        JarIntent.Discard -> repo.discard(requireNotNull(wallet))
                        is JarIntent.Navigate, is JarIntent.Pick, is JarIntent.Preview, JarIntent.Sources,
                        JarIntent.Close, JarIntent.Back -> error("无效操作")
                    }
                    val rows = jars(updated.items, updated.uid, LocalDate.now(clock))
                    val error = when {
                        updated.refreshRequired -> "回执未确认，请刷新后核对双方记录。"
                        updated.archive.submitted -> "仍有未确认记录，请核对双方差异。"
                        else -> ""
                    }
                    val target = if (intent == JarIntent.Repair && updated.archive.pending.isNotEmpty())
                        JarPage.Review() else JarPage.Overview
                    JarState(input.member.key, updated, rows, page = target, error = error)
                }
                reduce { next }
                if ((intent == JarIntent.Save || intent == JarIntent.Confirm) && next.error.isEmpty()) {
                    emit(if (next.wallet?.local == true) "已保存到本机" else "存钱罐已同步")
                }
                if (pendingRefresh) accept(JarIntent.Refresh)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (intent is JarIntent.Open || intent == JarIntent.Refresh ||
                    e is RequestFailure && e.status in setOf(401, 403)) {
                    reduce { JarState(input.member.key, error = "无法读取存钱罐，请检查登录和网络后重试") }
                } else {
                    val message = if (e is IllegalArgumentException || e is ArithmeticException)
                        "请检查名称和金额，目标不可重复，提款或解绑后余额不能为负。如流水有变化请返回刷新。"
                        else "操作未完成，请检查网络和存储后重试"
                    reduce { copy(busy = false, error = message) }
                }
            }
        }
    }
}
