package com.anki.loomi.update

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.security.cert.CertificateFactory

/** 当前安装的唯一签名者。多签名包不允许只核对其中一张证书。 */
@Suppress("DEPRECATION")
private fun PackageInfo.certificate(): ByteArray {
    val signers = if (Build.VERSION.SDK_INT >= 28) signingInfo?.apkContentsSigners else signatures
    return signers?.singleOrNull()?.toByteArray() ?: throw SecurityException()
}

/** 更新文件、签名校验与安装系统入口。除启动 Intent 外均由 IO 协程调用。 */
internal class UpdateFiles(private val app: Context, private val local: Installed) {
    @Suppress("DEPRECATION")
    private val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
        else PackageManager.GET_SIGNATURES
    private val directory by lazy { File(app.filesDir, "updates") }
    private val network by lazy { app.getSystemService(ConnectivityManager::class.java) }

    @Suppress("DEPRECATION")
    private val certificate by lazy { app.packageManager.getPackageInfo(app.packageName, flags).certificate() }

    /** 证书来自调用方自己在系统包管理器中的安装记录。 */
    val verifier: ReleaseVerifier by lazy {
        val key = CertificateFactory.getInstance("X.509").generateCertificate(certificate.inputStream()).publicKey
        ReleaseVerifier(local, certificate, key)
    }

    /** 无法确定网络资费时按计费网络处理。 */
    val metered: Boolean get() = network?.isActiveNetworkMetered != false

    /** 摘要同时作为续传文件标识，发布替换时不会复用旧字节。 */
    fun file(item: Release): File = File(directory, "${item.hash}.apk")

    /** 只清理更新专属目录，保留仍有效的强更或补丁文件。 */
    fun cleanup(target: Release?): Unit {
        val keep = target?.let(::file)
        directory.listFiles()?.forEach { if (it != keep && it.isFile) it.delete() }
    }

    /** 对大文件分块验签，取消时及时释放流，校验失败不复用损坏前缀。 */
    @Suppress("DEPRECATION")
    suspend fun verify(item: Release): Unit {
        val input = file(item)
        if (input.length() != item.size) throw IOException()
        val sha = MessageDigest.getInstance("SHA-256")
        val context = currentCoroutineContext()
        input.inputStream().use { stream ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                context.ensureActive()
                val count = stream.read(buffer)
                if (count == -1) break
                sha.update(buffer, 0, count)
            }
        }
        val expected = ByteArray(32) { item.hash.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        if (!MessageDigest.isEqual(expected, sha.digest())) {
            input.delete()
            throw SecurityException()
        }
        if (!item.full) return // Tinker 补丁本身由加载器校验，不能作为完整 APK 解析。
        val archive = app.packageManager.getPackageArchiveInfo(input.path, flags) ?: throw SecurityException()
        val version = if (Build.VERSION.SDK_INT >= 28) archive.longVersionCode else archive.versionCode.toLong()
        if (archive.packageName != local.packageName || version != item.version || version <= local.version ||
            !MessageDigest.isEqual(certificate, archive.certificate())) throw SecurityException()
    }

    /** 返回 true 表示已交给系统安装器，false 表示需在系统设置返回后重新核验。 */
    fun install(activity: Activity, item: Release): Boolean {
        require(item.full && item.version > local.version)
        val allowed = app.packageManager.canRequestPackageInstalls()
        val intent = if (allowed) {
            val content = FileProvider.getUriForFile(app, "${app.packageName}.fileprovider", file(item))
            Intent(Intent.ACTION_VIEW).setDataAndType(content, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } else {
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${app.packageName}"))
        }
        activity.startActivity(intent)
        return allowed
    }
}
