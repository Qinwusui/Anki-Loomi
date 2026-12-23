package com.anki.loomi.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.LoomiLogger
import com.anki.loomi.model.Membership
import com.anki.loomi.sync.*
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeParseException
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

/** 页面退出即取消扫描，切换账号或配对丢弃上次预览。 */
@Composable
internal fun CacheSheet(member: Membership, sid: String, close: () -> Unit): Unit = key(member.key, sid) {
    val cache = koinInject<Sync>().cache
    val scope = rememberCoroutineScope()
    var plan by remember { mutableStateOf<CachePlan?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    fun refresh(action: suspend () -> String) {
        if (busy) return
        busy = true
        scope.launch(LoomiLogger.handler) {
            try {
                message = action()
                plan = cache.preview(member, sid)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                message = "操作未完成，请检查登录与存储后刷新"
            } finally { busy = false }
        }
    }
    LaunchedEffect(Unit) { refresh { "" } }
    val current = plan
    if (current == null) {
        FluentSheet("缓存管理", close, headerActions = {
            if (!busy) FluentMoreMenu(listOf(FluentMenuItem("重试", "cache.retry") { refresh { "" } }), tag = "cache.menu")
        }) {
            Muted(if (busy) "正在检查本机缓存…" else message)
        }
    } else CacheOptions(current.rule, { current.select(it).bytes }, { filter ->
        val selection = current.select(filter)
        refresh { cache.clear(member, sid, selection).summary() }
    }, { rule ->
        refresh {
            cache.configure(member, sid, rule)
            if (rule.mode == CacheMode.Off) "已关闭自动清理"
            else "已保存，" + cache.automatic(member, sid).summary()
        }
    }, close, busy, message) { refresh { "" } }
}

private fun CacheResult.summary(): String = "已释放 ${space(bytes)}" +
    if (skipped == 0) "" else "，跳过 $skipped 个变动或暂不可清理的文件"

/** 采用二进制容量单位，输入和展示保持一致。 */
private fun space(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1_048_576 -> String.format(Locale.ROOT, "%.1f KiB", bytes / 1024.0)
    else -> String.format(Locale.ROOT, "%.1f MiB", bytes / 1_048_576.0)
}

private val CacheType.label: String get() = when (this) {
    CacheType.Image -> "图片和缩略图"
    CacheType.Video -> "视频"
    CacheType.Voice -> "语音"
    CacheType.Document -> "文件"
    CacheType.Avatar -> "头像"
    CacheType.Plaza -> "广场"
    CacheType.Life -> "生活图片"
    CacheType.Receipt -> "账本凭证"
    CacheType.Reference -> "聊天引用"
}

private val CacheScope.label: String get() = when (this) {
    CacheScope.All -> "全部"
    CacheScope.Chat -> "当前聊天"
    CacheScope.Other -> "聊天以外"
}

private val CacheMode.label: String get() = when (this) {
    CacheMode.Off -> "关闭"
    CacheMode.Month -> "30 天未使用（建议）"
    CacheMode.Limit -> "空间上限"
}

/** 手动筛选与自动策略分别确认；自动清理不继承手动筛选。 */
@Composable
fun CacheOptions(
    rule: CacheRule, estimate: (CacheFilter) -> Long, clear: (CacheFilter) -> Unit,
    save: (CacheRule) -> Unit, close: () -> Unit, busy: Boolean = false, message: String = "",
    refresh: (() -> Unit)? = null,
): Unit {
    var scope by remember { mutableStateOf(CacheScope.All) }
    var type by remember { mutableStateOf<CacheType?>(null) }
    var date by remember { mutableStateOf("") }
    var scopeConfirm by remember { mutableStateOf(false) }
    var auto by remember { mutableStateOf(false) }
    var mode by remember(rule) { mutableStateOf(rule.mode) }
    var capacity by remember(rule) { mutableStateOf((rule.maxBytes / 1_048_576).toString()) }
    val before = remember(date) {
        if (date.isBlank()) Long.MAX_VALUE else if (date.length != 10) null else try {
            LocalDate.parse(date).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        } catch (_: DateTimeParseException) { null }
    }
    val filter = remember(scope, type, before) { CacheFilter(scope, type, before ?: 0L) }
    val size = remember(filter, estimate) { estimate(filter) }
    FluentSheet("缓存管理 · 仅本机", close, Modifier.testTag("cache.sheet"),
        onBack = if (scopeConfirm) ({ scopeConfirm = false }) else null, backTag = "cache.cancel",
        headerActions = {
            if (!scopeConfirm && refresh != null) FluentMoreMenu(
                listOf(FluentMenuItem("刷新", "cache.refresh", enabled = !busy, onClick = refresh)), tag = "cache.menu")
        }) {
        Muted("只清理当前账号和配对可重新下载的副本。保留草稿、待上传、未同步、正在使用、主动保存的文件和离线模型。")
        if (message.isNotBlank()) Muted(message, Modifier.testTag("cache.result"))
        if (busy) Muted("处理中…")
        if (scopeConfirm) {
            Heading("确认清理 ${space(size)}？")
            Muted("${scope.label} · ${type?.label ?: "所有类型"} · ${if (date.isBlank()) "不限日期" else "$date 前使用"}。再次打开可能需要联网。")
            FluentButton("确认清理", ButtonStyle.Danger, Modifier.testTag("cache.confirm"), enabled = !busy) {
                scopeConfirm = false
                clear(filter)
            }
        } else {
            Heading("会话 · ${scope.label}")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (item in CacheScope.entries) FluentChip(item.label, scope == item, { scope = item },
                    enabled = !busy, tag = "cache.$item")
            }
            Heading("类型 · ${type?.label ?: "全部"}")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                FluentChip("全部", type == null, { type = null }, enabled = !busy, tag = "cache.type.all")
                for (item in CacheType.entries) FluentChip(item.label, type == item, { type = item },
                    enabled = !busy, tag = "cache.type.$item")
            }
            FluentInput("上次使用早于（留空不限）", date, Modifier.testTag("cache.date")) {
                date = it
            }
            Muted(if (before == null) "日期无效，请按年-月-日填写" else "例如 2026-10-01，按本地日期计算")
            Muted("预计释放 ${space(size)}", Modifier.testTag("cache.estimate"))
            FluentButton("清理所选缓存", ButtonStyle.Primary, Modifier.fillMaxWidth().testTag("cache.clear"),
                enabled = !busy && size > 0 && before != null) { scopeConfirm = true }
            FluentListRow("自动清理", subtitle = rule.mode.label, showChevron = true, tag = "cache.auto",
                enabled = !busy) { auto = !auto }
            if (auto) {
                Muted("保存时、登录配对后及应用运行期间每天检查全部可清理缓存，优先清理最久未使用的文件。")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (item in CacheMode.entries) FluentChip(item.label, mode == item, { mode = item },
                        enabled = !busy, tag = "cache.$item")
                }
                val amount = capacity.toIntOrNull()?.takeIf { it > 0 }
                if (mode == CacheMode.Limit) {
                    FluentInput("空间上限（MiB）", capacity, Modifier.testTag("cache.capacity")) { capacity = it }
                    if (amount == null) Muted("请输入有效正整数")
                }
                FluentButton("保存 · ${mode.label}", ButtonStyle.Tonal, Modifier.testTag("cache.save"),
                    enabled = !busy && (mode != CacheMode.Limit || amount != null)) {
                    save(CacheRule(mode, if (mode == CacheMode.Limit) requireNotNull(amount) * 1_048_576L else rule.maxBytes))
                    auto = false
                }
            }
        }
    }
}

@Preview
@Composable
private fun CachePreview(): Unit {
    FluentGlassTheme { CacheOptions(CacheRule(), { 124_000L }, {}, {}, {}) }
}
