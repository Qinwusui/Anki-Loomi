package com.anki.loomi.chat

import android.content.Context
import com.anki.loomi.database.ArchiveDao
import com.anki.loomi.database.Snapshot
import com.anki.loomi.database.TimelineDao
import com.anki.loomi.model.Membership
import com.anki.loomi.model.codec
import com.anki.loomi.model.messageKey
import com.anki.loomi.sync.backupThumbnail
import java.io.File
import java.util.Base64

/** 正文和分块均归属 SQLCipher 的账号/配对分区。路径只记录本机图号，不信任外部 URI。 */
internal const val EDITOR = "chat.editor"
private const val CHUNK = 192 * 1024

/** 仅用于当前编辑器的一次预览。销毁和换号时可整目录清除。 */
internal fun Context.previewDirectory(who: Membership): File =
    File(cacheDir, "chat-preview/" + who.key + "/" + messageKey())

/** 单图按块写入，避免大图超过 CursorWindow。文本修改复用已经提交的图块。 */
private suspend fun ArchiveDao.savePhoto(key: String, file: File): Int {
    require(file.length() in 1..67_108_864L)
    var count = 0
    file.inputStream().buffered().use { input ->
        val bytes = ByteArray(CHUNK)
        while (true) {
            val size = input.read(bytes)
            if (size < 0) break
            val data = Base64.getEncoder().encodeToString(bytes.copyOf(size))
            put(Snapshot(key, "chat-editor/" + file.name + "/" + count++, data))
        }
    }
    require(count > 0)
    return count
}

/** 只能在当前配对的事务里调用。图片、正文、旧图回收和恢复收件格一起提交。 */
internal suspend fun ArchiveDao.writeEditor(
    timeline: TimelineDao, key: String, dir: File, text: String, blocks: List<DraftInlineImage>,
): Unit {
    val old = read(key, EDITOR)?.let { codec.decodeFromString<PersistedDraft>(it) }
    val clear = botInput(text) != null || text.isBlank() && blocks.isEmpty()
    val images = if (clear) emptyList() else blocks.map { block ->
        val file = block.localFile
        val local = file.parentFile == dir
        val name = if (local) file.name else file.path
        val previous = old?.images?.firstOrNull { it.path == name }
        val parts = if (local) previous?.parts ?: savePhoto(key, file) else 0
        PersistedImg(block.token, name, block.mediaId, block.pick?.copy(uri = ""), parts)
    }
    for (img in old?.images.orEmpty()) {
        if (images.none { it.path == img.path }) repeat(img.parts) {
            timeline.dropIndex(key, "chat-editor/" + img.path + "/" + it)
        }
    }
    if (clear) timeline.dropIndex(key, EDITOR)
    else put(Snapshot(key, EDITOR, codec.encodeToString(PersistedDraft(text, images))))
}

/** 预览由加密原件重建，写入失败时不留下半幅图片。 */
internal suspend fun ArchiveDao.preview(
    key: String, img: PersistedImg, dir: File, name: String = img.path,
): File {
    require(img.parts > 0 && img.path.matches(Regex("[a-f0-9-]{36}\\.bin")))
    require(dir.mkdirs() || dir.isDirectory)
    val file = File(dir, name)
    var ready = false
    try {
        file.outputStream().buffered().use { output ->
            repeat(img.parts) {
                val data = requireNotNull(read(key, "chat-editor/" + img.path + "/" + it))
                output.write(Base64.getDecoder().decode(data))
            }
        }
        ready = true
        return file
    } finally {
        if (!ready) file.delete()
    }
}

/** 只打开本配对的图块。旧版已上传的媒体引用不由草稿拥有。 */
internal suspend fun ArchiveDao.openEditor(key: String, dir: File): PersistedDraft? {
    val raw = read(key, EDITOR) ?: return null
    val draft = codec.decodeFromString<PersistedDraft>(raw)
    return draft.copy(images = draft.images.map { img ->
        if (img.parts == 0) img else img.copy(path = preview(key, img, dir).path)
    })
}

/** 备份直接读取加密原件。未选媒体时不解密图片。旧版草稿沿用原有路径检查。 */
suspend fun ArchiveDao.editorBackup(context: Context, who: Membership, media: Boolean): ChatDraftBackup? {
    require(who.writable && who.pair.id.isNotBlank())
    val raw = read(who.key, EDITOR) ?: return chatDraftBackup(context, who, media)
    val saved = codec.decodeFromString<PersistedDraft>(raw)
    val dir = context.previewDirectory(who)
    var text = saved.text
    val images = mutableMapOf<String, String>()
    try {
        for (img in saved.images) {
            if (media && img.parts > 0 && img.mediaId.isNullOrEmpty() && img.pick?.kind == "image" && img.token in text) {
                images[img.token] = backupThumbnail(preview(who.key, img, dir))
                if (images.values.sumOf { it.length } > 1_200_000) throw DraftImagesTooLarge()
            } else text = text.replace(img.token, "")
        }
        return ChatDraftBackup(text, images).takeIf { it.valid() }
    } finally {
        dir.deleteRecursively()
    }
}
