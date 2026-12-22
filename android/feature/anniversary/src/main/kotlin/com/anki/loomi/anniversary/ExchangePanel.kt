package com.anki.loomi.anniversary

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.imePadding
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*
import com.anki.loomi.sync.Exchange

/** 用户选定目标后再录入口令，防止系统选取文档时将密码跨后台留存。 */
@Composable
internal fun ExchangePanel(s: TodoState, calendar: CalendarState, close: () -> Unit, send: (TodoIntent) -> Unit): Unit {
    val member = LocalMember.current
    var output by remember(s.saved) { mutableStateOf<Uri?>(null) }
    var input by remember(s.saved) { mutableStateOf<Uri?>(null) }
    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) {
        output = it
        input = null
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        input = it
        output = null
    }
    val ready = member.writable && s.ready && calendar.ready && !s.busy && !calendar.busy
    val uri = input ?: output
    val file = s.preview
    val exporting = output != null
    val selecting = uri == null && file == null
    val reset = {
        input = null
        output = null
        send(TodoIntent.Dismiss)
    }
    FluentSheet("清单与日程加密交换", close, Modifier.imePadding().testTag("life.exchange"),
        onBack = reset.takeUnless { selecting }, backTag = "exchange.reset", backEnabled = !s.busy,
        headerActions = {
            if (selecting) FluentMoreMenu(listOf(FluentMenuItem("新建加密文件", "exchange.create", enabled = ready) {
                create.launch("loomi.life")
            }), tag = "exchange.menu")
        }) {
        Muted("仅交换所选待办、购物商品（含数量、单位、预估价）、子任务、完成情况、日程、时间和重复规则。口令请另传，丢失无法恢复。")
        Muted("每份上限 200 项、1.5 MB。副本仅本机，不含指派、提醒、授权、共享或系统日历链接。")
        if (s.problem.isNotEmpty()) Muted(s.problem)
        if (uri == null && file == null) {
            FluentButton("选择加密文件", ButtonStyle.Primary, Modifier.testTag("exchange.open"), enabled = ready) {
                open.launch(arrayOf("*/*"))
            }
            return@FluentSheet
        }
        if (!s.ready) return@FluentSheet
        val available = remember(s.rows, calendar.all, member.uid) {
            Exchange(s.rows.filter { it.owner == member.uid }.map { it.task }.distinct(),
                calendar.all.filter { it.item.owner == member.uid }.map { it.item.plan }.distinct())
        }
        var selected by remember(file, uri) { mutableStateOf(Exchange(emptyList(), emptyList())) }
        val content = file ?: available
        val existing = if (exporting) emptyList() else s.rows.map { it.task }
        val existingPlans = if (exporting) emptyList() else calendar.all.map { it.item.plan }
        if (file != null || exporting) {
            Heading(if (exporting) "选择本人创建的内容" else "预览 · 逐项选择要保留的副本")
            if (content.tasks.isEmpty() && content.plans.isEmpty()) Muted("暂无可导出的本人记录")
            content.tasks.forEachIndexed { i, task ->
                TodoSummary(task, Modifier.testTag("exchange.task.$i.rule"))
                val duplicate = task in existing
                val chosen = task in selected.tasks
                val sameName = existing.filter { it.title == task.title && it != task }
                if (!duplicate && sameName.isNotEmpty()) {
                    Muted("已有同名待办，将保留两份。现有版本")
                    sameName.forEach { TodoSummary(it) }
                }
                FluentListRow(task.title, subtitle = pickLabel(duplicate, chosen), tag = "exchange.task.$i", enabled = ready && !duplicate) {
                    selected = selected.copy(tasks = if (chosen) selected.tasks - task else selected.tasks + task)
                }
            }
            content.plans.forEachIndexed { i, plan ->
                PlanPreview(plan)
                val duplicate = plan in existingPlans
                val chosen = plan in selected.plans
                val sameName = existingPlans.filter { it.title == plan.title && it != plan }
                if (!duplicate && sameName.isNotEmpty()) {
                    Muted("已有同名日程，将保留两份。现有版本")
                    sameName.forEach { PlanPreview(it) }
                }
                FluentListRow(plan.title, subtitle = pickLabel(duplicate, chosen), tag = "exchange.plan.$i", enabled = ready && !duplicate) {
                    selected = selected.copy(plans = if (chosen) selected.plans - plan else selected.plans + plan)
                }
            }
        }
        val chosen = Exchange(selected.tasks.filter { it in content.tasks && it !in existing },
            selected.plans.filter { it in content.plans && it !in existingPlans })
        val count = chosen.tasks.size + chosen.plans.size
        if (file != null) {
            FluentButton("确认创建 $count 份本机副本", ButtonStyle.Primary, Modifier.testTag("exchange.import"), enabled = ready && count in 1..200) {
                send(TodoIntent.Import(chosen))
            }
        } else if (uri != null) {
            var password by remember(uri) { mutableStateOf("") }
            FluentInput("口令 · 10 至 128 个字符", password, Modifier.testTag("exchange.password"), secret = true) { password = it }
            FluentButton(if (exporting) "加密导出 $count 项" else "解密并预览", ButtonStyle.Primary, Modifier.testTag("exchange.unlock"),
                enabled = ready && password.isNotBlank() && password.length in 10..128 && (!exporting || count in 1..200)) {
                send(TodoIntent.File(uri, password.toCharArray(), if (exporting) chosen else null))
                password = ""
            }
        }
    }
}

private fun pickLabel(duplicate: Boolean, chosen: Boolean): String = when {
    duplicate -> "已有相同内容 · 跳过"
    chosen -> "已选 · 取消"
    else -> "选择"
}

/** 预览不关联真实文档提供方。 */
@Composable @Preview
private fun PreviewExchange(): Unit {
    FluentGlassTheme { ExchangePanel(TodoState(), CalendarState(), {}) {} }
}
