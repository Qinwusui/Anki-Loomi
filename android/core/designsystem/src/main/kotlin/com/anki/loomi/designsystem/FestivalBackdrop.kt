package com.anki.loomi.designsystem

import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.anki.loomi.model.FestivalId
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

/** 预分配粒子样式，绘制阶段零分配。 */
private enum class ParticleKind { Snow, GoldSpark, Stardust, GoldCross, CrimsonCross }

/** 预分配节日氛围粒子参数，绘制阶段零内存分配。 */
@Immutable
private data class FestivalParticle(
    val xSeed: Float,
    val ySeed: Float,
    val radiusDp: Float,
    val speed: Float,
    val driftAmpDp: Float,
    val driftFreq: Float,
    val alpha: Float,
    val kind: ParticleKind,
)

private fun buildSnowParticles(): List<FestivalParticle> {
    val random = Random(20261225)
    return buildList {
        repeat(26) {
            add(
                FestivalParticle(
                    xSeed = random.nextFloat(),
                    ySeed = random.nextFloat(),
                    radiusDp = 1.4f + random.nextFloat() * 2.2f,
                    speed = 0.025f + random.nextFloat() * 0.038f,
                    driftAmpDp = 5f + random.nextFloat() * 11f,
                    driftFreq = 0.45f + random.nextFloat() * 0.65f,
                    alpha = 0.30f + random.nextFloat() * 0.45f,
                    kind = ParticleKind.Snow,
                ),
            )
        }
        repeat(8) {
            add(
                FestivalParticle(
                    xSeed = random.nextFloat(),
                    ySeed = random.nextFloat(),
                    radiusDp = 1.3f + random.nextFloat() * 1.5f,
                    speed = 0.008f + random.nextFloat() * 0.012f,
                    driftAmpDp = 3f + random.nextFloat() * 6f,
                    driftFreq = 0.8f + random.nextFloat() * 0.9f,
                    alpha = 0.35f + random.nextFloat() * 0.45f,
                    kind = ParticleKind.GoldSpark,
                ),
            )
        }
    }
}

private fun buildNewYearParticles(): List<FestivalParticle> {
    val random = Random(20270101)
    return buildList {
        repeat(20) {
            add(
                FestivalParticle(
                    xSeed = random.nextFloat(),
                    ySeed = random.nextFloat(),
                    radiusDp = 1.2f + random.nextFloat() * 2.0f,
                    speed = 0.014f + random.nextFloat() * 0.022f,
                    driftAmpDp = 4f + random.nextFloat() * 8f,
                    driftFreq = 0.55f + random.nextFloat() * 0.7f,
                    alpha = 0.30f + random.nextFloat() * 0.44f,
                    kind = ParticleKind.Stardust,
                ),
            )
        }
        repeat(8) {
            add(
                FestivalParticle(
                    xSeed = random.nextFloat(),
                    ySeed = random.nextFloat(),
                    radiusDp = 2.4f + random.nextFloat() * 2.2f,
                    speed = 0.008f + random.nextFloat() * 0.012f,
                    driftAmpDp = 2f + random.nextFloat() * 5f,
                    driftFreq = 0.85f + random.nextFloat() * 0.75f,
                    alpha = 0.40f + random.nextFloat() * 0.42f,
                    kind = ParticleKind.GoldCross,
                ),
            )
        }
        // 左右边缘点缀 2 颗绯红微芒十字星，避免干扰中部正文阅读。
        repeat(2) { idx ->
            val edgeSeed = if (idx == 0) 0.05f + random.nextFloat() * 0.16f else 0.79f + random.nextFloat() * 0.16f
            add(
                FestivalParticle(
                    xSeed = edgeSeed,
                    ySeed = random.nextFloat(),
                    radiusDp = 3.0f + random.nextFloat() * 1.8f,
                    speed = 0.007f + random.nextFloat() * 0.010f,
                    driftAmpDp = 2f + random.nextFloat() * 4f,
                    driftFreq = 0.7f + random.nextFloat() * 0.6f,
                    alpha = 0.38f + random.nextFloat() * 0.36f,
                    kind = ParticleKind.CrimsonCross,
                ),
            )
        }
    }
}

/**
 * 节日多层背景：插画壁纸（浅/深双版）+ 柔和过渡纱罩 + 低耗电微粒子动效。
 * 在减弱动画、省电模式或退到后台时自动降级为静态画面。
 */
@Composable
internal fun FestivalBackdropLayer(
    festivalId: FestivalId,
    dark: Boolean,
    animate: Boolean,
    modifier: Modifier = Modifier,
): Unit {
    val context = LocalContext.current
    val inspecting = LocalInspectionMode.current
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val canAnimate = remember(context, animate, inspecting, lifecycleState) {
        if (!animate || inspecting || lifecycleState != Lifecycle.State.RESUMED) {
            false
        } else {
            val scale = runCatching {
                Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
            }.getOrDefault(1f)
            val powerSave = runCatching {
                context.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true
            }.getOrDefault(false)
            scale > 0f && !powerSave
        }
    }
    val particles = remember(festivalId) {
        when (festivalId) {
            FestivalId.Christmas -> buildSnowParticles()
            FestivalId.NewYear -> buildNewYearParticles()
        }
    }
    var phaseSeconds by remember(festivalId) { mutableFloatStateOf(0f) }

    LaunchedEffect(canAnimate, festivalId) {
        if (!canAnimate) return@LaunchedEffect
        var startNanos = 0L
        var lastTickNanos = 0L
        while (true) {
            withFrameNanos { frameNanos ->
                if (startNanos == 0L) {
                    startNanos = frameNanos
                    lastTickNanos = frameNanos
                }
                // 限制到 ~30fps 更新频率，大幅降低背景氛围层功耗。
                if (frameNanos - lastTickNanos >= 33_000_000L) {
                    lastTickNanos = frameNanos
                    phaseSeconds = (frameNanos - startNanos) / 1_000_000_000f
                }
            }
        }
    }

    val scrim = remember(festivalId, dark) {
        when (festivalId) {
            FestivalId.Christmas -> if (dark) {
                Brush.verticalGradient(listOf(Color(0x3D1D1016), Color(0x280E1D18), Color(0x471D1016)))
            } else {
                Brush.verticalGradient(listOf(Color(0x2CFBF1EC), Color(0x1EFFFFFF), Color(0x30EEF4EE)))
            }
            FestivalId.NewYear -> if (dark) {
                Brush.verticalGradient(listOf(Color(0x40121226), Color(0x241B1530), Color(0x4A241328)))
            } else {
                Brush.verticalGradient(listOf(Color(0x2EFFF5E8), Color(0x20FFFFFF), Color(0x30FCEEF2)))
            }
        }
    }
    val wallpaperRes = when (festivalId) {
        FestivalId.Christmas -> if (dark) R.drawable.christmas_bg_dark else R.drawable.christmas_bg_light
        FestivalId.NewYear -> if (dark) R.drawable.new_year_bg_dark else R.drawable.new_year_bg_light
    }
    val flakeColor = if (dark) Color(0xFFFFFFFF) else Color(0xFFFFFDF9)
    val goldColor = if (dark) Color(0xFFF5C96B) else Color(0xFFC88A2B)
    val crimsonColor = if (dark) Color(0xFFFF6B8B) else Color(0xFFD94A6E)

    Box(modifier) {
        Image(
            painter = painterResource(wallpaperRes),
            contentDescription = null,
            modifier = Modifier.fillMaxSize(),
            contentScale = ContentScale.Crop,
            alpha = if (dark) 0.90f else 0.86f,
        )
        Box(Modifier.fillMaxSize().background(scrim))
        Canvas(Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val t = phaseSeconds
            val twoPi = (PI * 2.0).toFloat()
            val crossStroke = 1.2.dp.toPx()
            for (i in particles.indices) {
                val p = particles[i]
                val drift = sin(t * p.driftFreq + p.xSeed * twoPi) * p.driftAmpDp.dp.toPx()
                val x = (p.xSeed * w + drift).coerceIn(0f, w)
                val progress = (p.ySeed + t * p.speed) % 1f
                val y = when (p.kind) {
                    ParticleKind.Snow, ParticleKind.GoldSpark -> progress * h
                    ParticleKind.Stardust, ParticleKind.GoldCross, ParticleKind.CrimsonCross -> (1f - progress) * h
                }
                val baseAlpha = if (dark) p.alpha else p.alpha * 0.72f
                val twinkle = when (p.kind) {
                    ParticleKind.Snow -> 1f
                    ParticleKind.GoldSpark, ParticleKind.Stardust, ParticleKind.GoldCross, ParticleKind.CrimsonCross ->
                        0.45f + 0.55f * (0.5f + 0.5f * sin(t * 1.9f + p.ySeed * twoPi))
                }
                val color = when (p.kind) {
                    ParticleKind.Snow -> flakeColor
                    ParticleKind.GoldSpark, ParticleKind.Stardust, ParticleKind.GoldCross -> goldColor
                    ParticleKind.CrimsonCross -> crimsonColor
                }.copy(alpha = (baseAlpha * twinkle).coerceIn(0f, 1f))
                val radiusPx = p.radiusDp.dp.toPx()
                when (p.kind) {
                    ParticleKind.Snow, ParticleKind.GoldSpark, ParticleKind.Stardust -> {
                        drawCircle(color = color, radius = radiusPx, center = Offset(x, y))
                    }
                    ParticleKind.GoldCross, ParticleKind.CrimsonCross -> {
                        drawLine(
                            color = color,
                            start = Offset(x - radiusPx, y),
                            end = Offset(x + radiusPx, y),
                            strokeWidth = crossStroke,
                            cap = StrokeCap.Round,
                        )
                        drawLine(
                            color = color,
                            start = Offset(x, y - radiusPx),
                            end = Offset(x, y + radiusPx),
                            strokeWidth = crossStroke,
                            cap = StrokeCap.Round,
                        )
                    }
                }
            }
        }
    }
}

@Preview(widthDp = 240, heightDp = 420)
@Composable
private fun ChristmasBackdropLightPreview(): Unit {
    FestivalBackdropLayer(FestivalId.Christmas, dark = false, animate = false, modifier = Modifier.fillMaxSize())
}

@Preview(widthDp = 240, heightDp = 420)
@Composable
private fun ChristmasBackdropDarkPreview(): Unit {
    FestivalBackdropLayer(FestivalId.Christmas, dark = true, animate = false, modifier = Modifier.fillMaxSize())
}

@Preview(widthDp = 240, heightDp = 420)
@Composable
private fun NewYearBackdropLightPreview(): Unit {
    FestivalBackdropLayer(FestivalId.NewYear, dark = false, animate = false, modifier = Modifier.fillMaxSize())
}

@Preview(widthDp = 240, heightDp = 420)
@Composable
private fun NewYearBackdropDarkPreview(): Unit {
    FestivalBackdropLayer(FestivalId.NewYear, dark = true, animate = false, modifier = Modifier.fillMaxSize())
}
