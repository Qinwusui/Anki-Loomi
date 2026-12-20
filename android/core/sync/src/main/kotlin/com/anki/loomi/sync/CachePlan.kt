package com.anki.loomi.sync

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.MediaUse
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import kotlinx.serialization.Serializable

/** 可清理的来源。Chat 下按具体消息类型进一步区分。 */
enum class DownloadFolder(internal val path: String, internal val type: CacheType) {
    Plaza("plaza-media", CacheType.Plaza), Avatar("avatars", CacheType.Avatar),
    Life("life-images", CacheType.Life), Receipt("finance-receipts", CacheType.Receipt),
    Reference("references", CacheType.Reference),
}

/** 筛选依据来自已确认的媒体类型，绝不信任显示文件名。 */
enum class CacheType { Image, Video, Voice, Document, Plaza, Avatar, Life, Receipt, Reference }

/** 当前产品每个配对只有一个聊天会话。 */
enum class CacheScope { All, Chat, Other }

/** 自动清理默认关闭，两种开启方式互斥。 */
@Serializable enum class CacheMode { Off, Month, Limit }

/** [maxBytes] 为可管理副本的空间预算。 */
@Immutable @Serializable
data class CacheRule(val mode: CacheMode = CacheMode.Off, val maxBytes: Long = 512L * 1_048_576) {
    init { require(maxBytes > 0) }
}

/** [before] 为上次使用时间的开区间终点，单位毫秒。 */
@Immutable
data class CacheFilter(val scope: CacheScope = CacheScope.All, val type: CacheType? = null, val before: Long = Long.MAX_VALUE)

/** 保存预览时的文件标识及服务端消息引用，确认时逐项重验。 */
internal data class CacheEntry(
    val file: File, val type: CacheType, val chat: Boolean, val bytes: Long, val used: FileTime,
    val inode: Any, val source: ChatSource?,
) {
    /** 获取独占删除权之后复核文件变化，防止旧预览删除同路径新副本。 */
    fun removeIfUnchanged(): Boolean = MediaUse.whenIdle(file) {
        file.inspect(type, chat, source) == this && file.delete()
    }
}

/** UI 仅持有不可变计划，不持有文件路径、可修改列表或聊天内容。 */
@Immutable
class CachePlan internal constructor(
    internal val owner: String, internal val session: String, internal val entries: List<CacheEntry>,
    val rule: CacheRule,
) {
    val bytes: Long = entries.sumOf { it.bytes }
    val count: Int = entries.size

    /** 多条件取交集，确认只使用这一次预览选中的文件。 */
    fun select(filter: CacheFilter): CachePlan = CachePlan(owner, session, entries.filter {
        val scope = when (filter.scope) {
            CacheScope.All -> true
            CacheScope.Chat -> it.chat
            CacheScope.Other -> !it.chat
        }
        scope && (filter.type == null || it.type == filter.type) && it.used.toMillis() < filter.before
    }, rule)
}

/** 统计成功删除的字节数，跳过项交给用户刷新后复核。 */
@Immutable
data class CacheResult(val bytes: Long, val skipped: Int)

/** 空间不足优先清理最久未使用的文件，大小刚好达标不删。 */
internal fun List<CacheEntry>.automatic(rule: CacheRule, now: Long): List<CacheEntry> {
    if (rule.mode == CacheMode.Off) return emptyList()
    val ordered = sortedWith(compareBy(CacheEntry::used, { it.file.path }))
    return when (rule.mode) {
        CacheMode.Off -> emptyList()
        CacheMode.Month -> ordered.takeWhile { it.used.toMillis() <= now - 30L * 86_400_000 }
        CacheMode.Limit -> {
            var excess = sumOf { it.bytes } - rule.maxBytes
            val selected = mutableListOf<CacheEntry>()
            for (row in ordered) {
                if (excess <= 0) break
                selected.add(row)
                excess -= row.bytes
            }
            selected
        }
    }
}

private val completed = Regex("[A-Za-z0-9_-]{1,128}\\.bin")

/** 只检查普通文件，不追踪软链接。上传原件尚未释放时的硬链接既不计空间也不删除。 */
private fun File.inspect(type: CacheType, chat: Boolean, source: ChatSource?): CacheEntry? {
    if (!completed.matches(name)) return null
    return try {
        if (!MediaUse.direct(this)) return null
        val attributes = Files.readAttributes(toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        val key = attributes.fileKey() ?: return null
        if (!attributes.isRegularFile || attributes.size() <= 0 || attributes.lastModifiedTime().toMillis() <= 0) return null
        val links = Files.getAttribute(toPath(), "unix:nlink", NOFOLLOW_LINKS) as? Number
        if (links?.toLong() != 1L) return null
        CacheEntry(this, type, chat, attributes.size(), attributes.lastModifiedTime(), key, source)
    } catch (_: IOException) { null }
    catch (_: UnsupportedOperationException) { null }
    catch (_: SecurityException) { null }
}

/** 不持有借用锁做目录扫描；预览和实际清理均排除活跃文件。 */
internal fun File.candidate(type: CacheType, chat: Boolean, source: ChatSource? = null): CacheEntry? {
    if (!MediaUse.whenIdle(this) { true }) return null
    return inspect(type, chat, source)
}
