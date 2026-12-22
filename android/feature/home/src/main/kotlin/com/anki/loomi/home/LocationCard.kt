package com.anki.loomi.home

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.Presence
import com.anki.loomi.model.MeetingRequest
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

/** 首页只在 [showMap] 时挂载地图，弹出全屏页或离开可见区域即释放预览。 */
@Composable
internal fun LocationCard(
    s: State, writable: Boolean, showMap: Boolean, onRefresh: () -> Unit, onExpand: () -> Unit,
    onMeeting: (MeetingRequest?) -> Unit,
): Unit {
    GlassCard("", "home.location") {
        if (!writable) {
            Heading("两人位置")
            Muted("冷静期内暂停共享，双方位置均已隐藏。")
            return@GlassCard
        }
        MapHeading(s, false, onRefresh, onExpand)
        if (s.myPresence?.latitude != null || s.partner?.latitude != null) {
            Box(Modifier.fillMaxWidth().height(190.dp)
                .clip(RoundedCornerShape(15.dp))
                .background(LocalFluentPalette.current.primary.copy(.08f))) {
                if (showMap && !LocalInspectionMode.current) CartoBasemap(Modifier.fillMaxSize()) {
                    LiveMap(s, interactive = false)
                    // 仅在底图可用时覆盖点击区域，避免挡住重试按钮。
                    Box(Modifier.matchParentSize().testTag("home.location.preview")
                        .clickable(role = Role.Button, onClickLabel = "全屏查看地图", onClick = onExpand))
                }
            }
        }
        LocationDetails(s)
        MeetingPanel(s, onMeeting)
    }
}

/** 使用独立窗口避开浮动导航，地图高度取自实际剩余空间，横屏时详情可滚动。 */
@Composable
internal fun FullLocationMap(s: State, onRefresh: () -> Unit, onClose: () -> Unit): Unit {
    Dialog(onDismissRequest = onClose, properties = DialogProperties(
        usePlatformDefaultWidth = false, decorFitsSystemWindows = false,
    )) {
        MicaBackdrop(Modifier.fillMaxSize().testTag("location.fullscreen")) {
            BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding().padding(12.dp)) {
                val maxDetails = maxHeight * .38f
                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    MapHeading(s, true, onRefresh, onClose)
                    Box(Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(18.dp))
                        .background(LocalFluentPalette.current.primary.copy(.08f)), Alignment.Center) {
                        if (!LocalInspectionMode.current && (s.myPresence?.latitude != null || s.partner?.latitude != null)) {
                            CartoBasemap(Modifier.fillMaxSize()) { LiveMap(s, interactive = true) }
                        } else {
                            Column(horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Icon(Icons.Rounded.LocationOff, null, Modifier.size(32.dp), LocalFluentPalette.current.primary)
                                Muted("暂时没有可显示的精确位置")
                            }
                        }
                    }
                    GlassCard("", "location.details", Modifier.heightIn(max = maxDetails)) {
                        Column(Modifier.verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(8.dp)) { LocationDetails(s) }
                    }
                }
            }
        }
    }
}

/** 卡片与全屏复用标题、手动刷新进度及各自独立的测试索引。 */
@Composable
private fun MapHeading(s: State, full: Boolean, onRefresh: () -> Unit, onToggle: () -> Unit) {
    val tag = if (full) "location.full" else "home.location"
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Heading("两人位置")
            if (s.myPresence?.latitude != null && s.partner?.latitude != null) {
                val stale = s.myStale || s.partnerStale
                Text((if (stale) "上次 · " else "") + s.distance,
                    color = if (stale) LocalFluentPalette.current.warning else LocalFluentPalette.current.primary,
                    fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
            }
        }
        if (s.locating) Muted("刷新中")
        if (full) {
            if (!s.locating) FluentIconButton(Icons.Rounded.Refresh, "刷新位置", "$tag.refresh", onClick = onRefresh)
            FluentIconButton(Icons.Rounded.Close, "退出全屏", "$tag.close", onClick = onToggle)
        } else {
            FluentMoreMenu(tag = "$tag.menu", items = listOf(
                FluentMenuItem("刷新位置", "$tag.refresh", Icons.Rounded.Refresh, enabled = !s.locating, onClick = onRefresh),
                FluentMenuItem("全屏查看地图", "$tag.expand", Icons.Rounded.Fullscreen, onClick = onToggle),
            ))
        }
    }
}

/** 每个人的时刻均来自真正的定位采样，电量同步不能改变它。 */
@Composable
private fun LocationDetails(s: State) {
    val p = LocalFluentPalette.current
    val member = LocalMember.current
    val gradient = remember(p.primary, p.loveAccent) {
        Brush.horizontalGradient(listOf(p.primary.copy(.08f), p.loveAccent.copy(.06f)))
    }
    Column(Modifier.fillMaxWidth().background(gradient, RoundedCornerShape(12.dp)).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SampleRow("我", s.myPresence, s.myStale, mine = true, sharing = s.locationShared)
        SampleRow(member.partnerName, s.partner, s.partnerStale, mine = false, sharing = true)
    }
    if (s.locationNotice.isNotBlank()) Muted(s.locationNotice, Modifier.testTag("location.notice"))
    if (s.myPresence?.latitude == null || s.partner?.latitude == null) {
        Muted("仅共享城市时不显示坐标。双方都有精确位置后显示连线与距离。")
    }
}

/** [stale] 达到两分钟时标记陈旧。缺少采样或精度时不虚构定位精度。 */
@Composable
private fun SampleRow(name: String, point: Presence?, stale: Boolean, mine: Boolean, sharing: Boolean) {
    val palette = LocalFluentPalette.current
    val color = if (mine) palette.primary else palette.loveAccent
    val label = remember(point, stale, sharing) { sampleLabel(point, stale, sharing) }
    Row(Modifier.fillMaxWidth().testTag(if (mine) "location.me" else "location.partner"),
        Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
        Icon(Icons.Rounded.Place, null, Modifier.size(15.dp), color)
        Text(name, Modifier.weight(1f), color = color, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(label, Modifier.weight(3f, fill = false), fontSize = 12.sp, lineHeight = 17.sp,
            color = if (stale) palette.warning else palette.textSecondary)
    }
}

private val sampleClock = DateTimeFormatter.ofPattern("HH:mm:ss")

/** 返回当前设备时区的采样时刻，城市模式不携带精度。 */
internal fun sampleLabel(point: Presence?, stale: Boolean, sharing: Boolean): String {
    if (!sharing) return "已关闭共享"
    if (point == null) return "暂无共享位置"
    if (point.sampledAt <= 0 || point.locationMode == "off") {
        return if (stale) "位置已过期" else "暂无共享位置"
    }
    val time = sampleClock.format(Instant.ofEpochSecond(point.sampledAt).atZone(ZoneId.systemDefault()))
    val detail = when {
        point.locationMode == "city" -> "仅城市 · " + point.city.ifBlank { "城市未知" }
        point.locationAccuracy > 0 -> "±${point.locationAccuracy.roundToInt().coerceAtLeast(1)} 米"
        else -> "精度未知"
    }
    return (if (stale) "已超 2 分钟 · " else "") + "$time · $detail"
}

/** 预览只依赖本地示例数据，不初始化地图 SDK。 */
@Preview @Composable
private fun LocationCardPreview() {
    FluentGlassTheme {
        LocationCard(State(locationShared = true, myPresence = Presence(locationMode = "city",
            city = "上海", sampledAt = 1_800_000_000L)), true, false, {}, {}, {})
    }
}

/** 无定位时的全屏空态，同样提供可达的关闭及刷新操作。 */
@Preview @Composable
private fun FullLocationMapPreview() {
    FluentGlassTheme { FullLocationMap(State(), {}, {}) }
}
