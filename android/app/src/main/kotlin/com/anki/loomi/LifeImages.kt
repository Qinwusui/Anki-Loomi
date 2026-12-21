package com.anki.loomi

import android.graphics.Bitmap
import android.net.Uri
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickMultipleVisualMedia
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.foundation.clickable
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.RequestFailure
import com.anki.loomi.sync.Sync
import com.anki.loomi.sync.DownloadFolder
import com.anki.loomi.sync.SafeImages
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.Base64
import kotlinx.coroutines.*
import org.koin.compose.koinInject

/** 仅用于本地相册导出，禁止用此方法准备模型输入。 */
internal fun lifeJPEG(open: () -> InputStream): String {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    open().use { BitmapFactory.decodeStream(it, null, options) }
    require(options.outWidth in 1..65535 && options.outHeight in 1..65535)
    options.inJustDecodeBounds = false
    while (maxOf(options.outWidth, options.outHeight) > 1600 * options.inSampleSize.coerceAtLeast(1)) {
        options.inSampleSize = options.inSampleSize.coerceAtLeast(1) * 2
    }
    val orientation = try {
        open().use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1) }
    } catch (_: IOException) { 1 }
    val transform = Matrix()
    when (orientation) {
        2 -> transform.setScale(-1f, 1f)
        3 -> transform.setRotate(180f)
        4 -> transform.setScale(1f, -1f)
        5, 6 -> transform.setRotate(90f)
        7, 8 -> transform.setRotate(-90f)
    }
    if (orientation == 5 || orientation == 7) transform.postScale(-1f, 1f)
    val raw = requireNotNull(open().use { BitmapFactory.decodeStream(it, null, options) })
    val image = try {
        Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, transform, true)
    } catch (e: IllegalArgumentException) {
        raw.recycle()
        throw e
    }
    if (image !== raw) raw.recycle()
    try {
        ByteArrayOutputStream().use { buffer ->
            for (quality in 88 downTo 28 step 10) {
                buffer.reset()
                if (image.compress(Bitmap.CompressFormat.JPEG, quality, buffer) && buffer.size() in 1..900 * 1024) {
                    return Base64.getEncoder().encodeToString(buffer.toByteArray())
                }
            }
        }
        throw RequestFailure(400, "图片过大，请裁剪后重试")
    } finally { image.recycle() }
}

/** 系统照片选择器只读取本次所选项，拒绝把过量选择静默裁掉。 */
@Composable
internal fun LifePicker(count: Int, send: (LifeIntent) -> Unit, receipt: Boolean, busy: Boolean): Unit {
    val io = koinInject<CoroutineDispatcher>()
    val app = LocalContext.current.applicationContext
    fun scan(uris: List<Uri>) {
        send(LifeIntent.Scan {
            if (uris.size + count > 4) throw RequestFailure(400, "每批最多 4 张，请分批识别")
            withContext(io) {
                uris.map { uri ->
                    ensureActive()
                    SafeImages.readReceipt(app, uri)
                }
            }
        })
    }
    val picker = rememberLauncherForActivityResult(PickMultipleVisualMedia(4)) { uris ->
        if (uris.isEmpty() || busy) return@rememberLauncherForActivityResult
        if (receipt) scan(uris) else send(LifeIntent.Attach {
            if (uris.size + count > 4) throw RequestFailure(400, "最多选择 4 张图片")
            withContext(io) {
                uris.map { uri ->
                    ensureActive()
                    SafeImages.album { requireNotNull(app.contentResolver.openInputStream(uri)) }
                }
            }
        })
    }
    val canAdd = !busy && count < 4
    val camera = rememberReceiptCamera(LocalMember.current.key) { uri ->
        if (receipt && canAdd) scan(listOf(uri))
        receipt && canAdd
    }
    Actions {
        if (receipt) Action(if (count == 0) "拍照扫描" else "继续拍照", "life.scan", canAdd, camera)
        Action("添加图片 · $count / 4", "life.images", canAdd) {
            picker.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly))
        }
    }
    Muted(if (receipt) "只上传本机识别后重绘的票据摘要，请核对金额。"
        else "在本机遮挡文字、人脸和条码。识别可能有遗漏，请在预览中核对。")
    Muted("ML Kit 在设备上识别图片，可能向 Google 发送使用和性能指标。")
}

/** 本机照片显示实际压缩数据，共享照片通过已有媒体鉴权链路加载。 */
@Composable
internal fun LifePhotos(
    ids: List<String>, images: List<String>,
    onStatus: ((Int, Boolean) -> Unit)? = null, remove: ((Int) -> Unit)? = null,
): Unit {
    if (ids.isEmpty() && images.isEmpty()) return
    val io = koinInject<CoroutineDispatcher>()
    val sync = koinInject<Sync>()
    val owner = LocalMember.current
    Actions {
        repeat(ids.size + images.size) { index ->
            val id = ids.getOrNull(index)
            val local = index - ids.size
            val encoded = if (id == null) images[local] else null
            val tag = if (id != null) "life.photo.$id" else "life.image.$local"
            var retry by remember(index, id, encoded) { mutableIntStateOf(0) }
            key(index, id, encoded, retry) {
                var failed by remember { mutableStateOf(false) }
                var ready by remember { mutableStateOf(false) }
                var enlarged by remember { mutableStateOf(false) }
                val callback by rememberUpdatedState(onStatus)
                val source by produceState<Any?>(null) {
                    try {
                        value = withContext(io) {
                            if (id == null) Base64.getDecoder().decode(requireNotNull(encoded))
                            else {
                                require(id.matches(Regex("[a-zA-Z0-9_-]+")))
                                sync.cache.download(owner, DownloadFolder.Life, id, refresh = retry > 0)
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        failed = true
                    }
                }
                // 只接受实际显示的缩略图解码结果，下载完成并不等于可以核对。
                DisposableEffect(index) { onDispose { callback?.invoke(index, false) } }
                Column {
                    source?.let { data ->
                        HoldMedia(data)
                        val context = LocalContext.current
                        val request = remember(data, context) { ImageRequest.Builder(context).data(data).build() }
                        AsyncImage(request, "查看已选照片",
                            Modifier.size(100.dp).testTag(tag).clip(RoundedCornerShape(14.dp))
                                .clickable(enabled = ready) { enlarged = true },
                            contentScale = ContentScale.Crop,
                            onSuccess = { ready = true; callback?.invoke(index, true) },
                            onError = { failed = true; ready = false; callback?.invoke(index, false) })
                        if (enlarged) FullscreenImageDialog(data) { enlarged = false }
                    }
                    if (failed) Action("加载失败，重试", "life.retry.$index") { retry++ }
                    else if (!ready) Muted("照片加载中…")
                    if (remove != null && (id == null || onStatus != null)) {
                        val position = if (onStatus == null) local else index
                        Action("移除", "life.remove.$position") { remove(position) }
                    }
                }
            }
        }
    }
}
