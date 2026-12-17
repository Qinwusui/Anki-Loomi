package com.anki.loomi.model

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.onStart
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** 服务端独立记录各组结果，未知结果不能用于补单。 */
@Serializable
enum class AiStatus(val text: String) {
    @SerialName("pending") Pending("正在处理"),
    @SerialName("done") Done("已完成"),
    @SerialName("failed") Failed("生成失败"),
    @SerialName("unknown") Unknown("结果暂不确定，请先查看历史记录"),
    @SerialName("cancelled") Cancelled("已取消"),
}

/** 账户组只用于还原选择，禁止依据新增报告反推请求状态。 */
@Serializable
enum class AiScope(val label: String) {
    @SerialName("life") Life(""),
    @SerialName("mine") Mine("个人"),
    @SerialName("shared") Shared("共同"),
    @SerialName("ask") Ask("追问"),
}

/** [accounts] 为该组全部选中账户，追问的 [resultId] 指向原报告。 */
@Immutable @Serializable
data class AiPart(
    val scope: AiScope,
    val status: AiStatus,
    val accounts: List<String> = emptyList(),
    @SerialName("result_id") val resultId: String = "",
)

/** [requestId] 与一次性预览令牌独立，可安全用于后续查询。 */
@Immutable @Serializable
data class AiTask(
    @SerialName("request_id") val requestId: String,
    val feature: String,
    val month: String = "",
    val parts: List<AiPart>,
) {
    /** 所有分组结束后才能确认已读。 */
    val pending: Boolean get() = parts.any { it.status == AiStatus.Pending }

    /** 只有完全成功的任务可在展示结果后自动确认，其余保留独立提示。 */
    val succeeded: Boolean get() = parts.isNotEmpty() && parts.all { it.status == AiStatus.Done }

    /** 提示保留每个范围的真实状态。 */
    val summary: String get() = parts.joinToString(" · ") { it.scope.label + it.status.text }
}

/** 单项响应只更新同一请求；全量查询或切换隔离模式时替换全部任务。 */
fun List<AiTask>.mergeTasks(incoming: List<AiTask>, replace: Boolean, remove: String = ""): List<AiTask> {
    if (replace) return incoming
    // 同一轮状态查询沿用原顺序，避免仅因排序变化重启退避计时。
    val updates = incoming.associateBy { it.requestId }.toMutableMap()
    val merged = mapNotNull { old ->
        updates.remove(old.requestId) ?: old.takeUnless { it.requestId == remove }
    }
    return merged + updates.values
}

/** 只读恢复计划，登录切换、切页或主动操作会取消旧计划。 */
data class AiRecovery(
    val session: String,
    val tasks: List<AiTask>,
    val reload: Boolean = false,
    val displayed: String = "",
)

/** 限定在可见页面运行。网络恢复立即重查，失败时退避，绝不重放生成请求。 */
suspend fun Flow<AiRecovery?>.watchAiTasks(
    online: Flow<Boolean>,
    check: suspend (session: String, task: AiTask?) -> Unit,
    denied: () -> Unit,
): Unit {
    combine(online.onStart { emit(false) }) { plan, connected -> plan to connected }
        .distinctUntilChanged().collectLatest { (plan, connected) ->
            if (plan == null) return@collectLatest
            val work = plan.tasks.filter { task ->
                task.pending || task.succeeded && plan.displayed.isNotEmpty() &&
                    task.parts.any { it.resultId == plan.displayed }
            }
            if (work.isEmpty() && !plan.reload) return@collectLatest
            var wait = if (connected || work.any { it.succeeded }) 0L else 1_000L
            while (true) {
                delay(wait)
                wait = (wait * 2).coerceIn(1_000L, 30_000L)
                val queries = if (plan.reload) listOf(null) else work
                for (task in queries) {
                    currentCoroutineContext().ensureActive()
                    try {
                        check(plan.session, task)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (failure: RequestFailure) {
                        currentCoroutineContext().ensureActive()
                        if (failure.status == 401 || failure.status == 403) {
                            denied()
                            return@collectLatest
                        }
                    } catch (failure: Exception) {
                        currentCoroutineContext().ensureActive()
                        LoomiLogger.warn(failure)
                    }
                }
            }
        }
}
