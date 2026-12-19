package com.anki.loomi.anniversary

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.anki.loomi.designsystem.LocalFluentPalette
import com.anki.loomi.model.DecorationReceipt
import com.anki.loomi.model.GardenItem

/** 按容器宽度绘制原创庭院。成长和布置均由同一份记录驱动，文字另列在场景下方。 */
@Composable
internal fun CottageGarden(meals: Int, water: Int, purchases: List<DecorationReceipt>, playful: Boolean): Unit {
    val p = LocalFluentPalette.current
    val description = if (playful) "小猫眯起眼睛，尾巴翘了起来" else "小猫在树旁等你"
    Canvas(Modifier.fillMaxWidth().aspectRatio(2.4f).clip(RoundedCornerShape(20.dp))
        .testTag("cottage.scene").semantics { contentDescription = description }) {
        scale(size.width / 300f, pivot = Offset.Zero) {
            fun dot(x: Float, y: Float, radius: Float, color: Color): Unit = drawCircle(color, radius, Offset(x, y))
            fun box(x: Float, y: Float, width: Float, height: Float, color: Color, r: Float = 3f): Unit =
                drawRoundRect(color, Offset(x, y), Size(width, height), CornerRadius(r))
            fun line(x: Float, y: Float, endX: Float, endY: Float, color: Color, width: Float): Unit =
                drawLine(color, Offset(x, y), Offset(endX, endY), width, StrokeCap.Round)
            fun peak(x: Float, y: Float, w: Float, h: Float, color: Color): Unit {
                val triangle = Path().apply { moveTo(x, y); lineTo(x + w, y); lineTo(x + w / 2, y - h); close() }
                drawPath(triangle, color)
            }
            val ink = p.textPrimary
            val paper = p.cardSurface
            val grass = p.success
            drawRect(Brush.verticalGradient(listOf(p.micaEnd, paper), endY = 105f), size = Size(300f, 125f))
            dot(181f, 28f, 20f, p.warning.copy(.12f))
            dot(181f, 28f, 12f, p.warning.copy(.65f))
            drawOval(grass.copy(.14f), Offset(-60f, 68f), Size(420f, 118f))
            // 圆门小屋和十字窗。
            box(38f, 54f, 64f, 40f, paper)
            peak(27f, 57f, 86f, 36f, p.loveAccent)
            box(50f, 68f, 17f, 26f, p.primary, 8f)
            dot(63f, 82f, 1.6f, paper)
            dot(84f, 75f, 9f, p.warning.copy(.55f))
            line(75f, 75f, 93f, 75f, paper, 2f)
            line(84f, 66f, 84f, 84f, paper, 2f)
            // 从幼苗长到结果，树冠大小有上限，计数持续累积。
            val crown = 9f + water.coerceAtMost(8) * 2f
            val top = 84f - crown * 1.7f
            line(242f, 94f, 242f, top, ink, 5f)
            dot(242f, top - 6f, crown, grass)
            dot(242f - crown * .8f, top + 6f, crown * .8f, grass)
            dot(242f + crown * .8f, top + 6f, crown * .8f, grass)
            if (water >= 6) {
                dot(227f, top, 4f, p.warning)
                dot(250f, top - 9f, 4f, p.warning)
                dot(260f, top + 8f, 4f, p.warning)
            }
            // 小猫活动时会眯眼、翘尾，喂食后戴上领结。
            val fur = p.warning
            val tail = if (playful) 68f else 90f
            line(159f, 96f, 174f, 95f, fur, 7f)
            line(174f, 95f, 181f, tail, fur, 7f)
            box(138f, 75f, 27f, 26f, fur, 11f)
            peak(131f, 65f, 17f, 18f, fur)
            peak(154f, 65f, 17f, 18f, fur)
            box(130f, 57f, 42f, 28f, fur, 14f)
            for (x in listOf(143f, 159f)) {
                if (playful) line(x - 2f, 69f, x + 2f, 69f, ink, 2f) else dot(x, 69f, 2.3f, ink)
                dot(x, 100f, 4f, paper)
            }
            dot(151f, 75f, 2.4f, paper)
            if (meals > 0) {
                dot(147f, 87f, 4f, p.loveAccent)
                dot(155f, 87f, 4f, p.loveAccent)
                dot(151f, 87f, 2.5f, paper)
            }
            if (meals >= 6) dot(151f, 95f, 3f, paper)
            // 每件装饰固定一个位置，重开页面从收据恢复。
            purchases.forEach { receipt ->
                when (receipt.item) {
                    GardenItem.Lantern.name -> {
                        line(117f, 96f, 117f, 67f, ink, 3f)
                        dot(117f, 65f, 15f, fur.copy(.2f))
                        dot(117f, 65f, 7f, fur)
                        dot(117f, 65f, 4f, paper)
                        peak(108f, 59f, 18f, 6f, ink)
                    }
                    GardenItem.Flowers.name -> for (x in listOf(23f, 38f, 53f, 68f, 83f)) {
                        line(x, 104f, x, 111f, grass, 2f)
                        dot(x, 102f, 6f, p.loveAccent)
                        dot(x, 102f, 3f, paper)
                    }
                    GardenItem.Pond.name -> {
                        drawOval(p.primary.copy(.6f), Offset(194f, 98f), Size(73f, 21f))
                        line(206f, 106f, 228f, 106f, paper, 2f)
                        line(232f, 112f, 244f, 112f, paper, 2f)
                    }
                }
            }
        }
    }
}
