package com.anki.loomi.movie

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.anki.loomi.model.LoomiLogger
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow

/** 仅窗口内的状态，系统选择器返回也必须由同一个实例接收。 */
@Immutable
internal data class MovieState(
    val draft: MovieDraft = MovieDraft(),
    val albums: List<Pair<String, String>>? = null,
    val page: MoviePage? = null,
    val frame: Pair<MovieClip, Bitmap>? = null,
    val preview: File? = null,
    val playing: Boolean = false,
    val busy: Boolean = false,
    val message: String = "",
) {
    /** 候选列表和单张预览共用标题栏返回。 */
    val selecting: Boolean get() = frame != null || page != null || albums != null
}

/** 只有这三种用户手势能够启动系统选择器。 */
internal enum class MoviePicker { Clips, Music, Save }

/** 主线程串行提交编辑和系统回执，原件、合成和权限校验留在 IO 调度器。 */
internal class MovieEditor(
    private val scope: CoroutineScope, private val io: CoroutineDispatcher,
    private val inputs: MovieInputs, private val files: MovieFiles, private val process: CoroutineScope,
    private val renderMovie: suspend (MovieDraft, File, (Int) -> Unit) -> Unit = inputs::render,
) {
    var state by mutableStateOf(MovieState())
        private set
    val progress = MutableStateFlow(0)
    private var task: Job? = null
    private var picker: MoviePicker? = null
    private var shared: MovieShare? = null
    private var disposed = false

    /** 使用当前状态计算变更，避免在同一帧用旧草稿合成。 */
    fun edit(change: (MovieDraft) -> MovieDraft): Unit {
        if (state.busy || disposed) return
        try {
            val next = change(state.draft)
            if (next != state.draft) {
                clearFiles()
                state = MovieState(draft = next)
            }
        } catch (_: IllegalArgumentException) { state = state.copy(message = "最多选择 30 段，请减少素材") }
    }

    /** 新的系统请求不复用旧的接收标记。 */
    fun pick(kind: MoviePicker, launch: () -> Unit): Unit {
        if (disposed || state.busy || picker != null) return
        fun open() {
            picker = kind
            state = state.copy(busy = true, message = "")
            try { launch() } catch (_: ActivityNotFoundException) {
                picker = null
                state = state.copy(busy = false, message = "系统选择器不可用，可换用其他来源或分享")
            }
        }
        if (kind == MoviePicker.Save) {
            if (state.preview == null) return
            val draft = state.draft
            work {
                withContext(io) { inputs.verify(draft) }
                open()
            }
        } else open()
    }

    /** 关闭、切换配对或失权之后到达的结果直接丢弃。 */
    fun picked(kind: MoviePicker, uris: List<Uri>): Unit {
        if (disposed || picker != kind) return
        picker = null
        state = state.copy(busy = false)
        if (uris.isEmpty()) return
        when (kind) {
            MoviePicker.Music -> edit { it.copy(music = uris.single().toString()) }
            MoviePicker.Clips -> work {
                val clips = withContext(io) { uris.map(inputs::phone) }
                state = state.copy(busy = false)
                edit { it.add(clips) }
            }
            MoviePicker.Save -> {
                val file = state.preview ?: return
                val draft = state.draft
                work {
                    withContext(io) { files.export(file, uris.single()) { inputs.verify(draft) } }
                    state = state.copy(message = "已导出到所选位置")
                }
            }
        }
    }

    /** 同一窗口只运行一个任务。取消不转成业务错误，超时会清除未完成的文件。 */
    private fun work(block: suspend () -> Unit) {
        if (state.busy || disposed || !scope.isActive) return
        state = state.copy(busy = true, message = "")
        progress.value = 0
        task = scope.launch(LoomiLogger.handler) {
            try {
                if (withTimeoutOrNull(15 * 60_000L) { block() } == null)
                    fail("处理超时，可减少视频或改用照片重试")
            } catch (e: CancellationException) { throw e }
            catch (_: MovieAccessDenied) { fail("素材已撤回、删除或配对失效，请移除或重选") }
            catch (_: SecurityException) { fail("文件授权失效，请重新选择素材或保存位置") }
            catch (_: OutOfMemoryError) { fail("内存不足，请换用较小的素材") }
            catch (_: Exception) { fail("未完成。请检查文件、网络、配对、可用空间和设备编码支持后重试") }
            finally { if (isActive && !disposed && picker == null) state = state.copy(busy = false) }
        }
    }

    /** 共享列表与成片必须随失权一起失效。草稿仅保留操作所需出处和本人编辑内容。 */
    private fun fail(message: String) {
        if (disposed) return
        clearFiles()
        state = MovieState(draft = state.draft, message = message)
    }

    /** 退后台立即中止合成并收起画面。已完成预览返回后也需再次校验。 */
    fun pause(): Unit {
        if (disposed) return
        if (picker == null) task?.cancel()
        state = state.copy(playing = false, frame = null, albums = null, page = null, busy = picker != null)
    }

    /** 撤回、相册变化、手动中止及关窗都会撤掉现有预览。 */
    fun stop(message: String = "已中止，草稿仍在本窗口"): Unit {
        task?.cancel()
        picker = null
        fail(message)
    }

    /** 所有临时文件都绑定到本实例。 */
    fun dispose(): Unit {
        disposed = true
        task?.cancel()
        picker = null
        clearFiles()
    }

    private fun clearFiles() {
        state.preview?.delete()
        shared?.close()
        shared = null
    }

    /** 仅在点击后取候选列表。 */
    fun chat(after: Long?): Unit = work {
        val result = withContext(io) { inputs.chat(after) }
        state = state.copy(page = result, albums = null)
    }

    fun albums(): Unit = work {
        val rows = withContext(io) { inputs.albums() }
        state = state.copy(albums = rows, page = null)
    }

    fun photos(id: String): Unit = work {
        val result = withContext(io) { inputs.photos(id) }
        state = state.copy(page = result, albums = null)
    }

    /** 素材预览走真实的成片画布，仅展示首帧，不打开原音。 */
    fun inspect(clip: MovieClip): Unit = work {
        val bitmap = withContext(io) {
            var result: Bitmap? = null
            inputs.withFrames(MovieSpan(clip, 0, 1, true)) { _, frame ->
                MovieFrames().use { canvas ->
                    result = canvas.draw(requireNotNull(frame), clip.caption).copy(Bitmap.Config.ARGB_8888, false)
                }
            }
            inputs.verify(MovieDraft().add(listOf(clip.source)))
            requireNotNull(result)
        }
        state = state.copy(frame = clip to bitmap)
    }

    /** 先从单张预览回到候选列表，再回到编辑区。 */
    fun back(): Unit {
        if (!state.busy) state = if (state.frame != null) state.copy(frame = null)
            else state.copy(page = null, albums = null, playing = false)
    }

    /** 只有本次内容未变、权限再次通过且编码器已完整关闭时，才自动播放。 */
    fun render(): Unit = work {
        clearFiles()
        val draft = state.draft
        state = state.copy(preview = null)
        produceMovie(files.target(), { target ->
            withContext(io) {
                inputs.verify(draft)
                files.prepare(draft.seconds)
                renderMovie(draft, target) { progress.value = it }
            }
        }, { withContext(io) { inputs.verify(draft) } }) { file ->
            state = state.copy(preview = file, playing = true)
        }
    }

    /** 再次播放前核对手机、音乐和全部共享出处。 */
    fun replay(play: Boolean): Unit {
        if (state.preview == null) return
        val draft = state.draft
        work {
            withContext(io) { inputs.verify(draft) }
            state = state.copy(playing = play)
        }
    }

    /** 只有明确点分享后生成外部临时副本。选择器启动前最后一次检查完整草稿。 */
    fun share(open: (Intent) -> Unit): Unit {
        val file = state.preview ?: return
        val draft = state.draft
        work {
            shared?.close()
            produceMovie(files.shareTarget(), { target ->
                withContext(io) {
                    inputs.verify(draft)
                    files.copyForShare(file, target)
                }
            }, { withContext(io) { inputs.verify(draft) } }) { copy ->
                val handoff = files.handoff(copy, process, io)
                shared = handoff
                var launched = false
                try {
                    open(files.chooser(copy, handoff.bind()))
                    launched = true
                } finally { if (!launched) handoff.close() }
            }
        }
    }

    /** 选择器返回只表示可以检查交接结果，不能推断用户是否选了应用。 */
    fun shareReturned(): Unit { shared?.returned() }
}
