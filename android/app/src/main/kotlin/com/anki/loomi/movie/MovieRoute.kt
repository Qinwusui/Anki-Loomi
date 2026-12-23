package com.anki.loomi.movie

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.StopCircle
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.anki.loomi.designsystem.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.Sync
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import org.koin.compose.koinInject

/** 用户操作只携带所需参数，按当前草稿更新，避免旧的组合快照覆盖最新字幕。 */
internal sealed interface MovieAction {
    class Edit(val change: (MovieDraft) -> MovieDraft) : MovieAction
    class Inspect(val clip: MovieClip) : MovieAction
    class Chat(val after: Long?) : MovieAction
    class Photos(val album: String) : MovieAction
    class Pick(val picker: MoviePicker) : MovieAction
    data object Albums : MovieAction
    data object Back : MovieAction
    data object Render : MovieAction
    data object Play : MovieAction
    data object Share : MovieAction
    data object Cancel : MovieAction
}

/** 生命周期只绑定当前配对与登录会话，编辑不进入保存状态或后台。 */
@Composable
internal fun MovieRoute(session: String, close: () -> Unit): Unit {
    val member = LocalMember.current
    if (!member.writable || member.pair.id.isBlank() || session.isBlank()) {
        FluentSheet("年度视频", close) { Muted("请先确认登录和配对状态") }
        return
    }
    val sync = koinInject<Sync>()
    val api = koinInject<Api>()
    val io = koinInject<CoroutineDispatcher>()
    val context = LocalContext.current
    val app = context.applicationContext
    val scope = rememberCoroutineScope()
    val process = koinInject<CoroutineScope>()
    val editor = remember(session, member.key) {
        MovieEditor(scope, io, MovieInputs(app, api, sync, member, session), MovieFiles(app, member), process)
    }
    val clips = rememberLauncherForActivityResult(OpenMultipleDocuments()) { editor.picked(MoviePicker.Clips, it) }
    val music = rememberLauncherForActivityResult(OpenDocument()) { editor.picked(MoviePicker.Music, listOfNotNull(it)) }
    val save = rememberLauncherForActivityResult(CreateDocument("video/mp4")) {
        editor.picked(MoviePicker.Save, listOfNotNull(it))
    }
    val share = rememberLauncherForActivityResult(StartActivityForResult()) { editor.shareReturned() }
    DisposableEffect(editor) { onDispose { editor.dispose() } }
    LifecycleResumeEffect(editor) {
        editor.replay(false)
        onPauseOrDispose { editor.pause() }
    }
    LaunchedEffect(editor) {
        api.events.collect { event ->
            val state = editor.state
            val relevant = when (event.type) {
                "chat.recall" -> state.draft.shared.any { it.seq > 0 } || state.page != null
                "plaza.event" -> state.draft.shared.any { it.album.isNotEmpty() } ||
                    state.page != null || state.albums != null
                else -> false
            }
            if (relevant && (event.couple_id.isBlank() || event.couple_id == member.pair.id))
                editor.stop("共享内容有变化，请重新核对素材后合成")
        }
    }
    val progress by editor.progress.collectAsStateWithLifecycle()
    MovieSheet(editor.state, progress, close) { action ->
        when (action) {
            is MovieAction.Edit -> editor.edit(action.change)
            is MovieAction.Inspect -> editor.inspect(action.clip)
            is MovieAction.Chat -> editor.chat(action.after)
            is MovieAction.Photos -> editor.photos(action.album)
            MovieAction.Albums -> editor.albums()
            MovieAction.Render -> editor.render()
            MovieAction.Play -> editor.replay(true)
            MovieAction.Back -> editor.back()
            MovieAction.Cancel -> editor.stop()
            MovieAction.Share -> editor.share { share.launch(it) }
            is MovieAction.Pick -> editor.pick(action.picker) {
                when (action.picker) {
                    MoviePicker.Clips -> clips.launch(arrayOf("image/*", "video/*"))
                    MoviePicker.Music -> music.launch(arrayOf("audio/*"))
                    MoviePicker.Save -> save.launch("恋屿年度视频.mp4")
                }
            }
        }
    }
}

/** 预览与成片只在本人窗口展示，返回先退出预览和候选页。 */
@Composable
internal fun MovieSheet(state: MovieState, progress: Int, close: () -> Unit,
    send: (MovieAction) -> Unit): Unit {
    val draft = state.draft
    val selecting = state.selecting
    fun back(): Unit {
        if (state.busy) send(MovieAction.Cancel)
        else if (selecting) send(MovieAction.Back)
        else close()
    }
    FluentSheet("年度视频", ::back, Modifier.testTag("movie.sheet"), sheetGesturesEnabled = false,
        onBack = if (selecting && !state.busy) ({ send(MovieAction.Back) }) else null, backTag = "movie.back",
        headerActions = {
            when {
                state.busy -> FluentIconButton(Icons.Rounded.StopCircle, "中止", "movie.cancel",
                    tint = LocalFluentPalette.current.danger) { send(MovieAction.Cancel) }
                state.page != null -> {
                    val page = state.page
                    val pages = buildList {
                        page.older?.let { add(FluentMenuItem("更早", "movie.older") { send(MovieAction.Chat(it)) }) }
                        page.newer?.let { add(FluentMenuItem("更新", "movie.newer") { send(MovieAction.Chat(it)) }) }
                    }
                    if (pages.isNotEmpty()) FluentMoreMenu(pages, tag = "movie.pages.menu")
                }
                !selecting && draft.clips.isNotEmpty() -> FluentMoreMenu(tag = "movie.menu", items = buildList {
                    if (state.preview != null) {
                        add(FluentMenuItem("导出 MP4", "movie.save") { send(MovieAction.Pick(MoviePicker.Save)) })
                        add(FluentMenuItem("选择分享对象", "movie.share") { send(MovieAction.Share) })
                    }
                    if (draft.clips.isNotEmpty()) {
                        add(FluentMenuItem(if (draft.music == null) "自备音乐" else "更换音乐", "movie.music") {
                            send(MovieAction.Pick(MoviePicker.Music))
                        })
                        if (draft.music != null) add(FluentMenuItem("恢复静音", "movie.mute") {
                            send(MovieAction.Edit { it.copy(music = null) })
                        })
                    }
                })
            }
        }) {
        key(state.busy, state.frame != null, state.page, state.albums, state.preview) {
            Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state.message.isNotEmpty()) Muted(state.message, Modifier.testTag("movie.message"))
                when {
                    state.busy -> {
                        Muted(if (progress > 0) "本机合成 · $progress% · 请留在本页" else "正在处理，请留在本页")
                    }
                    state.frame != null -> {
                        val (clip, bitmap) = state.frame
                        Image(remember(bitmap) { bitmap.asImageBitmap() }, "字幕与首帧预览",
                            Modifier.fillMaxWidth().heightIn(max = 360.dp).testTag("movie.frame"))
                        if (clip.source.video) Muted("视频首帧 · 合成后可预览动态画面")
                        if (draft.clips.none { it.source == clip.source })
                            FluentButton("选入视频", ButtonStyle.Primary, Modifier.testTag("movie.add")) {
                                send(MovieAction.Edit { it.add(listOf(clip.source)) })
                            }
                    }
                    state.page != null -> Candidates(state.page, send)
                    state.albums != null -> {
                        if (state.albums.isEmpty()) Muted("双人相册里还没有相册")
                        state.albums.forEachIndexed { index, (id, name) ->
                            FluentListRow(name, showChevron = true, tag = "movie.album.$index") { send(MovieAction.Photos(id)) }
                        }
                    }
                    else -> MovieForm(draft, state.preview != null, send)
                }
            }
        }
    }
    if (state.playing && state.preview != null) FullscreenVideoDialog(state.preview) { send(MovieAction.Back) }
}

/** 浏览只显示来源时间，预览才读取原件。 */
@Composable
private fun Candidates(page: MoviePage, send: (MovieAction) -> Unit): Unit {
    if (page.items.isEmpty()) Muted("本页没有可用的照片或视频")
    page.items.forEachIndexed { i, (date, source) ->
        FluentListRow(source.label(), subtitle = date, showChevron = true, tag = "movie.source.$i") {
            send(MovieAction.Inspect(MovieClip(source)))
        }
    }
}

/** 时长、音乐和顺序均在同一页，修改任一项即失效旧成片。 */
@Composable
private fun MovieForm(draft: MovieDraft, ready: Boolean, send: (MovieAction) -> Unit): Unit {
    fun edit(change: (MovieDraft) -> MovieDraft) = send(MovieAction.Edit(change))
    Muted("仅本机 · 最多 30 段 · 关窗清除。共享素材需联网核对原出处，成片不会自动发给对方。")
    if (ready) {
        Muted("只交出本次预览的成片，含画面、字幕和所选音乐。导出或发送后，外部副本无法撤回。")
        FluentListRow("重播", showChevron = true, tag = "movie.play") { send(MovieAction.Play) }
    } else if (draft.clips.isNotEmpty()) {
        FluentButton("合成并预览 · ${draft.seconds} 秒", ButtonStyle.Love, Modifier.testTag("movie.render")) {
            send(MovieAction.Render)
        }
    }
    FluentListRow("手机照片或视频", showChevron = true, tag = "movie.phone") { send(MovieAction.Pick(MoviePicker.Clips)) }
    FluentListRow("双人相册", showChevron = true, tag = "movie.albums") { send(MovieAction.Albums) }
    FluentListRow("聊天素材", showChevron = true, tag = "movie.chat") { send(MovieAction.Chat(null)) }
    if (draft.clips.isEmpty()) return
    Muted("片段均分时长，短视频循环、长视频取开头。指定封面占第一秒，默认用第一段首帧。")
    Muted(if (draft.music == null) "静音 · 始终去掉原声" else "仅自备音乐 · 短歌循环，超长截断")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (seconds in listOf(30, 90)) FluentChip("$seconds 秒", seconds == draft.seconds,
            { edit { it.copy(seconds = seconds) } }, enabled = seconds != draft.seconds, tag = "movie.seconds.$seconds")
    }
    draft.clips.forEachIndexed { i, clip ->
        key(clip.source) {
            FluentListRow("第 ${i + 1} 段 · ${clip.source.label()}", tag = "movie.clip.$i", trailing = {
                FluentMoreMenu(tag = "movie.clip.$i.menu", items = listOf(
                    FluentMenuItem("预览", "movie.inspect.$i") { send(MovieAction.Inspect(clip)) },
                    FluentMenuItem(if (draft.cover == clip.source) "取消封面" else "设为封面", "movie.cover.$i") {
                        edit { it.copy(cover = if (it.cover == clip.source) null else clip.source) }
                    },
                    FluentMenuItem("上移", "movie.up.$i", enabled = i > 0) { edit { it.move(i, i - 1) } },
                    FluentMenuItem("下移", "movie.down.$i", enabled = i < draft.clips.lastIndex) { edit { it.move(i, i + 1) } },
                    FluentMenuItem("移除", "movie.remove.$i", destructive = true) { edit { it.remove(i) } },
                ))
            })
            FluentInput("字幕（最多 32 字）", clip.caption, Modifier.fillMaxWidth().testTag("movie.caption.$i")) { value ->
                edit { it.caption(i, value) }
            }
        }
    }
}

private fun MovieSource.label(): String {
    val source = when (this) {
        is MovieSource.Phone -> "手机"
        is MovieSource.Shared -> if (album.isEmpty()) "聊天" else "相册"
    }
    return source + if (video) "视频" else "照片"
}

/** 展示编辑状态，预览不需要登录、网络或存储权限。 */
@Preview
@Composable
private fun MoviePreview(): Unit {
    FluentGlassTheme {
        MovieSheet(MovieState(MovieDraft().add(listOf(MovieSource.Phone("", false)))), 0, {}) {}
    }
}
