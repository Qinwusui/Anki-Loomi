package com.anki.loomi.chat

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.Sync
import java.io.File
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** 预览只在打开收藏时从原件生成，不落盘。 */
@Immutable
data class StarItem(val star: ChatStar, val preview: String, val gif: Boolean = false, val thumbnail: File? = null)

/** 分组仅引用原件中的有效 GIF；撤回占位和同名伪装文件都不能进入分组。 */
internal suspend fun Message.starItem(star: ChatStar, cache: File?): StarItem? {
    if (star.message != id || star.seq != seq) return null
    val preview = starPreview() ?: return null
    val gif = chatAttachments().firstOrNull { it.kind == "image" && it.mime.equals("image/gif", ignoreCase = true) }
    val thumb = gif?.thumbId?.takeIf { it.isNotBlank() }
    val cached = if (cache != null && thumb != null) cachedAttachment(cache, thumb, null) else null
    return StarItem(star, preview, gif != null, cached)
}

/** 一条消息可在多个标签组中展示。空标签保留为未分组。 */
internal fun StarItem.groups(): List<String> = star.tags.split(' ').filter(String::isNotBlank).ifEmpty { listOf("") }

/** [group] 为 null 表示全部 GIF，空串表示未分组，不进行子串匹配。 */
internal fun List<StarItem>.gifFolder(shared: Boolean, group: String?): List<StarItem> =
    filter { it.gif && it.star.shared == shared && (group == null || group in it.groups()) }

/** 每次打开 GIF 面板创建独立对象，登录或配对变化时随收藏页销毁。 */
@Immutable
class GifTicket(val owner: String)

enum class StarAccess { Checking, Online, Local }

@Immutable
data class StarView(
    val open: Boolean = false,
    val target: ChatStar? = null,
    val items: List<StarItem> = emptyList(),
    val access: StarAccess = StarAccess.Checking,
    val busy: Boolean = false,
    val selected: Boolean = false,
    val error: String = "",
    val gif: GifTicket? = null,
)

/** 从原消息进入默认个人夹。迁移和替换必须经过单独的显式确认。 */
sealed interface StarAction {
    data class Open(val target: ChatStar? = null, val gif: Boolean = false) : StarAction
    data object Close : StarAction
    data object Refresh : StarAction
    data class Edit(val row: ChatStar?) : StarAction
    data class Change(val row: ChatStar, val before: ChatStar?, val publish: Boolean = false,
        val remove: Boolean = false, val expectedRemote: ChatStar? = null) : StarAction
}

internal fun List<StarItem>.inFolder(shared: Boolean, filter: String): List<StarItem> =
    filter { it.star.shared == shared && it.star.tags.contains(filter.trim(), ignoreCase = true) }

/** 比较时同时核对原件和范围，不允许跨范围复制标签。 */
internal fun List<StarItem>.conflict(row: ChatStar): ChatStar? = if (!row.local) null else firstOrNull {
    it.star.message == row.message && it.star.shared == row.shared && !it.star.local
}?.star

/** 卡片只展示类型，不绕过在线详情权限或泄漏独立事项字段。 */
internal fun Message.starPreview(): String? = when {
    recalledAt != null -> null
    cycleCard == 1 -> CYCLE_PLACEHOLDER
    botCard != null -> "[聊天卡片]"
    else -> summarizeQuote(this).first
}

/** 由聊天宿主统一管理观察任务和请求，切换账号时立即丢弃快照。 */
internal class ChatStars(
    private val member: Membership,
    private val api: Api,
    private val sync: Sync,
    private val io: CoroutineDispatcher,
    private val cache: File,
    private val state: () -> StarView,
    private val reduce: (StarView.() -> StarView) -> Unit,
    private val launch: (suspend CoroutineScope.() -> Unit) -> Job,
    private val emit: (String) -> Unit,
) {
    private var watch: Job? = null
    private var request: Job? = null

    fun clear(): Unit {
        watch?.cancel()
        request?.cancel()
        reduce { StarView() }
    }

    fun recalled(id: String): Unit {
        if (state().target?.message == id) clear()
        else reduce { copy(items = items.filterNot { it.star.message == id }) }
    }

    fun accept(action: StarAction, session: String): Unit {
        val current = state()
        if (current.busy) return
        when (action) {
            StarAction.Close -> clear()
            is StarAction.Open -> {
                clear()
                val ticket = if (action.gif) GifTicket(member.key) else null
                reduce { StarView(open = true, target = action.target, gif = ticket) }
                watch = launch {
                    sync.timeline().stars(member.key).distinctUntilChanged().map { records ->
                        records.mapNotNull {
                            val message = codec.decodeFromString<Message>(it.original)
                            message.starItem(codec.decodeFromString<ChatStar>(it.reference), if (action.gif) cache else null)
                        }
                    }.flowOn(io).collect { rows ->
                        reduce { copy(items = rows) }
                    }
                }
                refresh(session)
            }
            StarAction.Refresh -> refresh(session)
            is StarAction.Edit -> reduce { copy(target = action.row, selected = action.row != null, error = "") }
            is StarAction.Change -> {
                if (current.access == StarAccess.Checking || current.target?.message != action.row.message) return
                reduce { copy(busy = true, error = "") }
                request = launch {
                    try {
                        val result = save(session, action)
                        ensureActive()
                        reduce { copy(busy = false, selected = false, target = null) }
                        emit(result)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: RequestFailure) {
                        reduce { copy(busy = false, error = if (e.status == 409) "收藏已变化或已满，请刷新后核对" else e.reason) }
                    } catch (_: Exception) {
                        reduce { copy(busy = false, error = "未确认保存，请刷新或重试") }
                    }
                }
            }
        }
    }

    private fun refresh(session: String): Unit {
        request?.cancel()
        reduce { copy(access = StarAccess.Checking, error = "") }
        request = launch {
            try {
                sync.reconcileRecalls(member, session)
                val rows = api.chatStars(session, member.pair.id)
                sync.saveStars(member.key, session, remote = rows)
                reduce { copy(access = StarAccess.Online) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: RequestFailure) {
                if (e.status == 401 || e.status == 403) {
                    clear()
                    emit("当前无法访问收藏")
                } else reduce { copy(access = StarAccess.Local) }
            } catch (_: IOException) {
                reduce { copy(access = StarAccess.Local) }
            } catch (_: Exception) {
                reduce { copy(access = StarAccess.Local, error = "无法核对线上收藏，请刷新") }
            }
        }
    }

    /** 本机副本不自动上传，冲突时只允许覆盖用户刚刚预览的线上版本。 */
    private suspend fun save(session: String, action: StarAction.Change): String {
        val row = action.row
        val old = action.before
        val current = state()
        require(row.tags.length <= 100 && row.tags.none(Char::isISOControl))
        require(old == null || (old.copy(tags = row.tags) == row && current.items.any { it.star == old }))
        val local = old?.takeIf { it.local }
        if (!action.publish && (local != null || (old == null && current.access == StarAccess.Local))) {
            sync.saveStars(member.key, session, before = local, local = row.takeUnless { action.remove })
            return if (action.remove) "已移除本机收藏" else "已收藏 · 仅本机"
        }
        require(current.access == StarAccess.Online)
        val conflict = if (action.publish) current.items.conflict(requireNotNull(local)) else null
        if (conflict != action.expectedRemote) throw RequestFailure(409, "线上标签已变化")
        val change = StarChange(member.pair.id, row.message, row.shared, row.tags,
            conflict?.revision ?: row.revision, action.remove)
        val rows = api.chatStars(session, member.pair.id, change)
        sync.saveStars(member.key, session, remote = rows, before = local)
        return if (action.remove) "已移除收藏" else "已收藏 · 已同步"
    }
}
