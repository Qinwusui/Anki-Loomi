package com.anki.loomi

import android.content.Context
import com.anki.loomi.anniversary.LifePreferences
import com.anki.loomi.chat.ChatDraftBackup
import com.anki.loomi.chat.editorBackup
import com.anki.loomi.chat.hasChatDraft
import com.anki.loomi.database.ArchiveDao
import com.anki.loomi.database.Snapshot
import com.anki.loomi.database.TimelineDao
import com.anki.loomi.finance.LedgerBackup
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** 与当前预览不同的输入必须重新展示。 */
internal class StaleBackup : Exception()

/** 单行超限不能拆成半份恢复，提示保留其余模块。 */
internal class BackupSectionFull(section: String) : Exception() {
    val hint: String = when (section.substringBefore('/')) {
        "calendar" -> Part.Calendar
        "todos" -> Part.Tasks
        "habits" -> Part.Habits
        "chores" -> Part.Chores
        "travel" -> Part.Travel
        "favorites" -> Part.Favorites
        "favorite-photo" -> Part.Media
        "line-records" -> Part.Games
        "desk" -> Part.Desk
        "chat.restored" -> Part.Chat
        "budgets", "bill-import" -> Part.Ledger
        "life-home" -> Part.Home
        "chat.markers" -> Part.Reminders
        "assistant-memories" -> Part.Memory
        else -> error("未支持的备份分区")
    }.label + "合并后超过 1.5 MB，请取消选择该模块后重新预览"
}

/** 只有已确认的、复核后一致的写入集合才能进入 Room。 */
internal class BackupPreview(
    val file: BackupFile, val selected: Set<Part>, val marks: List<RemoteMark>,
    val rows: List<Snapshot>, val summary: List<String>, val changes: Int,
    private val priorHome: LifePreferences?, private val priorHours: ReminderHours,
) {
    fun matches(other: BackupPreview): Boolean = marks == other.marks && summary == other.summary &&
        rows == other.rows && changes == other.changes && priorHome == other.priorHome && priorHours == other.priorHours
}

/** 只对选中的类型读取已知分区。下层不存在按外部名称回放分区的接口。 */
internal class BackupRepository(
    private val context: Context, private val sync: Sync, private val api: Api,
    private val who: Membership, private val sid: String, private val guard: () -> Unit,
) {
    private val key = who.key

    /** 选择器返回及长时间加密后重新核对登录。 */
    suspend fun verify(): Unit {
        guard()
        api.verifyBackupOwner(who, sid)
        guard()
        require(sync.member.value.key == key && sync.member.value.writable)
    }

    /** 派生密钥期间可能已撤回、过期或在另一入口删除。写出前不允许保存旧原文。 */
    suspend fun verifyExport(file: BackupFile): Unit {
        verify()
        if (file.memories.isEmpty()) return
        val online = api.backupRemote(who, sid, setOf(Part.Memory), file.memories, guard)
        sync.backupTransaction(who, sid, guard) { dao, timeline ->
            val current = local(setOf(Part.Memory), dao, timeline)
            val rows = current.memories.rows.associateBy { it.id }
            if (!file.memories.all { row ->
                row == rows[row.id]?.copy(enabled = false) && row.value.validAt(now()) &&
                    (row.source.isEmpty() || row.source in online.verified && row.source !in current.recalled)
            }) throw StaleBackup()
        }
    }

    /** 网络请求不占用数据库锁。先取得候选来源，事务内再次核对撤回及当前记录。 */
    suspend fun capture(parts: Set<Part>): BackupFile {
        verify()
        val sources = if (Part.Memory in parts) sync.memories(who, sid, null).rows else emptyList()
        val online = api.backupRemote(who, sid, parts, sources, guard)
        val file = sync.backupTransaction(who, sid, guard) { dao, timeline ->
            val old = local(parts, dao, timeline)
            val images = mutableMapOf<String, String>()
            var size = 0
            val favorites = old.favorites.map { row ->
                val photo = if (Part.Media !in parts) null else row.photo?.also {
                    val data = requireNotNull(dao.read(key, "favorite-photo/${row.id}"))
                    size += data.length
                    require(size <= 6_000_000 && images.size < 64)
                    images[row.id] = data
                }
                row.copy(photo = photo, trip = null, product = null)
            }
            fun allowed(part: Part, id: String): Boolean = id !in old.excluded &&
                online.marks.none { it.part == part && it.id == id }
            val tasks = old.todos.exportTasks(who.uid, old.excluded).filter { allowed(Part.Tasks, it.id) }
            val plans = old.plans.map { it.item }.filter { it.revision == 0L && it.owner == who.uid &&
                it.status == PlanStatus.Private && allowed(Part.Calendar, it.id) }
            val memory = old.memories.rows.filter { row -> row.value.validAt(now()) &&
                (row.source.isEmpty() || row.source in online.verified && row.source !in old.recalled && row in sources)
            }.map { it.copy(enabled = false) }
            val hours = if (Part.Reminders in parts) ReminderHours(old.markers?.settings, old.desk?.settings?.hours) else null
            val chat = if (Part.Chat in parts) {
                dao.editorBackup(context, who, Part.Media in parts) ?: old.restored
            } else null
            val ledger = if (Part.Ledger in parts && Part.Ledger !in online.unavailable)
                LedgerBackup.capture(who, online.accounts, old.budgets, old.bills, old.excluded) else null
            BackupFile(who.uid, who.pair.id, parts, plans = plans, tasks = tasks,
                habits = old.habits.filter { it.privateFor(who.uid) && allowed(Part.Habits, it.id) },
                chores = old.chores.filter { it.privateFor(who.uid) && allowed(Part.Chores, it.id) },
                travel = old.travel.map { it.copy(links = emptySet(), ride = null) },
                favorites = favorites, photos = images, games = old.games,
                desk = old.desk?.draft?.takeIf { Part.Desk in parts && it.valid },
                chat = if (Part.Media in parts) chat else chat?.withoutImages(), ledger = ledger,
                home = old.home, hours = hours, memories = memory, remote = online.marks,
                omitted = online.unavailable + if (memory.size < old.memories.rows.size) setOf(Part.Memory) else emptySet())
        }
        guard()
        return file.checked(who)
    }

    /** 预览不写数据库，也不注册任何后台工作。 */
    suspend fun preview(file: BackupFile, selected: Set<Part>): BackupPreview = plan(file, selected, null)

    /** 应用前从服务器及本机重新构建，不信任 UI 带回的更新内容。 */
    suspend fun apply(preview: BackupPreview): Unit {
        plan(preview.file, preview.selected, preview)
    }

    private suspend fun plan(file: BackupFile, selected: Set<Part>, confirmed: BackupPreview?): BackupPreview {
        guard()
        file.checked(who)
        require(selected.isNotEmpty() && file.parts.containsAll(selected))
        verify()
        val online = api.backupRemote(who, sid, selected, file.memories, guard, file)
        return sync.backupTransaction(who, sid, guard) { dao, timeline ->
            val before = local(selected, dao, timeline)
            val next = restorePlan(who, file, selected, online, before)
            val size = next.rows.sumOf { row ->
                require(row.owner == key)
                row.payload.encodeToByteArray().size.also { if (it > 1_500_000) throw BackupSectionFull(row.section) }
            }
            context.checkBackupSpace(size)
            if (confirmed != null) {
                if (!confirmed.matches(next)) throw StaleBackup()
                for (row in next.rows) {
                    currentCoroutineContext().ensureActive()
                    guard()
                    dao.put(row)
                }
            }
            next
        }
    }

    private suspend fun local(parts: Set<Part>, dao: ArchiveDao, timeline: TimelineDao): LocalBackup {
        suspend fun read(part: Part, name: String): String? = if (part in parts) dao.read(key, name) else null
        val desk = if (Part.Desk in parts || Part.Reminders in parts) dao.read(key, "desk") else null
        val linked = if (parts.any { it in setOf(Part.Calendar, Part.Tasks, Part.Ledger) })
            timeline.linkedTargets(key, dao) else emptySet()
        return LocalBackup(
            excluded = linked,
            plans = read(Part.Calendar, "calendar")?.let { codec.decodeFromString(it) } ?: emptyList(),
            todos = read(Part.Tasks, "todos")?.let { codec.decodeFromString(it) } ?: TodoStore(),
            habits = read(Part.Habits, "habits")?.let { codec.decodeFromString(it) } ?: emptyList(),
            chores = read(Part.Chores, "chores")?.let { codec.decodeFromString(it) } ?: emptyList(),
            travel = read(Part.Travel, "travel")?.let { codec.decodeFromString(it) } ?: emptyList(),
            favorites = read(Part.Favorites, "favorites")?.let { codec.decodeFromString(it) } ?: emptyList(),
            games = read(Part.Games, "line-records")?.let { codec.decodeFromString(it) } ?: emptyList(),
            desk = desk?.let { codec.decodeFromString<DeskLocal>(it) },
            markers = read(Part.Reminders, "chat.markers")?.let { codec.decodeFromString<ChatMarkers>(it) },
            home = read(Part.Home, "life-home")?.let { codec.decodeFromString<LifePreferences>(it) },
            memories = read(Part.Memory, "assistant-memories")?.let { codec.decodeFromString(it) } ?: MemoryBook(),
            recalled = if (Part.Memory in parts) timeline.recalledIDs(key).toSet() else emptySet(),
            budgets = read(Part.Ledger, "budgets"),
            bills = if (Part.Ledger in parts) dao.billImports(key) else emptyList(),
            hasDraft = Part.Chat in parts && (dao.read(key, "chat.editor") != null || hasChatDraft(context, who)),
            restored = read(Part.Chat, "chat.restored")?.let { codec.decodeFromString<ChatDraftBackup>(it) },
        )
    }
}

/** 本机读模型保留当前权限与收件状态，写入时仅变动选中字段。 */
internal class LocalBackup(
    val excluded: Set<String>, val plans: List<PersonalPlan>, val todos: TodoStore, val habits: List<Habit>,
    val chores: List<Chore>, val travel: List<TravelStop>, val favorites: List<Favorite>, val games: List<LineRecord>,
    val desk: DeskLocal?, val markers: ChatMarkers?, val home: LifePreferences?, val memories: MemoryBook,
    val recalled: Set<String>, val budgets: String?, val bills: List<String>, val hasDraft: Boolean,
    val restored: ChatDraftBackup?,
)

/** 未选媒体时连同有效占位符一起移除，不留无法发送的孤立图片。 */
internal fun ChatDraftBackup.withoutImages(): ChatDraftBackup? =
    ChatDraftBackup(images.keys.fold(text) { value, token -> value.replace(token, "") }).takeIf { it.valid() }
