package com.anki.loomi.sync

import android.content.Context
import androidx.core.content.edit
import java.io.File
import com.anki.loomi.model.Message
import com.anki.loomi.model.chatAttachments

private val mediaLink = Regex("loomi://media/([a-zA-Z0-9_-]+)")
private val mediaName = Regex("[A-Za-z0-9_-]{1,128}")

/** 缓存名称仅来自协议允许的 ID，绝不拼接附件名或原始路径。 */
internal fun Message.cacheIds(): Set<String> = buildSet {
    mediaId?.let(::add)
    quotePostMediaId?.let(::add)
    quoteTxReceiptMediaId?.let(::add)
    for (item in chatAttachments()) {
        add(item.mediaId)
        add(item.thumbId)
    }
    for (match in mediaLink.findAll(contentMd)) add(match.groupValues[1])
    removeAll { !mediaName.matches(it) }
}

/** 仅清理应用私有的账号分区，绝不遍历用户选择的原始文件。 */
internal fun Context.clearArchivedChat(uid: String, keep: String): Unit {
    require(mediaName.matches(uid))
    val roots = listOf(File(cacheDir, "session-media"), File(filesDir, "chat-drafts"),
        File(noBackupFilesDir, "chat-media"))
    for (root in roots) {
        val user = File(root, uid)
        user.listFiles()?.filter { "${uid}/${it.name}" != keep }?.forEach { it.deleteRecursively() }
    }
    val drafts = getSharedPreferences("loomi_chat_drafts", Context.MODE_PRIVATE)
    val removed = drafts.all.keys.filter { it.startsWith("$uid/") && it != keep }
    if (removed.isNotEmpty()) drafts.edit { removed.forEach { remove(it) } }
}
