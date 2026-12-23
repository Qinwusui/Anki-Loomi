package com.anki.loomi.anniversary

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.*
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*
import com.anki.loomi.sync.*

/** 在生活页待处理中对照两份内容。只展示在线期间再次授权的共享待办。 */
@Composable
internal fun EditReview(row: LifeEdit, calendar: CalendarState, tasks: TodoState, enabled: Boolean,
    send: (LifeAction) -> Unit): Unit {
    val kind = if (row.body is EventEdit) "个人日程" else "共享待办"
    val status = when (row.state) {
        EditState.Queued -> "待同步 · 联网后自动核对"
        EditState.Failed -> "同步失败 · 请联网核对"
        EditState.Conflict -> "版本冲突 · 已保留修改"
        EditState.Removed -> "已删除 · 不会重新发布"
        EditState.Expired -> "已过期 · 需要本人确认"
    }
    FluentListRow(kind, subtitle = status, tag = "edit.row.${row.token}")
    when (val edit = row.body) {
        is EventEdit -> {
            if (row.state == EditState.Conflict && calendar.online) {
                calendar.all.find { it.item.id == edit.id }?.let { Muted("当前版本"); PlanPreview(it.item.plan) }
            }
            Muted("我的修改")
            PlanPreview(edit.plan)
            if (row.state != EditState.Queued) FluentButton("另存为本机副本并结束同步", ButtonStyle.Ghost, Modifier.testTag("edit.copy.${row.token}"), enabled = enabled) {
                send(LifeAction.Resolve(row, EditChoice.Copy))
            }
        }
        is TaskEdit -> {
            val current = if (tasks.online) tasks.rows.singleOrNull { it.id == edit.id && it.revision > 0 } else null
            val mine = remember(current, edit) { current?.let(edit::apply) }
            if (current != null && row.state != EditState.Removed) {
                Muted("当前版本")
                TodoSummary(current.task)
            }
            if (enabled && row.state == EditState.Conflict && current != null && current.ordinary() &&
                current.revision > edit.revision) {
                ReviewTaskChange(row, edit, current, tasks, send)
            }
            if (mine != null) {
                Muted("我的修改 · 同步后双方可见")
                TodoSummary(mine)
            } else {
                Muted("共享原文仅在联网核对后显示。")
                edit.title?.let { Muted("标题输入 · ${it.additions()}") }
                edit.steps?.let { Muted("子任务输入 · ${it.additions()}") }
                if (edit.check != null) Muted("修改子任务完成状态，版本变化后请重新选择")
                if (edit.complete) Muted("修改完成状态或推进重复事项")
                if (edit.date != null || edit.time != null || edit.zone != null || edit.repeat != null)
                    Muted("修改截止或重复 · " + listOfNotNull(edit.date, edit.time, edit.zone, edit.repeat?.label).joinToString(" "))
            }
        }
    }
    if (row.state == EditState.Failed || row.state == EditState.Expired) {
        val label = if (row.state == EditState.Expired) "确认仍要同步" else "核对并重试"
        FluentButton(label, ButtonStyle.Primary, Modifier.testTag("edit.retry.${row.token}"), enabled = enabled) { send(LifeAction.Resolve(row, EditChoice.Retry)) }
    }
    var discard by remember(row.token, row.state) { mutableStateOf(false) }
    FluentButton(if (discard) "确认放弃本机修改" else "保留线上结果，放弃修改", if (discard) ButtonStyle.Danger else ButtonStyle.Ghost, Modifier.testTag("edit.discard.${row.token}"), enabled = enabled) {
        if (discard) send(LifeAction.Resolve(row, EditChoice.Discard)) else discard = true
    }
}

/** 过期日程确认预览。 */
@Preview @Composable
private fun ReviewPreview(): Unit {
    val plan = Plan("晚餐", "2026-12-12", "18:00", "19:00", "UTC")
    val item = CalendarItem("id", "me", 1, PlanStatus.Private, plan)
    val edit = LifeEdit(EventEdit(item, plan.copy(title = "见面")), 0, state = EditState.Expired)
    FluentGlassTheme { Column { EditReview(edit, CalendarState(), TodoState(), true) {} } }
}
