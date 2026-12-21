package com.anki.loomi.finance

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.*
import java.time.Clock
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext

/** 表单、历史及迁移预览互斥，返回总是回到原账户列表。 */
@Immutable
internal data class AssetState(
    val key: String = "", val wallet: AssetWallet? = null, val form: AssetForm? = null,
    val review: String? = null, val busy: Boolean = false, val error: String = "",
)

/** 打开时检查能力。不同来源的同步均需明确确认。 */
internal sealed interface AssetIntent {
    data class Open(val member: Membership, val ledger: State) : AssetIntent
    data class Start(val account: String, val action: AssetAction, val holding: Holding? = null) : AssetIntent
    data class Edit(val form: AssetForm) : AssetIntent
    data class History(val id: String) : AssetIntent
    data object Save : AssetIntent
    data object Confirm : AssetIntent
    data object Discard : AssetIntent
    data object Refresh : AssetIntent
    data object Back : AssetIntent
    data object Close : AssetIntent
}

/** 单次操作绑定面板生命周期。账本推送不在确认过程中偷偷替换用户已预览的版本。 */
internal class AssetModel(private val repository: AssetRepository, private val worker: CoroutineDispatcher,
    private val clock: Clock) : ScreenModel<AssetState, AssetIntent>(AssetState()) {
    private var source: AssetIntent.Open? = null
    private var task: Job? = null
    private var refreshLater = false

    override fun accept(intent: AssetIntent): Unit {
        if (intent == AssetIntent.Close) {
            task?.cancel()
            source = null
            refreshLater = false
            reduce { AssetState() }
            return
        }
        if (intent is AssetIntent.Open) {
            if (intent.member.key != state.value.key) accept(AssetIntent.Close)
            if (!intent.member.writable || intent.member.key != intent.ledger.ledgerKey) return accept(AssetIntent.Close)
            source = intent
            reduce { copy(key = intent.member.key) }
            if (state.value.busy || state.value.form != null || state.value.review != null) {
                refreshLater = true
                return
            }
        }
        val input = source ?: return
        val current = state.value
        if (current.busy) return
        val wallet = current.wallet
        when (intent) {
            is AssetIntent.Start -> {
                val position = intent.holding
                val form = AssetForm(intent.account, intent.action, position?.instrument ?: Instrument.Stock,
                    position?.name.orEmpty(), date = LocalDate.now(clock).toString(),
                    kind = wallet?.report?.kinds?.get(intent.account) ?: AccountKind.Other)
                reduce { copy(form = form, error = "") }
                return
            }
            is AssetIntent.Edit -> { reduce { copy(form = intent.form, error = "") }; return }
            is AssetIntent.History -> { reduce { copy(review = intent.id, error = "") }; return }
            AssetIntent.Back -> {
                reduce { copy(form = null, review = null, error = "") }
                if (refreshLater) accept(AssetIntent.Refresh)
                return
            }
            AssetIntent.Close -> return
            is AssetIntent.Open, AssetIntent.Refresh -> refreshLater = false
            AssetIntent.Save, AssetIntent.Confirm, AssetIntent.Discard -> Unit
        }
        reduce { copy(busy = true, error = "") }
        task = perform {
            val next = try {
                withContext(worker) {
                    when (intent) {
                        is AssetIntent.Open, AssetIntent.Refresh -> repository.load(input.member, input.ledger)
                        AssetIntent.Save -> repository.save(requireNotNull(wallet), requireNotNull(current.form))
                        AssetIntent.Confirm -> repository.confirm(requireNotNull(wallet), requireNotNull(current.review))
                        AssetIntent.Discard -> repository.discard(requireNotNull(wallet), requireNotNull(current.review))
                        is AssetIntent.Start, is AssetIntent.Edit, is AssetIntent.History, AssetIntent.Back,
                        AssetIntent.Close -> error("无效操作")
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                val reason = if (intent == AssetIntent.Save && e is IllegalArgumentException)
                    "请核对名称、日期顺序、金额和剩余份额。金额最多两位小数，数量最多四位。"
                else "操作未完成，请检查登录、网络和存储后重试"
                // 只有仓库明确判定断网才能降级展示。身份、配对或权限错误不得停留在旧快照。
                if (intent is AssetIntent.Open || intent == AssetIntent.Refresh ||
                    (e is RequestFailure && e.status in setOf(401, 403))) {
                    reduce { AssetState(key = input.member.key, error = reason) }
                } else reduce { copy(busy = false, error = reason) }
                return@perform
            }
            val submitted = when (intent) {
                AssetIntent.Save -> current.form?.account
                AssetIntent.Confirm -> current.review
                is AssetIntent.Open, AssetIntent.Refresh, AssetIntent.Discard, is AssetIntent.Start,
                is AssetIntent.Edit, is AssetIntent.History, AssetIntent.Back, AssetIntent.Close -> null
            }
            val uncertain = !next.local && submitted != null && submitted in next.pending
            reduce { AssetState(input.member.key, next, error = if (uncertain)
                "本机已保留，未确认同步。请刷新后核对双方记录。" else "") }
            if (!uncertain && submitted != null) emit(if (next.local) "已保存到本机" else "资产已同步")
            if (refreshLater) accept(AssetIntent.Refresh)
        }
    }
}
