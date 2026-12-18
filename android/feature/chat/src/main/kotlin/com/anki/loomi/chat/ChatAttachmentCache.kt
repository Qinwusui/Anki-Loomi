package com.anki.loomi.chat

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** 与下载协议保持一致，禁止把 Markdown 的任意链接拼成缓存路径。 */
internal val attachmentId = Regex("[A-Za-z0-9_-]{1,128}")

/**
 * 在调用方的 IO 上下文中先查缓存。[fetch] 为空时绝不联网。
 * 完整下载后在同一目录原子改名，异常或页面关闭时清除未完成的副本。
 */
internal suspend fun cachedAttachment(
    cache: File,
    id: String,
    fetch: (suspend (File) -> Unit)?,
): File? {
    require(attachmentId.matches(id))
    val target = File(cache, "$id.bin")
    if (target.isFile && target.length() > 0L) return target
    if (fetch == null) return null
    cache.mkdirs()
    val staging = File.createTempFile("attachment-", ".part", cache)
    try {
        fetch(staging)
        currentCoroutineContext().ensureActive()
        require(staging.length() > 0L)
        Files.move(staging.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        return target
    } finally {
        staging.delete()
    }
}

/** 点击时以当前消息为准，撤回或已不在列表中的附件不再触发自动打开。 */
internal fun List<ChatListItem>.containsAttachment(id: String): Boolean = any { item ->
    item is BubbleItem && !item.recalled && item.transfer == null &&
        (item.mediaId == id || item.attachments.any { it.mediaId == id } ||
            mdMediaRegex.findAll(item.contentMd).any { it.groupValues[1] == id })
}

/** 预览权限可能在手动下载期间撤销。完成后先检查文件发布权限，确保过期原件被清除。 */
internal suspend fun loadManualMedia(
    visible: () -> Boolean,
    fetch: suspend () -> File,
    canPublish: suspend (File) -> Boolean,
): File? {
    if (!visible()) return null
    val file = fetch()
    return file.takeIf { canPublish(it) && visible() }
}
