package com.anki.loomi.sync

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import com.anki.loomi.database.ArchiveDao
import com.anki.loomi.database.Snapshot
import com.anki.loomi.model.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible

/** 有界采样后重编码，去除原图 EXIF，失败时可继续用文字保存。 */
internal suspend fun favoriteImage(context: Context, uri: Uri): String {
    require(uri.scheme == "content")
    val bitmap = loadPickerThumbnail(context, uri) ?: runInterruptible {
        requireNotNull(decodeSampled(768) { requireNotNull(context.contentResolver.openInputStream(uri)) })
    }
    try {
        currentCoroutineContext().ensureActive()
        return ByteArrayOutputStream().use { out ->
            require(bitmap.width in 1..1024 && bitmap.height in 1..1024)
            require(bitmap.compress(Bitmap.CompressFormat.JPEG, 87, out) && out.size() in 1..900_000)
            Base64.getEncoder().encodeToString(out.toByteArray())
        }
    } finally { bitmap.recycle() }
}

/** 仅对用户所选缩略图计算重复内容标识。 */
fun favoritePhotoId(data: String): String {
    require(data.length in 1..1_200_000)
    return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(Base64.getDecoder().decode(data)))
}

/** [Trip] 和 [Shop] 仅接收用户预览过的目标内容。关联已有项时必须与最新本机快照一致。 */
sealed interface FavoriteChange {
    data object Load : FavoriteChange
    data class Save(val before: Favorite?, val row: Favorite, val photo: String? = null) : FavoriteChange
    data class Delete(val row: Favorite) : FavoriteChange
    data class Trip(val row: Favorite, val stop: TravelStop, val existing: Boolean) : FavoriteChange
    data class Shop(val row: Favorite, val task: Todo, val existing: String? = null) : FavoriteChange
    data class Detach(val row: Favorite, val trip: Boolean) : FavoriteChange
}

/** 事务写入集。没有实际变更时不触发数据库通知。 */
internal data class FavoritePlan(val items: List<Favorite>, val rows: List<Snapshot> = emptyList(),
    val removePhoto: String? = null)

internal suspend fun ArchiveDao.favorites(key: String): List<Favorite> =
    read(key, "favorites")?.let { codec.decodeFromString<List<Favorite>>(it) }.orEmpty()

/** 不跨越 CursorWindow 单行限制。 */
private fun snapshot(key: String, section: String, data: String): Snapshot {
    require(data.encodeToByteArray().size <= 1_500_000)
    return Snapshot(key, section, data)
}

/** 目标删除或购物草稿转为线上事项时，原本机引用同时失效，不跟踪线上数据。 */
internal suspend fun ArchiveDao.saveFavoriteTarget(target: Snapshot, removed: List<String>, trip: Boolean): Unit {
    if (removed.isEmpty()) return put(target)
    val before = favorites(target.owner)
    val ids = removed.toSet()
    val after = before.map {
        if (trip && it.trip in ids) it.copy(trip = null)
        else if (!trip && it.product in ids) it.copy(product = null)
        else it
    }
    if (before == after) return put(target)
    saveFavorites(listOf(target, snapshot(target.owner, "favorites", codec.encodeToString(after))), null)
}

/** 配对锁内校验整行，拒绝旧预览、重复添加和夹带来源引用。 */
internal suspend fun ArchiveDao.favoritePlan(key: String, uid: String, action: FavoriteChange): FavoritePlan {
    val old = favorites(key)
    if (action == FavoriteChange.Load) return FavoritePlan(old)
    val rows = mutableListOf<Snapshot>()
    var remove: String? = null
    fun replace(row: Favorite, next: Favorite): List<Favorite> {
        require(row in old && row.id == next.id)
        return old.map { if (it == row) next else it }
    }
    val items = when (action) {
        FavoriteChange.Load -> old
        is FavoriteChange.Save -> {
            val before = action.before
            val draft = action.row
            require(draft.valid() && draft.trip == before?.trip && draft.product == before?.product)
            val next = if (action.photo == null) {
                require(draft.photo == null || draft.photo == before?.photo)
                if (draft.photo == null && before?.photo != null) remove = before.id
                draft
            } else {
                rows.add(snapshot(key, "favorite-photo/${draft.id}", action.photo))
                draft.copy(photo = favoritePhotoId(action.photo))
            }
            require(old.none { it.id != before?.id && (it.id == next.id || it.sameSource(next)) })
            if (before == null) listOf(next) + old else replace(before, next)
        }
        is FavoriteChange.Delete -> {
            require(action.row in old)
            remove = action.row.id
            old - action.row
        }
        is FavoriteChange.Detach -> {
            val row = action.row
            replace(row, if (action.trip) row.copy(trip = null) else row.copy(product = null))
        }
        is FavoriteChange.Trip -> {
            val target = action.stop
            val stops = read(key, "travel")?.let { codec.decodeFromString<List<TravelStop>>(it) }.orEmpty()
            require(action.row.trip == null)
            if (action.existing) require(target in stops)
            else {
                require(target.ride == null && target.links.isEmpty() && stops.none {
                    it.id == target.id || it.title.equals(target.title, true) && it.start == target.start
                })
                val next = sortedItinerary(stops + target)
                rows.add(snapshot(key, "travel", codec.encodeToString(next)))
            }
            replace(action.row, action.row.copy(trip = target.id))
        }
        is FavoriteChange.Shop -> {
            val task = action.task
            require(action.row.product == null && task.valid() && task.shopping != null && !task.done)
            val store = read(key, "todos")?.let { codec.decodeFromString<TodoStore>(it) } ?: TodoStore()
            val id = action.existing ?: messageKey()
            if (action.existing != null) {
                require(store.drafts.any { it.id == id && it.owner == uid && it.task == task && it.revision == 0L })
            } else {
                require(store.drafts.none { !it.task.done && it.task.title.equals(task.title, true) &&
                    it.task.shopping?.list == task.shopping?.list })
                val next = store.copy(drafts = store.drafts + TodoItem(id, uid, 0, task))
                rows.add(snapshot(key, "todos", codec.encodeToString(next)))
            }
            replace(action.row, action.row.copy(product = id))
        }
    }
    rows.add(snapshot(key, "favorites", codec.encodeToString(items)))
    return FavoritePlan(items, rows, remove)
}

/** 只为本人聊天草稿生成有限大小的 JPEG，清除原始路径、文件元数据和授权。 */
fun backupThumbnail(file: File): String {
    require(file.isFile && file.length() in 1..67_108_864L)
    val raw = requireNotNull(decodeSampled(512) { file.inputStream() })
    var oriented: Bitmap? = null
    return try {
        val image = orient(file, raw)
        oriented = image
        ByteArrayOutputStream().use {
            require(image.compress(Bitmap.CompressFormat.JPEG, 80, it))
            Base64.getEncoder().encodeToString(it.toByteArray())
        }
    } finally {
        if (oriented !== raw) oriented?.recycle()
        raw.recycle()
    }
}
