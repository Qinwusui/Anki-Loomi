package com.anki.loomi.home

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.MyLocation
import androidx.compose.material.icons.rounded.ZoomOutMap
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.Presence
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapLibreMapOptions
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import kotlin.math.roundToInt
import kotlin.math.abs

private enum class Focus { Both, Me, Partner, Free }
private const val MOVE_MS = 380

/** 只将有效精确坐标交给 SDK，城市、过期及异常数据都不会变成默认坐标。 */
private fun Presence?.position(): LatLng? {
    if (this == null || locationMode != "precise") return null
    val lat = latitude ?: return null
    val lon = longitude ?: return null
    if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
    return LatLng(lat, lon)
}

/** 地图与到达页共同管理前台生命周期，禁用保存位置及镜头。 */
@Composable
private fun rememberLocationMap(interactive: Boolean): Pair<MapView, MapLibreMap?> {
    val context = LocalContext.current
    val palette = LocalFluentPalette.current
    val view = remember(context, interactive) {
        MapLibre.getInstance(context)
        val options = MapLibreMapOptions.createFromAttributes(context)
            .textureMode(true).foregroundLoadColor(palette.cardSurface.toArgb())
            .tiltGesturesEnabled(false).rotateGesturesEnabled(false).maxZoomPreference(18.0)
        MapView(context, options).apply {
            // 位置只属于当前授权，不把相机中心随 Activity 实例状态持久化。
            isSaveEnabled = false
            isSaveFromParentEnabled = false
            onCreate(null)
        }
    }
    var map by remember(view) { mutableStateOf<MapLibreMap?>(null) }
    DisposableEffect(view) {
        var active = true
        view.getMapAsync { ready ->
            if (active) {
                if (!interactive) ready.uiSettings.setAllGesturesEnabled(false)
                map = ready
            }
        }
        onDispose {
            active = false
            view.onDestroy()
        }
    }
    LifecycleResumeEffect(view) {
        view.onStart()
        view.onResume()
        onPauseOrDispose {
            view.onPause()
            view.onStop()
        }
    }
    val current = map
    LaunchedEffect(current, palette.dark) {
        current?.setStyle(Style.Builder().fromJson(cartoStyle(palette.dark)))
    }
    return remember(view, current) { view to current }
}

/** 同一地图实例只更新镜头和覆盖层；全屏手动拖动后停止跟随，撤回位置后重置视角。 */
@Composable
internal fun LiveMap(s: State, interactive: Boolean): Unit {
    val palette = LocalFluentPalette.current
    val me = remember(s.myPresence) { s.myPresence.position() }
    val partner = remember(s.partner) { s.partner.position() }
    if (me == null && partner == null) return
    val (view, current) = rememberLocationMap(interactive)
    var bounds by remember(view) { mutableStateOf(IntSize.Zero) }
    // 点位或版本失效必须在下一帧之前清空镜头目标、旧投影与插值起点。
    val track = remember(view, s.memberKey, me != null, partner != null,
        s.myPresence?.locationRevision, s.partner?.locationRevision) { Track(me, partner) }
    var focus by remember(track) { mutableStateOf(Focus.Both) }
    val padding = with(LocalDensity.current) { (if (interactive) 64.dp else 42.dp).roundToPx() }
    DisposableEffect(current, track) {
        onDispose { current?.cancelTransitions() }
    }
    LaunchedEffect(current, bounds, me, partner, focus, padding, track) {
        if (current == null || bounds.width == 0 || bounds.height == 0) return@LaunchedEffect
        current.centerOn(me, partner, focus, minOf(padding, bounds.width / 3, bounds.height / 3),
            smooth = track.centered)
        track.centered = true
    }
    Box(Modifier.fillMaxSize().onSizeChanged { bounds = it }.testTag("location.map")) {
        AndroidView(factory = { view }, modifier = Modifier.fillMaxSize())
        if (current != null) {
            MapOverlay(current, s, track, me, partner, bounds) { focus = Focus.Free }
            if (interactive) {
                Row(Modifier.align(Alignment.TopEnd).padding(8.dp)
                    .background(palette.cardSurface.copy(.88f), CircleShape).padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (me != null) IconPill(Icons.Rounded.MyLocation, "居中到我", "location.center.me",
                        focus == Focus.Me) { focus = Focus.Me }
                    if (partner != null) IconPill(Icons.Rounded.Favorite, "居中到伴侣", "location.center.partner",
                        focus == Focus.Partner) { focus = Focus.Partner }
                    if (me != null && partner != null) IconPill(Icons.Rounded.ZoomOutMap, "查看双方",
                        "location.center.both", focus == Focus.Both) { focus = Focus.Both }
                }
            }
        }
    }
}

/** [padding] 使用实际像素。重合或相距很近时限制最大放大倍数，避免误示定位精度。 */
private fun MapLibreMap.centerOn(me: LatLng?, other: LatLng?, focus: Focus, padding: Int, smooth: Boolean) {
    val target = when (focus) {
        Focus.Me -> me
        Focus.Partner -> other
        Focus.Free -> return
        Focus.Both -> if (me == null || other == null || me == other) me ?: other else null
    }
    val update = if (target != null) {
        CameraUpdateFactory.newLatLngZoom(target, 15.0)
    } else if (me != null && other != null) {
        val bounds = LatLngBounds.Builder().include(me).include(other).build()
        val fitted = getCameraForLatLngBounds(bounds, IntArray(4) { padding }) ?: return
        val capped = CameraPosition.Builder(fitted).zoom(fitted.zoom.coerceAtMost(16.0)).build()
        CameraUpdateFactory.newCameraPosition(capped)
    } else return
    if (smooth) easeCamera(update, MOVE_MS) else moveCamera(update)
}

/** 仅在同一对、同一次授权、同一组可见点位内保留当前位置。 */
private class Track(var me: LatLng?, var other: LatLng?) {
    var centered: Boolean = false
}

/** 以双精度插值短距离更新，跨越日期变更线时直接显示目标，避免绕地球移动。 */
private fun LatLng?.towards(next: LatLng?, fraction: Float): LatLng? {
    if (this == null || next == null || this == next || fraction == 1f ||
        abs(next.longitude - longitude) > 180.0) return next
    return LatLng(latitude + (next.latitude - latitude) * fraction,
        longitude + (next.longitude - longitude) * fraction)
}

private data class Pin(val point: Offset, val radius: Float)
private data class Pins(val me: Pin?, val other: Pin?)

/** 每个精度圈使用其所在纬度的米/像素值，与相机缩放和显示密度同步。 */
private fun MapLibreMap.project(point: LatLng?, accuracy: Double?): Pin? {
    if (point == null) return null
    val pixel = projection.toScreenLocation(point)
    val scale = projection.getMetersPerPixelAtLatitude(point.latitude)
    val radius = if (accuracy != null && accuracy > 0 && scale > 0) (accuracy / scale).toFloat() else 0f
    return Pin(Offset(pixel.x, pixel.y), radius)
}

/** 相机回调只更新绘制、布局阶段读取的投影，地图内容和图片不跟随每帧重组。 */
@Composable
private fun MapOverlay(
    map: MapLibreMap, s: State, track: Track, me: LatLng?, partner: LatLng?, size: IntSize, onGesture: () -> Unit,
) {
    val myAccuracy = s.myPresence?.locationAccuracy
    val otherAccuracy = s.partner?.locationAccuracy
    var pins by remember(map, track) { mutableStateOf(Pins(null, null)) }
    val gesture by rememberUpdatedState(onGesture)
    fun project() {
        pins = Pins(map.project(track.me, myAccuracy), map.project(track.other, otherAccuracy))
    }
    // 直接按经纬度插值后投影，相机同步移动时不会在像素空间产生二次漂移。
    LaunchedEffect(map, track, me, partner, myAccuracy, otherAccuracy) {
        val fromMe = track.me
        val fromPartner = track.other
        if (fromMe == me && fromPartner == partner) return@LaunchedEffect
        animate(0f, 1f, animationSpec = tween(MOVE_MS)) { fraction, _ ->
            track.me = fromMe.towards(me, fraction)
            track.other = fromPartner.towards(partner, fraction)
            project()
        }
    }
    DisposableEffect(map, track, size, myAccuracy, otherAccuracy) {
        val move = MapLibreMap.OnCameraMoveListener { project() }
        val idle = MapLibreMap.OnCameraIdleListener { project() }
        val start = MapLibreMap.OnCameraMoveStartedListener { reason ->
            if (reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) gesture()
        }
        map.addOnCameraMoveListener(move)
        map.addOnCameraIdleListener(idle)
        map.addOnCameraMoveStartedListener(start)
        project()
        onDispose {
            map.removeOnCameraMoveListener(move)
            map.removeOnCameraIdleListener(idle)
            map.removeOnCameraMoveStartedListener(start)
        }
    }
    val p = LocalFluentPalette.current
    val mine = if (s.myStale) p.warning else p.primary
    val other = if (s.partnerStale) p.warning else p.loveAccent
    val dash = remember { PathEffect.dashPathEffect(floatArrayOf(14f, 9f)) }
    val colors = remember(mine, other) { listOf(mine, other) }
    Canvas(Modifier.fillMaxSize()) {
        val (a, b) = pins
        fun accuracy(pin: Pin?, color: Color) {
            if (pin == null || pin.radius <= 0f) return
            drawCircle(color.copy(.15f), pin.radius, pin.point)
            drawCircle(color.copy(.58f), pin.radius, pin.point, style = Stroke(1.dp.toPx()))
        }
        accuracy(a, mine)
        accuracy(b, other)
        if (a != null && b != null && a.point != b.point) {
            drawLine(Brush.linearGradient(colors, a.point, b.point), a.point, b.point, 2.dp.toPx(), pathEffect = dash)
        }
    }
    if (me != null) AvatarPin(true, mine, s) { pins }
    if (partner != null) AvatarPin(false, other, s) { pins }
}

/** 重合时稍微错开头像，精度圆心和连线仍锚定原始投影。 */
@Composable
private fun AvatarPin(mine: Boolean, color: Color, s: State, positions: () -> Pins) {
    val name = if (mine) "我" else LocalMember.current.partnerName
    val file = if (mine) LocalMyAvatarFile.current else s.partnerAvatar ?: LocalPartnerAvatarFile.current
    val rim = LocalFluentPalette.current.cardSurface
    Box(Modifier.absoluteOffset {
        val (a, b) = positions()
        val pin = (if (mine) a else b) ?: return@absoluteOffset IntOffset(-200, -200)
        val gap = if (a != null && b != null) (a.point - b.point).getDistance() else Float.MAX_VALUE
        val shift = (36.dp.toPx() - gap).coerceAtLeast(0f) / 2
        val direction = if ((a?.point?.x ?: 0f) <= (b?.point?.x ?: 0f)) -1 else 1
        val dx = if (mine) direction * shift else -direction * shift
        IntOffset((pin.point.x + dx).roundToInt() - 19.dp.roundToPx(), pin.point.y.roundToInt() - 19.dp.roundToPx())
    }.testTag(if (mine) "location.pin.me" else "location.pin.partner")
        .semantics { contentDescription = "$name 的位置" }
        .background(rim, CircleShape).border(2.dp, color, CircleShape).padding(4.dp)) {
        GradientAvatar(name, 30.dp, image = file)
    }
}

/** 选点与地点预览不请求定位。只有点按地图才会改动草稿，镜头移动不代表同意。 */
@Composable
internal fun MeetingMap(
    latitude: Double?, longitude: Double?, radius: Int, onPick: ((Double, Double) -> Unit)?,
): Unit {
    if (LocalInspectionMode.current) return
    val target = remember(latitude, longitude) {
        if (latitude != null && longitude != null && latitude in -85.0..85.0 && longitude in -180.0..180.0)
            LatLng(latitude, longitude) else null
    }
    CartoBasemap(Modifier.fillMaxWidth().height(230.dp).clipToBounds().testTag("meeting.map")) {
        val (view, map) = rememberLocationMap(onPick != null)
        val pick by rememberUpdatedState(onPick)
        val color = LocalFluentPalette.current.primary
        var pin by remember(map, target) { mutableStateOf<Pin?>(null) }
        var size by remember(map) { mutableStateOf(IntSize.Zero) }
        DisposableEffect(map, target, radius, size) {
            fun project() { pin = map?.project(target, radius.toDouble()) }
            val tap = MapLibreMap.OnMapClickListener { position ->
                pick?.invoke(position.latitude, position.longitude)
                pick != null
            }
            val move = MapLibreMap.OnCameraMoveListener { project() }
            map?.addOnMapClickListener(tap)
            map?.addOnCameraMoveListener(move)
            project()
            onDispose {
                map?.removeOnMapClickListener(tap)
                map?.removeOnCameraMoveListener(move)
            }
        }
        LaunchedEffect(map, target, size) {
            if (map != null && target != null && size.width > 0) {
                map.moveCamera(CameraUpdateFactory.newLatLngZoom(target, 15.0))
                pin = map.project(target, radius.toDouble())
            }
        }
        AndroidView({ view }, Modifier.fillMaxSize().onSizeChanged { size = it })
        Canvas(Modifier.fillMaxSize()) {
            pin?.let {
                drawCircle(color.copy(alpha = .16f), it.radius, it.point)
                drawCircle(color, it.radius, it.point, style = Stroke(1.dp.toPx()))
                drawCircle(color, 5.dp.toPx(), it.point)
            }
        }
    }
}
