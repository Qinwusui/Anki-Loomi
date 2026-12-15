package com.anki.loomi.home

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.anki.loomi.designsystem.LocalFluentPalette
import com.anki.loomi.model.Entry
import org.maplibre.android.MapLibre
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.Point

/** 主题化双城弧线足迹预览图，彻底避免首页瓦片未加载时的黑框。 */
@Composable
internal fun ArcFootprintPreview(
    partnerName: String,
    partnerCity: String,
    myCity: String,
    places: List<Entry>,
    onClick: () -> Unit,
) {
    val p = LocalFluentPalette.current
    val shape = RoundedCornerShape(14.dp)
    Box(
        Modifier.fillMaxWidth().height(126.dp).clip(shape)
            .background(Brush.linearGradient(listOf(p.primary.copy(.11f), p.secondary.copy(.09f), p.loveAccent.copy(.10f))))
            .clickable(onClick = onClick),
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val left = Offset(size.width * .18f, size.height * .38f)
            val right = Offset(size.width * .82f, size.height * .70f)
            val ctrl = Offset(size.width * .50f, size.height * .06f)
            val arc = Path().apply {
                moveTo(left.x, left.y)
                quadraticTo(ctrl.x, ctrl.y, right.x, right.y)
            }
            drawPath(
                arc,
                Brush.horizontalGradient(listOf(p.primary, p.loveAccent)),
                style = Stroke(width = 2.6.dp.toPx(), cap = StrokeCap.Round,
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(12f, 9f))),
            )
            // 已打卡足迹沿弧线点亮
            places.take(5).forEachIndexed { idx, _ ->
                val t = (idx + 1f) / (places.take(5).size + 1f)
                val x = (1 - t) * (1 - t) * left.x + 2 * (1 - t) * t * ctrl.x + t * t * right.x
                val y = (1 - t) * (1 - t) * left.y + 2 * (1 - t) * t * ctrl.y + t * t * right.y
                drawCircle(p.secondary.copy(.28f), 8.dp.toPx(), Offset(x, y))
                drawCircle(p.secondary, 4.dp.toPx(), Offset(x, y))
            }
            drawCircle(p.primary.copy(.24f), 13.dp.toPx(), left)
            drawCircle(p.primary, 6.dp.toPx(), left)
            drawCircle(p.loveAccent.copy(.24f), 13.dp.toPx(), right)
            drawCircle(p.loveAccent, 6.dp.toPx(), right)
        }
        Text(
            "${partnerCity.ifBlank { "TA 的城市" }} ($partnerName)",
            color = p.textPrimary, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.align(Alignment.TopStart).padding(12.dp),
        )
        Text(
            "${myCity.ifBlank { "我的城市" }} (我)",
            color = p.textPrimary, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.align(Alignment.BottomEnd).padding(12.dp),
        )
        if (places.isNotEmpty()) {
            Text(
                places.last().title,
                color = p.textSecondary, fontSize = 10.5.sp,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 12.dp),
            )
        }
    }
}

/** 交互式地图仅在用户展开地图弹窗时渲染。 */
@Composable
internal fun Footprints(points: List<Entry>) {
    val context = LocalContext.current
    val tint = MaterialTheme.colorScheme.primary.toArgb()
    key(points, tint) {
        val view = remember {
            MapLibre.getInstance(context)
            MapView(context).apply { onCreate(null) }
        }
        DisposableEffect(view) {
            var active = true
            view.getMapAsync { map ->
                if (active) map.setStyle(Style.Builder().fromJson(CARTO_LIGHT)) { style ->
                    if (active) {
                        val pins = points.map { Feature.fromGeometry(Point.fromLngLat(it.longitude, it.latitude)) }
                        style.addSource(GeoJsonSource("pins", FeatureCollection.fromFeatures(pins)))
                        style.addLayer(CircleLayer("points", "pins").withProperties(
                            PropertyFactory.circleColor(tint), PropertyFactory.circleRadius(8f)))
                    }
                }
            }
            onDispose { active = false; view.onDestroy() }
        }
        LifecycleResumeEffect(view) {
            view.onStart()
            view.onResume()
            onPauseOrDispose { view.onPause(); view.onStop() }
        }
        Box(Modifier.fillMaxWidth().height(340.dp).background(Color(0xFFF3F6FA))) {
            AndroidView({ view }, Modifier.fillMaxSize())
        }
    }
}

private const val CARTO_LIGHT = """{"version":8,"sources":{"carto":{"type":"raster","tiles":["https://basemaps.cartocdn.com/light_all/{z}/{x}/{y}.png"],"tileSize":256,"attribution":"© CARTO & OSM"}},"layers":[{"id":"base","type":"raster","source":"carto"}]}"""
