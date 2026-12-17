package com.anki.loomi.designsystem

import android.Manifest
import android.content.ActivityNotFoundException
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException

/** 系统相机只获得本次私有缓存文件的写入权限。取消和失败立即清除，成功由识别端清除。 */
@Composable
fun rememberReceiptCamera(owner: String, onPhoto: (Uri) -> Boolean): () -> Unit {
    val context = LocalContext.current
    var pending by rememberSaveable { mutableStateOf<Uri?>(null) }
    var requester by rememberSaveable { mutableStateOf<String?>(null) }
    fun fail(message: String) {
        pending?.let { context.contentResolver.delete(it, null, null) }
        pending = null
        requester = null
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val uri = pending
        pending = null
        val active = requester == owner
        requester = null
        if (uri != null && (!ok || !active || !onPhoto(uri))) context.contentResolver.delete(uri, null, null)
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (!allowed || requester != owner) {
            fail("未取得相机权限，可改从相册选择")
        } else {
            try {
                val dir = File(context.cacheDir, "capture").apply { mkdirs() }
                val file = File.createTempFile("scan_", ".jpg", dir)
                val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
                pending = uri
                camera.launch(uri)
            } catch (_: ActivityNotFoundException) {
                fail("未找到相机，请从相册选择")
            } catch (_: SecurityException) {
                fail("无法使用相机，请检查权限")
            } catch (_: IOException) {
                fail("无法保存临时照片，请检查可用空间")
            }
        }
    }
    return {
        if (requester == null) {
            requester = owner
            permission.launch(Manifest.permission.CAMERA)
        }
    }
}
