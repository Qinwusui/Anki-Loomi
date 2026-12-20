package com.anki.loomi.sync

import android.content.Context
import androidx.core.content.edit
import com.anki.loomi.model.MediaUse
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

private val mediaName = Regex("[A-Za-z0-9_-]{1,128}")

/** FileProvider 交给外部应用的路径不能直接包含账号、配对或媒体 ID。 */
private fun segment(value: String): String {
    require(mediaName.matches(value))
    val digest = MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray())
    return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
}

/** 只从本应用收到的聊天原件推导导出位置，每份临时副本在该目录内另建随机子目录。 */
fun Context.chatExportDirectory(original: File): File {
    val pair = requireNotNull(original.parentFile)
    val user = requireNotNull(pair.parentFile)
    require(user.parentFile == File(cacheDir, "session-media") && original.extension == "bin")
    return File(cacheDir, "chat-exports/${segment(user.name)}/${segment(pair.name)}/${segment(original.nameWithoutExtension)}")
}

/** 识别下载独立于普通预览，撤回可凭原件编号找回中断下载的临时文件。 */
fun imageTextDirectory(cache: File, id: String): File {
    require(mediaName.matches(id))
    return File(cache, "$id.ocr")
}

internal const val RECEIPT_DRAFTS = "receipt-drafts"

/** 单笔账单表单独占凭证路径。交接之前不出现在常规清理范围内。 */
fun Context.receiptDraft(owner: String): File =
    File(ownerDirectory(File(cacheDir, RECEIPT_DRAFTS), owner), "receipt-${UUID.randomUUID()}.bin")

/** 启动清理下载、旧版识别和未交接的进程暂存，当前进程正在写入或展示的凭证不能删。 */
internal fun Context.clearInterruptedMedia(): Boolean {
    fun File.partitions(): List<File> {
        if (Files.isSymbolicLink(toPath())) return emptyList()
        return listFiles().orEmpty().filter {
            mediaName.matches(it.name) && !Files.isSymbolicLink(it.toPath()) && it.isDirectory
        }
    }
    var complete = true
    for (account in File(cacheDir, "session-media").partitions()) {
        for (pair in account.partitions()) {
            for (entry in pair.listFiles().orEmpty()) {
                if (!MediaUse.discardInterrupted(entry)) complete = false
                if (entry.extension != "ocr" || !mediaName.matches(entry.nameWithoutExtension) ||
                    Files.isSymbolicLink(entry.toPath()) || !entry.isDirectory) continue
                if (!entry.deleteRecursively()) complete = false
            }
        }
    }
    for (account in File(cacheDir, DOWNLOADS).partitions()) {
        for (pair in account.partitions()) for (folder in pair.partitions()) {
            for (file in folder.listFiles().orEmpty()) if (!MediaUse.discardInterrupted(file)) complete = false
        }
    }
    for (account in File(cacheDir, RECEIPT_DRAFTS).partitions()) {
        for (pair in account.partitions()) for (file in pair.listFiles().orEmpty()) {
            if (file.extension == "bin" && !MediaUse.whenIdle(file) { file.delete() || !file.exists() }) complete = false
        }
    }
    // 仅旧版表单使用该前缀，原始选图或系统相机文件不在此范围。
    val oldReceipt = Regex("""receipt[0-9]+[.]bin""")
    for (file in cacheDir.listFiles().orEmpty()) {
        if (oldReceipt.matches(file.name) && !file.delete() && file.exists()) complete = false
    }
    return complete
}

/** 删除成功或本来已不存在才允许移除持久化清理记录。 */
internal fun Context.purgeChatMedia(key: String, media: Set<String>): Boolean {
    val root = ownerDirectory(File(cacheDir, "session-media"), key)
    val references = ownerDirectory(File(cacheDir, DOWNLOADS), key)
    var complete = true
    for (id in media) {
        require(mediaName.matches(id))
        val source = File(root, "$id.bin")
        val staging = File(root, "$id.tmp")
        val images = imageTextDirectory(root, id)
        if (images.exists() && !images.deleteRecursively()) complete = false
        val exports = chatExportDirectory(source)
        if (!MediaUse.revoke(source)) complete = false
        if (!MediaUse.revoke(File(references, "${DownloadFolder.Reference.path}/$id.bin"))) complete = false
        if (staging.exists() && !staging.delete()) complete = false
        if (exports.exists() && !exports.deleteRecursively()) complete = false
    }
    return complete
}

/** 应用私有媒体分区可能包含旧链接。只删除链接本身，不进入目标目录。 */
private fun File.dropPartition(): Unit {
    if (!Files.isSymbolicLink(toPath()) && isDirectory) {
        for (child in listFiles().orEmpty()) child.dropPartition()
    }
    delete()
}

/** 登出清理与在途下载失效共用入口，不影响 24 小时导出期限。 */
fun Context.clearSessionMedia(): Unit {
    for (name in listOf("session-media", DOWNLOADS, RECEIPT_DRAFTS, "chat-preview")) {
        val root = File(cacheDir, name)
        MediaUse.invalidate(root)
        root.dropPartition()
    }
}

/** 仅清理应用私有的账号分区，绝不遍历用户选择的原始文件。 */
internal fun Context.clearArchivedChat(uid: String, keep: String): Unit {
    require(mediaName.matches(uid))
    val roots = listOf(File(cacheDir, "session-media"), File(cacheDir, DOWNLOADS),
        File(cacheDir, RECEIPT_DRAFTS), File(filesDir, "chat-drafts"), File(cacheDir, "chat-preview"),
        File(noBackupFilesDir, "chat-media"))
    for (root in roots) {
        val user = File(root, uid)
        if (Files.isSymbolicLink(root.toPath()) || Files.isSymbolicLink(user.toPath())) continue
        user.listFiles()?.filter { "${uid}/${it.name}" != keep }?.forEach {
            MediaUse.invalidate(it)
            it.dropPartition()
        }
    }
    val exports = File(cacheDir, "chat-exports/${segment(uid)}")
    val retained = keep.substringAfter('/', "").takeIf { it.isNotBlank() }?.let(::segment)
    exports.listFiles()?.filter { it.name != retained }?.forEach { it.deleteRecursively() }
    val drafts = getSharedPreferences("loomi_chat_drafts", Context.MODE_PRIVATE)
    val removed = drafts.all.keys.filter { it.startsWith("$uid/") && it != keep }
    if (removed.isNotEmpty()) drafts.edit { removed.forEach { remove(it) } }
}
