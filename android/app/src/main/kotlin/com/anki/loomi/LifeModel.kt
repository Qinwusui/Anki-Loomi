package com.anki.loomi

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.*
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** 功能与可选来源的白名单。自动统计与共享设置由服务端单独核验。 */
internal enum class LifeTool(
    val key: String, val label: String, val hint: String,
    val sources: List<String> = emptyList(), val styles: List<String> = emptyList(),
) {
    Review("review", "恋爱回顾", "想回顾哪些时刻？默认仅汇总统计",
        listOf("post", "wish", "footprint", "anniversary", "message"), listOf("温柔", "幽默", "简洁")),
    Receipt("receipt", "智能记账", "例如，昨天午餐 58 元，地铁 6 元", listOf("message")),
    Date("date", "约会规划", "城市、预算、兴趣或时间安排",
        listOf("wish", "anniversary", "footprint"), listOf("轻松", "浪漫", "探索")),
    Daily("daily", "每日一问", "想聊的话题与希望避开的内容", styles = listOf("轻松", "走心", "趣味")),
    Reflect("reflect", "答案解读", "选一道双方已回答的问题，补充你想了解的方面", listOf("question")),
    Memoir("memoir", "恋爱回忆录", "写下我们的故事，或选择共同回忆",
        listOf("post", "wish", "footprint", "anniversary", "message", "photo"), listOf("散文", "书信", "时间线")),
    Chat("chat", "聊天助手", "写下想表达的话，或选择聊天消息",
        listOf("message"), listOf("回复", "润色", "道歉", "情书", "总结", "提炼待办", "提取约定日期")),
    Surprise("surprise", "纪念日惊喜", "纪念日、预算和对方的喜好",
        listOf("anniversary", "wish", "post"), listOf("温馨", "浪漫", "创意")),
    Wish("wish", "心愿规划", "想一起实现什么？可写下期限和预算", listOf("wish"));

    /** 入口和手动切换共用空白表单，防止跨功能夹带旧照片。 */
    fun form(): LifeRequest = LifeRequest("preview", key,
        period = if (this == Review) "month" else "", style = styles.firstOrNull().orEmpty())
}

/** 服务端快照、当前编辑内容及一次性预览仅在所属面板存活期间保留。 */
@Immutable
internal data class LifePanel(
    val session: String = "",
    val form: LifeRequest = LifeRequest("preview"),
    val remote: LifeState = LifeState(),
    val selected: String = "",
    val busy: Boolean = false,
    val error: String = "",
    val decoded: Set<Int> = emptySet(),
    val unsupported: Boolean = false,
    val confirming: String = "",
    val reload: Boolean = false,
    // 仅在当前会话保留未提交的商户和时间。异步生成按请求编号匹配，不能串入其他草稿。
    val scans: List<ReceiptScan> = emptyList(),
    val pendingScans: Map<String, List<ScannedPayment>> = emptyMap(),
    val reviewScans: Map<String, List<ScannedPayment>> = emptyMap(),
) {
    val tool: LifeTool? get() = LifeTool.entries.find { it.key == form.feature }
    val option: LifeFeature? get() = remote.features.find { it.feature == form.feature }
    val draft: LifeDraft? get() = remote.drafts.find { it.id == selected }
    val canShare: Boolean get() = !remote.testing && draft?.let {
        it.owner && !it.shared && it.feature != "receipt" && it.feature != "surprise"
    } == true
    /** 保持选择顺序，与服务端逐项核验图片引用的顺序相同。 */
    val photoIds: List<String> get() = form.ids.filter { id -> remote.sources.any { it.kind == "photo" && it.id == id } }
    val imageCount: Int get() = photoIds.size + form.images.size
    /** 每次新预览都重新核对实际解码成功的图片。 */
    val canConfirm: Boolean get() = canPreview && remote.requestId.isNotBlank() && remote.token.isNotBlank() && remote.preview.isNotBlank() &&
        (0 until imageCount).all { it in decoded }
    val canPreview: Boolean get() {
        val feature = tool ?: return false
        val rule = option ?: return false
        if (unsupported || busy || !remote.enabled || !remote.autoChat || !rule.enabled) return false
        if (form.ids.size > 12 || imageCount > 4 || form.ids.any { !allowed(it) }) return false
        if (form.text.codePointCount(0, form.text.length) > 2000) return false
        return when (feature) {
            LifeTool.Reflect -> form.ids.size == 1
            LifeTool.Receipt, LifeTool.Chat -> form.text.isNotBlank() || form.ids.isNotEmpty() || form.images.isNotEmpty()
            LifeTool.Review, LifeTool.Date, LifeTool.Daily, LifeTool.Memoir, LifeTool.Surprise, LifeTool.Wish -> true
        }
    }

    /** 外部带入的 ID 同样必须在当前会话的授权清单内。 */
    fun allowed(id: String): Boolean {
        val source = remote.sources.find { it.id == id } ?: return false
        val feature = tool ?: return false
        return source.kind in feature.sources
    }
}

/** 所有请求从明确的面板意图发起。 */
internal sealed interface LifeIntent {
    data class Open(val session: String, val feature: String, val text: String = "", val ids: List<String> = emptyList()) : LifeIntent
    data class Select(val feature: String) : LifeIntent
    data class Text(val value: String) : LifeIntent
    data class Style(val value: String) : LifeIntent
    data class Period(val value: String) : LifeIntent
    data class Source(val id: String) : LifeIntent
    data class Attach(val load: suspend () -> List<String>) : LifeIntent
    data class Scan(val load: suspend () -> List<ReceiptScan>) : LifeIntent
    data class Remove(val index: Int) : LifeIntent
    data class View(val id: String) : LifeIntent
    data object Preview : LifeIntent
    data object Edit : LifeIntent
    data class ImageStatus(val token: String, val index: Int, val ready: Boolean) : LifeIntent
    data object Confirm : LifeIntent
    data class CancelTask(val id: String) : LifeIntent
    data class Acknowledge(val id: String) : LifeIntent
    data object Favorite : LifeIntent
    data object Share : LifeIntent
    data object Delete : LifeIntent
    data object Refresh : LifeIntent
    data object Close : LifeIntent
}

/** 同时至多处理一个请求，关闭或切换会话同步取消底层 Ktor 调用。 */
internal class LifeModel(
    private val online: Flow<Boolean> = emptyFlow(),
    private val safePhoto: suspend (String) -> String = { throw RequestFailure(400, "暂时无法处理相册图片") },
    private val request: suspend (String, LifeRequest?) -> LifeState,
) :
    ScreenModel<LifePanel, LifeIntent>(LifePanel()) {
    private var job: Job? = null
    private var refreshDue = false

    /** 编辑任一字段都移除之前的确认凭据。 */
    private fun edit(next: LifeRequest, pages: List<ReceiptScan>? = null): Unit = reduce {
        copy(form = next.copy(albumImages = emptyList()), selected = "", decoded = emptySet(), error = "",
            scans = pages ?: scans.takeIf { next.feature == "receipt" && next.images == form.images }.orEmpty(),
            remote = remote.copy(preview = "", token = "", requestId = "", message = ""))
    }

    override fun accept(intent: LifeIntent): Unit {
        val s = state.value
        val input = s.form
        if (intent is LifeIntent.CancelTask) {
            if (s.busy && intent.id != s.confirming) return
            if (s.remote.tasks.none { it.pending && it.requestId == intent.id }) return
            job?.cancel()
            fetch(LifeRequest("cancel", requestId = intent.id))
            return
        }
        if (s.busy && intent != LifeIntent.Close && intent !is LifeIntent.Open) {
            // 保存回调与较早的读取交错时，合并为一次后续刷新。
            if (intent == LifeIntent.Refresh && s.selected.isNotBlank()) refreshDue = true
            return
        }
        if (intent == LifeIntent.Close || intent is LifeIntent.Open) refreshDue = false
        when (intent) {
            is LifeIntent.CancelTask -> return
            is LifeIntent.Acknowledge -> if (s.remote.tasks.any { !it.pending && it.requestId == intent.id }) {
                fetch(LifeRequest("ack", requestId = intent.id))
            }
            LifeIntent.Close -> {
                job?.cancel()
                job = null
                reduce { LifePanel() }
            }
            is LifeIntent.Open -> {
                job?.cancel()
                val tool = LifeTool.entries.find { it.key == intent.feature }
                val form = tool?.form()?.copy(text = intent.text, ids = intent.ids.distinct()) ?: LifeRequest("preview")
                reduce { LifePanel(intent.session, form) }
                fetch()
            }
            is LifeIntent.Select -> edit(LifeTool.entries.find { it.key == intent.feature }?.form() ?: LifeRequest("preview"))
            is LifeIntent.Text -> edit(input.copy(text = intent.value))
            is LifeIntent.Style -> edit(input.copy(style = intent.value))
            is LifeIntent.Period -> edit(input.copy(period = intent.value))
            is LifeIntent.Source -> {
                val ids = when {
                    intent.id in input.ids -> input.ids - intent.id
                    !s.allowed(intent.id) -> return
                    s.tool == LifeTool.Reflect -> listOf(intent.id)
                    input.ids.size >= 12 -> return emit("最多选择 12 条来源")
                    intent.id in s.remote.sources.filter { it.kind == "photo" }.map { it.id } && s.imageCount >= 4 ->
                        return emit("最多选择 4 张图片")
                    else -> input.ids + intent.id
                }
                edit(input.copy(ids = ids))
            }
            is LifeIntent.Scan -> if (s.tool == LifeTool.Receipt) work {
                val found = intent.load()
                currentCoroutineContext().ensureActive()
                val pages = s.scans.appendScans(found, 20)
                edit(input.copy(images = pages.map { it.summary }), pages)
            }
            is LifeIntent.Attach -> if (s.tool == LifeTool.Memoir) {
                work {
                    val images = intent.load()
                    currentCoroutineContext().ensureActive()
                    if (images.size + s.imageCount > 4) emit("最多选择 4 张图片")
                    else edit(input.copy(images = input.images + images))
                }
            }
            is LifeIntent.Remove -> edit(input.copy(images = input.images.filterIndexed { i, _ -> i != intent.index }),
                s.scans.filterIndexed { i, _ -> i != intent.index })
            is LifeIntent.View -> {
                edit(input)
                reduce { copy(selected = intent.id) }
            }
            LifeIntent.Preview -> if (s.canPreview) fetch(input)
            LifeIntent.Edit -> edit(input)
            is LifeIntent.ImageStatus -> if (intent.token.isNotBlank() && intent.token == s.remote.token &&
                intent.index in 0 until s.imageCount) {
                reduce { copy(decoded = if (intent.ready) decoded + intent.index else decoded - intent.index) }
            }
            LifeIntent.Confirm -> if (s.canConfirm) {
                fetch(input.copy(action = "confirm", token = s.remote.token))
            }
            LifeIntent.Delete -> if (s.draft?.owner == true) fetch(LifeRequest("delete", id = s.selected))
            LifeIntent.Favorite -> s.draft?.takeIf { it.owner }?.let {
                fetch(LifeRequest("favorite", id = it.id, agree = !it.favorite))
            }
            LifeIntent.Share -> if (s.canShare)
                fetch(LifeRequest("share", id = s.selected))
            LifeIntent.Refresh -> fetch()
        }
    }

    /** 网络错误后清除旧令牌；保留待查询编号，不重发确认。 */
    private fun work(command: LifeRequest? = null, block: suspend () -> Unit): Unit {
        reduce {
            if (command?.action == "confirm") {
                val task = AiTask(remote.requestId, form.feature, parts = listOf(AiPart(AiScope.Life, AiStatus.Pending)))
                copy(busy = true, confirming = task.requestId, error = "",
                    pendingScans = if (scans.isEmpty()) pendingScans else
                        pendingScans + (task.requestId to scans.flatMap { it.payments }),
                    remote = remote.copy(tasks = remote.tasks.mergeTasks(listOf(task), false), token = "", preview = ""))
            } else copy(busy = true, confirming = "", error = "")
        }
        job = perform {
            var complete = false
            var unavailable = false
            var reason = if (command?.action == "confirm") "未收到完整结果，请先刷新查看草稿。"
                else "操作未完成，请检查网络与输入后刷新"
            try {
                block()
                complete = true
            } catch (failure: RequestFailure) {
                ensureActive()
                unavailable = command == null && failure.status == 404
                reason = if (unavailable) "服务器暂未提供生活助手，请稍后刷新" else failure.reason
                if (failure.status == 401 || failure.status == 403) {
                    reduce { LifePanel(session, error = failure.reason) }
                    complete = true
                } else if (failure.status in 400..499) {
                    reduce {
                        copy(error = reason, confirming = "", unsupported = unavailable, decoded = emptySet(),
                            reload = false, remote = remote.copy(
                            tasks = remote.tasks.filterNot { it.requestId == confirming },
                            requestId = "", preview = "", token = ""))
                    }
                    complete = true
                }
            } finally {
                ensureActive()
                reduce {
                    if (complete) copy(busy = false)
                    else copy(busy = false, confirming = "", error = reason, decoded = emptySet(),
                        reload = command == null && remote.features.isEmpty(),
                        remote = remote.copy(preview = "", token = "", requestId = ""))
                }
                if (refreshDue) {
                    refreshDue = false
                    fetch()
                }
            }
        }
    }

    /** 页面在前台时恢复状态。新操作、切换会话和关页均可取消查询。 */
    fun watch(): Job = launch {
        state.map { s ->
            if (s.busy || s.session.isBlank() || s.remote.token.isNotEmpty()) null
            else AiRecovery(s.session, s.remote.tasks, s.reload, s.draft?.id.orEmpty())
        }.watchAiTasks(online, { session, task ->
            val command = task?.let { LifeRequest(if (it.pending) "status" else "ack", requestId = it.requestId) }
            val result = request(session, command)
            currentCoroutineContext().ensureActive()
            reduce {
                if (this.session != session || busy || remote.token.isNotEmpty()) this
                else if (command?.action == "ack" && remote.testing == result.testing) {
                    copy(remote = remote.copy(tasks = remote.tasks.filterNot { it.requestId == command.requestId }))
                } else receive(result, command)
            }
        }, {
            reduce { LifePanel(session, error = "登录状态或访问权限已变化，请重新进入生活助手") }
        })
    }

    /** 请求完成后用整份可见快照替换旧历史。 */
    private fun fetch(command: LifeRequest? = null): Unit = work(command) {
        val snapshot = state.value
        // 相册引用只在预览时解析一次，确认时复用实际展示过的已遮挡图片。
        val prepared = if (command?.action == "preview") {
            command.copy(albumImages = snapshot.photoIds.map { safePhoto(it) })
        } else command
        currentCoroutineContext().ensureActive()
        val result = request(snapshot.session, prepared)
        currentCoroutineContext().ensureActive()
        reduce {
            val next = receive(result, prepared)
            if (prepared?.action == "preview" && next.remote.token.isNotEmpty())
                next.copy(form = prepared) else next
        }
    }

    /** 只打开明确关联的草稿；同一功能的历史条目不能充当本次结果。 */
    private fun LifePanel.receive(result: LifeState, command: LifeRequest?): LifePanel {
        val requested = if (command?.action == "confirm") confirming else command?.requestId.orEmpty()
        val incoming = when {
            command?.action == "ack" -> emptyList()
            requested.isNotEmpty() -> result.tasks.filter { it.requestId == requested }
            else -> result.tasks
        }
        val tasks = remote.tasks.mergeTasks(incoming, command == null || remote.testing != result.testing, requested)
        val done = if (command == null || requested.isNotEmpty()) incoming.firstOrNull { it.succeeded } else null
        val draft = result.drafts.find { it.owner && it.id == done?.parts?.firstOrNull()?.resultId }
        val shown = draft?.id ?: selected.takeIf { id -> result.drafts.any { it.id == id } }.orEmpty()
        val snapshot = if (command?.action == "preview" && result.requestId.isNotEmpty()) result
            else result.copy(preview = "", token = "", requestId = "")
        val history = snapshot.drafts.sortedByDescending { it.owner && it.favorite }
        val missing = result.message.isBlank() && requested.isNotEmpty() && incoming.isEmpty() && command?.action != "ack"
        val pending = pendingScans.toMutableMap()
        val reviews = reviewScans.toMutableMap()
        for (task in incoming) {
            if (task.pending) continue
            val rows = pending[task.requestId] ?: continue
            val receipt = history.find { it.owner && it.feature == "receipt" && it.id == task.parts.firstOrNull()?.resultId }
            if (task.succeeded && receipt != null) reviews[receipt.id] = rows
            if (!task.succeeded || receipt != null) pending.remove(task.requestId)
        }
        val reset = draft != null && command?.action == "confirm"
        return copy(remote = snapshot.copy(drafts = history, tasks = tasks), selected = shown,
            pendingScans = pending, reviewScans = reviews.filterKeys { id -> history.any { it.id == id && !it.posted } },
            scans = if (reset) emptyList() else scans,
            decoded = emptySet(), unsupported = false, confirming = "", reload = false,
            error = when {
                !result.autoChat -> "当前服务暂不支持新版本的 AI 隐私保护，已暂停生成。"
                missing -> "暂时无法确认结果，请刷新查看草稿。"
                else -> ""
            },
            form = if (reset) tool?.form() ?: form else form)
    }
}
