package com.anki.loomi.sync

import android.content.Context
import android.net.Uri
import com.anki.loomi.model.ReceiptScan
import com.anki.loomi.model.ScannedPayment
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import androidx.exifinterface.media.ExifInterface
import com.anki.loomi.model.RequestFailure
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.Base64
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 随包模型只在本机处理。调用方在受生命周期约束的 I/O 协程内传入可重复开启的流。
 * 对外只返回处理后的 JPEG 或固定词表标签。仅 [readText] 用于本人本机查看。
 */
object SafeImages {
    private val scans = Semaphore(1)

    /** 仅删除本应用创建的扫描缓存，绝不删除相册或文档选择器返回的文件。 */
    suspend fun readReceipt(context: Context, uri: Uri): ReceiptScan = try {
        scanReceipt { requireNotNull(context.contentResolver.openInputStream(uri)) }
    } finally {
        if (uri.authority == context.packageName + ".fileprovider" &&
            uri.pathSegments.size == 2 && uri.pathSegments.first() == "capture" &&
            uri.lastPathSegment?.matches(Regex("scan_[0-9]+[.]jpg")) == true
        ) context.contentResolver.delete(uri, null, null)
    }

    /** 保留既有仅取脱敏摘要的调用约定。 */
    suspend fun receipt(open: () -> InputStream): String = scanReceipt(open).summary

    /** ML Kit 会把商户、金额拆成左右两列，按垂直位置对齐后再判定收支。 */
    private fun receiptText(result: Text): String {
        val parts = result.textBlocks.flatMap { it.lines }
        if (parts.any { it.boundingBox == null }) return result.text
        val rows = mutableListOf<MutableList<Text.Line>>()
        for (line in parts.sortedBy { it.boundingBox!!.centerY() }) {
            val box = line.boundingBox!!
            val row = rows.lastOrNull()
            val ref = row?.firstOrNull()?.boundingBox
            if (ref != null && box.centerY() - ref.centerY() <= minOf(ref.height(), box.height()) / 2) {
                row.add(line)
            } else rows.add(mutableListOf(line))
        }
        return rows.joinToString("\n") { group ->
            group.sortedBy { it.boundingBox!!.left }.joinToString(" ") { it.text }
        }
    }

    /** 每一笔单独重绘，原始文字、商户、二维码和原图都不会成为上传内容。 */
    private suspend fun scanReceipt(open: () -> InputStream): ReceiptScan = scan(open) { _, input ->
        val text = receiptText(recognize(input))
        val payments = ImagePolicy.receiptPayments(text)
        if (payments.isEmpty()) throw RequestFailure(400, "未能安全识别票据金额，请换图或手动填写")
        if (payments.size > 20) throw RequestFailure(400, "单张超过 20 笔，请分段截图后分批识别")
        val fields = ImagePolicy.receiptFields(text, payments)
        // 兼容既有服务端的 760 × (80 + 70n) 票据格式，最多 1060 像素高。
        val page = createBitmap(760, ImagePolicy.summaryHeight(fields.size))
        val spacing = (page.height - 80f) / fields.size
        try {
            val canvas = Canvas(page)
            canvas.drawColor(Color.WHITE)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = minOf(38f, spacing * .75f) }
            fields.forEachIndexed { index, line -> canvas.drawText(line, 32f, 72f + index * spacing, paint) }
            ReceiptScan(encode(page), payments)
        } finally { page.recycle() }
    }

    /** 只允许高置信的日常场景；遮挡全部识别区域再缩小并重新编码，不保留 EXIF。 */
    suspend fun album(open: () -> InputStream): String = scan(open) { bitmap, input ->
        val words = recognize(input)
        if (ImagePolicy.tags(labels(input), words.text, true).isEmpty()) throw unsafe()
        val covers = words.textBlocks.map { it.boundingBox ?: throw unsafe() }.toMutableList()
        val options = FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
            .setMinFaceSize(.05f).build()
        FaceDetection.getClient(options).use { faces ->
            covers += faces.process(input).resultOrSkip().map { it.boundingBox }
        }
        BarcodeScanning.getClient().use { codes ->
            covers += codes.process(input).resultOrSkip().map { it.boundingBox ?: throw unsafe() }
        }
        val masked = bitmap.copy(Bitmap.Config.ARGB_8888, true) ?: throw unsafe()
        try {
            val canvas = Canvas(masked)
            val paint = Paint().apply { color = Color.BLACK }
            covers.forEach { box ->
                if (box.isEmpty || !Rect.intersects(box, Rect(0, 0, bitmap.width, bitmap.height))) throw unsafe()
                val area = Rect(box)
                area.inset(-maxOf(16, box.width() / 4), -maxOf(16, box.height() / 4))
                canvas.drawRect(area, paint)
            }
            val ratio = 384f / maxOf(384, masked.width, masked.height)
            val small = masked.scale((ratio * masked.width).toInt().coerceAtLeast(1),
                (ratio * masked.height).toInt().coerceAtLeast(1), true)
            try { encode(small) } finally { if (small !== masked) small.recycle() }
        } finally { masked.recycle() }
    }

    /** 聊天素材只取日常标签和 OCR 匹配的主题，不提供任何画面或自由文本。 */
    internal suspend fun chat(open: () -> InputStream): List<String> = scan(open) { _, input ->
        ImagePolicy.tags(labels(input), recognize(input).text, false)
    }

    /** 仅在用户主动长按后调用。模型随包提供，原图和识别文字均不外发。 */
    suspend fun readText(open: () -> InputStream): ImageText = scans.withPermit {
        localImageText({ decode(open) }) { picture ->
            // SDK 没有中止接口。取消时 use 关闭识别器，让仍持有位图的任务释放它。
            val words = recognize(InputImage.fromBitmap(picture, 0))
            try { receiptText(words) } finally { picture.recycle() }
        }
    }

    /** 和脱敏路径使用相同的像素限制及 EXIF 处理。 */
    private fun decode(open: () -> InputStream): Bitmap {
        val orientation = open().use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1) }
        val decoded = decodeSampled(1600, open) ?: throw unsafe()
        return rotated(decoded, orientation)
    }

    private fun unsafe(): RequestFailure = RequestFailure(400, "图片无法可靠脱敏，请换一张照片或改用文字")

    /** 单张串行，关闭面板时关闭检测器，避免把迟到的结果写回新会话。 */
    private suspend fun <T> scan(open: () -> InputStream, block: suspend (Bitmap, InputImage) -> T): T =
        scans.withPermit {
            try {
                val picture = decode(open)
                var finished = false
                try {
                    if (minOf(picture.width, picture.height) < 96) throw unsafe()
                    val result = withTimeoutOrNull(30_000) {
                        block(picture, InputImage.fromBitmap(picture, 0))
                    }
                    currentCoroutineContext().ensureActive()
                    finished = result != null
                    result ?: throw unsafe()
                } finally {
                    // ML Kit 任务无法强制中断。超时或取消时让仍持有图像的 SDK 完成释放。
                    if (finished) picture.recycle()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: RequestFailure) {
                throw e
            } catch (_: IOException) {
                throw unsafe()
            } catch (_: RuntimeException) {
                throw unsafe()
            } catch (_: LinkageError) {
                // 特定 ABI 缺少原生识别库时仍应允许正常聊天，禁止改用未处理图像。
                throw unsafe()
            }
        }

    private fun rotated(source: Bitmap, orientation: Int): Bitmap {
        val transform = Matrix()
        when (orientation) {
            2 -> transform.setScale(-1f, 1f)
            3 -> transform.setRotate(180f)
            4 -> transform.setScale(1f, -1f)
            5, 6 -> transform.setRotate(90f)
            7, 8 -> transform.setRotate(-90f)
        }
        if (orientation == 5 || orientation == 7) transform.postScale(-1f, 1f)
        return Bitmap.createBitmap(source, 0, 0, source.width, source.height, transform, true).also {
            if (source !== it) source.recycle()
        }
    }

    private suspend fun recognize(input: InputImage): Text =
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()).use {
            it.process(input).resultOrSkip()
        }

    private suspend fun labels(input: InputImage): List<Pair<String, Float>> =
        ImageLabeling.getClient(ImageLabelerOptions.Builder().setConfidenceThreshold(.35f).build()).use {
            it.process(input).resultOrSkip().map { label -> label.text to label.confidence }
        }

    private suspend fun <T> Task<T>.resultOrSkip(): T = suspendCancellableCoroutine { waiting ->
        addOnCompleteListener { task ->
            if (task.isSuccessful) waiting.resume(task.result)
            else waiting.resumeWithException(unsafe())
        }
    }

    private fun encode(image: Bitmap): String = ByteArrayOutputStream().use { output ->
        if (!image.compress(Bitmap.CompressFormat.JPEG, 85, output) || output.size() !in 1..900 * 1024) throw unsafe()
        Base64.getEncoder().encodeToString(output.toByteArray())
    }
}

/** 原文只在当前预览有效。普通类避免生成包含原文和付款信息的 toString。 */
sealed interface ImageText {
    class Found(val text: String, val payments: List<ScannedPayment>) : ImageText
    data object Empty : ImageText
    data object Decode : ImageText
    data object Model : ImageText
}

/** 区分原件、模型和空白图片。超时只转换本次等待，保留宿主取消信号。 */
internal suspend fun <T> localImageText(decode: () -> T, read: suspend (T) -> String): ImageText {
    var failure: ImageText = ImageText.Decode
    return try {
        val picture = decode()
        currentCoroutineContext().ensureActive()
        failure = ImageText.Model
        val text = withTimeoutOrNull(30_000) { read(picture) } ?: return ImageText.Model
        currentCoroutineContext().ensureActive()
        if (text.isBlank()) ImageText.Empty else ImageText.Found(text, ImagePolicy.receiptPayments(text))
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        failure
    } catch (_: LinkageError) {
        failure
    }
}
