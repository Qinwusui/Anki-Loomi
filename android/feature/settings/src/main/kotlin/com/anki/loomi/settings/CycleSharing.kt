package com.anki.loomi.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.anki.loomi.designsystem.Action
import com.anki.loomi.designsystem.ButtonStyle
import com.anki.loomi.designsystem.FluentButton
import com.anki.loomi.designsystem.FluentSheet
import com.anki.loomi.designsystem.LocalMember
import com.anki.loomi.designsystem.Muted
import com.anki.loomi.model.CycleBook
import com.anki.loomi.model.CycleHistory
import com.anki.loomi.model.CycleScope
import com.anki.loomi.model.defaultCycleScope
import com.anki.loomi.model.needsNoteConfirmation
import com.anki.loomi.model.visibleFrom
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset

/** [book] 是已生效的授权快照。状态不明确时仍保留直接撤回入口。 */
@Composable
internal fun CycleSharing(book: CycleBook, state: MyState, enabled: Boolean, send: (MyIntent) -> Unit): Unit {
    val member = LocalMember.current
    if (!member.writable) {
        Muted("记录仅自己可见，配对生效后可以选择与伴侣共享的内容。")
        return
    }
    val scope = book.scope
    val unknown = state.sharingUnknown || book.sharing != (scope != null)
    // 身份、日期或快照变化后丢弃整份草稿，包括尚未提交的备注确认。
    var open by remember(member.key, book, state.today, unknown) { mutableStateOf(false) }
    when {
        unknown -> Muted("共享状态待核实，${member.partnerName} 可能仍能查看。请联网核对或停止共享。")
        scope != null -> {
            Muted("正在与 ${member.partnerName} 共享 · 仅可查看")
            CycleText(remember(scope) { scope.fields.joinToString("、") { it.label } })
            Muted(remember(scope, state.today) { scope.historySummary(state.today) })
        }
        else -> Muted("仅自己可见。你可以选择让 ${member.partnerName} 查看哪些内容。")
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (unknown) {
            Action("核对共享状态", "cycle.share.check", enabled) { send(MyIntent.Refresh) }
        } else {
            Action(if (book.sharing) "修改共享范围" else "设置共享范围", "cycle.share", enabled) { open = true }
        }
        if (book.sharing || unknown) {
            FluentButton("停止共享", ButtonStyle.Danger, Modifier.testTag("cycle.share.stop"), enabled = enabled) {
                send(MyIntent.Share(false))
            }
        }
    }
    if (open && !unknown) {
        SharingSheet(book, state, enabled, send) { open = false }
    }
}

/** 固定日期不随编辑顺延。跨时区时以授权偏移为准，避免用手机日期误报可见边界。 */
private fun CycleScope.historySummary(today: LocalDate): String = when (history) {
    CycleHistory.Since, CycleHistory.Custom -> "从 $start 起，含当天和今后记录"
    CycleHistory.Last3, CycleHistory.Last6 -> {
        val offset = ZoneOffset.ofTotalSeconds(offsetMinutes * 60)
        val boundary = if (OffsetDateTime.now().offset == offset) "当前从 ${visibleFrom(today)} 起"
        else "按 UTC${offset.id.removeSuffix("Z")}"
        "${history.label} · $boundary，每天更新"
    }
    CycleHistory.All -> "全部历史和今后记录"
}

/** 备注二次确认与预览互斥，二者都不直接修改原有授权。 */
private enum class SharingStep(val title: String) {
    Edit("共享范围"), Preview("伴侣看到的日历"), Notes("确认共享私人备注"),
}

/** 草稿仅存于当前弹层，保存和预览均携带打开时的 [book] 版本。 */
@Composable
private fun SharingSheet(
    book: CycleBook, state: MyState, enabled: Boolean, send: (MyIntent) -> Unit, close: () -> Unit,
): Unit {
    var step by remember { mutableStateOf(SharingStep.Edit) }
    val today = state.today
    var draft by remember { mutableStateOf(book.scope ?: defaultCycleScope(today)) }
    val valid = enabled && draft.fields.isNotEmpty()
    val notes = remember(draft, book.scope, today) { draft.needsNoteConfirmation(book.scope, today) }
    val range = remember(draft, today) { draft.historySummary(today) }
    val partner = LocalMember.current.partnerName

    FluentSheet(step.title, close, Modifier.testTag("cycle.share.sheet"), sheetGesturesEnabled = false) {
        CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
            if (state.busy) Muted("正在保存共享范围…")
            if (state.error.isNotBlank()) CycleText(state.error)
            key(step) {
                when (step) {
                    SharingStep.Edit -> {
                        EditorFields {
                            Muted("仅供 $partner 查看。勾选要共享的内容，点下划线查看解释。")
                            SharingFields(draft, today, enabled) { draft = it }
                        }
                        if (draft.fields.isEmpty()) Muted("请至少选择一项内容")
                        else Muted("已选 ${draft.fields.size} 项 · $range", Modifier.testTag("cycle.share.summary"))
                        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(6.dp)) {
                            FluentButton("取消", ButtonStyle.Ghost, Modifier.testTag("cycle.share.cancel"), onClick = close)
                            FluentButton("预览", ButtonStyle.Tonal, Modifier.testTag("cycle.share.preview"), enabled = valid) {
                                send(MyIntent.Preview(draft, book.revision))
                                step = SharingStep.Preview
                            }
                            val label = if (notes) "下一步" else if (book.sharing) "保存修改" else "确认共享"
                            FluentButton(label, ButtonStyle.Primary, Modifier.weight(1f).testTag("cycle.share.confirm"),
                                enabled = valid) {
                                if (notes) step = SharingStep.Notes
                                else send(MyIntent.Share(true, draft, revision = book.revision))
                            }
                        }
                    }
                    SharingStep.Preview -> {
                        DisposableEffect(Unit) { onDispose { send(MyIntent.ClearPreview) } }
                        EditorFields {
                            Muted("按当前选择预览，尚未保存修改。")
                            val view = state.preview
                            when {
                                state.previewing -> Muted("正在加载预览…")
                                state.previewError.isNotBlank() -> Muted(state.previewError)
                                view?.authorized == true -> PartnerCalendar(view, today, preview = true)
                                else -> Muted("暂无预览，请返回后重试。")
                            }
                        }
                        Action("返回修改", "cycle.share.preview.back") { step = SharingStep.Edit }
                    }
                    SharingStep.Notes -> {
                        EditorFields {
                            Muted("允许 $partner 查看以下内容")
                            CycleText(remember(draft) { draft.fields.joinToString("、") { it.label } })
                            Muted(range)
                            Muted("这个范围内的备注全文和对应日期都会共享，也包括今后新写和修改的备注。")
                            Muted("停止共享后，对方已经看到的内容无法收回。")
                        }
                        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) {
                            Action("返回修改", "cycle.share.notes.back", enabled) { step = SharingStep.Edit }
                            FluentButton("确认共享备注", ButtonStyle.Primary,
                                Modifier.weight(1f).testTag("cycle.share.notes.confirm"), enabled = valid && notes) {
                                send(MyIntent.Share(true, draft, notesConfirmed = true, revision = book.revision))
                            }
                        }
                    }
                }
            }
        }
    }
}
