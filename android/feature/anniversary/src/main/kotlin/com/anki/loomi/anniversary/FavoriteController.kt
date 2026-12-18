package com.anki.loomi.anniversary

import android.net.Uri
import androidx.compose.runtime.Immutable
import com.anki.loomi.model.Favorite
import com.anki.loomi.sync.FavoriteChange
import com.anki.loomi.sync.Sync
import com.anki.loomi.sync.favoritePhotoId
import java.util.Base64
import kotlinx.coroutines.*

/** 选择器返回后要等前台重新校验登录，再按需解码图片。 */
sealed interface FavoriteIntent {
    data class Apply(val change: FavoriteChange) : FavoriteIntent
    data class Read(val row: Favorite) : FavoriteIntent
    data class Pick(val uri: Uri) : FavoriteIntent
    data object ClearPhoto : FavoriteIntent
}

/** 只持有当前详情或本次编辑的单张缩略图，不保存外部 URI。 */
@Immutable
class FavoritePhoto(val id: String, val encoded: String, val bytes: ByteArray)

/** 预览状态与写入回执分离，后台恢复后不重放上次操作。 */
@Immutable
data class FavoriteState(
    val rows: List<Favorite> = emptyList(), val ready: Boolean = false, val busy: Boolean = false,
    val saved: Int = 0, val selected: String? = null, val problem: String = "",
    val photo: FavoritePhoto? = null, val writing: Boolean = false,
    /** 只有现有收藏读图失败才绑定来源，读取列表和提交失败仍单独保留。 */
    val failedPhotoFor: String? = null,
)

/** 登录切换或者宿主退出时取消未完成的工作，图片和列表不跨会话复用。 */
internal class FavoriteController(
    private val sync: Sync, private val io: CoroutineDispatcher,
    private val state: () -> FavoriteState, private val update: (FavoriteState) -> Unit,
    private val reloadTrip: () -> Unit, private val reloadShop: () -> Unit,
    private val notice: (String) -> Unit, private val task: (suspend CoroutineScope.() -> Unit) -> Job,
) {
    private val owner = sync.member.value.key
    private var session = ""
    private var job: Job? = null
    private var reading = false
    private var membership: Job? = null

    fun start(id: String): Unit {
        stop()
        session = id
        if (!active(id)) return
        membership = task { sync.member.collect { if (!active(id)) stop() } }
        dispatch(FavoriteIntent.Apply(FavoriteChange.Load))
    }

    fun stop(): Unit {
        session = ""
        membership?.cancel()
        job?.cancel()
        reading = false
        update(FavoriteState(saved = state().saved))
    }

    private fun active(id: String): Boolean = id.isNotBlank() && session == id &&
        sync.member.value.key == owner && sync.member.value.writable

    /** 暂停、换号、重复点击不能使旧回执重开之前的详情。 */
    fun dispatch(intent: FavoriteIntent): Unit {
        val sid = session
        if (!active(sid)) return
        val current = state()
        if (intent == FavoriteIntent.ClearPhoto) {
            if (reading) job?.cancel()
            val keep = if (current.failedPhotoFor == null) current.problem else ""
            update(current.copy(photo = null, busy = current.busy && !reading, failedPhotoFor = null, problem = keep))
            return
        }
        val change = (intent as? FavoriteIntent.Apply)?.change
        if (current.busy || (!current.ready && change != FavoriteChange.Load)) return
        reading = change == null
        update(current.copy(busy = true, problem = "", failedPhotoFor = null, writing = change != null && change != FavoriteChange.Load))
        job = task {
            try {
                if (change != null) {
                    val rows = sync.editFavorites(owner, sid, change)
                    ensureActive()
                    if (!active(sid)) return@task
                    val selected = when (change) {
                        FavoriteChange.Load, is FavoriteChange.Delete -> null
                        is FavoriteChange.Save -> change.row.id
                        is FavoriteChange.Trip -> change.row.id
                        is FavoriteChange.Shop -> change.row.id
                        is FavoriteChange.Detach -> change.row.id
                    }
                    val changed = change != FavoriteChange.Load
                    // 只保留同一个来源、同一张图，解除关联不应让缩略图消失。
                    val retained = current.photo?.takeIf { image ->
                        rows.any { it.id == selected && it.photo == image.id }
                    }
                    update(FavoriteState(rows, true, saved = current.saved + if (changed) 1 else 0,
                        selected = selected, photo = retained))
                    if (change is FavoriteChange.Trip) reloadTrip()
                    if (change is FavoriteChange.Shop) reloadShop()
                    if (changed) notice("本机收藏已更新")
                } else {
                    val encoded = when (intent) {
                        is FavoriteIntent.Pick -> sync.pickFavoritePhoto(intent.uri)
                        is FavoriteIntent.Read -> sync.favoritePhoto(owner, sid, intent.row)
                        FavoriteIntent.ClearPhoto, is FavoriteIntent.Apply -> return@task
                    }
                    val image = withContext(io) {
                        FavoritePhoto(favoritePhotoId(encoded), encoded, Base64.getDecoder().decode(encoded))
                    }
                    ensureActive()
                    if (active(sid)) update(current.copy(busy = false, problem = "", failedPhotoFor = null, photo = image))
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (!active(sid)) return@task
                val error = when (change) {
                    null -> if (intent is FavoriteIntent.Read) "收藏图片读取失败，请重试"
                        else "图片无法读取，请重选或继续填写文字"
                    FavoriteChange.Load -> "收藏读取失败，请重试"
                    else -> "未保存，请检查重复内容、可用空间或重新预览"
                }
                update(current.copy(busy = false, problem = error, failedPhotoFor = (intent as? FavoriteIntent.Read)?.row?.id))
            }
        }
    }
}
