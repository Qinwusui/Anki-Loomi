package com.anki.loomi.chat

import android.content.Context
import android.net.Uri
import com.anki.loomi.model.*
import com.anki.loomi.sync.backupThumbnail
import java.io.File
import java.util.Base64
import kotlinx.serialization.Serializable

/** 手工取回前保留在加密数据库。任何外部路径、引用、上传编号和发送动作都不进入文件。 */
@Serializable
data class ChatDraftBackup(val text: String, val images: Map<String, String> = emptyMap()) {
    /** 只接受普通文本与本次随附的图片占位符。 */
    fun valid(): Boolean = text.isNotBlank() && text.length <= 32000 && botInput(text) == null &&
        !text.contains("loomi://", ignoreCase = true) && images.size <= 9 &&
        images.values.sumOf { it.length } <= 1200000 &&
        images.keys.all { it.matches(Regex("\\[图片[1-9][0-9]{0,5}]")) && it in text }

    override fun toString(): String = "ChatDraftBackup(***)"

    /** 只在当前编辑器的临时目录解码预览，持久副本由同一加密事务接管。 */
    internal fun prepare(dir: File, rows: MutableList<DraftInlineImage>): Unit {
        require(valid())
        if (images.isNotEmpty()) require(dir.mkdirs() || dir.isDirectory)
        for ((token, photo) in images) {
            val file = File(dir, "${messageKey()}.bin")
            val bytes = Base64.getDecoder().decode(photo)
            val pick = MediaPick(Uri.fromFile(file).toString(), "草稿.jpg", "image/jpeg", "image",
                bytes.size.toLong(), token = token)
            rows.add(DraftInlineImage(token, file, pick = pick))
            file.outputStream().use { it.write(bytes) }
        }
    }
}

/** 选中插图后不能静默丢失整份草稿，提示本人去掉媒体后再保存。 */
class DraftImagesTooLarge : IllegalArgumentException()

/** 恢复只检查本机是否已有输入，不能为了判断冲突读取或重新编码草稿图片。 */
fun hasChatDraft(context: Context, who: Membership): Boolean =
    context.getSharedPreferences("loomi_chat_drafts", Context.MODE_PRIVATE).contains(who.key)

/** 只读本人配对目录中的独立选图副本。未选择媒体时移除对应占位符。 */
fun chatDraftBackup(context: Context, who: Membership, media: Boolean): ChatDraftBackup? {
    require(who.writable && who.pair.id.isNotBlank())
    val prefs = context.getSharedPreferences("loomi_chat_drafts", Context.MODE_PRIVATE)
    val raw = prefs.getString(who.key, null) ?: return null
    val saved = codec.decodeFromString<PersistedDraft>(raw)
    val dir = File(context.filesDir, "chat-drafts/${who.key}")
    val photos = mutableMapOf<String, String>()
    var text = saved.text
    require(saved.images.size <= 9)
    for (item in saved.images) {
        val file = File(item.path)
        if (media && item.mediaId.isNullOrEmpty() && item.pick?.kind == "image" &&
            file.parentFile == dir && file.canonicalFile == file && file.name.matches(Regex("[a-f0-9-]{36}\\.bin")) &&
            item.token in text && file.isFile) {
            photos[item.token] = backupThumbnail(file)
            if (photos.values.sumOf { it.length } > 1_200_000) throw DraftImagesTooLarge()
        } else text = text.replace(item.token, "")
    }
    return ChatDraftBackup(text, photos).takeIf { it.valid() }
}
