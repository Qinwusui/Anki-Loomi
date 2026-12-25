package com.anki.loomi.settings

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.toArgb
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*
import org.koin.compose.viewmodel.koinViewModel
import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import kotlin.math.roundToInt

/** 宿主注入渠道对应的版本卡片，设置模块不直接访问更新服务。 */
val LocalUpdateCard = staticCompositionLocalOf<@Composable () -> Unit> { {} }

/** 应用宿主负责跨模块备份，设置页只提供受配对约束的入口。 */
val LocalBackupSheet = staticCompositionLocalOf<@Composable (() -> Unit) -> Unit> { {} }

/** 仅路由层依赖 ViewModel。 */
@Composable
fun SettingsRoute(back: () -> Unit): Unit {
    val vm = koinViewModel<SettingsViewModel>()
    val state by vm.state.collectAsStateWithLifecycle()
    Notices(vm.effects)
    SettingsScreen(state, back, vm::accept)
}

/** 用只读设置快照渲染页面，交互通过 [send] 派发。 */
@Composable
fun SettingsScreen(s: State, back: () -> Unit, send: (Intent) -> Unit): Unit {
    val member = LocalMember.current
    key(member.key, member.writable) { SettingsContent(s, back, send) }
}

/** 配对范围切换时关闭弹层并重置尚未提交的操作。 */
@Composable
private fun SettingsContent(s: State, back: () -> Unit, send: (Intent) -> Unit): Unit {
    val p = s.privacy
    val member = LocalMember.current
    var requested by rememberSaveable(member.key) { mutableStateOf(SharingMode.Off) }
    var denied by rememberSaveable(member.key) { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        if (requested != SharingMode.Off && member.writable) {
            denied = if (requested == SharingMode.Precise) grants[Manifest.permission.ACCESS_FINE_LOCATION] != true
                else grants.values.none { it }
            if (!denied) send(Intent.LocationMode(requested))
        }
        requested = SharingMode.Off
    }
    // 其他设备也可能已开启精确共享。仅本人主动关闭或切换城市时确认，不拦截系统撤权。
    var pending by remember(member.key, member.writable, p.sharingRevision) { mutableStateOf<SharingMode?>(null) }
    fun choose(mode: SharingMode) {
        denied = false
        requested = mode
        when (mode) {
            SharingMode.Off -> send(Intent.LocationMode(mode))
            SharingMode.City -> permission.launch(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION))
            SharingMode.Precise -> permission.launch(arrayOf(
                Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION))
        }
    }
    pending?.let { mode ->
        FluentSheet("确认更改位置共享", { pending = null }, Modifier.testTag("location.confirm")) {
            val label = if (mode == SharingMode.Off) "关闭位置共享" else "改为仅城市"
            Muted("$label 将停止记录距离趋势，并清除双方全部历史距离。再次开启需要双方重新同意。")
            Actions {
                FluentButton("保留现状", ButtonStyle.Ghost, Modifier.testTag("location.keep")) { pending = null }
                FluentButton("确认更改并清除", ButtonStyle.Danger, Modifier.testTag("location.erase")) {
                    pending = null
                    choose(mode)
                }
            }
        }
    }
    val notify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) send(Intent.Share(p.copy(keepAlive = true)))
    }
    val avatarPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { send(Intent.Avatar(it)) }
    }
    fun share(value: Privacy) = send(Intent.Share(value))
    var nickEdit by remember(s.nickname) { mutableStateOf(s.nickname) }
    var lockSettings by remember(member.key) { mutableStateOf(false) }
    var cacheOpen by remember(member.key, s.sid) { mutableStateOf(false) }
    if (cacheOpen && member.writable && s.sid.isNotBlank()) CacheSheet(member, s.sid) { cacheOpen = false }
    var backup by remember(member.key, member.writable) { mutableStateOf(false) }
    if (backup && member.writable) LocalBackupSheet.current.invoke { backup = false }
    if (lockSettings) FluentSheet("应用锁与通知预览", { lockSettings = false }) { DevicePrivacy() }
    FluentPage("settings", refreshing = s.refreshing, onRefresh = { send(Intent.Reload) }, top = {
        FluentTopBar("设置", "账号、配对与安全", leading = {
            FluentIconButton(Icons.AutoMirrored.Rounded.ArrowBack, "返回", "settings.back", onClick = back)
        }, showAvatar = false)
    }, master = {
        item {
            GlassCard("个人资料", "profile") {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    GradientAvatar(
                        name = s.nickname.ifBlank { "我" },
                        size = 52.dp,
                        onClick = { avatarPicker.launch(arrayOf("image/*")) },
                        image = s.avatarFile ?: LocalMyAvatarFile.current,
                    )
                    Column(Modifier.weight(1f), Arrangement.spacedBy(4.dp)) {
                        FluentInput("昵称", nickEdit, Modifier.testTag("profile.nick")) { nickEdit = it }
                        if (s.email.isNotBlank()) Muted(s.email)
                    }
                    if (nickEdit.isNotBlank() && nickEdit.trim() != s.nickname) {
                        FluentButton("保存", ButtonStyle.Ghost, Modifier.testTag("profile.save")) {
                            send(Intent.Profile(nickEdit))
                        }
                    }
                }
                Muted("点击左侧头像可从相册更换头像")
            }
        }
        item {
            GlassCard("安全与数据", "settings.security") {
                FluentListRow("应用锁与通知预览", showChevron = true, tag = "settings.lock") { lockSettings = true }
                FluentListRow("加密备份", showChevron = true, tag = "settings.backup", enabled = member.writable) {
                    backup = true
                }
                FluentListRow("缓存管理", showChevron = true, tag = "settings.cache",
                    enabled = member.writable && s.sid.isNotBlank()) { cacheOpen = true }
            }
        }
        item {
            ThemeCustomizerCard(s.theme) { send(Intent.Style(it)) }
        }
        item { LocalUpdateCard.current.invoke() }
    }, detail = {
        item {
            GlassCard("隐私权限", "privacy") {
                PillBadge("SQLCipher AES-256", Tone.Success, icon = Icons.Rounded.Lock)
                Heading("位置共享")
                Muted("仅城市会先模糊坐标。精确位置会把经纬度发给伴侣。退到后台停止定位，最后位置最多保留显示 15 分钟。")
                if (member.writable) {
                    FluentSegmentedControl(
                        options = remember { SharingMode.entries.map { it.label } },
                        selected = p.sharing.ordinal,
                        modifier = Modifier.fillMaxWidth().testTag("privacy.location"),
                        tags = remember { SharingMode.entries.map { "location." + it.wire } },
                    ) { index ->
                        val mode = SharingMode.entries[index]
                        if (mode == SharingMode.Precise) choose(mode) else pending = mode
                    }
                    Muted("选择关闭会撤回所有设备的位置。重新配对后需再次授权。")
                    Muted("关闭或改为仅城市会停记距离趋势并清除双方历史距离，再次开启须双方重新同意。")
                } else if (member.paired) Muted("冷静期内已停止共享，恢复关系后需要重新授权。")
                else Muted("配对后可设置位置共享。")
                if (denied) Muted("未获相应权限，请在系统设置中授权或选择仅城市。")
                if (p.pendingRevoke) {
                    Muted("本机已停止，全部设备撤回待同步")
                    FluentListRow("重试撤回", tag = "location.retry", enabled = member.writable) { pending = SharingMode.Off }
                } else if (s.locationNotice.isNotBlank()) {
                    Muted(s.locationNotice, Modifier.testTag("location.notice"))
                }
                if (p.location) {
                    Muted("城市 · " + s.myCity.ifBlank { "城市未知" } + "（自动定位）", Modifier.testTag("city.auto"))
                    Toggle("天气 · 位置将用于查询天气", "weather", p.weather) { share(p.copy(weather = it)) }
                    s.sources?.let { source ->
                        val citySource = if (source.citySource == "qweather") "和风天气" else "© OpenStreetMap contributors"
                        val weatherSource = if (source.weatherSource == "qweather") "和风天气" else "Open-Meteo"
                        Muted("城市数据：$citySource · 天气数据：$weatherSource", Modifier.testTag("data.attribution"))
                    }
                    if (p.sharing == SharingMode.Precise) {
                        Muted("仅在前台获取新位置时判断安全区，定位误差过大时不会提醒到达。")
                        FluentListRow("以当前位置设为安全区", tag = "fence.set") { send(Intent.Fence) }
                    }
                    if (p.sharing == SharingMode.Precise && p.latitude != null) {
                        Toggle("安全区状态", "fence", p.fence) { share(p.copy(fence = it)) }
                        Range("围栏半径 · 米", "radius", p.radius.toFloat(), 100f..2000f) {
                            share(p.copy(radius = it.roundToInt()))
                        }
                    }
                }
                Toggle("电量和充电状态", "battery", p.battery) { share(p.copy(battery = it)) }
                Toggle("勿扰状态", "dnd", p.dnd) { share(p.copy(dnd = it)) }
                Toggle("后台保持消息连接", "keepAlive", p.keepAlive) {
                    if (it && Build.VERSION.SDK_INT >= 33) notify.launch(Manifest.permission.POST_NOTIFICATIONS)
                    else share(p.copy(keepAlive = it))
                }
            }
        }
        item {
            GlassCard("多设备管理", "devices") {
                s.devices.forEach { device ->
                    FluentListRow(device.deviceName, subtitle = device.deviceOs,
                        badgeText = if (device.id == s.sid) "本机" else null, badgeTone = Tone.Success,
                        tag = "device.${device.id}", trailing = {
                            if (device.id != s.sid) {
                                FluentButton("下线", ButtonStyle.Danger, Modifier.testTag("kick.${device.id}")) {
                                    send(Intent.Kick(device.id))
                                }
                            }
                        })
                }
                FluentListRow("退出登录", destructive = true, tag = "logout") { send(Intent.Logout) }
            }
        }
        item {
            GlassCard("配对与冷静期", "couple") {
                if (member.writable) {
                    if (s.confirm) {
                        Muted("确认解除会立即清除双方历史距离和见面地点。解除生效后，本机将清除这段配对的账单导入批次和未完成记录。")
                        Muted("冷静期内无法打开双人白板。期满会清除画板、历史和未同步笔画，请先导出需要保留的画面。",
                            Modifier.testTag("unbind.board"))
                    }
                    Text("解除后进入 24 小时只读冷静期。期满将归档，无法继续访问。")
                    Actions {
                        FluentButton(if (s.confirm) "确认解除" else "解除配对", ButtonStyle.Danger, Modifier.testTag("unbind")) { send(Intent.Unbind) }
                        if (s.confirm) Action("再想想", "dismiss") { send(Intent.Dismiss) }
                    }
                } else if (member.paired) Action("撤销解除配对", "cancel") { send(Intent.Cancel) }
                else Muted("尚未配对，可返回配对页创建或填写邀请码。")
            }
        }
    })
}

@Composable
private fun Toggle(label: String, tag: String, value: Boolean, change: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(value, change, Modifier.testTag("privacy.$tag"))
    }
}

@Composable
private fun Range(label: String, tag: String, value: Float, range: ClosedFloatingPointRange<Float>,
    change: (Float) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Muted(label, Modifier.weight(1f))
        PillBadge(((value * 100).roundToInt() / 100f).toString().removeSuffix(".0"), Tone.Primary)
    }
    FluentSlider(value, range, Modifier.testTag("slider.$tag"), change)
}

private val THEME_SWATCHES = listOf(
    "樱玫柔雾" to 0xFFB63E7AL,
    "微软晴空" to 0xFF0078D4L,
    "极光薄荷" to 0xFF0F9D8AL,
    "薰衣草紫" to 0xFF7C3AEDL,
    "落日珊瑚" to 0xFFE05A47L,
    "琥珀暖茶" to 0xFFC96A1BL,
    "莓果酒红" to 0xFF9F1239L,
    "雾霭青蓝" to 0xFF3B6E8CL,
)

@Composable
private fun ThemeCustomizerCard(theme: ThemeConfig, onChange: (ThemeConfig) -> Unit) {
    val palette = LocalFluentPalette.current
    val festival = LocalFestival.current
    val locked = festival != null
    val currentHex = remember(theme.primary, palette.primary) {
        val argb = theme.primary ?: palette.primary.toArgb().toLong()
        String.format("#%06X", argb and 0xFFFFFFL)
    }
    var hexInput by remember(currentHex) { mutableStateOf(currentHex) }
    val initialHue = remember(theme.primary, palette.primary) {
        val hsv = FloatArray(3)
        val c = theme.primary?.toInt() ?: palette.primary.toArgb()
        android.graphics.Color.colorToHSV(c, hsv)
        hsv[0]
    }
    var hue by remember(initialHue) { mutableStateOf(initialHue) }

    GlassCard("外观与主题色", "theme.card") {
        if (festival != null) {
            val restoreDate = festival.restoreDate
            val nextName = festival.nextFestivalName
            val subtitle = when {
                restoreDate != null && !nextName.isNullOrBlank() ->
                    "预计 ${restoreDate.monthValue} 月 ${restoreDate.dayOfMonth} 日切换至${nextName}主题，仍可切换浅色/深色模式"
                restoreDate != null ->
                    "预计 ${restoreDate.monthValue} 月 ${restoreDate.dayOfMonth} 日自动恢复原主题色，仍可切换浅色/深色模式"
                else ->
                    "当前由管理员开启，关闭后自动恢复原主题色，仍可切换浅色/深色模式"
            }
            Row(
                Modifier.fillMaxWidth()
                    .testTag("theme.festival.banner")
                    .clip(RoundedCornerShape(14.dp))
                    .background(palette.primary.copy(alpha = 0.12f))
                    .border(1.dp, palette.primary.copy(alpha = 0.28f), RoundedCornerShape(14.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = festival.id.bannerIcon(),
                    contentDescription = null,
                    tint = palette.secondary,
                    modifier = Modifier.size(22.dp),
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        "${festival.name}限定主题生效中",
                        color = palette.primary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Muted(subtitle)
                }
            }
        }

        FluentSegmentedControl(
            options = Mode.entries.map { it.label },
            selected = Mode.entries.indexOf(theme.mode),
            tags = Mode.entries.map { "theme.mode.${it.name}" },
        ) { idx -> onChange(theme.copy(mode = Mode.entries[idx])) }

        Column(
            Modifier.fillMaxWidth().alpha(if (locked) 0.45f else 1f),
            verticalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            Muted("精选毛玻璃主题色")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                THEME_SWATCHES.forEach { (label, argb) ->
                    val selected = (theme.primary == null && argb == 0xFFB63E7AL) || theme.primary == argb
                    Column(
                        Modifier.testTag("theme.swatch.${String.format("%06X", argb and 0xFFFFFFL)}")
                            .clickable(enabled = !locked) {
                                val next = if (argb == 0xFFB63E7AL) theme.copy(preset = Preset.Sakura, primary = null)
                                else theme.copy(primary = argb)
                                onChange(next)
                            },
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Box(
                            Modifier.size(34.dp).clip(CircleShape)
                                .background(Color(argb))
                                .border(if (selected) 2.5.dp else 1.dp, if (selected) palette.textPrimary else Color.White.copy(.65f), CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (selected) Icon(Icons.Rounded.Check, label, Modifier.size(16.dp), Color.White)
                        }
                        Text(label, fontSize = 10.5.sp, color = if (selected) palette.primary else palette.textSecondary)
                    }
                }
            }

            Muted("自定义色相")
            FluentSlider(hue, 0f..360f, Modifier.testTag("theme.hue"), enabled = !locked, onChange = { h ->
                hue = h
                val argb = android.graphics.Color.HSVToColor(floatArrayOf(h, 0.66f, 0.72f)).toLong() and 0xFFFFFFFFL
                onChange(theme.copy(primary = argb))
            })

            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FluentInput("#RRGGBB", hexInput, Modifier.weight(1f).testTag("theme.hex"), enabled = !locked, onChange = { hexInput = it })
                val parsed = remember(hexInput) {
                    val clean = hexInput.trim().removePrefix("#")
                    clean.toLongOrNull(16)?.takeIf { clean.length == 6 && clean.first().isLetterOrDigit() }
                        ?.let { 0xFF000000L or it }
                }
                val changed = parsed != null && !hexInput.trim().removePrefix("#").equals(currentHex.drop(1), ignoreCase = true)
                FluentButton("应用", if (changed && !locked) ButtonStyle.Tonal else ButtonStyle.Ghost,
                    Modifier.testTag("theme.apply"), enabled = !locked && changed) {
                    parsed?.let { onChange(theme.copy(primary = it)) }
                }
                FluentButton("恢复默认", ButtonStyle.Ghost, Modifier.testTag("theme.reset"), enabled = !locked) {
                    onChange(ThemeConfig(preset = Preset.Sakura, mode = theme.mode, primary = null))
                }
            }
        }
    }
}

@Preview @Composable
private fun SettingsPreview(): Unit {
    FluentGlassTheme { SettingsScreen(State(), {}) {} }
}

/** 本机设置与远端隐私偏好分离，不同步到对方或本人的其他设备。 */
@Composable
private fun DevicePrivacy(): Unit {
    val options = LocalLock.current.options
    val change = LocalConfigureLock.current
    GlassCard("验证方式", "privacy.lock") {
        Muted("仅本设备 · 使用系统生物识别或锁屏凭据。开启后最近任务隐藏预览，锁屏立即上锁。")
        Toggle("应用锁", "appLock", options.app) { change(options.copy(app = it)) }
        Toggle("账本二次验证", "ledgerLock", options.ledger) { change(options.copy(ledger = it)) }
        Toggle("相册二次验证", "albumLock", options.album) { change(options.copy(album = it)) }
        if (options.protected) {
            Muted("离开后上锁 · 上锁后需重新验证已打开的模块")
            val delays = remember { listOf(0L, 30_000L, 60_000L, 300_000L) }
            FluentSegmentedControl(
                options = remember { listOf("立即", "30 秒", "1 分钟", "5 分钟") },
                selected = delays.indexOf(options.delayMs).coerceAtLeast(0),
                modifier = Modifier.fillMaxWidth().testTag("privacy.delay"),
                tags = remember { delays.map { "privacy.delay.$it" } },
            ) { index -> change(options.copy(delayMs = delays[index])) }
        }
        Toggle("未锁定时显示通知预览", "previews", options.previews) { change(options.copy(previews = it)) }
        Muted("应用锁定时，通知和桌面组件都隐藏正文。")
    }
}

@Preview(showBackground = true)
@Composable
private fun DevicePrivacyPreview(): Unit {
    FluentGlassTheme { DevicePrivacy() }
}
