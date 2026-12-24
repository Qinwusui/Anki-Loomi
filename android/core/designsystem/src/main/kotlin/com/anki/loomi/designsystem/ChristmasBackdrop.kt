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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

/** 预分配雪花/星光粒子参数，绘制阶段零分配。 */
@Immutable
private data class SnowParticle(
    val xSeed: Float,
    val ySeed: Float,
    val radiusDp: Float,
    val speed: Float,
    val driftAmpDp: Float,
    val driftFreq: Float,
    val alpha: Float,
    val isGoldSpark: Boolean,
)

private fun buildSnowParticles(): List<SnowParticle> {
    val random = Random(20261225)
    return buildList {
        repeat(26) {
            add(
                SnowParticle(
                    xSeed = random.nextFloat(),
                    ySeed = random.nextFloat(),
                    radiusDp = 1.4f + random.nextFloat() * 2.2f,
                    speed = 0.025f + random.nextFloat() * 0.038f,
                    driftAmpDp = 5f + random.nextFloat() * 11f,
                    driftFreq = 0.45f + random.nextFloat() * 0.65f,
                    alpha = 0.30f + random.nextFloat() * 0.45f,
                    isGoldSpark = false,
                ),
            )
        }
        repeat(8) {
            add(
                SnowParticle(
                    xSeed = random.nextFloat(),
                    ySeed = random.nextFloat(),
                    radiusDp = 1.3f + random.nextFloat() * 1.5f,
                    speed = 0.008f + random.nextFloat() * 0.012f,
                    driftAmpDp = 3f + random.nextFloat() * 6f,
                    driftFreq = 0.8f + random.nextFloat() * 0.9f,
                    alpha = 0.35f + random.nextFloat() * 0.45f,
                    isGoldSpark = true,
                ),
            )
        }
    }
}

/**
 * 圣诞多层背景：插画壁纸（浅/深双版）+ 柔和过渡纱罩 + 低耗电飘雪/星光微动效。
 * 在减弱动画、省电模式或退到后台时自动降级为静态画面。
 */
@Composable
internal fun ChristmasBackdropLayer(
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
    val particles = remember { buildSnowParticles() }
    var phaseSeconds by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(canAnimate) {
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

    val scrim = remember(dark) {
        if (dark) {
            Brush.verticalGradient(
                listOf(Color(0x3D1D1016), Color(0x280E1D18), Color(0x471D1016)),
            )
        } else {
            Brush.verticalGradient(
                listOf(Color(0x2CFBF1EC), Color(0x1EFFFFFF), Color(0x30EEF4EE)),
            )
        }
    }
    val flakeColor = if (dark) Color(0xFFFFFFFF) else Color(0xFFFFFDF9)
    val goldColor = if (dark) Color(0xFFF5C469) else Color(0xFFC88A2B)

    Box(modifier) {
        Image(
            painter = painterResource(if (dark) R.drawable.christmas_bg_dark else R.drawable.christmas_bg_light),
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
            for (i in particles.indices) {
                val p = particles[i]
                val progressY = (p.ySeed + t * p.speed) % 1f
                val drift = sin(t * p.driftFreq + p.xSeed * twoPi) * p.driftAmpDp.dp.toPx()
                val x = (p.xSeed * w + drift).coerceIn(0f, w)
                val y = progressY * h
                val twinkle = if (p.isGoldSpark) {
                    (0.45f + 0.55f * (0.5f + 0.5f * sin(t * 1.9f + p.ySeed * twoPi)))
                } else 1f
                val baseAlpha = if (dark) p.alpha else p.alpha * 0.72f
                drawCircle(
                    color = (if (p.isGoldSpark) goldColor else flakeColor).copy(alpha = (baseAlpha * twinkle).coerceIn(0f, 1f)),
                    radius = p.radiusDp.dp.toPx(),
                    center = Offset(x, y),
                )
            }
        }
    }
}

@Preview(widthDp = 240, heightDp = 420)
@Composable
private fun ChristmasBackdropLightPreview(): Unit {
    ChristmasBackdropLayer(dark = false, animate = false, modifier = Modifier.fillMaxSize())
}

@Preview(widthDp = 240, heightDp = 420)
@Composable
private fun ChristmasBackdropDarkPreview(): Unit {
    ChristmasBackdropLayer(dark = true, animate = false, modifier = Modifier.fillMaxSize())
}
