package com.anki.loomi

import android.graphics.*
import android.graphics.pdf.PdfDocument
import android.text.StaticLayout
import android.text.TextPaint
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.LifeDraft
import com.anki.loomi.sync.Sync
import com.anki.loomi.sync.DownloadFolder
import com.anki.loomi.model.MediaUse
import java.io.Closeable
import java.io.File
import java.io.OutputStream
import java.util.Base64
import kotlinx.coroutines.*
import org.koin.compose.koinInject

/** 通过系统文档选择器导出，由用户选择位置。仅在导出时读取已选相册照片。 */
@Composable
internal fun LifeExports(draft: LifeDraft): Unit {
    val story = publicStory(draft) ?: return
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var running by remember(draft.id) { mutableStateOf(false) }
    var notice by remember(draft.id) { mutableStateOf("") }
    val io = koinInject<CoroutineDispatcher>()
    val sync = koinInject<Sync>()
    val owner = LocalMember.current
    @Composable fun option(pdf: Boolean) {
        val suffix = if (pdf) "pdf" else "png"
        val picker = rememberLauncherForActivityResult(CreateDocument(if (pdf) "application/pdf" else "image/png")) { uri ->
            if (uri != null) scope.launch {
                running = true
                try {
                    withContext(io) {
                        val leases = mutableListOf<Closeable>()
                        try {
                            val files = mutableListOf<File>()
                            for (id in draft.photos) {
                                val photo = sync.cache.download(owner, DownloadFolder.Life, id)
                                leases.add(MediaUse.pin(photo))
                                files.add(photo)
                            }
                            ensureActive()
                            requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).use {
                                StoryPrint(draft.title, story, files).write(it, pdf)
                            }
                        } finally {
                            leases.forEach(Closeable::close)
                        }
                    }
                    notice = "已保存到所选位置"
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    notice = "导出失败，请检查照片与存储空间。超长内容可导出 PDF"
                } finally {
                    running = false
                }
            }
        }
        Action(if (pdf) "保存 PDF" else "保存长图", "life.export.$suffix", !running) {
            picker.launch("恋屿回忆-${draft.createdAt}.$suffix")
        }
    }
    Actions { option(false); option(true) }
    if (running) Muted("正在排版…") else if (notice.isNotEmpty()) Muted(notice)
}

/** 首屏留出照片区域，随后按完整行分页。 */
internal fun storyPages(lines: Int, first: Int, next: Int): List<IntRange> = buildList {
    require(first > 0 && next > 0)
    var pos = 0
    while (pos < lines) {
        val end = minOf(lines, pos + if (pos == 0) first else next)
        add(pos until end)
        pos = end
    }
}

/** 以相同的文字排版生成长图和可缩放文档，私有备注不在渲染输入中。 */
internal class StoryPrint(title: String, story: String, private val photos: List<File>) {
    private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 30f; color = 0xff39343c.toInt() }
    private val text = "$title\n\n$story"
    private val body = StaticLayout.Builder.obtain(text, 0, text.length, paint, 800)
        .setLineSpacing(12f, 1f).setIncludePad(false).build()
    private val rows = (photos.size + 1) / 2

    /** PDF 分页后按真实行高裁切，PNG 限制单张峰值内存。 */
    suspend fun write(out: OutputStream, pdf: Boolean) {
        if (pdf) {
            val doc = PdfDocument()
            try {
                renderPages { number, height, render ->
                    val page = doc.startPage(PdfDocument.PageInfo.Builder(960, height, number).create())
                    try { render(page.canvas) } finally { doc.finishPage(page) }
                }
                doc.writeTo(out)
            } finally { doc.close() }
        } else {
            val height = body.height + 200 + rows * 260
            require(height <= 12000)
            val bitmap = Bitmap.createBitmap(960, height, Bitmap.Config.ARGB_8888)
            try {
                draw(Canvas(bitmap), 0 until body.lineCount, 0)
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
            } finally { bitmap.recycle() }
        }
    }

    /** 分页画布由调用端提供，图文只在首页合排。 */
    suspend fun renderPages(page: suspend (Int, Int, suspend (Canvas) -> Unit) -> Unit) {
        storyPages(body.lineCount, 22 - rows * 5, 22).forEachIndexed { index, range ->
            currentCoroutineContext().ensureActive()
            val top = body.getLineTop(range.first)
            val height = body.getLineTop(range.last + 1) - top + 200 + if (index == 0) rows * 260 else 0
            page(index + 1, maxOf(1360, height)) { canvas -> draw(canvas, range, index) }
        }
    }

    /** 照片逐张降采样并居中裁切，及时释放位图。 */
    private suspend fun draw(canvas: Canvas, range: IntRange, index: Int) {
        canvas.drawColor(0xfffff9f3.toInt())
        val accent = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            color = 0xff974557.toInt(); textSize = 26f; isFakeBoldText = true
        }
        canvas.drawText("恋屿    /    我们的故事", 80f, 72f, accent)
        canvas.drawText((index + 1).toString(), 836f, 72f, accent)
        canvas.drawLine(80f, 95f, 880f, 95f, accent)
        canvas.translate(80f, 130f)
        if (index == 0) {
            photos.forEachIndexed { i, file ->
                currentCoroutineContext().ensureActive()
                val jpeg = Base64.getDecoder().decode(lifeJPEG { file.inputStream() })
                val image = requireNotNull(BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size))
                try {
                    val x = (i % 2) * 410f
                    val y = (i / 2) * 260f
                    val w = if (i == photos.lastIndex && i % 2 == 0) 800f else 390f
                    val scale = maxOf(w / image.width, 232f / image.height)
                    val dx = x + (w - image.width * scale) / 2
                    val dy = y + (232f - image.height * scale) / 2
                    canvas.save()
                    canvas.clipRect(x, y, x + w, y + 232f)
                    canvas.drawBitmap(image, null, RectF(dx, dy, dx + image.width * scale, dy + image.height * scale), accent)
                    canvas.restore()
                } finally { image.recycle() }
            }
            canvas.translate(0f, rows * 260f)
        }
        val top = body.getLineTop(range.first)
        canvas.translate(0f, -top.toFloat())
        canvas.clipRect(0, top, 800, body.getLineTop(range.last + 1))
        body.draw(canvas)
    }
}
