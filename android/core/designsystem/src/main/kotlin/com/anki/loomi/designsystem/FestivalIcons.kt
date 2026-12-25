package com.anki.loomi.designsystem

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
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
import com.anki.loomi.model.FestivalId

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
        festivalIcon(name, block)
}

private fun festivalIcon(name: String, block: ImageVector.Builder.() -> Unit): ImageVector =
    ImageVector.Builder(
        name = name,
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply(block).build()

/**
 * 元旦限定全站矢量图标集（24×24 视口，单色渲染配合主题色着墨）。
 * 围绕跨年钟楼、绽放烟花、福袋元宝、新历星芒与星冠等意象构建。
 */
object NewYearIcons {
    /** 此刻 · 跨年钟楼 */
    val ClockTower: ImageVector by lazy {
        festivalIcon("NewYearClockTower") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(12f, 2f)
                lineTo(12.7f, 3.8f)
                lineTo(14.5f, 4f)
                lineTo(13.1f, 5.2f)
                lineTo(13.5f, 7f)
                lineTo(12f, 6f)
                lineTo(10.5f, 7f)
                lineTo(10.9f, 5.2f)
                lineTo(9.5f, 4f)
                lineTo(11.3f, 3.8f)
                close()
            }
            path(fill = SolidColor(Color.Black)) {
                moveTo(12f, 6.8f)
                lineTo(6.8f, 11.4f)
                lineTo(7.4f, 21f)
                lineTo(16.6f, 21f)
                lineTo(17.2f, 11.4f)
                close()
                moveTo(12f, 10.6f)
                curveTo(13.7f, 10.6f, 15f, 11.9f, 15f, 13.6f)
                curveTo(15f, 15.3f, 13.7f, 16.6f, 12f, 16.6f)
                curveTo(10.3f, 16.6f, 9f, 15.3f, 9f, 13.6f)
                curveTo(9f, 11.9f, 10.3f, 10.6f, 12f, 10.6f)
                close()
                moveTo(4.5f, 20f)
                lineTo(19.5f, 20f)
                lineTo(19.5f, 21.8f)
                lineTo(4.5f, 21.8f)
                close()
            }
            path(
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.4f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(12f, 11.7f)
                lineTo(12f, 13.7f)
                lineTo(13.5f, 14.5f)
            }
        }
    }

    /** 广场 · 绽放烟花 */
    val FireworkBurst: ImageVector by lazy {
        festivalIcon("NewYearFireworkBurst") {
            path(
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.8f,
                strokeLineCap = StrokeCap.Round,
            ) {
                moveTo(12f, 2.5f); lineTo(12f, 6.2f)
                moveTo(12f, 17.8f); lineTo(12f, 21.5f)
                moveTo(2.5f, 12f); lineTo(6.2f, 12f)
                moveTo(17.8f, 12f); lineTo(21.5f, 12f)
                moveTo(5.3f, 5.3f); lineTo(8f, 8f)
                moveTo(16f, 16f); lineTo(18.7f, 18.7f)
                moveTo(18.7f, 5.3f); lineTo(16f, 8f)
                moveTo(8f, 16f); lineTo(5.3f, 18.7f)
            }
            path(fill = SolidColor(Color.Black)) {
                moveTo(12f, 8.2f)
                lineTo(13.1f, 10.9f)
                lineTo(15.8f, 12f)
                lineTo(13.1f, 13.1f)
                lineTo(12f, 15.8f)
                lineTo(10.9f, 13.1f)
                lineTo(8.2f, 12f)
                lineTo(10.9f, 10.9f)
                close()
            }
        }
    }

    /** 账本 · 金元宝福袋 */
    val LuckyPouch: ImageVector by lazy {
        festivalIcon("NewYearLuckyPouch") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(8.2f, 3.6f)
                lineTo(15.8f, 3.6f)
                lineTo(14.3f, 7.2f)
                lineTo(9.7f, 7.2f)
                close()
            }
            path(fill = SolidColor(Color.Black)) {
                moveTo(9.2f, 8.4f)
                lineTo(14.8f, 8.4f)
                curveTo(18.4f, 10.2f, 20f, 13.6f, 19.2f, 17.2f)
                curveTo(18.6f, 19.9f, 16f, 21f, 12f, 21f)
                curveTo(8f, 21f, 5.4f, 19.9f, 4.8f, 17.2f)
                curveTo(4f, 13.6f, 5.6f, 10.2f, 9.2f, 8.4f)
                close()
                moveTo(12f, 11.4f)
                lineTo(12.9f, 13.7f)
                lineTo(15.2f, 14.6f)
                lineTo(12.9f, 15.5f)
                lineTo(12f, 17.8f)
                lineTo(11.1f, 15.5f)
                lineTo(8.8f, 14.6f)
                lineTo(11.1f, 13.7f)
                close()
            }
        }
    }

    /** 生活 · 新历星芒 */
    val NewCalendar: ImageVector by lazy {
        festivalIcon("NewYearCalendar") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(7f, 2.5f); lineTo(9f, 2.5f); lineTo(9f, 6f); lineTo(7f, 6f); close()
                moveTo(15f, 2.5f); lineTo(17f, 2.5f); lineTo(17f, 6f); lineTo(15f, 6f); close()
                moveTo(5f, 5f)
                lineTo(19f, 5f)
                curveTo(20.6f, 5f, 21.5f, 6f, 21.5f, 7.5f)
                lineTo(21.5f, 19f)
                curveTo(21.5f, 20.5f, 20.6f, 21.5f, 19f, 21.5f)
                lineTo(5f, 21.5f)
                curveTo(3.4f, 21.5f, 2.5f, 20.5f, 2.5f, 19f)
                lineTo(2.5f, 7.5f)
                curveTo(2.5f, 6f, 3.4f, 5f, 5f, 5f)
                close()
                moveTo(4.5f, 9f)
                lineTo(4.5f, 19.3f)
                lineTo(19.5f, 19.3f)
                lineTo(19.5f, 9f)
                close()
            }
            path(fill = SolidColor(Color.Black)) {
                moveTo(12f, 10.2f)
                lineTo(13.1f, 13.1f)
                lineTo(16f, 14.2f)
                lineTo(13.1f, 15.3f)
                lineTo(12f, 18.2f)
                lineTo(10.9f, 15.3f)
                lineTo(8f, 14.2f)
                lineTo(10.9f, 13.1f)
                close()
            }
        }
    }

    /** 我的 · 迷你三峰星冠 */
    val StarCrown: ImageVector by lazy {
        festivalIcon("NewYearStarCrown") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(3f, 8.2f)
                lineTo(7.8f, 12.2f)
                lineTo(12f, 5.2f)
                lineTo(16.2f, 12.2f)
                lineTo(21f, 8.2f)
                lineTo(19.2f, 17.8f)
                lineTo(4.8f, 17.8f)
                close()
                moveTo(4.5f, 19f)
                lineTo(19.5f, 19f)
                lineTo(19.5f, 20.8f)
                lineTo(4.5f, 20.8f)
                close()
            }
            path(fill = SolidColor(Color.Black)) {
                moveTo(12f, 2.2f)
                curveTo(12.8f, 2.2f, 13.4f, 2.8f, 13.4f, 3.6f)
                curveTo(13.4f, 4.4f, 12.8f, 5f, 12f, 5f)
                curveTo(11.2f, 5f, 10.6f, 4.4f, 10.6f, 3.6f)
                curveTo(10.6f, 2.8f, 11.2f, 2.2f, 12f, 2.2f)
                close()
            }
        }
    }

    /** 聊天 · 星芒私语气泡 */
    val FestiveChat: ImageVector by lazy {
        festivalIcon("NewYearFestiveChat") {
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
                moveTo(12f, 6.8f)
                lineTo(13.1f, 9.9f)
                lineTo(16.2f, 11f)
                lineTo(13.1f, 12.1f)
                lineTo(12f, 15.2f)
                lineTo(10.9f, 12.1f)
                lineTo(7.8f, 11f)
                lineTo(10.9f, 9.9f)
                close()
            }
        }
    }

    /** 纪念 · 烟火星芒爱心 */
    val FireworkHeart: ImageVector by lazy {
        festivalIcon("NewYearFireworkHeart") {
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
                moveTo(12f, 8.4f)
                lineTo(12.8f, 10.6f)
                lineTo(15f, 11.4f)
                lineTo(12.8f, 12.2f)
                lineTo(12f, 14.4f)
                lineTo(11.2f, 12.2f)
                lineTo(9f, 11.4f)
                lineTo(11.2f, 10.6f)
                close()
            }
            path(fill = SolidColor(Color.Black)) {
                moveTo(19.2f, 1.5f)
                lineTo(19.8f, 3.1f)
                lineTo(21.4f, 3.7f)
                lineTo(19.8f, 4.3f)
                lineTo(19.2f, 5.9f)
                lineTo(18.6f, 4.3f)
                lineTo(17f, 3.7f)
                lineTo(18.6f, 3.1f)
                close()
            }
        }
    }

    /** 设置 · 八芒星环 */
    val CompassStar: ImageVector by lazy {
        festivalIcon("NewYearCompassStar") {
            path(
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.8f,
                strokeLineCap = StrokeCap.Round,
            ) {
                moveTo(12f, 2.6f); lineTo(12f, 5.8f)
                moveTo(12f, 18.2f); lineTo(12f, 21.4f)
                moveTo(2.6f, 12f); lineTo(5.8f, 12f)
                moveTo(18.2f, 12f); lineTo(21.4f, 12f)
                moveTo(5.4f, 5.4f); lineTo(7.6f, 7.6f)
                moveTo(16.4f, 16.4f); lineTo(18.6f, 18.6f)
                moveTo(18.6f, 5.4f); lineTo(16.4f, 7.6f)
                moveTo(7.6f, 16.4f); lineTo(5.4f, 18.6f)
            }
            path(fill = SolidColor(Color.Black)) {
                moveTo(12f, 7.4f)
                curveTo(14.5f, 7.4f, 16.6f, 9.5f, 16.6f, 12f)
                curveTo(16.6f, 14.5f, 14.5f, 16.6f, 12f, 16.6f)
                curveTo(9.5f, 16.6f, 7.4f, 14.5f, 7.4f, 12f)
                curveTo(7.4f, 9.5f, 9.5f, 7.4f, 12f, 7.4f)
                close()
                moveTo(12f, 10f)
                curveTo(10.9f, 10f, 10f, 10.9f, 10f, 12f)
                curveTo(10f, 13.1f, 10.9f, 14f, 12f, 14f)
                curveTo(13.1f, 14f, 14f, 13.1f, 14f, 12f)
                curveTo(14f, 10.9f, 13.1f, 10f, 12f, 10f)
                close()
            }
        }
    }

    /** 卡片与标题栏微装饰 · 璀璨双星芒徽标 */
    val StarburstEmblem: ImageVector by lazy {
        festivalIcon("NewYearStarburstEmblem") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(10f, 2.5f)
                lineTo(11.8f, 8.2f)
                lineTo(17.5f, 10f)
                lineTo(11.8f, 11.8f)
                lineTo(10f, 17.5f)
                lineTo(8.2f, 11.8f)
                lineTo(2.5f, 10f)
                lineTo(8.2f, 8.2f)
                close()
            }
            path(fill = SolidColor(Color.Black)) {
                moveTo(18.5f, 12.6f)
                lineTo(19.4f, 15.6f)
                lineTo(22.4f, 16.5f)
                lineTo(19.4f, 17.4f)
                lineTo(18.5f, 20.4f)
                lineTo(17.6f, 17.4f)
                lineTo(14.6f, 16.5f)
                lineTo(17.6f, 15.6f)
                close()
            }
        }
    }
}

/** 头像右上角香槟金星冠角标，采用 drawWithCache 缓存路径实现零绘制分配。 */
@Composable
fun StarCrownOverlay(modifier: Modifier = Modifier): Unit {
    Box(
        modifier.drawWithCache {
            val w = size.width
            val h = size.height
            val crown = Path().apply {
                moveTo(w * 0.08f, h * 0.38f)
                lineTo(w * 0.31f, h * 0.56f)
                lineTo(w * 0.50f, h * 0.16f)
                lineTo(w * 0.69f, h * 0.56f)
                lineTo(w * 0.92f, h * 0.38f)
                lineTo(w * 0.84f, h * 0.82f)
                lineTo(w * 0.16f, h * 0.82f)
                close()
            }
            val goldBrush = Brush.linearGradient(
                listOf(Color(0xFFFFE59E), Color(0xFFCF8E1E)),
                start = Offset(w * 0.1f, h * 0.15f),
                end = Offset(w * 0.9f, h * 0.85f),
            )
            onDrawBehind {
                drawPath(path = crown, brush = goldBrush)
                drawLine(
                    color = Color(0xFFCF8E1E),
                    start = Offset(w * 0.17f, h * 0.86f),
                    end = Offset(w * 0.83f, h * 0.86f),
                    strokeWidth = h * 0.11f,
                    cap = StrokeCap.Round,
                )
                // 三峰暖白微星点
                drawCircle(color = Color(0xFFFFFDF5), radius = w * 0.075f, center = Offset(w * 0.09f, h * 0.34f))
                drawCircle(color = Color(0xFFFFFDF5), radius = w * 0.09f, center = Offset(w * 0.50f, h * 0.14f))
                drawCircle(color = Color(0xFFFFFDF5), radius = w * 0.075f, center = Offset(w * 0.91f, h * 0.34f))
                // 底座绯红宝石点
                drawCircle(color = Color(0xFFE03158), radius = w * 0.075f, center = Offset(w * 0.50f, h * 0.72f))
            }
        },
    )
}

/** 按当前节日绘制对应头像右上角角标。 */
@Composable
fun FestivalAvatarOverlay(festivalId: FestivalId, modifier: Modifier = Modifier): Unit {
    when (festivalId) {
        FestivalId.Christmas -> SantaHatOverlay(modifier)
        FestivalId.NewYear -> StarCrownOverlay(modifier)
        FestivalId.Valentines -> RoseHeartOverlay(modifier)
        FestivalId.SpringFestival -> LanternOverlay(modifier)
    }
}

/** 返回标题栏与 Hero 卡片的节日徽标。 */
fun FestivalId.emblemIcon(): ImageVector = when (this) {
    FestivalId.Christmas -> ChristmasIcons.HollyEmblem
    FestivalId.NewYear -> NewYearIcons.StarburstEmblem
    FestivalId.Valentines -> ValentinesIcons.RoseEmblem
    FestivalId.SpringFestival -> SpringFestivalIcons.LanternEmblem
}

/** 返回设置页节日横幅图标。 */
fun FestivalId.bannerIcon(): ImageVector = when (this) {
    FestivalId.Christmas -> ChristmasIcons.PineTree
    FestivalId.NewYear -> NewYearIcons.FireworkBurst
    FestivalId.Valentines -> ValentinesIcons.RoseBloom
    FestivalId.SpringFestival -> SpringFestivalIcons.LanternGlow
}

/** 返回聊天快捷入口的节日图标。 */
fun FestivalId.chatIcon(): ImageVector = when (this) {
    FestivalId.Christmas -> ChristmasIcons.FestiveChat
    FestivalId.NewYear -> NewYearIcons.FestiveChat
    FestivalId.Valentines -> ValentinesIcons.LoveLetter
    FestivalId.SpringFestival -> SpringFestivalIcons.FestiveChat
}

/** 返回心意/纪念入口的节日图标。 */
fun FestivalId.heartIcon(): ImageVector = when (this) {
    FestivalId.Christmas -> ChristmasIcons.HollyHeart
    FestivalId.NewYear -> NewYearIcons.FireworkHeart
    FestivalId.Valentines -> ValentinesIcons.DoubleHeart
    FestivalId.SpringFestival -> SpringFestivalIcons.KnotHeart
}

/** 返回设置入口的节日图标。 */
fun FestivalId.settingsIcon(): ImageVector = when (this) {
    FestivalId.Christmas -> ChristmasIcons.SnowflakeGear
    FestivalId.NewYear -> NewYearIcons.CompassStar
    FestivalId.Valentines -> ValentinesIcons.HeartFlowerGear
    FestivalId.SpringFestival -> SpringFestivalIcons.FuGear
}

/**
 * 春节限定全站矢量图标集（24×24 视口，单色渲染配合主题色着墨）。
 * 围绕飞檐亭台、灯笼微光、福袋红包、祥云日历、中国结与窗花徽标构建。
 */
object SpringFestivalIcons {
    /** 此刻 · 飞檐暖亭 */
    val PavilionHome: ImageVector by lazy {
        festivalIcon("SpringPavilionHome") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(2.5f, 10.5f)
                curveTo(6.5f, 9.2f, 9.8f, 6.6f, 12f, 3.8f)
                curveTo(14.2f, 6.6f, 17.5f, 9.2f, 21.5f, 10.5f)
                lineTo(19.8f, 12.2f)
                lineTo(17.5f, 11.4f)
                lineTo(17.5f, 19.8f)
                lineTo(19.5f, 19.8f)
                lineTo(19.5f, 21.5f)
                lineTo(4.5f, 21.5f)
                lineTo(4.5f, 19.8f)
                lineTo(6.5f, 19.8f)
                lineTo(6.5f, 11.4f)
                lineTo(4.2f, 12.2f)
                close()
                moveTo(10f, 19.8f)
                lineTo(14f, 19.8f)
                lineTo(14f, 14.2f)
                lineTo(10f, 14.2f)
                close()
            }
        }
    }

    /** 广场 · 红金灯笼 */
    val LanternGlow: ImageVector by lazy {
        festivalIcon("SpringLanternGlow") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(9f, 3f); lineTo(15f, 3f); lineTo(15f, 5.2f); lineTo(9f, 5.2f); close()
                moveTo(9f, 16.8f); lineTo(15f, 16.8f); lineTo(15f, 18.8f); lineTo(9f, 18.8f); close()
                moveTo(11.1f, 18.8f); lineTo(12.9f, 18.8f); lineTo(12.9f, 22f); lineTo(11.1f, 22f); close()
                moveTo(8.5f, 5.8f)
                lineTo(15.5f, 5.8f)
                curveTo(18.6f, 7.2f, 19.6f, 14.8f, 15.5f, 16.2f)
                lineTo(8.5f, 16.2f)
                curveTo(4.4f, 14.8f, 5.4f, 7.2f, 8.5f, 5.8f)
                close()
                moveTo(12f, 8.4f)
                lineTo(12.9f, 10.2f)
                lineTo(14.8f, 11f)
                lineTo(12.9f, 11.8f)
                lineTo(12f, 13.6f)
                lineTo(11.1f, 11.8f)
                lineTo(9.2f, 11f)
                lineTo(11.1f, 10.2f)
                close()
            }
        }
    }

    /** 账本 · 新春红包 */
    val RedEnvelope: ImageVector by lazy {
        festivalIcon("SpringRedEnvelope") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(5f, 3.5f)
                lineTo(19f, 3.5f)
                curveTo(20.1f, 3.5f, 20.8f, 4.3f, 20.8f, 5.4f)
                lineTo(20.8f, 19f)
                curveTo(20.8f, 20.2f, 20f, 21f, 18.8f, 21f)
                lineTo(5.2f, 21f)
                curveTo(4f, 21f, 3.2f, 20.2f, 3.2f, 19f)
                lineTo(3.2f, 5.4f)
                curveTo(3.2f, 4.3f, 3.9f, 3.5f, 5f, 3.5f)
                close()
                moveTo(4.8f, 5.6f)
                lineTo(12f, 11.2f)
                lineTo(19.2f, 5.6f)
                lineTo(19.2f, 7.6f)
                lineTo(12f, 13.2f)
                lineTo(4.8f, 7.6f)
                close()
                moveTo(12f, 11.4f)
                curveTo(13.2f, 11.4f, 14.2f, 12.4f, 14.2f, 13.6f)
                curveTo(14.2f, 14.8f, 13.2f, 15.8f, 12f, 15.8f)
                curveTo(10.8f, 15.8f, 9.8f, 14.8f, 9.8f, 13.6f)
                curveTo(9.8f, 12.4f, 10.8f, 11.4f, 12f, 11.4f)
                close()
            }
        }
    }

    /** 生活 · 祥云新历 */
    val CloudCalendar: ImageVector by lazy {
        festivalIcon("SpringCloudCalendar") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(7f, 2.5f); lineTo(9f, 2.5f); lineTo(9f, 6f); lineTo(7f, 6f); close()
                moveTo(15f, 2.5f); lineTo(17f, 2.5f); lineTo(17f, 6f); lineTo(15f, 6f); close()
                moveTo(5f, 5f)
                lineTo(19f, 5f)
                curveTo(20.6f, 5f, 21.5f, 6f, 21.5f, 7.5f)
                lineTo(21.5f, 19f)
                curveTo(21.5f, 20.5f, 20.6f, 21.5f, 19f, 21.5f)
                lineTo(5f, 21.5f)
                curveTo(3.4f, 21.5f, 2.5f, 20.5f, 2.5f, 19f)
                lineTo(2.5f, 7.5f)
                curveTo(2.5f, 6f, 3.4f, 5f, 5f, 5f)
                close()
                moveTo(4.5f, 9f)
                lineTo(4.5f, 19.3f)
                lineTo(19.5f, 19.3f)
                lineTo(19.5f, 9f)
                close()
            }
            path(fill = SolidColor(Color.Black)) {
                moveTo(9f, 16.5f)
                curveTo(7.4f, 16.5f, 6.8f, 14.3f, 8.3f, 13.7f)
                curveTo(8.5f, 11.9f, 10.7f, 11.4f, 11.8f, 12.6f)
                curveTo(13.1f, 11.3f, 15.6f, 12f, 15.6f, 13.9f)
                curveTo(17f, 14.3f, 16.6f, 16.5f, 15f, 16.5f)
                close()
            }
        }
    }

    /** 我的 · 如意中国结 */
    val ChineseKnot: ImageVector by lazy {
        festivalIcon("SpringChineseKnot") {
            path(
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.7f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(12f, 3f); lineTo(12f, 6f)
                moveTo(12f, 17f); lineTo(12f, 21.2f)
                moveTo(9.4f, 18.8f); lineTo(10.6f, 21.2f)
                moveTo(14.6f, 18.8f); lineTo(13.4f, 21.2f)
            }
            path(fill = SolidColor(Color.Black)) {
                moveTo(12f, 5.8f)
                lineTo(17.8f, 11.6f)
                lineTo(12f, 17.4f)
                lineTo(6.2f, 11.6f)
                close()
                moveTo(12f, 9.1f)
                lineTo(9.5f, 11.6f)
                lineTo(12f, 14.1f)
                lineTo(14.5f, 11.6f)
                close()
            }
        }
    }

    /** 聊天 · 吉祥私语气泡 */
    val FestiveChat: ImageVector by lazy {
        festivalIcon("SpringFestiveChat") {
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
                moveTo(12f, 7.2f)
                lineTo(15.8f, 11f)
                lineTo(12f, 14.8f)
                lineTo(8.2f, 11f)
                close()
            }
        }
    }

    /** 纪念 · 同心结爱心 */
    val KnotHeart: ImageVector by lazy {
        festivalIcon("SpringKnotHeart") {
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
                moveTo(12f, 8.7f)
                lineTo(14.5f, 11.2f)
                lineTo(12f, 13.7f)
                lineTo(9.5f, 11.2f)
                close()
            }
        }
    }

    /** 设置 · 回纹八角窗花 */
    val FuGear: ImageVector by lazy {
        festivalIcon("SpringFuGear") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(8.2f, 3f); lineTo(15.8f, 3f); lineTo(15.8f, 6f); lineTo(18f, 6f)
                lineTo(18f, 8.2f); lineTo(21f, 8.2f); lineTo(21f, 15.8f); lineTo(18f, 15.8f)
                lineTo(18f, 18f); lineTo(15.8f, 18f); lineTo(15.8f, 21f); lineTo(8.2f, 21f)
                lineTo(8.2f, 18f); lineTo(6f, 18f); lineTo(6f, 15.8f); lineTo(3f, 15.8f)
                lineTo(3f, 8.2f); lineTo(6f, 8.2f); lineTo(6f, 6f); lineTo(8.2f, 6f); close()
                moveTo(12f, 7.6f); lineTo(16.4f, 12f); lineTo(12f, 16.4f); lineTo(7.6f, 12f); close()
            }
        }
    }

    /** 卡片与标题栏微装饰 · 迷你宫灯徽标 */
    val LanternEmblem: ImageVector by lazy {
        festivalIcon("SpringLanternEmblem") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(9.2f, 3.2f); lineTo(14.8f, 3.2f); lineTo(14.8f, 5f); lineTo(9.2f, 5f); close()
                moveTo(9.2f, 16.6f); lineTo(14.8f, 16.6f); lineTo(14.8f, 18.2f); lineTo(9.2f, 18.2f); close()
                moveTo(11.3f, 18.2f); lineTo(12.7f, 18.2f); lineTo(12.7f, 21.6f); lineTo(11.3f, 21.6f); close()
                moveTo(8.2f, 5.6f)
                lineTo(15.8f, 5.6f)
                curveTo(19f, 7.4f, 19.6f, 14.4f, 15.8f, 16f)
                lineTo(8.2f, 16f)
                curveTo(4.4f, 14.4f, 5f, 7.4f, 8.2f, 5.6f)
                close()
            }
        }
    }
}

/**
 * 情人节限定全站矢量图标集（24×24 视口，单色渲染配合主题色着墨）。
 * 围绕恋屿花屋、玫瑰花冠、礼袋、爱心日历、双心与情书构建。
 */
object ValentinesIcons {
    /** 此刻 · 玫瑰暖屋 */
    val LoveCabin: ImageVector by lazy {
        festivalIcon("ValentinesLoveCabin") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(12f, 3f)
                lineTo(3f, 10.6f)
                lineTo(4.8f, 12.2f)
                lineTo(6f, 11.2f)
                lineTo(6f, 20.5f)
                lineTo(18f, 20.5f)
                lineTo(18f, 11.2f)
                lineTo(19.2f, 12.2f)
                lineTo(21f, 10.6f)
                close()
                moveTo(12f, 17.5f)
                lineTo(11.1f, 16.7f)
                curveTo(9.4f, 15.2f, 8.4f, 14.1f, 8.4f, 12.7f)
                curveTo(8.4f, 11.4f, 9.4f, 10.6f, 10.5f, 10.6f)
                curveTo(11.2f, 10.6f, 11.7f, 10.9f, 12f, 11.4f)
                curveTo(12.3f, 10.9f, 12.8f, 10.6f, 13.5f, 10.6f)
                curveTo(14.6f, 10.6f, 15.6f, 11.4f, 15.6f, 12.7f)
                curveTo(15.6f, 14.1f, 14.6f, 15.2f, 12.9f, 16.7f)
                close()
            }
        }
    }

    /** 广场 · 绽放玫瑰 */
    val RoseBloom: ImageVector by lazy {
        festivalIcon("ValentinesRoseBloom") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(12f, 3f)
                curveTo(15.6f, 3f, 18.2f, 5.5f, 18.2f, 8.9f)
                curveTo(18.2f, 12.4f, 15.5f, 15f, 12f, 15f)
                curveTo(8.5f, 15f, 5.8f, 12.4f, 5.8f, 8.9f)
                curveTo(5.8f, 5.5f, 8.4f, 3f, 12f, 3f)
                close()
                moveTo(12f, 6.2f)
                curveTo(10.5f, 6.2f, 9.4f, 7.2f, 9.4f, 8.6f)
                curveTo(9.4f, 10f, 10.6f, 11f, 12f, 11f)
                curveTo(13.4f, 11f, 14.6f, 10f, 14.6f, 8.6f)
                curveTo(14.6f, 7.2f, 13.5f, 6.2f, 12f, 6.2f)
                close()
            }
            path(
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
            ) {
                moveTo(12f, 14.8f); lineTo(12f, 21.5f)
            }
            path(fill = SolidColor(Color.Black)) {
                moveTo(11.6f, 17.6f)
                curveTo(9f, 15.8f, 6.8f, 16.4f, 5.8f, 18.6f)
                curveTo(8.2f, 19.6f, 10.4f, 19.2f, 11.6f, 17.6f)
                close()
                moveTo(12.4f, 17.6f)
                curveTo(15f, 15.8f, 17.2f, 16.4f, 18.2f, 18.6f)
                curveTo(15.8f, 19.6f, 13.6f, 19.2f, 12.4f, 17.6f)
                close()
            }
        }
    }

    /** 账本 · 浪漫心礼 */
    val LoveGift: ImageVector by lazy {
        festivalIcon("ValentinesLoveGift") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(4f, 8.2f); lineTo(20f, 8.2f); lineTo(20f, 11.5f); lineTo(13f, 11.5f)
                lineTo(13f, 8.2f); lineTo(11f, 8.2f); lineTo(11f, 11.5f); lineTo(4f, 11.5f); close()
                moveTo(5f, 13f); lineTo(11f, 13f); lineTo(11f, 20.5f); lineTo(5f, 20.5f); close()
                moveTo(13f, 13f); lineTo(19f, 13f); lineTo(19f, 20.5f); lineTo(13f, 20.5f); close()
            }
            path(fill = SolidColor(Color.Black)) {
                moveTo(12f, 8.1f)
                lineTo(11.1f, 7.3f)
                curveTo(9f, 5.5f, 8f, 4.4f, 8f, 3.2f)
                curveTo(8f, 2.2f, 8.8f, 1.5f, 9.8f, 1.5f)
                curveTo(10.6f, 1.5f, 11.4f, 2f, 12f, 2.7f)
                curveTo(12.6f, 2f, 13.4f, 1.5f, 14.2f, 1.5f)
                curveTo(15.2f, 1.5f, 16f, 2.2f, 16f, 3.2f)
                curveTo(16f, 4.4f, 15f, 5.5f, 12.9f, 7.3f)
                close()
            }
        }
    }

    /** 生活 · 心动日历 */
    val HeartCalendar: ImageVector by lazy {
        festivalIcon("ValentinesHeartCalendar") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(7f, 2.5f); lineTo(9f, 2.5f); lineTo(9f, 6f); lineTo(7f, 6f); close()
                moveTo(15f, 2.5f); lineTo(17f, 2.5f); lineTo(17f, 6f); lineTo(15f, 6f); close()
                moveTo(5f, 5f)
                lineTo(19f, 5f)
                curveTo(20.6f, 5f, 21.5f, 6f, 21.5f, 7.5f)
                lineTo(21.5f, 19f)
                curveTo(21.5f, 20.5f, 20.6f, 21.5f, 19f, 21.5f)
                lineTo(5f, 21.5f)
                curveTo(3.4f, 21.5f, 2.5f, 20.5f, 2.5f, 19f)
                lineTo(2.5f, 7.5f)
                curveTo(2.5f, 6f, 3.4f, 5f, 5f, 5f)
                close()
                moveTo(4.5f, 9f)
                lineTo(4.5f, 19.3f)
                lineTo(19.5f, 19.3f)
                lineTo(19.5f, 9f)
                close()
            }
            path(fill = SolidColor(Color.Black)) {
                moveTo(12f, 17.6f)
                lineTo(11f, 16.7f)
                curveTo(9f, 15f, 7.9f, 13.8f, 7.9f, 12.4f)
                curveTo(7.9f, 11.1f, 8.9f, 10.2f, 10.1f, 10.2f)
                curveTo(10.9f, 10.2f, 11.6f, 10.6f, 12f, 11.2f)
                curveTo(12.4f, 10.6f, 13.1f, 10.2f, 13.9f, 10.2f)
                curveTo(15.1f, 10.2f, 16.1f, 11.1f, 16.1f, 12.4f)
                curveTo(16.1f, 13.8f, 15f, 15f, 13f, 16.7f)
                close()
            }
        }
    }

    /** 我的 · 爱神羽翼心 */
    val CupidHeart: ImageVector by lazy {
        festivalIcon("ValentinesCupidHeart") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(12f, 20f)
                lineTo(10.5f, 18.6f)
                curveTo(6.2f, 14.8f, 3.5f, 12.2f, 3.5f, 9f)
                curveTo(3.5f, 6.4f, 5.5f, 4.5f, 7.9f, 4.5f)
                curveTo(9.5f, 4.5f, 11f, 5.3f, 12f, 6.6f)
                curveTo(13f, 5.3f, 14.5f, 4.5f, 16.1f, 4.5f)
                curveTo(18.5f, 4.5f, 20.5f, 6.4f, 20.5f, 9f)
                curveTo(20.5f, 12.2f, 17.8f, 14.8f, 13.5f, 18.6f)
                close()
            }
            path(
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.8f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            ) {
                moveTo(2.4f, 19.2f); lineTo(21.4f, 4.2f)
                moveTo(18.1f, 3.8f); lineTo(21.6f, 4.1f); lineTo(20.8f, 7.6f)
            }
        }
    }

    /** 聊天 · 封蜡情书 */
    val LoveLetter: ImageVector by lazy {
        festivalIcon("ValentinesLoveLetter") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(3.5f, 5.5f)
                lineTo(20.5f, 5.5f)
                curveTo(21.6f, 5.5f, 22.2f, 6.3f, 22.2f, 7.4f)
                lineTo(22.2f, 16.8f)
                curveTo(22.2f, 17.9f, 21.4f, 18.7f, 20.3f, 18.7f)
                lineTo(3.7f, 18.7f)
                curveTo(2.6f, 18.7f, 1.8f, 17.9f, 1.8f, 16.8f)
                lineTo(1.8f, 7.4f)
                curveTo(1.8f, 6.3f, 2.4f, 5.5f, 3.5f, 5.5f)
                close()
                moveTo(3.8f, 7.7f)
                lineTo(12f, 13.4f)
                lineTo(20.2f, 7.7f)
                lineTo(18.9f, 7.3f)
                lineTo(12f, 11.7f)
                lineTo(5.1f, 7.3f)
                close()
            }
        }
    }

    /** 纪念 · 依偎双心 */
    val DoubleHeart: ImageVector by lazy {
        festivalIcon("ValentinesDoubleHeart") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(9.4f, 19.6f)
                lineTo(8.2f, 18.5f)
                curveTo(4.4f, 15.1f, 2f, 12.8f, 2f, 10f)
                curveTo(2f, 7.8f, 3.7f, 6.2f, 5.9f, 6.2f)
                curveTo(7.3f, 6.2f, 8.6f, 6.9f, 9.4f, 8f)
                curveTo(10.2f, 6.9f, 11.5f, 6.2f, 12.9f, 6.2f)
                curveTo(15.1f, 6.2f, 16.8f, 7.8f, 16.8f, 10f)
                curveTo(16.8f, 12.8f, 14.4f, 15.1f, 10.6f, 18.5f)
                close()
            }
            path(fill = SolidColor(Color.Black)) {
                moveTo(16.6f, 13.4f)
                lineTo(15.9f, 12.8f)
                curveTo(13.6f, 10.7f, 12.1f, 9.3f, 12.1f, 7.6f)
                curveTo(12.1f, 6.2f, 13.2f, 5.2f, 14.5f, 5.2f)
                curveTo(15.4f, 5.2f, 16.1f, 5.6f, 16.6f, 6.3f)
                curveTo(17.1f, 5.6f, 17.8f, 5.2f, 18.7f, 5.2f)
                curveTo(20f, 5.2f, 21.1f, 6.2f, 21.1f, 7.6f)
                curveTo(21.1f, 9.3f, 19.6f, 10.7f, 17.3f, 12.8f)
                close()
            }
        }
    }

    /** 设置 · 柔心花环 */
    val HeartFlowerGear: ImageVector by lazy {
        festivalIcon("ValentinesHeartFlowerGear") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(12f, 2.8f)
                curveTo(13.6f, 2.8f, 14.8f, 4.1f, 14.8f, 5.6f)
                curveTo(16.4f, 4.8f, 18.1f, 5.1f, 19.2f, 6.3f)
                curveTo(20.2f, 7.5f, 20.1f, 9.3f, 19f, 10.6f)
                curveTo(20.6f, 11.2f, 21.5f, 12.8f, 21f, 14.5f)
                curveTo(20.5f, 16.1f, 19f, 17f, 17.4f, 16.7f)
                curveTo(17.7f, 18.3f, 16.8f, 19.9f, 15.2f, 20.5f)
                curveTo(13.6f, 21.1f, 11.9f, 20.4f, 11.2f, 18.9f)
                curveTo(10.5f, 20.4f, 8.8f, 21.1f, 7.2f, 20.5f)
                curveTo(5.6f, 19.9f, 4.7f, 18.3f, 5f, 16.7f)
                curveTo(3.4f, 17f, 1.9f, 16.1f, 1.4f, 14.5f)
                curveTo(0.9f, 12.8f, 1.8f, 11.2f, 3.4f, 10.6f)
                curveTo(2.3f, 9.3f, 2.2f, 7.5f, 3.2f, 6.3f)
                curveTo(4.3f, 5.1f, 6f, 4.8f, 7.6f, 5.6f)
                curveTo(7.6f, 4.1f, 8.8f, 2.8f, 10.4f, 2.8f)
                curveTo(11f, 2.8f, 11.5f, 3f, 12f, 3.4f)
                close()
                moveTo(12f, 14.8f)
                lineTo(11.3f, 14.2f)
                curveTo(9.8f, 12.8f, 8.9f, 11.9f, 8.9f, 10.7f)
                curveTo(8.9f, 9.7f, 9.7f, 9f, 10.6f, 9f)
                curveTo(11.2f, 9f, 11.7f, 9.3f, 12f, 9.8f)
                curveTo(12.3f, 9.3f, 12.8f, 9f, 13.4f, 9f)
                curveTo(14.3f, 9f, 15.1f, 9.7f, 15.1f, 10.7f)
                curveTo(15.1f, 11.9f, 14.2f, 12.8f, 12.7f, 14.2f)
                close()
            }
        }
    }

    /** 卡片与标题栏微装饰 · 玫瑰花瓣微标 */
    val RoseEmblem: ImageVector by lazy {
        festivalIcon("ValentinesRoseEmblem") {
            path(fill = SolidColor(Color.Black)) {
                moveTo(12f, 20.2f)
                lineTo(10.6f, 18.9f)
                curveTo(6.2f, 14.9f, 3.4f, 12.2f, 3.4f, 8.9f)
                curveTo(3.4f, 6.2f, 5.5f, 4.2f, 8f, 4.2f)
                curveTo(9.6f, 4.2f, 11f, 5f, 12f, 6.3f)
                curveTo(13f, 5f, 14.4f, 4.2f, 16f, 4.2f)
                curveTo(18.5f, 4.2f, 20.6f, 6.2f, 20.6f, 8.9f)
                curveTo(20.6f, 12.2f, 17.8f, 14.9f, 13.4f, 18.9f)
                close()
            }
            path(fill = SolidColor(Color.Black)) {
                moveTo(19f, 2.2f)
                lineTo(19.6f, 3.9f)
                lineTo(21.3f, 4.5f)
                lineTo(19.6f, 5.1f)
                lineTo(19f, 6.8f)
                lineTo(18.4f, 5.1f)
                lineTo(16.7f, 4.5f)
                lineTo(18.4f, 3.9f)
                close()
            }
        }
    }
}

/** 头像右上角春节红金小宫灯角标，采用 drawWithCache 缓存画笔实现零绘制分配。 */
@Composable
fun LanternOverlay(modifier: Modifier = Modifier): Unit {
    Box(
        modifier.drawWithCache {
            val w = size.width
            val h = size.height
            val bodyBrush = Brush.radialGradient(
                listOf(Color(0xFFFFB15E), Color(0xFFD62229), Color(0xFF9C1219)),
                center = Offset(w * 0.44f, h * 0.46f),
                radius = w * 0.45f,
            )
            onDrawBehind {
                // 顶部挂绳
                drawLine(
                    color = Color(0xFFD99A26),
                    start = Offset(w * 0.50f, h * 0.04f),
                    end = Offset(w * 0.50f, h * 0.22f),
                    strokeWidth = w * 0.07f,
                    cap = StrokeCap.Round,
                )
                // 灯笼红金灯体
                drawOval(
                    brush = bodyBrush,
                    topLeft = Offset(w * 0.14f, h * 0.22f),
                    size = androidx.compose.ui.geometry.Size(w * 0.72f, h * 0.54f),
                )
                // 金帽与金底
                drawLine(
                    color = Color(0xFFF3C65F),
                    start = Offset(w * 0.34f, h * 0.22f),
                    end = Offset(w * 0.66f, h * 0.22f),
                    strokeWidth = h * 0.09f,
                    cap = StrokeCap.Round,
                )
                drawLine(
                    color = Color(0xFFF3C65F),
                    start = Offset(w * 0.36f, h * 0.76f),
                    end = Offset(w * 0.64f, h * 0.76f),
                    strokeWidth = h * 0.09f,
                    cap = StrokeCap.Round,
                )
                // 底部金穗
                drawLine(
                    color = Color(0xFFE6AD3A),
                    start = Offset(w * 0.50f, h * 0.79f),
                    end = Offset(w * 0.50f, h * 0.96f),
                    strokeWidth = w * 0.08f,
                    cap = StrokeCap.Round,
                )
            }
        },
    )
}

/** 头像右上角情人节柔粉玫瑰心角标，采用 drawWithCache 缓存路径与渐变实现零绘制分配。 */
@Composable
fun RoseHeartOverlay(modifier: Modifier = Modifier): Unit {
    Box(
        modifier.drawWithCache {
            val w = size.width
            val h = size.height
            val heart = Path().apply {
                moveTo(w * 0.50f, h * 0.88f)
                cubicTo(w * 0.14f, h * 0.62f, w * 0.08f, h * 0.28f, w * 0.30f, h * 0.18f)
                cubicTo(w * 0.42f, h * 0.13f, w * 0.49f, h * 0.24f, w * 0.50f, h * 0.30f)
                cubicTo(w * 0.51f, h * 0.24f, w * 0.58f, h * 0.13f, w * 0.70f, h * 0.18f)
                cubicTo(w * 0.92f, h * 0.28f, w * 0.86f, h * 0.62f, w * 0.50f, h * 0.88f)
                close()
            }
            val roseBrush = Brush.linearGradient(
                listOf(Color(0xFFFF98BE), Color(0xFFD6296C)),
                start = Offset(w * 0.2f, h * 0.15f),
                end = Offset(w * 0.85f, h * 0.88f),
            )
            onDrawBehind {
                drawPath(path = heart, brush = roseBrush)
                // 珠光左上高光点
                drawCircle(
                    color = Color(0xD9FFF5F9),
                    radius = w * 0.09f,
                    center = Offset(w * 0.31f, h * 0.34f),
                )
                drawCircle(
                    color = Color(0xFFFFE5B4),
                    radius = w * 0.06f,
                    center = Offset(w * 0.82f, h * 0.22f),
                )
            }
        },
    )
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

@Preview(showBackground = true)
@Composable
private fun NewYearIconsPreview(): Unit {
    Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(NewYearIcons.ClockTower, null, Modifier.size(24.dp), tint = Color(0xFFC8284B))
        Icon(NewYearIcons.FireworkBurst, null, Modifier.size(24.dp), tint = Color(0xFFB57C18))
        Icon(NewYearIcons.LuckyPouch, null, Modifier.size(24.dp), tint = Color(0xFFC8284B))
        Icon(NewYearIcons.NewCalendar, null, Modifier.size(24.dp), tint = Color(0xFFB57C18))
        Icon(NewYearIcons.StarCrown, null, Modifier.size(24.dp), tint = Color(0xFFC8284B))
        Icon(NewYearIcons.FestiveChat, null, Modifier.size(24.dp), tint = Color(0xFFC8284B))
        Icon(NewYearIcons.FireworkHeart, null, Modifier.size(24.dp), tint = Color(0xFFD94A6E))
        Icon(NewYearIcons.CompassStar, null, Modifier.size(24.dp), tint = Color(0xFFB57C18))
        Icon(NewYearIcons.StarburstEmblem, null, Modifier.size(24.dp), tint = Color(0xFFB57C18))
        StarCrownOverlay(Modifier.size(24.dp))
    }
}

@Preview(showBackground = true)
@Composable
private fun SpringFestivalIconsPreview(): Unit {
    Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(SpringFestivalIcons.PavilionHome, null, Modifier.size(24.dp), tint = Color(0xFFC81D25))
        Icon(SpringFestivalIcons.LanternGlow, null, Modifier.size(24.dp), tint = Color(0xFFC81D25))
        Icon(SpringFestivalIcons.RedEnvelope, null, Modifier.size(24.dp), tint = Color(0xFFC98A16))
        Icon(SpringFestivalIcons.CloudCalendar, null, Modifier.size(24.dp), tint = Color(0xFFC98A16))
        Icon(SpringFestivalIcons.ChineseKnot, null, Modifier.size(24.dp), tint = Color(0xFFC81D25))
        Icon(SpringFestivalIcons.FestiveChat, null, Modifier.size(24.dp), tint = Color(0xFFC81D25))
        Icon(SpringFestivalIcons.KnotHeart, null, Modifier.size(24.dp), tint = Color(0xFFE0533C))
        Icon(SpringFestivalIcons.FuGear, null, Modifier.size(24.dp), tint = Color(0xFFC98A16))
        Icon(SpringFestivalIcons.LanternEmblem, null, Modifier.size(24.dp), tint = Color(0xFFC81D25))
        LanternOverlay(Modifier.size(24.dp))
    }
}

@Preview(showBackground = true)
@Composable
private fun ValentinesIconsPreview(): Unit {
    Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(ValentinesIcons.LoveCabin, null, Modifier.size(24.dp), tint = Color(0xFFD6296C))
        Icon(ValentinesIcons.RoseBloom, null, Modifier.size(24.dp), tint = Color(0xFFD6296C))
        Icon(ValentinesIcons.LoveGift, null, Modifier.size(24.dp), tint = Color(0xFFC27488))
        Icon(ValentinesIcons.HeartCalendar, null, Modifier.size(24.dp), tint = Color(0xFFD6296C))
        Icon(ValentinesIcons.CupidHeart, null, Modifier.size(24.dp), tint = Color(0xFFE8437F))
        Icon(ValentinesIcons.LoveLetter, null, Modifier.size(24.dp), tint = Color(0xFFD6296C))
        Icon(ValentinesIcons.DoubleHeart, null, Modifier.size(24.dp), tint = Color(0xFFE8437F))
        Icon(ValentinesIcons.HeartFlowerGear, null, Modifier.size(24.dp), tint = Color(0xFFC27488))
        Icon(ValentinesIcons.RoseEmblem, null, Modifier.size(24.dp), tint = Color(0xFFD6296C))
        RoseHeartOverlay(Modifier.size(24.dp))
    }
}
