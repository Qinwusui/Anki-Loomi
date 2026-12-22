package com.anki.loomi.finance

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent as SystemIntent
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.anki.loomi.designsystem.*
import java.time.ZoneId

/** 摘要不泄露金额、商户或时间。即使未授权，也能核对旧草稿与选择文件。 */
@Composable
internal fun PaymentCard(state: BillState, send: (ImportAction) -> Unit): Unit {
    val count = state.inbox.pending.size
    Heading("通知记账 · 仅本机")
    Text("待核对 $count 笔", Modifier.testTag("payments.count"))
    state.inbox.held?.let { held ->
        Muted("上次共享购物结果未明。核对仅查询原操作，未成交才解除占用，不会重新记账。")
        FluentListRow("核对共享购物 · ¥${money(held.request.checkout.total)}", tag = "payments.recover", enabled = !state.busy, showChevron = true) {
            send(ImportAction.Recover(held))
        }
    }
    if (count >= MAX_PENDING_PAYMENTS) Muted("已满，核对或跳过后才能继续接收。")
    if (count > 0) FluentListRow("核对通知", tag = "payments.review", enabled = !state.busy, showChevron = true) {
        send(ImportAction.ReviewNotices)
    }
    FluentListRow("通知设置", tag = "payments.settings", enabled = !state.busy, showChevron = true,
        trailing = if (!state.active) null else {
            {
                FluentMoreMenu(listOf(FluentMenuItem("暂停", "payments.pause") { send(ImportAction.Pause) }),
                    tag = "payments.menu", label = "通知记账操作", enabled = !state.busy)
            }
        },
        onClick = { send(ImportAction.Settings) },
    )
}

/** 系统设置返回时重新读取实际权限，不依赖 Settings 的 resultCode。 */
@Composable
internal fun PaymentSettings(state: BillState, send: (ImportAction) -> Unit): Unit {
    val context = LocalContext.current
    var granted by remember { mutableStateOf(context.paymentGranted()) }
    var failed by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        granted = context.paymentGranted()
    }
    LaunchedEffect(granted, state.active, state.busy) {
        if (!granted && state.active && !state.busy) send(ImportAction.Pause)
    }
    var rules by remember(state.inbox.rules) { mutableStateOf(state.inbox.rules) }
    var editing by remember { mutableStateOf<PaymentSource?>(null) }
    var pickerFailed by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val pkg = result.data?.component?.packageName
        if (result.resultCode == Activity.RESULT_OK && !pkg.isNullOrEmpty()) rules = rules.copy(customPackage = pkg)
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Heading(if (state.active && granted) "通知记账已开启" else "通知记账已暂停")
        Muted("Android 通知访问可读取所有应用的通知。恋屿只解析你勾选的来源，不读取短信或联系人。原文不保存、不上传，草稿仅本人在本机可见。")
        Muted("不授权或通知内容不足时，仍可返回选择账单文件。")
        Muted("通知服务断开或应用进程重启后，请回来重新保存开启。")
        Actions {
            FluentListRow(if (granted) "去系统撤权" else "授权通知访问", tag = "payments.access", enabled = !state.busy) {
                failed = false
                try {
                    launcher.launch(SystemIntent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                } catch (_: ActivityNotFoundException) {
                    failed = true
                } catch (_: SecurityException) {
                    failed = true
                }
            }
        }
        if (failed) Text("请在系统设置中搜索「通知使用权」，找到「恋屿 · 通知记账」。")
        Muted("勾选来源后点保存才生效。银行需要单独填写规则。")
        for (source in PaymentSource.entries) {
            val checked = source in rules.enabled
            FluentListRow(source.label, tag = "payments.row.${source.name}", trailing = {
                FluentChip("启用", checked, onClick = {
                    rules = if (checked) rules.copy(enabled = rules.enabled - source, templates = rules.templates - source,
                        customPackage = if (source == PaymentSource.Custom) "" else rules.customPackage)
                    else rules.copy(enabled = rules.enabled + source)
                    editing = if (!checked && source.bank) source else null
                }, tag = "payments.source.${source.name}", enabled = !state.busy)
                if (checked) FluentMoreMenu(listOf(FluentMenuItem(
                    if (editing == source) "收起" else "规则与试算", "payments.edit.${source.name}",
                ) { editing = if (editing == source) null else source }),
                    tag = "payments.source.menu.${source.name}", label = "${source.label}操作")
            })
            if (source == editing) key(source) {
                if (source == PaymentSource.Custom) {
                    Muted("请本人核对已安装银行应用的完整包名。恋屿无法认证银行身份，请勿选择短信或聊天应用。仅匹配「交易提醒」「交易通知」「动账提醒」「动账通知」。")
                    FluentListRow("从系统选择银行应用", tag = "payments.chooseBank", showChevron = true) {
                        try {
                            val apps = SystemIntent(SystemIntent.ACTION_MAIN).addCategory(SystemIntent.CATEGORY_LAUNCHER)
                            picker.launch(SystemIntent(SystemIntent.ACTION_PICK_ACTIVITY).putExtra(SystemIntent.EXTRA_INTENT, apps))
                        } catch (_: ActivityNotFoundException) {
                            pickerFailed = true
                        } catch (_: SecurityException) {
                            pickerFailed = true
                        }
                    }
                    if (pickerFailed) Muted("系统不支持选择应用，请输入银行应用完整包名。")
                    FluentInput("已安装银行应用的完整包名", rules.customPackage, Modifier.testTag("payments.package")) {
                        if (it.length <= 200) rules = rules.copy(customPackage = it.trim())
                    }
                }
                PaymentEditor(source, rules) { value ->
                    rules = rules.copy(templates = if (value.isEmpty()) rules.templates - source
                        else rules.templates + (source to value))
                }
            }
        }
        val bankAllowed = remember(rules, granted) { context.bankAllowed(rules) }
        if (!bankAllowed) Muted("请核对自选银行包名。短信应用、已知聊天应用或无法完成安全检查时不能开启。")
        else if (!rules.valid) Muted("请勾选来源，检查每个已选银行及自定义规则。")
        if (!granted) Muted("尚未授权。系统授权后仍需本人保存开启。")
        FluentButton("保存并开启", ButtonStyle.Primary,
            Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("payments.start"),
            enabled = granted && rules.valid && bankAllowed && !state.busy) { send(ImportAction.Start(rules)) }
    }
}

/** 试算输入不进入可恢复状态，使用安全文本框，规则和试算均不送到网络。 */
@Composable
private fun PaymentEditor(source: PaymentSource, rules: PaymentRules, change: (String) -> Unit) {
    val template = rules.templates[source].orEmpty()
    var sample by remember { mutableStateOf("") }
    var result by remember(template) { mutableStateOf("") }
    Muted("仅匹配 ${source.pkg.ifEmpty { rules.customPackage }} 的完整支付正文。必填 {方向}{金额}，可加 {商户}、{时间}（年-月-日 时:分:秒）。未给时间按通知时间。")
    Muted("规则最多 96 字，受限正则 \\d{4} 跳过四位尾号，\\s 匹配一个空格。不可填写真实卡号。")
    if (!source.bank) Muted("留空使用内置模板，如「支付成功12.30元，商户：示例餐厅」。")
    FluentInput("模板", template, Modifier.testTag("payments.template"), lines = 3) {
        if (it.length <= TEMPLATE_LIMIT) change(it)
    }
    Actions {
        FluentChip("填入示例规则", false, onClick = { change("{方向}{金额}元，商户：{商户}") }, tag = "payments.example")
        FluentChip("清空规则", false, onClick = { change("") }, tag = "payments.clear")
    }
    FluentInput("仅输入虚构示例，最多 512 字", sample, Modifier.testTag("payments.sample"), secret = true) {
        sample = it
        if (it.isNotEmpty()) result = ""
    }
    FluentButton("脱敏试算", ButtonStyle.Ghost, Modifier.testTag("payments.trial"), enabled = sample.isNotEmpty()) {
        result = rules.trial(source, sample, ZoneId.systemDefault()) ?: "未匹配，请检查格式、长度和敏感字段。"
        sample = ""
    }
    if (result.isNotEmpty()) Text(result, Modifier.testTag("payments.result"))
}

@Preview @Composable
private fun PaymentCardPreview() {
    FluentGlassTheme { Column { PaymentCard(BillState()) {} } }
}

@Preview @Composable
private fun PaymentSettingsPreview() {
    FluentGlassTheme { PaymentSettings(BillState()) {} }
}
