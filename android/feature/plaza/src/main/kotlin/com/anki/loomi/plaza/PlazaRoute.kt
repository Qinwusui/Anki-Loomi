package com.anki.loomi.plaza

import android.Manifest
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Reply
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*
import org.koin.compose.viewmodel.koinViewModel
import kotlinx.coroutines.delay
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

/** 仅路由层依赖 ViewModel。 */
@Composable
fun PlazaRoute(
    targetPostId: String? = null,
    targetPostTick: Int = 0,
    onPostTargetConsumed: () -> Unit = {},
    onReplyToChat: (QuotedPost) -> Unit = {},
): Unit {
    val vm = koinViewModel<PlazaViewModel>()
    val state by vm.state.collectAsStateWithLifecycle()
    Notices(vm.effects)
    PlazaScreen(
        s = state,
        targetPostId = targetPostId,
        targetPostTick = targetPostTick,
        onPostTargetConsumed = onPostTargetConsumed,
        onReplyToChat = onReplyToChat,
        send = vm::accept,
    )
}

private enum class Editor { Publish, Reply, Bio, NewAlbum, GuestbookReply }
private val MOODS = listOf("🥰 开心", "✨ 心动", "☕ 悠闲", "🌙 想你", "🌧️ emo", "🎉 庆祝")
private val REPLY_EMOJIS = listOf("❤️", "🥰", "😘", "🫂", "💞", "✨", "🌙", "☕", "🍓", "🎉", "😭", "👍")
private val MONTH_FMT = DateTimeFormatter.ofPattern("yyyy-MM")
private val MONTH_LABEL_FMT = DateTimeFormatter.ofPattern("yyyy年MM月")
private val POST_TIME_FMT = DateTimeFormatter.ofPattern("MM-dd HH:mm")

private sealed interface GallerySource {
    data class Album(val id: String) : GallerySource
    data class Month(val label: String) : GallerySource
    data class FeedPost(val id: String) : GallerySource
}

private data class GalleryViewer(
    val source: GallerySource,
    val ids: List<String>,
    val initialIndex: Int,
    val albumPhotos: List<PlazaAlbumPhoto> = emptyList(),
)

/** 情侣 QQ 空间：自定义头部封面 + 说说（九宫格/心情/置顶/筛选）+ 双人相册 + 留言板。 */
@Composable
fun PlazaScreen(
    s: State,
    targetPostId: String? = null,
    targetPostTick: Int = 0,
    onPostTargetConsumed: () -> Unit = {},
    onReplyToChat: (QuotedPost) -> Unit = {},
    send: (Intent) -> Unit,
): Unit {
    val member = LocalMember.current
    // 只替换相册分支，保留说说和留言板。弹出的照片浏览器也随授权立即关闭。
    if (s.tab == PlazaTab.Albums && !LocalLock.current.allowed(LockArea.Album)) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column {
                needsUnlock(LockArea.Album)
                Action("返回说说", "album.unlock.back") { send(Intent.SelectTab(PlazaTab.Feed)) }
            }
        }
        return
    }
    if (s.tab == PlazaTab.Albums) PickerScope(LockArea.Album)
    val wide = LocalTablet.current
    val context = LocalContext.current
    val p = LocalFluentPalette.current
    val myName = LocalUserName.current

    var selected by rememberSaveable { mutableStateOf("") }
    var editor by rememberSaveable { mutableStateOf<Editor?>(null) }
    var gallery by remember(member.key, s.tab) { mutableStateOf<GalleryViewer?>(null) }
    var draftPreviewFile by remember { mutableStateOf<File?>(null) }
    var deleteTarget by rememberSaveable { mutableStateOf<String?>(null) }
    var bioDraft by rememberSaveable { mutableStateOf("") }
    var albumName by rememberSaveable { mutableStateOf("") }
    var albumDesc by rememberSaveable { mutableStateOf("") }
    var guestbookInput by rememberSaveable { mutableStateOf("") }
    var replyGbTarget by rememberSaveable { mutableStateOf("") }
    var replyGbDraft by rememberSaveable { mutableStateOf("") }
    var emojiTarget by remember { mutableStateOf<Pair<String, String>?>(null) }

    val multiPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(9)) { uris ->
        if (uris.isNotEmpty()) send(Intent.AttachImages(uris))
    }
    val replyPhotoPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(4)) { uris ->
        if (uris.isNotEmpty()) send(Intent.AttachReplyImages(uris))
    }
    val coverPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        uri?.let { send(Intent.UpdateSpaceCover(it)) }
    }
    val albumPhotoPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(9)) { uris ->
        val aid = s.selectedAlbumId
        if (aid != null && uris.isNotEmpty()) send(Intent.AddAlbumPhotos(aid, uris))
    }
    var captureUri by remember { mutableStateOf<Uri?>(null) }
    var captureForReply by remember { mutableStateOf(false) }
    val takePhoto = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        if (ok) captureUri?.let {
            if (captureForReply) send(Intent.AttachReplyImages(listOf(it)))
            else send(Intent.AttachImages(listOf(it)))
        }
    }
    val camPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            val dir = File(context.cacheDir, "capture").apply { mkdirs() }
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", File(dir, "plaza_${System.currentTimeMillis()}.jpg"))
            captureUri = uri
            takePhoto.launch(uri)
        }
    }

    val months = remember(s.threads) {
        s.threads.map {
            Instant.ofEpochSecond(it.post.createdAt).atZone(ZoneId.systemDefault()).format(MONTH_FMT)
        }.distinct()
    }
    val filteredThreads = remember(s.threads, s.filter, s.monthFilter, member.uid) {
        s.threads.filter { t ->
            val matchAuthor = when (s.filter) {
                FeedFilter.All -> true
                FeedFilter.Partner -> t.post.authorId != member.uid
                FeedFilter.Photos -> decodeMediaIds(t.post.mediaIdsJson).isNotEmpty()
            }
            val matchMonth = if (s.monthFilter.isBlank()) true else {
                Instant.ofEpochSecond(t.post.createdAt).atZone(ZoneId.systemDefault()).format(MONTH_FMT) == s.monthFilter
            }
            matchAuthor && matchMonth
        }
    }
    val current = filteredThreads.find { it.post.id == selected } ?: filteredThreads.firstOrNull()
    val reactions = remember(s.threads) {
        s.threads.associate { thread ->
            thread.post.id to thread.replies.filter { it.emoji.isNotBlank() }.groupBy { it.parentId.orEmpty() }
        }
    }
    // 先按 ID 排版占位，避免用“已经下载”代替“出现在视口”。
    val wallByMonth = remember(s.threads) {
        s.threads.flatMap { t ->
            val month = Instant.ofEpochSecond(t.post.createdAt).atZone(ZoneId.systemDefault()).format(MONTH_LABEL_FMT)
            decodeMediaIds(t.post.mediaIdsJson).map { month to it }
        }.groupBy({ it.first }, { it.second })
    }

    fun reply(post: String, parent: String) {
        send(Intent.Target(post, parent))
        editor = Editor.Reply
    }
    fun quoteToChat(post: Post) {
        onReplyToChat(
            QuotedPost(
                id = post.id,
                authorId = post.authorId,
                title = post.title.trim(),
                excerpt = plainPostExcerpt(post.contentMd),
                mediaId = firstPostMediaId(post.mediaIdsJson, post.contentMd),
            )
        )
    }
    val listState = rememberLazyListState()
    var pendingTargetPostId by remember { mutableStateOf<String?>(null) }
    var highlightedPostId by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(targetPostTick, targetPostId) {
        val id = targetPostId ?: return@LaunchedEffect
        pendingTargetPostId = id
        editor = null
        if (s.tab != PlazaTab.Feed) send(Intent.SelectTab(PlazaTab.Feed))
        if (s.filter != FeedFilter.All) send(Intent.SelectFilter(FeedFilter.All))
        if (s.monthFilter.isNotBlank()) send(Intent.SelectMonth(""))
    }
    LaunchedEffect(pendingTargetPostId, s.loaded, s.tab, s.filter, s.monthFilter, filteredThreads) {
        val id = pendingTargetPostId ?: return@LaunchedEffect
        if (!s.loaded || s.tab != PlazaTab.Feed || s.filter != FeedFilter.All || s.monthFilter.isNotBlank()) {
            return@LaunchedEffect
        }
        val index = filteredThreads.indexOfFirst { it.post.id == id }
        if (index < 0) {
            pendingTargetPostId = null
            Toast.makeText(context, "原说说已删除", Toast.LENGTH_SHORT).show()
            onPostTargetConsumed()
            return@LaunchedEffect
        }
        selected = id
        highlightedPostId = id
        withFrameNanos {}
        listState.animateScrollToItem(3 + index)
        pendingTargetPostId = null
        onPostTargetConsumed()
    }
    LaunchedEffect(highlightedPostId) {
        val id = highlightedPostId ?: return@LaunchedEffect
        delay(1600)
        if (highlightedPostId == id) highlightedPostId = null
    }

    CompositionLocalProvider(LocalMediaLoader provides { id -> s.media[id] }) {
        FluentPage(
            "plaza", refreshing = s.refreshing, onRefresh = { send(Intent.Reload) }, top = {
            FluentTopBar("甜蜜广场", "专属二人 QQ 空间") {
                if (member.writable) {
                    FluentIconButton(Icons.Rounded.Add, "发说说", "post.open") {
                        send(Intent.CancelEdit)
                        editor = Editor.Publish
                    }
                    // 时间线无需开通模型，仍由助手宿主验证登录、配对和投屏状态。
                    LocalLifeAI.current?.let { launcher ->
                        FluentMoreMenu(
                            buildList {
                                add(FluentMenuItem("那年今日", "plaza.onDay", Icons.Rounded.History) {
                                    launcher.open("on_day")
                                })
                                if (member.pair.memoirAvailable) {
                                    add(FluentMenuItem("写回忆录", "life.memoir", Icons.Rounded.AutoAwesome) {
                                        launcher.open("memoir")
                                    })
                                }
                            },
                            tag = "plaza.more",
                            label = "广场更多操作",
                        )
                    }
                }
            }
        }, listState = listState, master = {
            item(key = "qzone.header") {
                SpaceHeaderCard(
                    coverFile = s.media[member.pair.spaceCoverMediaId],
                    onVisible = {
                        val id = member.pair.spaceCoverMediaId
                        if (id.isNotBlank()) send(Intent.VisibleMedia(listOf(id)))
                    },
                    myName = myName,
                    partnerName = member.partnerName,
                    loveStartDate = member.pair.loveStartDate,
                    bio = member.pair.spaceBio,
                    uploadingCover = s.uploadingCover,
                    writable = member.writable,
                    onChangeCover = { coverPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                    onEditBio = { bioDraft = member.pair.spaceBio; editor = Editor.Bio },
                )
            }
            item(key = "qzone.tabs") {
                FluentSegmentedControl(
                    options = PlazaTab.entries.map { it.label },
                    selected = PlazaTab.entries.indexOf(s.tab),
                    tags = listOf("plaza.tab.feed", "plaza.tab.albums", "plaza.tab.guestbook"),
                ) { idx -> send(Intent.SelectTab(PlazaTab.entries[idx])) }
            }

            val failed = s.tab in s.failures ||
                (s.tab == PlazaTab.Albums && s.failedAlbum != null && s.failedAlbum == s.selectedAlbumId)
            if (failed) item(key = "plaza.retry") {
                GlassCard("${s.tab.label}未能刷新", "plaza.error") {
                    Action("重新加载", "plaza.retry") { send(Intent.Reload) }
                }
            }
            when (s.tab) {
                PlazaTab.Feed -> {
                    item(key = "feed.filters") {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FeedFilter.entries.forEach { f ->
                                    FluentChip(f.label, s.filter == f, onClick = { send(Intent.SelectFilter(f)) })
                                }
                            }
                            if (months.isNotEmpty()) {
                                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    FluentChip("全部月份", s.monthFilter.isBlank(), onClick = { send(Intent.SelectMonth("")) })
                                    months.forEach { m ->
                                        FluentChip(m, s.monthFilter == m, onClick = {
                                            send(Intent.SelectMonth(if (s.monthFilter == m) "" else m))
                                        })
                                    }
                                }
                            }
                        }
                    }
                    if (filteredThreads.isEmpty() && !failed && s.loaded) {
                        item(key = "plaza.empty") {
                            GlassCard("还没有说说", "plaza.empty") {
                                Muted("点右上角「发说说」，记录两个人的日常与照片")
                            }
                        }
                    }
                    filteredThreads.forEach { thread ->
                        val post = thread.post
                        item(key = post.id) {
                            val mine = post.authorId == member.uid
                            val name = if (mine) myName else member.partnerName
                            val authorAvatar = if (mine) LocalMyAvatarFile.current else LocalPartnerAvatarFile.current
                            val pick = if (wide) Modifier.clickable { selected = post.id } else Modifier
                            val mediaIds = remember(post.mediaIdsJson) { decodeMediaIds(post.mediaIdsJson) }
                            val rootEmojis = reactions[post.id]?.get("").orEmpty()
                            val highlightAlpha by animateFloatAsState(
                                targetValue = if (post.id == highlightedPostId) .20f else 0f,
                                animationSpec = tween(350),
                                label = "postTargetHighlight",
                            )

                            GlassCard(
                                "", "post." + post.id, pick.onVisibilityChanged(minFractionVisible = .01f) { visible ->
                                    if (visible && (mediaIds.isNotEmpty() || "loomi://media/" in post.contentMd))
                                        send(Intent.VisibleMedia(mediaIds, post.contentMd))
                                },
                                overlay = if (highlightAlpha > .001f) {
                                    Brush.linearGradient(
                                        listOf(p.primary.copy(alpha = highlightAlpha), p.loveAccent.copy(alpha = highlightAlpha))
                                    )
                                } else null,
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    GradientAvatar(name, 34.dp, image = authorAvatar)
                                    Column(Modifier.weight(1f)) {
                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Heading(name)
                                            if (post.pinned == 1) PillBadge("置顶", Tone.Love, icon = Icons.Rounded.PushPin)
                                        }
                                        val timeStr = Instant.ofEpochSecond(post.createdAt).atZone(ZoneId.systemDefault()).format(POST_TIME_FMT)
                                        val meta = buildList {
                                            add(timeStr)
                                            if (post.locationName.isNotBlank()) add(post.locationName)
                                            if (post.weather.isNotBlank()) add(post.weather)
                                        }.joinToString(" · ")
                                        Muted(meta)
                                    }
                                    if (post.mood.isNotBlank()) PillBadge(post.mood, Tone.Primary)
                                    if (member.writable) {
                                        FluentMoreMenu(
                                            buildList {
                                                add(FluentMenuItem("回复到聊天", "post.quote.${post.id}", Icons.AutoMirrored.Rounded.Reply) {
                                                    quoteToChat(post)
                                                })
                                                add(FluentMenuItem(
                                                    if (post.pinned == 1) "取消置顶" else "置顶说说",
                                                    "post.pin.${post.id}", Icons.Rounded.PushPin,
                                                ) { send(Intent.TogglePinPost(post)) })
                                                if (mine) {
                                                    add(FluentMenuItem("编辑说说", "post.edit.${post.id}", Icons.Rounded.Edit) {
                                                        send(Intent.StartEditPost(post))
                                                        editor = Editor.Publish
                                                    })
                                                    add(FluentMenuItem("删除", "post.del.${post.id}", Icons.Rounded.DeleteOutline,
                                                        destructive = true) { deleteTarget = post.id })
                                                }
                                            },
                                            tag = "post.menu.${post.id}",
                                            label = "动态操作",
                                        )
                                    }
                                }
                                if (post.title.isNotBlank()) Heading(post.title)
                                if (post.contentMd.isNotBlank()) LoomiMarkdown(post.contentMd, "body." + post.id)
                                if (mediaIds.isNotEmpty()) {
                                    QzonePhotoGrid(mediaIds, s.media) { idx ->
                                        gallery = GalleryViewer(GallerySource.FeedPost(post.id), mediaIds, idx)
                                    }
                                }
                                // QQ空间式点赞头像条
                                if (rootEmojis.isNotEmpty()) {
                                    val likers = rootEmojis.map { r ->
                                        val who = if (r.authorId == member.uid) myName else member.partnerName
                                        "${r.emoji} $who"
                                    }.distinct().joinToString("、")
                                    Row(
                                        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                                            .background(p.primary.copy(.08f)).padding(horizontal = 10.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Icon(Icons.Rounded.Favorite, null, Modifier.size(14.dp), tint = p.loveAccent)
                                        Text("$likers 觉得很赞", fontSize = 12.sp, color = p.textPrimary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                                Respond(post.id, "", rootEmojis, send, ::reply) { pId, parentId ->
                                    emojiTarget = pId to parentId
                                }
                                if (wide) Action("${thread.replies.count { it.reactionType != "emoji" }} 条回复", "thread." + post.id) { selected = post.id }
                            }
                        }
                        if (!wide) replies(thread, reactions[post.id].orEmpty(), send, ::reply) { pId, parentId ->
                            emojiTarget = pId to parentId
                        }
                    }
                }

                PlazaTab.Albums -> {
                    val activeAlbum = s.albums.firstOrNull { it.id == s.selectedAlbumId }
                    if (activeAlbum != null) {
                        val photos = s.albumPhotos[activeAlbum.id].orEmpty()
                        item(key = "album.detail.bar") {
                            GlassCard("", "album.detail") {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    FluentIconButton(Icons.Rounded.ArrowBackIosNew, "返回相册", "album.back") { send(Intent.OpenAlbum(null)) }
                                    Column(Modifier.weight(1f)) {
                                        Heading(activeAlbum.name)
                                        Muted(activeAlbum.description.ifBlank { "${photos.size} 张照片" })
                                    }
                                    if (member.writable) {
                                        FluentButton(
                                            if (s.uploadingAlbumPhotos > 0) "上传中…" else "传照片",
                                            ButtonStyle.Primary,
                                            Modifier.testTag("album.upload"),
                                            enabled = s.uploadingAlbumPhotos == 0,
                                            icon = Icons.Rounded.AddPhotoAlternate,
                                        ) {
                                            albumPhotoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                                        }
                                        val reference = rememberChatLinkMenuItem("album", activeAlbum.id, "引用相册到聊天")
                                        FluentMoreMenu(
                                            listOfNotNull(reference, FluentMenuItem("删除相册", "album.del",
                                                Icons.Rounded.DeleteOutline, destructive = true) {
                                                send(Intent.DeleteAlbum(activeAlbum.id))
                                            }),
                                            tag = "album.menu",
                                            label = "相册操作",
                                        )
                                    }
                                }
                            }
                        }
                        if (photos.isEmpty()) {
                            if (!failed && activeAlbum.id in s.albumPhotos) item(key = "album.empty") {
                                GlassCard("空相册", "album.photos.empty") { Muted("点击右上角「传照片」放入两人的珍贵合影") }
                            }
                        } else {
                            item(key = "album.photos.grid") {
                                GlassCard("", "album.photos.card") {
                                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        photos.chunked(3).forEachIndexed { rowIdx, row ->
                                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                                row.forEachIndexed { colIdx, ap ->
                                                    val idx = rowIdx * 3 + colIdx
                                                    Box(Modifier.weight(1f).aspectRatio(1f).clip(RoundedCornerShape(10.dp))
                                                        .background(p.cardSurface.copy(.5f)).loadVisible(ap.mediaId, send)) {
                                                        val open = Modifier.fillMaxSize().testTag("album.photo.${ap.id}")
                                                            .clickable(onClickLabel = "浏览相册照片", role = Role.Button) {
                                                                gallery = GalleryViewer(GallerySource.Album(activeAlbum.id),
                                                                    photos.map { it.mediaId }, idx, photos)
                                                            }
                                                        val file = s.media[ap.mediaId]
                                                        if (file != null) {
                                                            LoomiImage(file, "相册照片", open, ContentScale.Crop)
                                                        } else {
                                                            Box(open, contentAlignment = Alignment.Center) {
                                                                Icon(Icons.Rounded.Image, "相册照片待加载", tint = p.textSecondary)
                                                            }
                                                        }
                                                    }
                                                }
                                                repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        item(key = "albums.header") {
                            GlassCard("主题相册", "albums.custom") {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Muted("按旅行、纪念日归档你们的专属照片", Modifier.weight(1f))
                                    if (member.writable) FluentIconButton(Icons.Rounded.CreateNewFolder, "新建相册", "album.new") {
                                        albumName = ""; albumDesc = ""; editor = Editor.NewAlbum
                                    }
                                }
                                if (s.albums.isEmpty()) {
                                    if (!failed) Muted("还没有自定义相册")
                                } else {
                                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                        s.albums.chunked(2).forEach { pair ->
                                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                                pair.forEach { album ->
                                                    Column(
                                                        Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
                                                            .background(p.cardSurface.copy(.65f))
                                                            .border(1.dp, p.borderHighlight.copy(.4f), RoundedCornerShape(12.dp))
                                                            .clickable { send(Intent.OpenAlbum(album.id)) }
                                                            .padding(8.dp),
                                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                                    ) {
                                                        Box(Modifier.fillMaxWidth().height(92.dp).clip(RoundedCornerShape(8.dp))
                                                            .loadVisible(album.coverMediaId, send)
                                                            .background(Brush.linearGradient(listOf(p.primary.copy(.22f), p.secondary.copy(.22f)))),
                                                            contentAlignment = Alignment.Center) {
                                                            val cover = s.media[album.coverMediaId]
                                                            if (cover != null) LoomiImage(cover, album.name, Modifier.fillMaxSize(), ContentScale.Crop)
                                                            else Icon(Icons.Rounded.PhotoLibrary, null, Modifier.size(28.dp), p.primary)
                                                        }
                                                        Text(album.name, fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                        Muted("${album.photoCount} 张照片")
                                                    }
                                                }
                                                if (pair.size == 1) Spacer(Modifier.weight(1f))
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        item(key = "albums.wall") {
                            GlassCard("时光照片墙", "albums.wall") {
                                if (wallByMonth.isEmpty()) {
                                    Muted("发带图说说后，这里会自动按月份汇总照片墙")
                                } else {
                                    wallByMonth.forEach { (month, ids) ->
                                        Text(month, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, color = p.primary)
                                        ids.chunked(3).forEachIndexed { rowIndex, row ->
                                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                                row.forEachIndexed { column, id ->
                                                    Box(Modifier.weight(1f).aspectRatio(1f).clip(RoundedCornerShape(10.dp))
                                                        .background(p.cardSurface).loadVisible(id, send)) {
                                                        s.media[id]?.let { file ->
                                                            LoomiImage(file, "时光照片", Modifier.fillMaxSize().clickable {
                                                                gallery = GalleryViewer(GallerySource.Month(month), ids, rowIndex * 3 + column)
                                                            }, ContentScale.Crop)
                                                        }
                                                    }
                                                }
                                                repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                PlazaTab.Guestbook -> {
                    item(key = "guestbook.compose") {
                        GlassCard("双人留言板 · 共 ${s.guestbook.size} 条", "guestbook.compose") {
                            Muted("留下想悄悄告诉对方的话、约定或小碎碎念")
                            if (member.writable) {
                                FluentInput("给 TA 写一句留言…", guestbookInput, Modifier.testTag("gb.input"), lines = 3) {
                                    guestbookInput = it
                                }
                                FluentButton("写上留言板", ButtonStyle.Primary, enabled = guestbookInput.isNotBlank(), icon = Icons.AutoMirrored.Rounded.Send) {
                                    send(Intent.PostGuestbook(guestbookInput))
                                    guestbookInput = ""
                                }
                            }
                        }
                    }
                    if (s.guestbook.isEmpty() && !failed) {
                        item(key = "gb.empty") { GlassCard("还没有留言", "gb.empty") { Muted("写下第一条暖心留言吧") } }
                    }
                    items(s.guestbook, key = { "gb." + it.id }) { entry ->
                        val authorName = if (entry.authorId == member.uid) myName else member.partnerName
                        val authorAvatar = if (entry.authorId == member.uid) LocalMyAvatarFile.current else LocalPartnerAvatarFile.current
                        val timeStr = Instant.ofEpochSecond(entry.createdAt).atZone(ZoneId.systemDefault()).format(POST_TIME_FMT)
                        GlassCard("", "gb." + entry.id) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                GradientAvatar(authorName, 30.dp, image = authorAvatar)
                                Column(Modifier.weight(1f)) {
                                    Heading(authorName)
                                    Muted(timeStr)
                                }
                                if (member.writable) {
                                    val reference = rememberChatLinkMenuItem("guestbook", entry.id)
                                    FluentMoreMenu(
                                        listOfNotNull(
                                            reference,
                                            FluentMenuItem("回复", "gb.reply.${entry.id}", Icons.AutoMirrored.Rounded.Reply) {
                                                replyGbTarget = entry.id
                                                replyGbDraft = entry.replyContent
                                                editor = Editor.GuestbookReply
                                            },
                                            FluentMenuItem("删除留言", "gb.del.${entry.id}", Icons.Rounded.DeleteOutline,
                                                destructive = true) { send(Intent.DeleteGuestbook(entry.id)) },
                                        ),
                                        tag = "gb.menu.${entry.id}",
                                        label = "留言操作",
                                    )
                                }
                            }
                            Text(entry.content, fontSize = 14.sp, lineHeight = 20.sp)
                            if (entry.replyContent.isNotBlank()) {
                                val replier = if (entry.replyAuthorId == member.uid) myName else member.partnerName
                                Row(
                                    Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                                        .background(p.primary.copy(.09f)).padding(10.dp, 7.dp),
                                ) {
                                    Text("$replier 回复：${entry.replyContent}", fontSize = 12.5.sp, color = p.textPrimary)
                                }
                            }
                        }
                    }
                }
            }
        }, detail = {
            if (wide && s.tab == PlazaTab.Feed) {
                item { Heading(current?.post?.title?.ifBlank { "树形表态与回复" } ?: "树形表态与回复") }
                if (current != null) replies(current, reactions[current.post.id].orEmpty(), send, ::reply) { pId, parentId ->
                    emojiTarget = pId to parentId
                }
                if (current?.replies?.none { it.reactionType != "emoji" } != false) item { Muted("还没有回复") }
            }
        })
    }

    gallery?.let { viewer ->
        // 授权来自当前相册或说说。来源变化时立即收起，不能继续显示旧文件。
        val authorized = when (val source = viewer.source) {
            is GallerySource.Album -> s.albumPhotos[source.id]
                ?.takeIf { s.selectedAlbumId == source.id && s.albums.any { it.id == source.id } }
                ?.takeIf { it.map { photo -> photo.id } == viewer.albumPhotos.map { photo -> photo.id } }
                ?.map { it.mediaId }
            is GallerySource.Month -> wallByMonth[source.label]
            is GallerySource.FeedPost -> s.threads.firstOrNull { it.post.id == source.id }
                ?.let { decodeMediaIds(it.post.mediaIdsJson) }
        }
        if (authorized == viewer.ids) {
            key(member.key, viewer) {
                SwipeGalleryDialog(
                    viewer, s.media, send,
                    onDeletePhoto = { albumId, photoId ->
                        gallery = null
                        send(Intent.DeleteAlbumPhoto(albumId, photoId))
                    },
                    onDismiss = { gallery = null },
                )
            }
        } else {
            LaunchedEffect(viewer) { gallery = null }
        }
    }
    draftPreviewFile?.let { file ->
        FullscreenImageDialog(file) { draftPreviewFile = null }
    }
    deleteTarget?.let { pid ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Heading("删除这条说说？") },
            text = { Text("删除后双方都无法恢复。") },
            confirmButton = { FluentButton("删除", ButtonStyle.Danger) { send(Intent.DeletePost(pid)); deleteTarget = null } },
            dismissButton = { Action("取消", "post.del.cancel") { deleteTarget = null } },
        )
    }
    if (member.writable) {
        emojiTarget?.let { (postId, parentId) ->
            val selectedEmojis = reactions[postId]?.get(parentId).orEmpty()
                .filter { it.authorId == member.uid }
                .map { it.emoji }
                .toSet()
            FluentEmojiPickerSheet(
                title = "选择表情表态",
                selectedEmojis = selectedEmojis,
                onSelect = { emoji ->
                    send(Intent.React(postId, parentId, emoji))
                    emojiTarget = null
                },
                onDismiss = { emojiTarget = null },
            )
        }
    }

    if (member.writable) when (editor) {
        Editor.Publish -> FluentSheet(if (s.editingPostId == null) "发表说说" else "编辑说说", { editor = null; send(Intent.CancelEdit) }, Modifier.testTag("post.editor")) {
            FluentInput("标题（可选）", s.title, Modifier.testTag("post.title")) { send(Intent.DraftTitle(it)) }
            FluentInput("支持 Markdown（如 # 标题、**加粗**、> 引用）", s.draft, Modifier.testTag("post.draft").heightIn(min = 120.dp), lines = 8) {
                send(Intent.Draft(it))
            }
            Text("心情标签", fontSize = 12.sp, color = p.textSecondary, fontWeight = FontWeight.SemiBold)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                MOODS.forEach { m ->
                    FluentChip(m, s.draftMood == m, onClick = { send(Intent.DraftMood(m)) })
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FluentInput("地点（可选）", s.location, Modifier.weight(1f).testTag("post.location")) { send(Intent.DraftLocation(it)) }
                FluentInput("天气（可选）", s.draftWeather, Modifier.weight(1f).testTag("post.weather")) { send(Intent.DraftWeather(it)) }
            }
            Actions {
                FluentIconButton(Icons.Rounded.Image, "选照片（最多9张）", "post.pickImg") {
                    multiPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                }
                FluentIconButton(Icons.Rounded.PhotoCamera, "拍照", "post.takeImg") {
                    captureForReply = false
                    camPerm.launch(Manifest.permission.CAMERA)
                }
            }
            if (s.draftPhotos.isNotEmpty()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    s.draftPhotos.forEach { photo ->
                        Box(Modifier.size(76.dp).clip(RoundedCornerShape(10.dp)).background(p.cardSurface.copy(.5f))) {
                            LoomiImage(
                                photo.localFile,
                                "附件",
                                Modifier.fillMaxSize().clickable { draftPreviewFile = photo.localFile },
                                ContentScale.Crop,
                            )
                            if (photo.uploading) {
                                Box(Modifier.fillMaxSize().background(Color.Black.copy(.45f)), Alignment.Center) {
                                    CircularProgressIndicator(Modifier.size(22.dp), color = Color.White, strokeWidth = 2.dp)
                                }
                            } else if (photo.failed) {
                                Box(Modifier.fillMaxSize().background(Color(0x99C50F1F))
                                    .clickable { send(Intent.RetryDraftPhoto(photo.localId)) }, Alignment.Center) {
                                    Text("重试", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                            Box(Modifier.align(Alignment.TopEnd).padding(3.dp).background(Color.Black.copy(.6f), CircleShape)
                                .clickable { send(Intent.RemoveDraftPhoto(photo.localId)) }.padding(3.dp)) {
                                Icon(Icons.Rounded.Close, "移除", Modifier.size(13.dp), tint = Color.White)
                            }
                        }
                    }
                }
            }
            val uploadingCount = s.draftPhotos.count { it.uploading }
            val hasFailed = s.draftPhotos.any { it.failed }
            val canPublish = uploadingCount == 0 && !hasFailed && (s.draft.isNotBlank() || s.draftPhotos.isNotEmpty() || s.title.isNotBlank())
            val btnLabel = when {
                uploadingCount > 0 -> "正在上传图片 (${s.draftPhotos.size - uploadingCount}/${s.draftPhotos.size})…"
                hasFailed -> "有图片上传失败，请重试或移除"
                s.editingPostId != null -> "保存修改"
                else -> "发布说说"
            }
            FluentButton(btnLabel, ButtonStyle.Primary, modifier = Modifier.fillMaxWidth().testTag("post.publish"), enabled = canPublish) {
                send(Intent.Publish)
                editor = null
            }
        }
        Editor.Reply -> FluentSheet("写回复", { editor = null }) {
            var showReplyEmojis by rememberSaveable { mutableStateOf(false) }
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FluentIconButton(Icons.Rounded.FormatBold, "加粗", "reply.bold") {
                    send(Intent.Reply(s.reply + "**粗体**"))
                }
                FluentIconButton(Icons.Rounded.FormatItalic, "斜体", "reply.italic") {
                    send(Intent.Reply(s.reply + "*斜体*"))
                }
                FluentIconButton(Icons.Rounded.FormatQuote, "引用", "reply.formatQuote") {
                    send(Intent.Reply(s.reply + "\n> "))
                }
                FluentIconButton(Icons.Rounded.SentimentSatisfiedAlt, "表情", "reply.emoji", active = showReplyEmojis) {
                    showReplyEmojis = !showReplyEmojis
                }
                FluentIconButton(Icons.Rounded.Image, "回复选图", "reply.pickImg") {
                    replyPhotoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                }
                FluentIconButton(Icons.Rounded.PhotoCamera, "回复拍照", "reply.takeImg") {
                    captureForReply = true
                    camPerm.launch(Manifest.permission.CAMERA)
                }
            }
            if (showReplyEmojis) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    REPLY_EMOJIS.forEach { em ->
                        Text(em, Modifier.clip(CircleShape).clickable { send(Intent.Reply(s.reply + em)) }.padding(5.dp, 3.dp), fontSize = 19.sp)
                    }
                }
            }
            FluentInput("回复内容（支持 Markdown、表情与图片）", s.reply, Modifier.testTag("reply.text").heightIn(min = 96.dp), lines = 6) {
                send(Intent.Reply(it))
            }
            if (s.replyPhotos.isNotEmpty()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    s.replyPhotos.forEach { photo ->
                        Box(Modifier.size(68.dp).clip(RoundedCornerShape(10.dp)).background(p.cardSurface.copy(.5f))) {
                            LoomiImage(
                                photo.localFile,
                                "回复图片",
                                Modifier.fillMaxSize().clickable { draftPreviewFile = photo.localFile },
                                ContentScale.Crop,
                            )
                            if (photo.uploading) {
                                Box(Modifier.fillMaxSize().background(Color.Black.copy(.45f)), Alignment.Center) {
                                    CircularProgressIndicator(Modifier.size(20.dp), color = Color.White, strokeWidth = 2.dp)
                                }
                            } else if (photo.failed) {
                                Box(Modifier.fillMaxSize().background(Color(0x99C50F1F))
                                    .clickable { send(Intent.RetryReplyPhoto(photo.localId)) }, Alignment.Center) {
                                    Text("重试", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                            Box(Modifier.align(Alignment.TopEnd).padding(3.dp).background(Color.Black.copy(.6f), CircleShape)
                                .clickable { send(Intent.RemoveReplyPhoto(photo.localId)) }.padding(2.dp)) {
                                Icon(Icons.Rounded.Close, "移除", Modifier.size(12.dp), tint = Color.White)
                            }
                        }
                    }
                }
            }
            val replyUploading = s.replyPhotos.count { it.uploading }
            val replyFailed = s.replyPhotos.any { it.failed }
            val canReplySend = replyUploading == 0 && !replyFailed && (s.reply.isNotBlank() || s.replyPhotos.isNotEmpty())
            FluentButton(
                when {
                    replyUploading > 0 -> "正在上传图片…"
                    replyFailed -> "有图片上传失败"
                    else -> "发送"
                },
                ButtonStyle.Primary,
                modifier = Modifier.fillMaxWidth().testTag("reply.send"),
                enabled = canReplySend,
            ) {
                send(Intent.React(s.target, s.parent))
                editor = null
            }
        }
        Editor.Bio -> FluentSheet("编辑空间签名", { editor = null }) {
            FluentInput("写给两个人的空间签名", bioDraft, lines = 3) { bioDraft = it }
            FluentButton("保存签名", ButtonStyle.Primary, Modifier.fillMaxWidth()) {
                send(Intent.UpdateSpaceBio(bioDraft))
                editor = null
            }
        }
        Editor.NewAlbum -> FluentSheet("新建双人相册", { editor = null }) {
            FluentInput("相册名称（如：杭州旅行）", albumName) { albumName = it }
            FluentInput("相册描述（可选）", albumDesc, lines = 2) { albumDesc = it }
            FluentButton("创建相册", ButtonStyle.Primary, Modifier.fillMaxWidth(), enabled = albumName.isNotBlank()) {
                send(Intent.CreateAlbum(albumName, albumDesc))
                editor = null
            }
        }
        Editor.GuestbookReply -> FluentSheet("回复留言", { editor = null }) {
            FluentInput("回复内容", replyGbDraft, lines = 3) { replyGbDraft = it }
            FluentButton("发送回复", ButtonStyle.Primary, Modifier.fillMaxWidth(), enabled = replyGbDraft.isNotBlank()) {
                send(Intent.ReplyGuestbook(replyGbTarget, replyGbDraft))
                editor = null
            }
        }
        null -> Unit
    }
}

/** 封面和签名本身是编辑入口，上传中的封面不可重复选择。 */
@Composable
private fun SpaceHeaderCard(
    coverFile: File?,
    onVisible: () -> Unit,
    myName: String,
    partnerName: String,
    loveStartDate: String,
    bio: String,
    uploadingCover: Boolean,
    writable: Boolean,
    onChangeCover: () -> Unit,
    onEditBio: () -> Unit,
): Unit {
    val p = LocalFluentPalette.current
    val days = remember(loveStartDate) {
        runCatching { ChronoUnit.DAYS.between(LocalDate.parse(loveStartDate), LocalDate.now()).coerceAtLeast(0) }.getOrNull()
    }
    GlassSurface(Modifier.fillMaxWidth().testTag("qzone.cover").onVisibilityChanged(minFractionVisible = .01f) {
        if (it) onVisible()
    }) {
        Column {
            val coverAction = if (writable) {
                Modifier.testTag("qzone.cover.edit").clickable(
                    enabled = !uploadingCover, onClickLabel = "更换封面", role = Role.Button, onClick = onChangeCover,
                )
            } else Modifier
            Box(Modifier.fillMaxWidth().height(136.dp).then(coverAction).background(
                Brush.linearGradient(listOf(p.primary.copy(.42f), p.secondary.copy(.38f), p.loveAccent.copy(.32f))),
            )) {
                if (coverFile != null) {
                    LoomiImage(coverFile, "空间封面", Modifier.fillMaxSize(), ContentScale.Crop)
                    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(.45f)))))
                }
                if (uploadingCover) {
                    PillBadge("封面上传中…", Tone.Primary, Modifier.align(Alignment.TopStart).padding(10.dp))
                }
                Row(
                    Modifier.align(Alignment.BottomStart).padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy((-8).dp),
                ) {
                    GradientAvatar(myName, 40.dp, Modifier.border(2.dp, Color.White, CircleShape), image = LocalMyAvatarFile.current)
                    GradientAvatar(partnerName, 40.dp, Modifier.border(2.dp, Color.White, CircleShape), image = LocalPartnerAvatarFile.current)
                }
                if (days != null) {
                    Row(
                        Modifier.align(Alignment.BottomEnd).padding(14.dp)
                            .clip(CircleShape).background(Color.Black.copy(.45f)).padding(horizontal = 10.dp, vertical = 4.dp),
                        Arrangement.spacedBy(4.dp), Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Rounded.Favorite, null, Modifier.size(12.dp), Color(0xFFFF7A9F))
                        Text("相恋 $days 天", color = Color.White, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
            val bioAction = if (writable) {
                Modifier.testTag("qzone.bio.edit").clickable(
                    onClickLabel = "编辑签名", role = Role.Button, onClick = onEditBio,
                )
            } else Modifier
            Row(
                Modifier.fillMaxWidth().then(bioAction).padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text("$myName & $partnerName 的小空间", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    Muted(bio.ifBlank { "把每个平凡的日子，都写成我们的情书" })
                }
            }
        }
    }
}

/** 相册和照片墙各格单独判定，避免一整面长墙都被视为可见。 */
private fun Modifier.loadVisible(id: String, send: (Intent) -> Unit): Modifier =
    onVisibilityChanged(minFractionVisible = .01f) { if (it) send(Intent.VisibleMedia(listOf(id))) }

/** QQ空间自适应照片排布：1张大图、2/4张两列、3/5-9张九宫格。 */
@Composable
private fun QzonePhotoGrid(mediaIds: List<String>, media: Map<String, File>, onTap: (Int) -> Unit) {
    val p = LocalFluentPalette.current
    if (mediaIds.size == 1) {
        val file = media[mediaIds.first()]
        if (file != null) {
            LoomiImage(file, "动态照片",
                Modifier.fillMaxWidth().heightIn(max = 240.dp).clip(RoundedCornerShape(12.dp)).clickable { onTap(0) },
                ContentScale.Crop)
        } else {
            PillBadge("加载图片中…", Tone.Primary)
        }
        return
    }
    val cols = if (mediaIds.size == 2 || mediaIds.size == 4) 2 else 3
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        mediaIds.chunked(cols).forEachIndexed { rIdx, row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                row.forEachIndexed { cIdx, mid ->
                    val idx = rIdx * cols + cIdx
                    val file = media[mid]
                    Box(Modifier.weight(1f).aspectRatio(1f).clip(RoundedCornerShape(10.dp))
                        .background(p.cardSurface.copy(.5f))) {
                        if (file != null) {
                            LoomiImage(file, "动态照片", Modifier.fillMaxSize().clickable { onTap(idx) }, ContentScale.Crop)
                        } else {
                            Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) }
                        }
                    }
                }
                repeat(cols - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

/** 只有当前授权相册的照片显示引用和删除，其他来源只支持浏览。 */
@Composable
private fun SwipeGalleryDialog(
    viewer: GalleryViewer,
    media: Map<String, File>,
    send: (Intent) -> Unit,
    onDeletePhoto: (String, String) -> Unit,
    onDismiss: () -> Unit,
): Unit {
    val pagerState = rememberPagerState(initialPage = viewer.initialIndex) { viewer.ids.size }
    val currentId = viewer.ids[pagerState.currentPage]
    val source = viewer.source
    val photo = viewer.albumPhotos.getOrNull(pagerState.currentPage)
    val member = LocalMember.current
    val links = LocalChatLinks.current
    LaunchedEffect(viewer, currentId) { send(Intent.VisibleMedia(listOf(currentId))) }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Box(Modifier.fillMaxSize().background(Color.Black.copy(.94f))) {
            HorizontalPager(pagerState, Modifier.fillMaxSize().testTag("plaza.gallery.pages")) { page ->
                val id = viewer.ids[page]
                val file = media[id]
                if (file == null) {
                    Box(Modifier.fillMaxSize(), Alignment.Center) {
                        TextButton({ send(Intent.VisibleMedia(listOf(id))) }) {
                            Text("照片加载中，点击重试", color = Color.White)
                        }
                    }
                    return@HorizontalPager
                }
                var scale by remember { mutableStateOf(1f) }
                var offset by remember { mutableStateOf(Offset.Zero) }
                val transform = rememberTransformableState { _, zoom, pan, _ ->
                    scale = (scale * zoom).coerceIn(1f, 4f)
                    offset = if (scale > 1f) offset + pan else Offset.Zero
                }
                LoomiImage(
                    file, "查看大图",
                    Modifier.fillMaxSize()
                        .transformable(transform, canPan = { scale > 1f })
                        .clickable { if (scale <= 1.05f) onDismiss() else { scale = 1f; offset = Offset.Zero } }
                        .graphicsLayer(scaleX = scale, scaleY = scale, translationX = offset.x, translationY = offset.y),
                    ContentScale.Fit,
                )
            }
            Row(
                Modifier.align(Alignment.TopCenter).fillMaxWidth().safeDrawingPadding().padding(16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("${pagerState.currentPage + 1} / ${viewer.ids.size}", Modifier.weight(1f),
                    color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                if (source is GallerySource.Album && photo != null && member.writable) {
                    if (links != null) {
                        FluentIconButton(Icons.AutoMirrored.Rounded.Reply, "引用到聊天", "reference.photo.${photo.id}",
                            tint = Color.White) {
                            onDismiss()
                            links.quote("photo", photo.id)
                        }
                    }
                    FluentIconButton(Icons.Rounded.DeleteOutline, "删除照片", "album.photo.del.${photo.id}",
                        tint = Color.White) { onDeletePhoto(source.id, photo.id) }
                }
                FluentIconButton(Icons.Rounded.Close, "关闭照片", "plaza.gallery.close", tint = Color.White, onClick = onDismiss)
            }
        }
    }
}

/** 仅将文字回复渲染成树形节点，纯 Emoji 聚合展示在胶囊栏。超过三层后锁定缩进防挤压。 */
private fun LazyListScope.replies(thread: Thread, reactions: Map<String, List<Reaction>>,
    send: (Intent) -> Unit, reply: (String, String) -> Unit, onMoreEmoji: (String, String) -> Unit) {
    val textReplies = thread.replies.filter { it.reactionType != "emoji" }
    val authors = textReplies.associate { it.id to it.authorId }
    items(textReplies, key = { it.id }) { row ->
        val palette = LocalFluentPalette.current
        val member = LocalMember.current
        val uid = member.uid
        val partner = member.partnerName
        val capped = row.showReplyBadge
        Column(Modifier.padding(start = (12 * row.indent).dp).testTag("reply." + row.id)
            .onVisibilityChanged(minFractionVisible = .01f) { visible ->
                if (visible && "loomi://media/" in row.content) send(Intent.VisibleMedia(emptyList(), row.content))
            }
            .drawBehind {
                drawLine(palette.primary.copy(.35f), Offset.Zero, Offset(0f, size.height), 2.dp.toPx(),
                    pathEffect = if (capped) PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx())) else null)
            }.padding(start = if (capped) 6.dp else 12.dp).fillMaxWidth()
            .background(palette.cardSurface.copy(.65f), RoundedCornerShape(12.dp)).padding(10.dp, 7.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (capped) PillBadge(if (authors[row.parentId] == uid) "回复 @我" else "回复 @$partner", Tone.Primary)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                val isMine = row.authorId == uid
                GradientAvatar(
                    if (isMine) "我" else partner,
                    22.dp,
                    image = if (isMine) LocalMyAvatarFile.current else LocalPartnerAvatarFile.current,
                )
                Text(if (isMine) "我" else partner, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = palette.primary)
                if (row.createdAt > 0L) {
                    Muted(Instant.ofEpochSecond(row.createdAt).atZone(ZoneId.systemDefault()).format(POST_TIME_FMT))
                }
            }
            LoomiMarkdown(row.content, "reply.body." + row.id)
            Respond(thread.post.id, row.id, reactions[row.id].orEmpty(), send, reply, onMoreEmoji)
        }
    }
}

/** 只展示直接子节点中已经出现的表态，未使用的表情从选择器添加。 */
@Composable
private fun Respond(
    post: String,
    parent: String,
    children: List<Reaction>,
    send: (Intent) -> Unit,
    reply: (String, String) -> Unit,
    onMoreEmoji: (String, String) -> Unit,
): Unit {
    val tag = parent.ifBlank { post }
    val member = LocalMember.current
    val byEmoji = remember(children) { children.filter { it.emoji.isNotBlank() }.groupBy { it.emoji } }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        FlowRow(
            Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            byEmoji.forEach { (emoji, reactions) ->
                FluentChip(
                    "$emoji ${reactions.size}",
                    reactions.any { it.authorId == member.uid },
                    onClick = { send(Intent.React(post, parent, emoji)) },
                    enabled = member.writable,
                    tag = "emoji.$tag.$emoji",
                )
            }
        }
        if (member.writable) {
            FluentIconButton(Icons.Rounded.AddReaction, "选择表情表态", "emoji.more.$tag") { onMoreEmoji(post, parent) }
            FluentIconButton(Icons.AutoMirrored.Rounded.Reply, "回复", "replyTo.$tag") { reply(post, parent) }
        }
    }
}

@Preview @Composable
private fun PlazaPreview() {
    FluentGlassTheme { PlazaScreen(State()) {} }
}
