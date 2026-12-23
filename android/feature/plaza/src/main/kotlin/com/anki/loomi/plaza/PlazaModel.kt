package com.anki.loomi.plaza

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.Immutable
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.Closeable
import java.io.File
import java.util.UUID

enum class PlazaTab(val label: String) { Feed("说说"), Albums("相册"), Guestbook("留言板") }
enum class FeedFilter(val label: String) { All("全部"), Partner("仅看TA"), Photos("有图") }

@Immutable
data class DraftPhoto(
    val localId: String,
    val sourceUri: Uri?,
    val localFile: File,
    val mediaId: String? = null,
    val uploading: Boolean = true,
    val failed: Boolean = false,
)

@Immutable
data class Thread(val post: Post, val replies: List<Reaction>)

@Immutable
data class State(
    val tab: PlazaTab = PlazaTab.Feed,
    val filter: FeedFilter = FeedFilter.All,
    val monthFilter: String = "",
    val title: String = "",
    val location: String = "",
    val draft: String = "",
    val draftMood: String = "",
    val draftWeather: String = "",
    val editingPostId: String? = null,
    val draftPhotos: List<DraftPhoto> = emptyList(),
    val reply: String = "",
    val replyPhotos: List<DraftPhoto> = emptyList(),
    val parent: String = "",
    val target: String = "",
    val threads: List<Thread> = emptyList(),
    val albums: List<PlazaAlbum> = emptyList(),
    val albumPhotos: Map<String, List<PlazaAlbumPhoto>> = emptyMap(),
    val selectedAlbumId: String? = null,
    val guestbook: List<GuestbookEntry> = emptyList(),
    val media: Map<String, File> = emptyMap(),
    val uploadingCover: Boolean = false,
    val uploadingAlbumPhotos: Int = 0,
    val loaded: Boolean = false,
    val failures: Set<PlazaTab> = emptySet(),
    val failedAlbum: String? = null,
    /** 页面刷新请求仍在读取分区或当前相册。 */
    val refreshing: Boolean = false,
)

sealed interface Intent {
    /** 只请求当前进入视口的封面、照片或正文中的图片。 */
    data class VisibleMedia(val ids: List<String>, val markdown: String = "") : Intent
    data class SelectTab(val tab: PlazaTab) : Intent
    data class SelectFilter(val filter: FeedFilter) : Intent
    data class SelectMonth(val month: String) : Intent
    data class DraftTitle(val value: String) : Intent
    data class DraftLocation(val value: String) : Intent
    data class DraftMood(val value: String) : Intent
    data class DraftWeather(val value: String) : Intent
    data class Draft(val value: String) : Intent
    data class AttachImages(val uris: List<Uri>) : Intent
    data class RetryDraftPhoto(val localId: String) : Intent
    data class RemoveDraftPhoto(val localId: String) : Intent
    data class StartEditPost(val post: Post) : Intent
    data object CancelEdit : Intent
    data class TogglePinPost(val post: Post) : Intent
    data class Reply(val value: String) : Intent
    data class AttachReplyImages(val uris: List<Uri>) : Intent
    data class RetryReplyPhoto(val localId: String) : Intent
    data class RemoveReplyPhoto(val localId: String) : Intent
    data class Target(val post: String, val parent: String) : Intent
    data class React(val post: String, val parent: String, val emoji: String = "") : Intent
    data class DeletePost(val id: String) : Intent
    data object Publish : Intent
    data class UpdateSpaceCover(val uri: Uri) : Intent
    data class UpdateSpaceBio(val bio: String) : Intent
    data class CreateAlbum(val name: String, val description: String) : Intent
    data class DeleteAlbum(val id: String) : Intent
    data class OpenAlbum(val id: String?) : Intent
    data class AddAlbumPhotos(val albumId: String, val uris: List<Uri>) : Intent
    data class DeleteAlbumPhoto(val albumId: String, val photoId: String) : Intent
    data class PostGuestbook(val content: String) : Intent
    data class ReplyGuestbook(val id: String, val reply: String) : Intent
    data class DeleteGuestbook(val id: String) : Intent
    data object Reload : Intent
}

/** Plaza 的单向状态入口（情侣 QQ 空间）。 */
class PlazaViewModel(
    private val api: Api,
    private val sync: Sync,
    private val context: Application,
    private val io: CoroutineDispatcher,
) : ScreenModel<State, Intent>(State()) {
    private var loading: Job? = null
    private var restoreFeed = true
    private val owner = sync.member.value
    private val editing = mutableListOf<Closeable>()

    /** 编辑期间保留旧帖子照片，即使暂时离开页面也不清理。 */
    private fun endEdit(): Unit {
        editing.forEach(Closeable::close)
        editing.clear()
    }

    override fun onCleared(): Unit {
        endEdit()
    }

    /** 发表得到确认后才将新上传照片转为可重下副本，缓存失败不能导致重复发帖。 */
    private suspend fun confirmed(id: String, source: File): Unit = safely {
        val cached = sync.cache.confirmed(owner, DownloadFolder.Plaza, id, source)
        reduce { copy(media = media + (id to cached)) }
        withContext(io) { source.delete() }
    }

    private val prefetching = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private val mdMediaRegex = Regex("loomi://media/([a-zA-Z0-9_-]+)")

    init {
        reload()
        perform {
            api.events.filter { it.type == "plaza.event" || it.type == "couple.meta" }.collect {
                if (it.type == "couple.meta") sync.refresh()
                reload()
            }
        }
    }

    /** 只核对可见内容。切回页面不遍历旧媒体地图，也不补回已离屏的清理项。 */
    private fun visibleMedia(intent: Intent.VisibleMedia) {
        val ids = intent.ids.toMutableSet()
        for (match in mdMediaRegex.findAll(intent.markdown)) ids.add(match.groupValues[1])
        ids.forEach { id ->
            if (id.isBlank() || !prefetching.add(id)) return@forEach
            perform {
                try {
                    val known = state.value.media[id]
                    if (known != null && withContext(io) { known.isFile && known.length() > 0 }) return@perform
                    if (known != null) reduce { copy(media = media - id) }
                    val file = sync.cache.download(owner, DownloadFolder.Plaza, id)
                    reduce { copy(media = media + (id to file)) }
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    // 预加载失败不影响正文，点开后可按需加载。
                } finally {
                    prefetching.remove(id)
                }
            }
        }
    }

    private fun render(posts: List<Post>, rows: List<Reaction>) {
        val grouped = rows.groupBy { it.postId }
        reduce { copy(threads = posts.map { Thread(it, grouped[it.id].orEmpty()) }) }
    }

    /** 一个分区失败时保留上次成功结果，不取消其他分区的加载。 */
    private suspend fun section(tab: PlazaTab, block: suspend () -> Unit) {
        try {
            block()
            currentCoroutineContext().ensureActive()
            reduce { copy(failures = failures - tab) }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            LoomiLogger.warn(error)
            reduce { copy(failures = failures + tab) }
        }
    }

    private var photosJob: Job? = null
    private val photoRequests = mutableMapOf<String, Any>()
    private var albumSummaryRequest: Any? = null

    /** 只记录当前摘要查询期间已确认增删的相册编号，结束后释放。 */
    private var pendingAlbumChanges: MutableSet<String>? = null

    /** 创建响应可能晚于摘要和删除确认。各请求独立保留这段时间的删除记录。 */
    private val albumCreations = mutableMapOf<Any, MutableSet<String>>()

    /** 摘要覆盖全部相册。仅接收最近一次全量刷新或照片变更的结果。 */
    private suspend fun loadAlbumSummaries(request: Any) {
        if (albumSummaryRequest !== request) return
        val changes = mutableSetOf<String>()
        pendingAlbumChanges = changes
        try {
            val summary = api.albums()
            currentCoroutineContext().ensureActive()
            if (albumSummaryRequest !== request) return
            reduce {
                // 变动过的编号以本地为准，保留新建顺序，排除已删除项和重复项。
                val merged = if (changes.isEmpty()) summary else {
                    albums.filter { it.id in changes } + summary.filterNot { it.id in changes }
                }
                copy(albums = merged)
            }
        } finally {
            if (pendingAlbumChanges === changes) pendingAlbumChanges = null
        }
    }

    /** 重新浏览只取代同一相册的照片请求，保留上传或删除后仍在途的摘要。 */
    private suspend fun loadPhotos(aid: String, updateAlbums: Boolean) {
        val request = Any()
        photoRequests[aid] = request
        // 先使旧摘要失效，即使本次照片查询失败也不能恢复已删除的封面。
        if (updateAlbums) albumSummaryRequest = request
        try {
            val photos = api.albumPhotos(aid)
            currentCoroutineContext().ensureActive()
            if (photoRequests[aid] === request) reduce {
                copy(
                    albumPhotos = albumPhotos + (aid to photos),
                    failedAlbum = failedAlbum?.takeUnless { it == aid },
                )
            }
        } finally {
            photoRequests.remove(aid, request)
        }
        if (updateAlbums) loadAlbumSummaries(request)
    }

    private fun refreshPhotos(aid: String?): Job? {
        photosJob?.cancel()
        if (aid == null) return null
        photosJob = perform {
            try {
                loadPhotos(aid, updateAlbums = false)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                ensureActive()
                LoomiLogger.warn(error)
                reduce { copy(failedAlbum = aid) }
            }
        }
        return photosJob
    }

    private var refreshRequest: Any? = null

    /** 新一轮刷新替换前一次读取，过期任务结束时不能清除新的加载状态。 */
    private fun reload(): Unit {
        val request = Any()
        refreshRequest = request
        loading?.cancel()
        val photos = refreshPhotos(state.value.selectedAlbumId)
        loading = perform {
            reduce { copy(refreshing = true) }
            try {
                coroutineScope {
                    launch {
                        section(PlazaTab.Albums) {
                            val request = Any()
                            albumSummaryRequest = request
                            loadAlbumSummaries(request)
                        }
                    }
                    launch {
                        section(PlazaTab.Guestbook) {
                            val entries = api.guestbook()
                            reduce { copy(guestbook = entries) }
                        }
                    }
                    section(PlazaTab.Feed) {
                        val key = owner.key
                        if (sync.member.value.key != key) return@section
                        val archive = sync.archive()
                        val revision = archive.plazaRevision(key)
                        // 本机快照只用于首次恢复。首次联网失败时也不重复覆盖页面上的删除结果。
                        if (restoreFeed) {
                            val saved = archive.posts(key).orEmpty()
                            val replies = archive.reactions(key).orEmpty()
                            currentCoroutineContext().ensureActive()
                            render(saved, replies)
                            restoreFeed = false
                        }
                        val posts = api.posts()
                        val replies = posts.chunked(4).flatMap { batch ->
                            coroutineScope { batch.map { async { api.reactions(it.id) } }.awaitAll().flatten() }
                        }
                        currentCoroutineContext().ensureActive()
                        if (sync.member.value.key != key || !sync.savePlaza(key, revision, posts, replies)) return@section
                        currentCoroutineContext().ensureActive()
                        render(posts, replies)
                        reduce { copy(loaded = true) }
                    }
                    photos?.join()
                }
            } finally {
                if (refreshRequest === request) reduce { copy(refreshing = false) }
            }
        }
    }

    private fun uploadDraftPhoto(photo: DraftPhoto) {
        perform {
            try {
                val uploaded = api.upload(photo.localFile)
                val cached = photo.localFile
                reduce {
                    copy(
                        media = media + (uploaded.id to cached),
                        draftPhotos = draftPhotos.map {
                            if (it.localId == photo.localId) it.copy(mediaId = uploaded.id, uploading = false, failed = false)
                            else it
                        },
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reduce {
                    copy(draftPhotos = draftPhotos.map {
                        if (it.localId == photo.localId) it.copy(uploading = false, failed = true) else it
                    })
                }
                emit((e as? RequestFailure)?.reason ?: "图片上传失败，请点击缩略图重试")
            }
        }
    }

    private fun uploadReplyPhoto(photo: DraftPhoto) {
        perform {
            try {
                val uploaded = api.upload(photo.localFile)
                val cached = photo.localFile
                reduce {
                    copy(
                        media = media + (uploaded.id to cached),
                        replyPhotos = replyPhotos.map {
                            if (it.localId == photo.localId) it.copy(mediaId = uploaded.id, uploading = false, failed = false)
                            else it
                        },
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reduce {
                    copy(replyPhotos = replyPhotos.map {
                        if (it.localId == photo.localId) it.copy(uploading = false, failed = true) else it
                    })
                }
                emit((e as? RequestFailure)?.reason ?: "回复图片上传失败，请点击重试")
            }
        }
    }

    override fun accept(intent: Intent) {
        when (intent) {
            is Intent.VisibleMedia -> visibleMedia(intent)
            is Intent.SelectTab -> reduce { copy(tab = intent.tab) }
            is Intent.SelectFilter -> reduce { copy(filter = intent.filter) }
            is Intent.SelectMonth -> reduce { copy(monthFilter = intent.month) }
            is Intent.DraftTitle -> reduce { copy(title = intent.value) }
            is Intent.DraftLocation -> reduce { copy(location = intent.value) }
            is Intent.DraftMood -> reduce { copy(draftMood = if (draftMood == intent.value) "" else intent.value) }
            is Intent.DraftWeather -> reduce { copy(draftWeather = intent.value) }
            is Intent.Draft -> reduce { copy(draft = intent.value) }
            is Intent.RemoveDraftPhoto -> reduce { copy(draftPhotos = draftPhotos.filterNot { it.localId == intent.localId }) }
            is Intent.RetryDraftPhoto -> {
                val target = state.value.draftPhotos.firstOrNull { it.localId == intent.localId } ?: return
                reduce {
                    copy(draftPhotos = draftPhotos.map {
                        if (it.localId == intent.localId) it.copy(uploading = true, failed = false) else it
                    })
                }
                uploadDraftPhoto(target)
            }
            is Intent.AttachImages -> {
                if (intent.uris.isEmpty()) return
                val room = (9 - state.value.draftPhotos.size).coerceAtLeast(0)
                val picked = intent.uris.take(room)
                if (picked.isEmpty()) {
                    emit("最多可添加 9 张照片")
                    return
                }
                perform {
                    picked.forEach { uri ->
                        val file = withContext(io) { prepareImageForUpload(context, uri) }
                        val item = DraftPhoto(localId = UUID.randomUUID().toString(), sourceUri = uri, localFile = file, uploading = true)
                        reduce { copy(draftPhotos = draftPhotos + item) }
                        uploadDraftPhoto(item)
                    }
                }
            }
            is Intent.StartEditPost -> {
                val ids = decodeMediaIds(intent.post.mediaIdsJson)
                val existingPhotos = ids.mapNotNull { mid ->
                    state.value.media[mid]?.let { file ->
                        DraftPhoto(localId = mid, sourceUri = null, localFile = file, mediaId = mid, uploading = false, failed = false)
                    }
                }
                endEdit()
                for (photo in existingPhotos) editing.add(MediaUse.pin(photo.localFile))
                reduce {
                    copy(
                        editingPostId = intent.post.id,
                        title = intent.post.title,
                        location = intent.post.locationName,
                        draft = intent.post.contentMd,
                        draftMood = intent.post.mood,
                        draftWeather = intent.post.weather,
                        draftPhotos = existingPhotos,
                    )
                }
            }
            Intent.CancelEdit -> {
                endEdit()
                reduce { copy(editingPostId = null, title = "", location = "", draft = "", draftMood = "", draftWeather = "", draftPhotos = emptyList()) }
            }
            is Intent.TogglePinPost -> perform {
                api.updatePost(intent.post.id, PostInput(pinned = intent.post.pinned != 1))
                reload()
            }
            is Intent.Reply -> reduce { copy(reply = intent.value) }
            is Intent.RemoveReplyPhoto -> reduce { copy(replyPhotos = replyPhotos.filterNot { it.localId == intent.localId }) }
            is Intent.RetryReplyPhoto -> {
                val target = state.value.replyPhotos.firstOrNull { it.localId == intent.localId } ?: return
                reduce {
                    copy(replyPhotos = replyPhotos.map {
                        if (it.localId == intent.localId) it.copy(uploading = true, failed = false) else it
                    })
                }
                uploadReplyPhoto(target)
            }
            is Intent.AttachReplyImages -> {
                if (intent.uris.isEmpty()) return
                val room = (4 - state.value.replyPhotos.size).coerceAtLeast(0)
                val picked = intent.uris.take(room)
                if (picked.isEmpty()) {
                    emit("单条回复最多附加 4 张图片")
                    return
                }
                perform {
                    picked.forEach { uri ->
                        val file = withContext(io) { prepareImageForUpload(context, uri) }
                        val item = DraftPhoto(localId = UUID.randomUUID().toString(), sourceUri = uri, localFile = file, uploading = true)
                        reduce { copy(replyPhotos = replyPhotos + item) }
                        uploadReplyPhoto(item)
                    }
                }
            }
            is Intent.Target -> reduce { copy(target = intent.post, parent = intent.parent, reply = "", replyPhotos = emptyList()) }
            Intent.Publish -> perform {
                val s = state.value
                if (s.draftPhotos.any { it.uploading }) {
                    emit("图片正在上传，请稍候…")
                    return@perform
                }
                val failedCount = s.draftPhotos.count { it.failed || it.mediaId.isNullOrBlank() }
                if (failedCount > 0) {
                    emit("有 $failedCount 张图片上传失败，请点击重试或移除")
                    return@perform
                }
                val mediaIds = s.draftPhotos.mapNotNull { it.mediaId }
                val input = PostInput(
                    title = s.title.trim(),
                    contentMd = s.draft,
                    mediaIds = mediaIds,
                    locationName = s.location.trim(),
                    mood = s.draftMood.trim(),
                    weather = s.draftWeather.trim(),
                )
                if (s.editingPostId != null) {
                    api.updatePost(s.editingPostId, input)
                } else {
                    api.post(input)
                }
                reduce {
                    copy(
                        editingPostId = null, title = "", location = "", draft = "",
                        draftMood = "", draftWeather = "", draftPhotos = emptyList(),
                    )
                }
                endEdit()
                for (photo in s.draftPhotos) if (photo.sourceUri != null) {
                    confirmed(photo.mediaId.orEmpty(), photo.localFile)
                }
                reload()
            }
            is Intent.DeletePost -> perform {
                api.deletePost(intent.id)
                loading?.cancel()
                restoreFeed = false
                reduce { copy(threads = threads.filterNot { it.post.id == intent.id }) }
                // 服务端已经确认删除，即使离开页面也要完成本机的短事务。
                withContext(NonCancellable + io) { sync.removePost(owner.key, intent.id) }
                ensureActive()
                reload()
            }
            is Intent.React -> perform {
                val value = if (intent.emoji.isNotEmpty()) {
                    ReactionInput(intent.parent, "emoji", intent.emoji)
                } else {
                    val s = state.value
                    if (s.replyPhotos.any { it.uploading }) {
                        emit("图片正在上传，请稍候…")
                        return@perform
                    }
                    if (s.replyPhotos.any { it.failed || it.mediaId.isNullOrBlank() }) {
                        emit("有图片上传失败，请重试或移除")
                        return@perform
                    }
                    val imgsMd = s.replyPhotos.mapNotNull { it.mediaId }.joinToString("\n") { "![照片](loomi://media/$it)" }
                    val combined = listOf(s.reply.trim(), imgsMd).filter { it.isNotBlank() }.joinToString("\n")
                    if (combined.isBlank()) return@perform
                    ReactionInput(intent.parent, "reply", content = combined)
                }
                val photos = state.value.replyPhotos
                api.react(intent.post, value)
                reduce { copy(reply = "", replyPhotos = emptyList(), target = "", parent = "") }
                if (intent.emoji.isEmpty()) for (photo in photos) confirmed(photo.mediaId.orEmpty(), photo.localFile)
                reload()
            }
            is Intent.UpdateSpaceCover -> perform {
                reduce { copy(uploadingCover = true) }
                val file = withContext(io) { prepareImageForUpload(context, intent.uri) }
                try {
                    val m = api.upload(file)
                    api.updateSpace(SpaceMetaInput(m.id, sync.member.value.pair.spaceBio))
                    confirmed(m.id, file)
                    sync.refresh()
                } finally {
                    file.delete()
                    reduce { copy(uploadingCover = false) }
                }
            }
            is Intent.UpdateSpaceBio -> perform {
                api.updateSpace(SpaceMetaInput(sync.member.value.pair.spaceCoverMediaId, intent.bio.trim()))
                sync.refresh()
            }
            is Intent.CreateAlbum -> perform {
                if (intent.name.isBlank()) return@perform
                val request = Any()
                val deleted = mutableSetOf<String>()
                albumCreations[request] = deleted
                val album = try {
                    api.createAlbum(PlazaAlbumInput(intent.name.trim(), intent.description.trim()))
                } finally {
                    albumCreations.remove(request)
                }
                if (album.id in deleted) return@perform
                pendingAlbumChanges?.add(album.id)
                reduce {
                    // 事件触发的全量刷新可能先于新建响应带回同一相册。
                    val updated = if (albums.any { it.id == album.id }) albums else listOf(album) + albums
                    copy(albums = updated, selectedAlbumId = album.id)
                }
            }
            is Intent.DeleteAlbum -> perform {
                api.deleteAlbum(intent.id)
                albumCreations.values.forEach { it.add(intent.id) }
                pendingAlbumChanges?.add(intent.id)
                reduce {
                    copy(
                        albums = albums.filterNot { it.id == intent.id },
                        selectedAlbumId = if (selectedAlbumId == intent.id) null else selectedAlbumId,
                    )
                }
            }
            is Intent.OpenAlbum -> {
                reduce { copy(selectedAlbumId = intent.id) }
                refreshPhotos(intent.id)
            }
            is Intent.AddAlbumPhotos -> {
                if (intent.uris.isEmpty()) return
                perform {
                    reduce { copy(uploadingAlbumPhotos = uploadingAlbumPhotos + intent.uris.size) }
                    try {
                        for (uri in intent.uris) {
                            val file = withContext(io) { prepareImageForUpload(context, uri) }
                            try {
                                val uploaded = api.upload(file)
                                api.addAlbumPhoto(intent.albumId, PlazaAlbumPhotoInput(uploaded.id))
                                confirmed(uploaded.id, file)
                            } finally {
                                file.delete()
                            }
                        }
                        loadPhotos(intent.albumId, updateAlbums = true)
                    } finally {
                        reduce { copy(uploadingAlbumPhotos = (uploadingAlbumPhotos - intent.uris.size).coerceAtLeast(0)) }
                    }
                }
            }
            is Intent.DeleteAlbumPhoto -> perform {
                // 等待删除确认时，推送可能提前刷新照片列表。
                val deleted = state.value.albumPhotos[intent.albumId]?.firstOrNull { it.id == intent.photoId }
                api.deleteAlbumPhoto(intent.albumId, intent.photoId)
                // 删除已生效。旧请求或后续刷新失败都不能继续授权查看。
                if (state.value.selectedAlbumId == intent.albumId) photosJob?.cancel()
                reduce {
                    val remaining = albumPhotos[intent.albumId].orEmpty().filterNot { it.id == intent.photoId }
                    // 服务端按时间倒序返回完整照片列表。等摘要时先用剩余首图替换已删除的封面。
                    copy(
                        albumPhotos = albumPhotos + (intent.albumId to remaining),
                        albums = albums.map { album ->
                            if (album.id != intent.albumId) return@map album
                            val cover = if (album.coverMediaId == deleted?.mediaId) {
                                remaining.firstOrNull()?.mediaId.orEmpty()
                            } else album.coverMediaId
                            album.copy(coverMediaId = cover, photoCount = remaining.size)
                        },
                    )
                }
                loadPhotos(intent.albumId, updateAlbums = true)
            }
            is Intent.PostGuestbook -> perform {
                if (intent.content.isBlank()) return@perform
                api.postGuestbook(GuestbookInput(intent.content.trim()))
                val entries = api.guestbook()
                reduce { copy(guestbook = entries) }
            }
            is Intent.ReplyGuestbook -> perform {
                if (intent.reply.isBlank()) return@perform
                api.replyGuestbook(intent.id, GuestbookReplyInput(intent.reply.trim()))
                val entries = api.guestbook()
                reduce { copy(guestbook = entries) }
            }
            is Intent.DeleteGuestbook -> perform {
                api.deleteGuestbook(intent.id)
                val entries = api.guestbook()
                reduce { copy(guestbook = entries) }
            }
            Intent.Reload -> reload()
        }
    }
}

internal fun decodeMediaIds(json: String): List<String> {
    if (json.isBlank() || json == "null") return emptyList()
    return runCatching { codec.decodeFromString<List<String>>(json) }.getOrDefault(emptyList())
}
