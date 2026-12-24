package com.anki.loomi.designsystem

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp

/**
 * 圣诞限定全站矢量图标集（24×24 视口，单色渲染配合主题色着墨）。
 * 兼顾节日氛围与各业务入口辨识度。
 */
object ChristmasIcons {
    /** 此刻 · 积雪小屋 */
    val SnowCabin: ImageVector by lazy {
        icon("ChristmasSnowCabin") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(12f, 3f)
                lineTo(3f, 10.5f)
                lineTo(4.6f, 12.2f)
                lineTo(6f, 11f)
                lineTo(6f, 20f)
                lineTo(18f, 20f)
                lineTo(18f, 11f)
                lineTo(19.4f, 12.2f)
                lineTo(21f, 10.5f)
                close()
                moveTo(10f, 18f)
                lineTo(10f, 14f)
                lineTo(14f, 14f)
                lineTo(14f, 18f)
                close()
            }
            path(fill = SolidColor(Color.Black)) {
                moveTo(12f, 1.5f)
                lineTo(12.6f, 3.1f)
                lineTo(14.3f, 3.2f)
                lineTo(13f, 4.3f)
                lineTo(13.4f, 5.9f)
                lineTo(12f, 5f)
                lineTo(10.6f, 5.9f)
                lineTo(11f, 4.3f)
                lineTo(9.7f, 3.2f)
                lineTo(11.4f, 3.1f)
                close()
            }
        }
    }

    /** 广场 · 圣诞星光 */
    val StarSparkle: ImageVector by lazy {
        icon("ChristmasStarSparkle") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(11f, 2.5f)
                lineTo(13.1f, 8.2f)
                lineTo(19f, 8.6f)
                lineTo(14.4f, 12.4f)
                lineTo(15.9f, 18.2f)
                lineTo(11f, 15f)
                lineTo(6.1f, 18.2f)
                lineTo(7.6f, 12.4f)
                lineTo(3f, 8.6f)
                lineTo(8.9f, 8.2f)
                close()
            }
            path(fill = SolidColor(Color.Black)) {
                moveTo(19.2f, 14f)
                lineTo(19.9f, 16.1f)
                lineTo(22f, 16.8f)
                lineTo(19.9f, 17.5f)
                lineTo(19.2f, 19.6f)
                lineTo(18.5f, 17.5f)
                lineTo(16.4f, 16.8f)
                lineTo(18.5f, 16.1f)
                close()
            }
        }
    }

    /** 账本 · 丝带礼物盒 */
    val GiftBox: ImageVector by lazy {
        icon("ChristmasGiftBox") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(4f, 8f)
                lineTo(20f, 8f)
                lineTo(20f, 11.5f)
                lineTo(13f, 11.5f)
                lineTo(13f, 8f)
                lineTo(11f, 8f)
                lineTo(11f, 11.5f)
                lineTo(4f, 11.5f)
                close()
                moveTo(5f, 13f)
                lineTo(11f, 13f)
                lineTo(11f, 20f)
                lineTo(5f, 20f)
                close()
                moveTo(13f, 13f)
                lineTo(19f, 13f)
                lineTo(19f, 20f)
                lineTo(13f, 20f)
                close()
            }
            path(
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.6f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(12f, 8f)
                curveTo(10f, 3.8f, 6f, 4.5f, 7.6f, 7.2f)
                lineTo(12f, 8f)
                curveTo(14f, 3.8f, 18f, 4.5f, 16.4f, 7.2f)
                close()
            }
        }
    }

    /** 生活 · 圣诞冷杉树 */
    val PineTree: ImageVector by lazy {
        icon("ChristmasPineTree") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(12f, 2f)
                lineTo(13f, 4.3f)
                lineTo(15.5f, 4.5f)
                lineTo(13.6f, 6.2f)
                lineTo(14.2f, 8.6f)
                lineTo(12f, 7.3f)
                lineTo(9.8f, 8.6f)
                lineTo(10.4f, 6.2f)
                lineTo(8.5f, 4.5f)
                lineTo(11f, 4.3f)
                close()
            }
            path(fill = SolidColor(Color.Black)) {
                moveTo(12f, 6.8f)
                lineTo(7.3f, 12.2f)
                lineTo(9.6f, 12.2f)
                lineTo(5.8f, 16.2f)
                lineTo(8.4f, 16.2f)
                lineTo(4.6f, 19.6f)
                lineTo(19.4f, 19.6f)
                lineTo(15.6f, 16.2f)
                lineTo(18.2f, 16.2f)
                lineTo(14.4f, 12.2f)
                lineTo(16.7f, 12.2f)
                close()
                moveTo(10.6f, 19.6f)
                lineTo(13.4f, 19.6f)
                lineTo(13.4f, 22f)
                lineTo(10.6f, 22f)
                close()
            }
        }
    }

    /** 我的 · 圣诞帽 */
    val SantaHat: ImageVector by lazy {
        icon("ChristmasSantaHat") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(4f, 16.5f)
                curveTo(5.5f, 9f, 11.5f, 5.5f, 16.5f, 6.5f)
                curveTo(18.3f, 6.9f, 19.6f, 8.2f, 19.8f, 9.8f)
                lineTo(17.5f, 11.4f)
                curveTo(16.5f, 10.6f, 15.2f, 10.5f, 14.3f, 11.1f)
                lineTo(16.8f, 16.5f)
                close()
            }
            path(fill = SolidColor(Color.Black)) {
                moveTo(3f, 16.5f)
                lineTo(18f, 16.5f)
                curveTo(19f, 16.5f, 19.5f, 17.5f, 19.5f, 18.4f)
                curveTo(19.5f, 19.4f, 18.8f, 20.2f, 17.8f, 20.2f)
                lineTo(3.2f, 20.2f)
                curveTo(2.2f, 20.2f, 1.5f, 19.4f, 1.5f, 18.4f)
                curveTo(1.5f, 17.4f, 2.2f, 16.5f, 3f, 16.5f)
                close()
            }
            path(fill = SolidColor(Color.Black)) {
                moveTo(20f, 10.4f)
                curveTo(21.2f, 10.4f, 22.2f, 11.4f, 22.2f, 12.6f)
                curveTo(22.2f, 13.8f, 21.2f, 14.8f, 20f, 14.8f)
                curveTo(18.8f, 14.8f, 17.8f, 13.8f, 17.8f, 12.6f)
                curveTo(17.8f, 11.4f, 18.8f, 10.4f, 20f, 10.4f)
                close()
            }
        }
    }

    /** 聊天 · 铃铛私语气泡 */
    val FestiveChat: ImageVector by lazy {
        icon("ChristmasFestiveChat") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(5f, 4f)
                lineTo(19f, 4f)
                curveTo(20.6f, 4f, 22f, 5.4f, 22f, 7f)
                lineTo(22f, 15f)
                curveTo(22f, 16.6f, 20.6f, 18f, 19f, 18f)
                lineTo(9f, 18f)
                lineTo(4f, 21.5f)
                lineTo(4f, 18f)
                curveTo(2.8f, 17.5f, 2f, 16.4f, 2f, 15f)
                lineTo(2f, 7f)
                curveTo(2f, 5.4f, 3.4f, 4f, 5f, 4f)
                close()
                moveTo(12f, 8.2f)
                curveTo(10.7f, 6.9f, 8.4f, 7.6f, 8.4f, 9.7f)
                curveTo(8.4f, 11.5f, 10.5f, 12.8f, 12f, 14.2f)
                curveTo(13.5f, 12.8f, 15.6f, 11.5f, 15.6f, 9.7f)
                curveTo(15.6f, 7.6f, 13.3f, 6.9f, 12f, 8.2f)
                close()
            }
        }
    }

    /** 纪念 · 冬青双叶爱心 */
    val HollyHeart: ImageVector by lazy {
        icon("ChristmasHollyHeart") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(12f, 20.5f)
                lineTo(10.5f, 19.1f)
                curveTo(5.6f, 14.8f, 2.5f, 12f, 2.5f, 8.6f)
                curveTo(2.5f, 5.8f, 4.7f, 3.8f, 7.4f, 3.8f)
                curveTo(9.1f, 3.8f, 10.8f, 4.6f, 12f, 6f)
                curveTo(13.2f, 4.6f, 14.9f, 3.8f, 16.6f, 3.8f)
                curveTo(19.3f, 3.8f, 21.5f, 5.8f, 21.5f, 8.6f)
                curveTo(21.5f, 12f, 18.4f, 14.8f, 13.5f, 19.1f)
                close()
            }
            path(fill = SolidColor(Color.Black)) {
                moveTo(12f, 1.5f)
                lineTo(12.6f, 3.2f)
                lineTo(14.3f, 3.3f)
                lineTo(13f, 4.4f)
                lineTo(12f, 4.1f)
                lineTo(11f, 4.4f)
                lineTo(9.7f, 3.3f)
                lineTo(11.4f, 3.2f)
                close()
            }
        }
    }

    /** 设置 · 冰雪六角晶 */
    val SnowflakeGear: ImageVector by lazy {
        icon("ChristmasSnowflakeGear") {
            path(
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(12f, 2.5f); lineTo(12f, 21.5f)
                moveTo(3.8f, 7.2f); lineTo(20.2f, 16.8f)
                moveTo(20.2f, 7.2f); lineTo(3.8f, 16.8f)
                moveTo(9.8f, 4.6f); lineTo(12f, 6.6f); lineTo(14.2f, 4.6f)
                moveTo(9.8f, 19.4f); lineTo(12f, 17.4f); lineTo(14.2f, 19.4f)
                moveTo(4.6f, 10.1f); lineTo(6.9f, 9f); lineTo(6.4f, 6.5f)
                moveTo(19.4f, 13.9f); lineTo(17.1f, 15f); lineTo(17.6f, 17.5f)
                moveTo(17.6f, 6.5f); lineTo(17.1f, 9f); lineTo(19.4f, 10.1f)
                moveTo(6.4f, 17.5f); lineTo(6.9f, 15f); lineTo(4.6f, 13.9f)
            }
        }
    }

    /** 卡片与标题栏微装饰 · 冬青红果徽标 */
    val HollyEmblem: ImageVector by lazy {
        icon("ChristmasHollyEmblem") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(11f, 12.5f)
                curveTo(8.5f, 8.5f, 4.5f, 8f, 2.5f, 10.8f)
                curveTo(4.2f, 12.2f, 4.5f, 13.5f, 3.6f, 15f)
                curveTo(6.2f, 15.8f, 9.2f, 15f, 11f, 12.5f)
                close()
                moveTo(13f, 12.5f)
                curveTo(15.5f, 8.5f, 19.5f, 8f, 21.5f, 10.8f)
                curveTo(19.8f, 12.2f, 19.5f, 13.5f, 20.4f, 15f)
                curveTo(17.8f, 15.8f, 14.8f, 15f, 13f, 12.5f)
                close()
            }
            path(fill = SolidColor(Color.Black)) {
                moveTo(12f, 10.2f)
                curveTo(13.2f, 10.2f, 14.2f, 11.2f, 14.2f, 12.4f)
                curveTo(14.2f, 13.6f, 13.2f, 14.6f, 12f, 14.6f)
                curveTo(10.8f, 14.6f, 9.8f, 13.6f, 9.8f, 12.4f)
                curveTo(9.8f, 11.2f, 10.8f, 10.2f, 12f, 10.2f)
                close()
                moveTo(9.9f, 14.1f)
                curveTo(11f, 14.1f, 11.8f, 14.9f, 11.8f, 16f)
                curveTo(11.8f, 17.1f, 11f, 17.9f, 9.9f, 17.9f)
                curveTo(8.8f, 17.9f, 8f, 17.1f, 8f, 16f)
                curveTo(8f, 14.9f, 8.8f, 14.1f, 9.9f, 14.1f)
                close()
                moveTo(14.1f, 14.1f)
                curveTo(15.2f, 14.1f, 16f, 14.9f, 16f, 16f)
                curveTo(16f, 17.1f, 15.2f, 17.9f, 14.1f, 17.9f)
                curveTo(13f, 17.9f, 12.2f, 17.1f, 12.2f, 16f)
                curveTo(12.2f, 14.9f, 13f, 14.1f, 14.1f, 14.1f)
                close()
            }
        }
    }

    private fun icon(name: String, block: ImageVector.Builder.() -> Unit): ImageVector =
        ImageVector.Builder(
            name = name,
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f,
        ).apply(block).build()
}

/**
 * 头像右上角圣诞帽角标，使用轻量矢量绘制并自带柔和白边与金星高光。
 */
@Composable
fun SantaHatOverlay(modifier: Modifier = Modifier): Unit {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val cap = Path().apply {
            moveTo(w * 0.08f, h * 0.72f)
            cubicTo(w * 0.18f, h * 0.18f, w * 0.56f, h * 0.04f, w * 0.84f, h * 0.30f)
            lineTo(w * 0.90f, h * 0.48f)
            lineTo(w * 0.68f, h * 0.42f)
            lineTo(w * 0.74f, h * 0.76f)
            close()
        }
        drawPath(
            path = cap,
            brush = Brush.linearGradient(
                listOf(Color(0xFFE0384A), Color(0xFFA81D2B)),
                start = Offset(w * 0.15f, h * 0.15f),
                end = Offset(w * 0.85f, h * 0.75f),
            ),
        )
        // 帽檐绒边
        drawLine(
            color = Color(0xFFFFFCF9),
            start = Offset(w * 0.08f, h * 0.74f),
            end = Offset(w * 0.76f, h * 0.78f),
            strokeWidth = h * 0.24f,
            cap = StrokeCap.Round,
        )
        // 帽尖绒球
        drawCircle(
            color = Color(0xFFFFFCF9),
            radius = w * 0.14f,
            center = Offset(w * 0.89f, h * 0.46f),
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun ChristmasIconsPreview(): Unit {
    Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(ChristmasIcons.SnowCabin, null, Modifier.size(24.dp), tint = Color(0xFFC42838))
        Icon(ChristmasIcons.StarSparkle, null, Modifier.size(24.dp), tint = Color(0xFF1E6B4B))
        Icon(ChristmasIcons.GiftBox, null, Modifier.size(24.dp), tint = Color(0xFFC88A2B))
        Icon(ChristmasIcons.PineTree, null, Modifier.size(24.dp), tint = Color(0xFF1E6B4B))
        Icon(ChristmasIcons.SantaHat, null, Modifier.size(24.dp), tint = Color(0xFFC42838))
        Icon(ChristmasIcons.FestiveChat, null, Modifier.size(24.dp), tint = Color(0xFFC42838))
        Icon(ChristmasIcons.HollyHeart, null, Modifier.size(24.dp), tint = Color(0xFFC42838))
        Icon(ChristmasIcons.SnowflakeGear, null, Modifier.size(24.dp), tint = Color(0xFF1E6B4B))
        Icon(ChristmasIcons.HollyEmblem, null, Modifier.size(24.dp), tint = Color(0xFFC42838))
        SantaHatOverlay(Modifier.size(24.dp))
    }
}
