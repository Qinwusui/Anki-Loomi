package com.anki.loomi

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.BitmapFactory
import com.anki.loomi.anniversary.LifePreferences
import com.anki.loomi.anniversary.LifeShortcut
import com.anki.loomi.chat.ChatDraftBackup
import com.anki.loomi.finance.LedgerBackup
import com.anki.loomi.model.*
import com.anki.loomi.sync.*
import java.io.InputStream
import java.time.LocalDate
import java.time.ZoneId
import java.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** 文件有自己的版本和显式模块集合。媒体和个人记忆每次均需本人另选。 */
@Serializable
internal enum class Part(val label: String) {
    Calendar("个人日程"), Tasks("待办与购物草稿"), Habits("个人打卡"), Chores("个人家务"),
    Travel("旅行行程"), Favorites("收藏"), Games("本机棋谱"), Desk("桌面便签草稿"),
    Chat("聊天草稿"), Ledger("预算与导入草稿"), Moments("广场与相册同步摘要"),
    Dates("纪念、愿望与胶囊同步摘要"), Home("生活页偏好"), Reminders("聊天与桌面提醒时段"), Media("收藏图片与聊天插图缩略图"),
    Memory("助手个人记忆（恢复后停用）"),
}

internal val defaultParts: Set<Part> = Part.entries.toSet() - Part.Memory - Part.Media

/** 读取备份时文件尚未认证，需提前验证两种受限范围。 */
internal fun backupAreas(parts: Set<Part>): Set<LockArea> = buildSet {
    if (Part.Ledger in parts) add(LockArea.Ledger)
    if (Part.Media in parts || Part.Moments in parts) add(LockArea.Album)
}

/** 提醒时段与发送权限、远端邀请、通知回执分离。 */
@Serializable
internal data class ReminderHours(val chat: MarkerSettings? = null, val desk: MarkerSettings? = null)

/** 服务器记录仅保留比对用的编号和版本摘要，绝不含可回写的业务内容。 */
@Serializable
internal data class RemoteMark(val part: Part, val id: String, val version: String)

/** 仅支持同账号同配对的当前格式。新字段必须先明确归属和恢复语义。 */
@Serializable
internal data class BackupFile(
    val uid: String, val couple: String, val parts: Set<Part>, val version: Int = 1,
    val plans: List<CalendarItem> = emptyList(), val tasks: List<TodoItem> = emptyList(),
    val habits: List<Habit> = emptyList(), val chores: List<Chore> = emptyList(),
    val travel: List<TravelStop> = emptyList(), val favorites: List<Favorite> = emptyList(),
    val photos: Map<String, String> = emptyMap(), val games: List<LineRecord> = emptyList(),
    val desk: DeskDraft? = null, val chat: ChatDraftBackup? = null, val ledger: LedgerBackup? = null,
    val home: LifePreferences? = null, val hours: ReminderHours? = null,
    val memories: List<PersonalMemory> = emptyList(), val remote: List<RemoteMark> = emptyList(),
    val omitted: Set<Part> = emptySet(),
) {
    override fun toString(): String = "BackupFile(v$version)"

    /** 先校验身份、容量和每个字段归属，再验证内容。恢复前后均不接受动作或授权字段。 */
    fun checked(who: Membership): BackupFile {
        require(version == 1 && who.writable && uid == who.uid && couple == who.pair.id && couple.isNotBlank())
        require(parts.isNotEmpty() && parts.containsAll(omitted))
        require(Part.Media !in parts || Part.Chat in parts || Part.Favorites in parts)
        require(remote.size <= 20000 && remote.distinctBy { it.part to it.id }.size == remote.size)
        require(remote.all { it.part in parts && it.id.length in 1..180 && it.version.length in 1..80 })
        var remaining = 4000
        fun checkRows(part: Part, ids: List<String>) {
            remaining -= ids.size
            require(remaining >= 0 && (ids.isEmpty() || part in parts))
            require(ids.distinct().size == ids.size && ids.all { it.matches(safeId) })
        }
        checkRows(Part.Calendar, plans.map { it.id })
        require(plans.all { it.owner == uid && it.revision == 0L && it.status == PlanStatus.Private && it.plan.valid() })
        checkRows(Part.Tasks, tasks.map { it.id })
        require(tasks.all { it.privateDraft(uid) })
        checkRows(Part.Habits, habits.map { it.id })
        for (row in habits) {
            ZoneId.of(row.rule.zone)
            require(row.privateFor(uid) && row.rule.valid(LocalDate.parse(row.start)))
            row.marks.forEach { LocalDate.parse(it.date) }
            row.pauses.forEach { LocalDate.parse(it.from); if (it.until.isNotEmpty()) LocalDate.parse(it.until) }
        }
        checkRows(Part.Chores, chores.map { it.id })
        for (row in chores) {
            ZoneId.of(row.zone)
            LocalDate.parse(row.start)
            if (row.end.isNotEmpty()) LocalDate.parse(row.end)
            require(row.privateFor(uid) && row.entries.all {
                it.action in setOf(ChoreAction.Done, ChoreAction.Skip, ChoreAction.Undo) && row.due(LocalDate.parse(it.date))
            })
        }
        checkRows(Part.Travel, travel.map { it.id })
        require(travel.all { it.links.isEmpty() && it.ride == null })
        checkRows(Part.Favorites, favorites.map { it.id })
        require(favorites.all { it.valid() && it.trip == null && it.product == null })
        require(photos.size <= 64 && (Part.Media in parts || photos.isEmpty() && chat?.images.isNullOrEmpty()))
        require(photos.keys == favorites.filter { it.photo != null }.map { it.id }.toSet())
        for (row in favorites) row.photo?.let { require(favoritePhotoId(photos.getValue(row.id)) == it) }
        require(games.size <= 12 && games.distinct() == games && games.all {
            Part.Games in parts && it.moves.isNotEmpty() && it.valid()
        })
        desk?.let { require(Part.Desk in parts && it.valid && it.id.matches(safeId)) }
        chat?.let { require(Part.Chat in parts && it.valid()) }
        ledger?.let { require(Part.Ledger in parts && it.size <= remaining); it.validate(); remaining -= it.size }
        home?.let { value ->
            require(Part.Home in parts && value.order.distinct() == value.order &&
                LifeShortcut.entries.map { it.name }.containsAll(value.order))
        }
        require(hours == null || Part.Reminders in parts)
        checkRows(Part.Memory, memories.map { it.id })
        require(memories.size <= 500 && memories.count { it.source.isNotEmpty() } <= 100)
        require(memories.all { !it.enabled && it.value.text.isNotBlank() && it.value.text.length <= 200 &&
            it.at in 1..253402300799 && it.value.until in 0..253402300799 &&
            (it.source.isEmpty() || it.source.matches(safeId) && it.value.kind != MemoryKind.Health) })
        for (data in photos.values + chat?.images.orEmpty().values) validatePhoto(data)
        return this
    }

    /** 先在内存完成认证加密，文件提供方只接触密文。 */
    fun seal(password: CharArray): ByteArray {
        checked(Membership(uid, Couple(couple, status = "active")))
        val text = Json.encodeToString(this)
        checkStructure(text)
        val raw = text.encodeToByteArray()
        return try { encryptBackup(raw, password) } finally { raw.fill(0) }
    }
}

private val safeId = Regex("[a-zA-Z0-9_-]{1,128}")

/** 先读边界再完整解码单张 JPEG，不保留位图。 */
private fun validatePhoto(data: String): Unit {
    require(data.length in 1..1_200_000)
    val raw = Base64.getDecoder().decode(data)
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(raw, 0, raw.size, options)
    require(options.outMimeType == "image/jpeg" && options.outWidth in 1..1024 && options.outHeight in 1..1024)
    requireNotNull(BitmapFactory.decodeByteArray(raw, 0, raw.size)).recycle()
}

/** 正在发布、已结算、被指派、源自聊天的任务都不进入私人草稿。 */
private fun TodoItem.privateDraft(uid: String): Boolean = owner == uid && revision == 0L && requestedBy.isEmpty() &&
    assignee.isEmpty() && order.isEmpty() && transactions.isEmpty() && task.valid()

internal fun TodoStore.exportTasks(uid: String, linked: Set<String>): List<TodoItem> =
    drafts.filter { it.privateDraft(uid) && it.id !in publishing && it.id !in linked }

/** 从不信任文件声明的长度或类型。 */
internal fun openBackup(input: InputStream, password: CharArray, who: Membership, guard: () -> Unit = {}): BackupFile {
    val raw = decryptBackup(input, password, guard)
    return try {
        guard()
        decodeBackup(raw.decodeToString(throwOnInvalidSequence = true), who)
    } finally { raw.fill(0) }
}

/** 反序列化前限制小对象密度、嵌套深度，拒绝非当前编码器输出的重复键和额外字段。 */
private fun checkStructure(text: String): Unit {
    var quoted = false
    var escaped = false
    var depth = 0
    var entries = 0
    for (c in text) {
        if (escaped) escaped = false
        else if (quoted && c == '\\') escaped = true
        else if (c == '"') quoted = !quoted
        else if (!quoted) {
            if (c == '{' || c == '[') require(++depth <= 12)
            if (c == '}' || c == ']') require(--depth >= 0)
            if (c == ',' || c == '{' || c == '[') require(++entries <= 150000)
        }
    }
}

/** 重复键或不同的字段编码会破坏唯一解释，整份拒绝。 */
internal fun decodeBackup(text: String, who: Membership): BackupFile {
    checkStructure(text)
    val file = Json.decodeFromString<BackupFile>(text).checked(who)
    require(Json.encodeToString(file) == text)
    return file
}

/** 预留密文、数据库页和 WAL 空间，提交前按合并后的实际行大小再检查。 */
internal fun checkSpace(free: Long, bytes: Int): Unit {
    if (free < 8_000_000L + 4L * bytes) throw InsufficientSpace()
}

internal class InsufficientSpace : Exception()

/** 仅按当前可用空间保守预检。用户尚未确认时不为预览申请分配或清理其他应用缓存。 */
@SuppressLint("UsableSpace")
internal fun Context.checkBackupSpace(bytes: Int): Unit = checkSpace(filesDir.usableSpace, bytes)
