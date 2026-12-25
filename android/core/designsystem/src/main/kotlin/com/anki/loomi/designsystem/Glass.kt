package com.anki.loomi.designsystem

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.PointMode
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

import com.anki.loomi.model.*
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import com.mikepenz.markdown.m3.Markdown
import dev.chrisbanes.haze.*
import dev.chrisbanes.haze.blur.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.random.Random

val LocalTheme: ProvidableCompositionLocal<ThemeConfig> = compositionLocalOf { ThemeConfig() }
val LocalFestival: ProvidableCompositionLocal<ActiveFestival?> = compositionLocalOf { null }
val LocalMember: ProvidableCompositionLocal<Membership> = compositionLocalOf { Membership() }
val LocalMediaLoader: ProvidableCompositionLocal<(String) -> File?> = compositionLocalOf { { null } }
/** 聊天图片列表只取缩略图，点击时交给消息宿主按原始 ID 加载大图。 */
val LocalInlineMediaOpen: ProvidableCompositionLocal<((String) -> Unit)?> = compositionLocalOf { null }
/** 仅聊天宿主提供图片长按菜单。其他 Markdown 预览沿用单击行为。 */
val LocalInlineMediaLongClick: ProvidableCompositionLocal<((String) -> Unit)?> = compositionLocalOf { null }
val LocalInlineProgress: ProvidableCompositionLocal<Map<String, Int>> = compositionLocalOf { emptyMap() }
val LocalMyAvatarFile: ProvidableCompositionLocal<File?> = compositionLocalOf { null }
val LocalPartnerAvatarFile: ProvidableCompositionLocal<File?> = compositionLocalOf { null }
private val LocalGlass = staticCompositionLocalOf { HazeState() }

/** 依次为主色、辅助色、心动色、云母渐变起止色。 */
private fun colors(preset: Preset, dark: Boolean): List<Color> = when (preset) {
    Preset.Sakura -> if (dark) listOf(Color(0xFFFF7EB6), Color(0xFFB794F4), Color(0xFFFF6B8B), Color(0xFF1F1221), Color(0xFF17132B))
        else listOf(Color(0xFFD9468F), Color(0xFF8B5CF6), Color(0xFFF43F5E), Color(0xFFFFF0F6), Color(0xFFF3EEFF))
    Preset.Sky -> if (dark) listOf(Color(0xFF4CC2FF), Color(0xFF8B9EFF), Color(0xFFFF759F), Color(0xFF0F1726), Color(0xFF1D162B))
        else listOf(Color(0xFF0078D4), Color(0xFF4F6BED), Color(0xFFE84D7A), Color(0xFFE9F2FF), Color(0xFFFCEEF5))
    Preset.Mint -> if (dark) listOf(Color(0xFF3FE0C5), Color(0xFF60A5FA), Color(0xFFFF75A8), Color(0xFF0B1D1E), Color(0xFF111A2E))
        else listOf(Color(0xFF0F9D8A), Color(0xFF2563EB), Color(0xFFEC4899), Color(0xFFE6FAF6), Color(0xFFEEF4FF))
    Preset.Amber -> if (dark) listOf(Color(0xFFF6AD55), Color(0xFFFBBF24), Color(0xFFFF85A6), Color(0xFF1F1811), Color(0xFF24151D))
        else listOf(Color(0xFFC96A1B), Color(0xFFB45309), Color(0xFFD9467A), Color(0xFFFFF5EA), Color(0xFFFCEFF3))
}

/** 预设只替换品牌色和云母色，语义色跟随实际明暗模式。 */
@Immutable
data class FluentPalette(
    val primary: Color, val secondary: Color, val loveAccent: Color,
    val micaStart: Color, val micaEnd: Color, val acrylicSurface: Color, val cardSurface: Color,
    val textPrimary: Color, val textSecondary: Color, val success: Color, val warning: Color,
    val danger: Color, val borderHighlight: Color = Color.White,
    val dark: Boolean = false,
)

/** 根据主色与明暗模式推导出和谐的微软云母毛玻璃色板。默认 Sakura 未自定义时精确匹配核准色板。 */
fun fluentPalette(config: ThemeConfig, dark: Boolean): FluentPalette =
    fluentPalette(config, dark, festival = null)

/** 叠加节日限定主题色板，不篡改用户已保存的个人 [ThemeConfig]。 */
fun fluentPalette(config: ThemeConfig, dark: Boolean, festival: ActiveFestival?): FluentPalette {
    when (festival?.id) {
        FestivalId.Christmas -> return if (dark) FluentPalette(
            primary = Color(0xFFFF6B78),
            secondary = Color(0xFF3E9E75),
            loveAccent = Color(0xFFF5C469),
            micaStart = Color(0xFF1D1016),
            micaEnd = Color(0xFF0E1D18),
            acrylicSurface = Color(0xFF1E242B),
            cardSurface = Color(0xFF262D35),
            textPrimary = Color(0xFFF4F6FA),
            textSecondary = Color(0xFFB4BECB),
            success = Color(0xFF54B054),
            warning = Color(0xFFFAA06B),
            danger = Color(0xFFFF6B78),
            borderHighlight = Color.White,
            dark = true,
        ) else FluentPalette(
            primary = Color(0xFFC42838),
            secondary = Color(0xFF1E6B4B),
            loveAccent = Color(0xFFC88A2B),
            micaStart = Color(0xFFFBF1EC),
            micaEnd = Color(0xFFEEF4EE),
            acrylicSurface = Color(0xFFFAF6F3),
            cardSurface = Color(0xFFFFFBF8),
            textPrimary = Color(0xFF292E38),
            textSecondary = Color(0xFF5A6475),
            success = Color(0xFF1E6B4B),
            warning = Color(0xFFC87A19),
            danger = Color(0xFFC50F1F),
            borderHighlight = Color.White,
            dark = false,
        )
        FestivalId.NewYear -> return if (dark) FluentPalette(
            primary = Color(0xFFF5C96B),
            secondary = Color(0xFFFF6B8B),
            loveAccent = Color(0xFFFF8866),
            micaStart = Color(0xFF121226),
            micaEnd = Color(0xFF241328),
            acrylicSurface = Color(0xFF1D1D33),
            cardSurface = Color(0xFF262640),
            textPrimary = Color(0xFFF7F5FA),
            textSecondary = Color(0xFFB8B4CC),
            success = Color(0xFF54B054),
            warning = Color(0xFFFAA06B),
            danger = Color(0xFFFF6B78),
            borderHighlight = Color.White,
            dark = true,
        ) else FluentPalette(
            primary = Color(0xFFC8284B),
            secondary = Color(0xFFB57C18),
            loveAccent = Color(0xFFD94A6E),
            micaStart = Color(0xFFFFF5E8),
            micaEnd = Color(0xFFFCEEF2),
            acrylicSurface = Color(0xFFFCF7F0),
            cardSurface = Color(0xFFFFFCF7),
            textPrimary = Color(0xFF282530),
            textSecondary = Color(0xFF615B6C),
            success = Color(0xFF1F7A53),
            warning = Color(0xFFC87A19),
            danger = Color(0xFFC50F1F),
            borderHighlight = Color.White,
            dark = false,
        )
        FestivalId.SpringFestival -> return if (dark) FluentPalette(
            primary = Color(0xFFFFCA5C),
            secondary = Color(0xFFFF5E57),
            loveAccent = Color(0xFFFF9654),
            micaStart = Color(0xFF210D10),
            micaEnd = Color(0xFF2B170E),
            acrylicSurface = Color(0xFF281619),
            cardSurface = Color(0xFF331D20),
            textPrimary = Color(0xFFFAF4EE),
            textSecondary = Color(0xFFCBB6B0),
            success = Color(0xFF54B054),
            warning = Color(0xFFFAA06B),
            danger = Color(0xFFFF6B78),
            borderHighlight = Color.White,
            dark = true,
        ) else FluentPalette(
            primary = Color(0xFFC81D25),
            secondary = Color(0xFFC98A16),
            loveAccent = Color(0xFFE0533C),
            micaStart = Color(0xFFFFF4E6),
            micaEnd = Color(0xFFFDECE5),
            acrylicSurface = Color(0xFFFDF6EE),
            cardSurface = Color(0xFFFFFBF5),
            textPrimary = Color(0xFF2B2120),
            textSecondary = Color(0xFF6B5854),
            success = Color(0xFF1F7A53),
            warning = Color(0xFFC87A19),
            danger = Color(0xFFC50F1F),
            borderHighlight = Color.White,
            dark = false,
        )
        FestivalId.Valentines -> return if (dark) FluentPalette(
            primary = Color(0xFFFF7AA8),
            secondary = Color(0xFFF2B8C6),
            loveAccent = Color(0xFFFF5C8A),
            micaStart = Color(0xFF220E19),
            micaEnd = Color(0xFF1B1024),
            acrylicSurface = Color(0xFF2B1723),
            cardSurface = Color(0xFF351E2C),
            textPrimary = Color(0xFFFCF3F7),
            textSecondary = Color(0xFFCBB2BF),
            success = Color(0xFF54B054),
            warning = Color(0xFFFAA06B),
            danger = Color(0xFFFF6B78),
            borderHighlight = Color.White,
            dark = true,
        ) else FluentPalette(
            primary = Color(0xFFD6296C),
            secondary = Color(0xFFC27488),
            loveAccent = Color(0xFFE8437F),
            micaStart = Color(0xFFFFF0F5),
            micaEnd = Color(0xFFFBE9F0),
            acrylicSurface = Color(0xFFFEF5F8),
            cardSurface = Color(0xFFFFFAFC),
            textPrimary = Color(0xFF2D2028),
            textSecondary = Color(0xFF6E5563),
            success = Color(0xFF1F7A53),
            warning = Color(0xFFC87A19),
            danger = Color(0xFFC50F1F),
            borderHighlight = Color.White,
            dark = false,
        )
        null -> Unit
    }
    if (config.primary == null && config.preset == Preset.Sakura) {
        return if (dark) FluentPalette(
            primary = Color(0xFFEE5899),
            secondary = Color(0xFF514E56),
            loveAccent = Color(0xFFC64E68),
            micaStart = Color(0xFF1F1221),
            micaEnd = Color(0xFF17132B),
            acrylicSurface = Color(0xFF1F2636),
            cardSurface = Color(0xFF262E40),
            textPrimary = Color(0xFFF4F6FA),
            textSecondary = Color(0xFFA8B3C7),
            success = Color(0xFF54B054),
            warning = Color(0xFFFAA06B),
            danger = Color(0xFFFF6B78),
            borderHighlight = Color.White,
            dark = true,
        ) else FluentPalette(
            primary = Color(0xFFB63E7A),
            secondary = Color(0xFFDF9677),
            loveAccent = Color(0xFF913B49),
            micaStart = Color(0xFFCFBFC5),
            micaEnd = Color(0xFFE6DBFF),
            acrylicSurface = Color(0xFFF0F0F0),
            cardSurface = Color(0xFFF8FBFF),
            textPrimary = Color(0xFF292E38),
            textSecondary = Color(0xFF5A6475),
            success = Color(0xFF057A05),
            warning = Color(0xFFD83B01),
            danger = Color(0xFFC50F1F),
            borderHighlight = Color.White,
            dark = false,
        )
    }

    val base = config.primary?.let { Color(it) } ?: colors(config.preset, dark)[0]
    val hsv = FloatArray(3)
    android.graphics.Color.colorToHSV(
        android.graphics.Color.argb(
            255,
            (base.red * 255).toInt(),
            (base.green * 255).toInt(),
            (base.blue * 255).toInt(),
        ),
        hsv,
    )
    val hue = hsv[0]
    val sat = hsv[1].coerceIn(0.32f, 0.88f)
    fun hslColor(h: Float, s: Float, l: Float): Color =
        Color(androidx.core.graphics.ColorUtils.HSLToColor(floatArrayOf(((h % 360f) + 360f) % 360f, s.coerceIn(0f, 1f), l.coerceIn(0f, 1f))))

    return if (dark) {
        val p = hslColor(hue, (sat * 0.95f).coerceAtLeast(0.55f), 0.68f)
        val sec = hslColor(hue + 28f, 0.42f, 0.56f)
        val love = hslColor((hue - 18f), 0.72f, 0.62f)
        val mStart = hslColor(hue, 0.28f, 0.10f)
        val mEnd = hslColor(hue + 36f, 0.34f, 0.13f)
        FluentPalette(
            primary = p, secondary = sec, loveAccent = love,
            micaStart = mStart, micaEnd = mEnd,
            acrylicSurface = Color(0xFF1F2636), cardSurface = Color(0xFF262E40),
            textPrimary = Color(0xFFF4F6FA), textSecondary = Color(0xFFA8B3C7),
            success = Color(0xFF54B054), warning = Color(0xFFFAA06B), danger = Color(0xFFFF6B78),
            borderHighlight = Color.White, dark = true,
        )
    } else {
        val p = hslColor(hue, sat, 0.46f)
        val sec = hslColor(hue + 30f, (sat * 0.72f).coerceIn(0.35f, 0.75f), 0.64f)
        val love = hslColor(hue - 18f, (sat * 0.85f).coerceIn(0.45f, 0.82f), 0.44f)
        val mStart = hslColor(hue, 0.24f, 0.83f)
        val mEnd = hslColor(hue + 38f, 0.36f, 0.90f)
        FluentPalette(
            primary = p, secondary = sec, loveAccent = love,
            micaStart = mStart, micaEnd = mEnd,
            acrylicSurface = Color(0xFFF0F0F0), cardSurface = Color(0xFFF8FBFF),
            textPrimary = Color(0xFF292E38), textSecondary = Color(0xFF5A6475),
            success = Color(0xFF057A05), warning = Color(0xFFD83B01), danger = Color(0xFFC50F1F),
            borderHighlight = Color.White, dark = false,
        )
    }
}

val LocalFluentPalette: ProvidableCompositionLocal<FluentPalette> = compositionLocalOf {
    fluentPalette(ThemeConfig(), false)
}

/** 保留系统字体倍率，页面与弹层共享同一套颜色，支持设置页自定义主题色、明暗模式与节日限定主题覆盖。 */
@Composable
fun FluentGlassTheme(
    config: ThemeConfig = ThemeConfig(),
    festival: ActiveFestival? = null,
    content: @Composable () -> Unit,
): Unit {
    val dark = when (config.mode) {
        Mode.Light -> false
        Mode.Dark -> true
        Mode.System -> isSystemInDarkTheme()
    }
    val p = remember(config.preset, config.primary, config.accent, dark, festival?.id) {
        fluentPalette(config, dark, festival)
    }
    val scheme = remember(p) {
        val base = if (dark) darkColorScheme() else lightColorScheme()
        base.copy(primary = p.primary, secondary = p.secondary, tertiary = p.loveAccent,
            background = p.micaStart, onBackground = p.textPrimary, onSurface = p.textPrimary,
            surface = p.acrylicSurface, surfaceVariant = p.cardSurface,
            onSurfaceVariant = p.textSecondary, error = p.danger,
            primaryContainer = p.primary.copy(.16f), onPrimaryContainer = p.textPrimary)
    }
    val density = LocalDensity.current
    CompositionLocalProvider(LocalTheme provides config,
        LocalFestival provides festival,
        LocalFluentPalette provides p, LocalContentColor provides p.textPrimary,
        LocalDensity provides Density(density.density, density.fontScale * config.font)) {
        MaterialTheme(colorScheme = scheme, shapes = Shapes(extraLarge = RoundedCornerShape(23.dp)),
            typography = Typography(bodyLarge = TextStyle(fontSize = 14.sp, lineHeight = 21.7.sp),
                bodyMedium = TextStyle(fontSize = 13.sp, lineHeight = 20.sp))) {
            MicaBackdrop(Modifier.fillMaxSize(), content)
        }
    }
}

/** 每个导航条目在不透明云母底色上独立采样，即使转场重叠也不会模糊到其他页面。 */
@Composable
fun MicaBackdrop(modifier: Modifier = Modifier, content: @Composable () -> Unit): Unit {
    val p = LocalFluentPalette.current
    val festival = LocalFestival.current
    val haze = rememberHazeState()
    CompositionLocalProvider(LocalGlass provides haze) {
        Box(modifier) {
            Box(Modifier.matchParentSize().hazeSource(haze)) {
                Canvas(Modifier.fillMaxSize()) {
                    drawRect(Brush.linearGradient(listOf(p.micaStart, p.micaEnd),
                        end = Offset(size.width * .58f, size.height)))
                    fun glow(color: Color, x: Float, y: Float, radius: Float) {
                        drawRect(Brush.radialGradient(listOf(color, color.copy(alpha = 0f)),
                            Offset(size.width * x, size.height * y), size.maxDimension * radius))
                    }
                    glow(p.primary.copy(.26f), .18f, .15f, .48f)
                    glow(p.loveAccent.copy(.24f), .86f, .22f, .44f)
                    glow(p.secondary.copy(.22f), .60f, .82f, .50f)
                }
                if (festival != null) {
                    FestivalBackdropLayer(festivalId = festival.id, dark = p.dark, animate = true, modifier = Modifier.fillMaxSize())
                }
            }
            content()
        }
    }
}

internal fun glassAlpha(tint: Float, legacy: Boolean): Float =
    if (legacy) (tint + .22f).coerceAtMost(.97f) else tint

/** 背景与内容分层，阴影在裁切外。旧系统以单次批量绘点模拟磨砂纹理。 */
@Composable
fun GlassSurface(
    modifier: Modifier = Modifier, pill: Boolean = false,
    shape: Shape = RoundedCornerShape(if (pill) 999.dp else LocalTheme.current.card.dp),
    overlay: Brush? = null, accentColor: Color? = null, content: @Composable () -> Unit,
): Unit {
    val config = LocalTheme.current
    val haze = LocalGlass.current
    val p = LocalFluentPalette.current
    val legacy = Build.VERSION.SDK_INT < 31 || LocalInspectionMode.current
    val shadow = Color(0xFF0A1222).copy(if (p.dark) .28f else .11f)
    val rim = Brush.verticalGradient(listOf(p.borderHighlight.copy(.32f), p.borderHighlight.copy(.18f)))
    val effect = if (!legacy && config.blur > 0f) Modifier.hazeBlur(
        HazeInput.Sources(haze), HazeBlurStyle {
            blurRadius(config.blur.dp)
            noiseFactor(.06f)
            backgroundColor(p.acrylicSurface)
        }) else Modifier
    Box(modifier.shadow(if (pill) 10.dp else 8.dp, shape, false, shadow, shadow)
        .clip(shape).then(effect)
        .background(p.acrylicSurface.copy(glassAlpha(config.tint, legacy)))
        .then(if (overlay == null) Modifier else Modifier.background(overlay))
        .then(if (accentColor == null) Modifier else Modifier.drawBehind {
            drawRect(accentColor, size = Size(4.dp.toPx(), size.height))
        })
        .border(1.dp, rim, shape)
        .drawWithCache {
            val random = Random(17)
            val points = List(if (legacy) (size.width * size.height / 35).toInt().coerceAtMost(12000) else 0) {
                Offset(random.nextFloat() * size.width, random.nextFloat() * size.height)
            }
            onDrawBehind {
                if (legacy) drawPoints(points, PointMode.Points, Color.Gray.copy(.063f), strokeWidth = 2f)
            }
        }) { content() }
}

/** 统一卡片内距和标题，允许业务页提供动态标题栏。 */
@Composable
fun GlassCard(title: String, tag: String, modifier: Modifier = Modifier, overlay: Brush? = null,
    accentColor: Color? = null, content: @Composable ColumnScope.() -> Unit): Unit {
    GlassSurface(modifier.fillMaxWidth().testTag(tag), overlay = overlay, accentColor = accentColor) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            if (title.isNotBlank()) Heading(title)
            content()
        }
    }
}

/** 恋爱状态、基金与纪念日共用的渐变横幅。 */
@Composable
fun HeroGlassCard(tag: String, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit): Unit {
    val p = LocalFluentPalette.current
    val festivalId = LocalFestival.current?.id
    GlassSurface(
        modifier.fillMaxWidth().testTag(tag),
        overlay = Brush.linearGradient(
            listOf(
                p.primary.copy(if (festivalId != null) .24f else .22f),
                p.loveAccent.copy(if (festivalId != null) .22f else .20f),
            ),
        ),
    ) {
        Box(Modifier.fillMaxWidth()) {
            if (festivalId != null) {
                Icon(
                    imageVector = festivalId.emblemIcon(),
                    contentDescription = null,
                    modifier = Modifier.align(Alignment.TopEnd).padding(10.dp).size(22.dp),
                    tint = p.loveAccent.copy(alpha = 0.55f),
                )
            }
            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(9.dp), content = content)
        }
    }
}

@Composable
fun Actions(content: @Composable RowScope.() -> Unit): Unit {
    Row(Modifier.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp),
        Alignment.CenterVertically, content)
}

/** 保留已有媒体控件调用入口。 */
@Composable
fun Action(label: String, tag: String, enabled: Boolean = true, onClick: () -> Unit): Unit =
    FluentButton(label, ButtonStyle.Tonal, modifier = Modifier.testTag(tag), enabled = enabled, onClick = onClick)

/** 简短纯文本同步排版，避免异步解析时气泡和表态按钮跳位。支持内嵌 loomi://media/<id> 图文混排与点击放大。 */
private val plainText = Regex("[\\p{L}\\p{N} ，。？！、！]+")
private val mdMediaPattern = Regex("""!\[([^\]]*)\]\(loomi://media/([a-zA-Z0-9_-]+|local:\[图片[0-9]+\])\)""")

@Composable
fun LoomiMarkdown(text: String, tag: String): Unit {
    var expanded by remember(text) { mutableStateOf(false) }
    var previewFile by remember { mutableStateOf<Any?>(null) }
    val loader = LocalMediaLoader.current
    val open = LocalInlineMediaOpen.current
    val longClick = LocalInlineMediaLongClick.current
    val downloads = LocalInlineProgress.current
    val displayText = remember(text, expanded) {
        if (expanded || text.length <= 400) text else {
            val cut = mdMediaPattern.findAll(text).firstOrNull { 400 in it.range }?.range?.first ?: 400
            text.take(cut) + "…"
        }
    }
    val matches = remember(displayText) { mdMediaPattern.findAll(displayText).toList() }

    Column(Modifier.testTag(tag), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (matches.isEmpty()) {
            if (text.length <= 400 && plainText.matches(text)) {
                Text(text, style = MaterialTheme.typography.bodyMedium)
            } else {
                Markdown(displayText, modifier = Modifier.heightIn(min = 20.dp))
            }
        } else {
            var cursor = 0
            matches.forEach { m ->
                val chunk = displayText.substring(cursor, m.range.first).trim()
                if (chunk.isNotEmpty()) Markdown(chunk, modifier = Modifier.heightIn(min = 18.dp))
                val mid = m.groupValues[2]
                val file = loader(mid)
                val remote = open != null && !mid.startsWith("local:")
                val progress = downloads[mid]
                val menu: (() -> Unit)? = if (remote && longClick != null) ({ longClick(mid) }) else null
                if (file != null) {
                    Box(contentAlignment = Alignment.Center) {
                        LoomiImage(file, m.groupValues[1].ifBlank { "图片" },
                            Modifier.fillMaxWidth().heightIn(max = 220.dp).clip(RoundedCornerShape(12.dp))
                                .testTag("inline.$mid").combinedClickable(enabled = progress == null, onLongClick = menu) {
                                    if (remote) open?.invoke(mid) else previewFile = file
                                }, contentScale = ContentScale.Crop)
                        if (progress != null) PillBadge("下载 $progress%", Tone.Primary,
                            Modifier.testTag("inline.download.$mid"))
                    }
                } else if (menu != null && progress == null) {
                    GlassSurface(Modifier.testTag("inline.$mid").clip(CircleShape)
                        .combinedClickable(onLongClick = menu) { open?.invoke(mid) }, pill = true) {
                        Text("查看图片", Modifier.padding(14.dp))
                    }
                } else if (remote) {
                    Action(if (progress == null) "查看图片" else "下载 $progress%", "inline.$mid",
                        enabled = progress == null) { open?.invoke(mid) }
                } else {
                    PillBadge(if (mid.startsWith("local:")) "正在准备图片…" else "加载图片中…", Tone.Primary)
                }
                cursor = m.range.last + 1
            }
            val tail = displayText.substring(cursor).trim()
            if (tail.isNotEmpty()) Markdown(tail, modifier = Modifier.heightIn(min = 18.dp))
        }
        if (text.length > 400) Action(if (expanded) "收起" else "阅读全文", "$tag.expand") { expanded = !expanded }
    }
    previewFile?.let { FullscreenImageDialog(it) { previewFile = null } }
}

/** 由应用宿主提供 IO；预览及无本机媒体的宿主无需注入。 */
val LocalMediaIO: ProvidableCompositionLocal<CoroutineDispatcher?> = staticCompositionLocalOf { null }

/** 覆盖内存命中的真实展示。仅更新受管副本，不能延长临时导出或草稿寿命。 */
@Composable
fun HoldMedia(source: Any): Unit {
    if (source !is File || source.extension != "bin") return
    if (MediaUse.cacheRoot(source) == null) return
    DisposableEffect(source) {
        val lease = MediaUse.pin(source)
        onDispose { lease.close() }
    }
    val io = LocalMediaIO.current ?: return
    LaunchedEffect(source) { withContext(io) { MediaUse.touch(source) } }
}

@Composable
fun LoomiImage(source: Any, description: String, modifier: Modifier, contentScale: ContentScale = ContentScale.Fit): Unit {
    val context = LocalContext.current
    HoldMedia(source)
    val request = remember(source, context) { ImageRequest.Builder(context).data(source).build() }
    AsyncImage(request, description, modifier, contentScale = contentScale)
}

@Composable
fun FullscreenImageDialog(source: Any, onDismiss: () -> Unit): Unit {
    var scale by remember { mutableStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Box(Modifier.fillMaxSize().background(Color.Black.copy(.92f)).clickable { onDismiss() }, Alignment.Center) {
            LoomiImage(source, "查看大图",
                Modifier.fillMaxSize().pointerInput(Unit) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        scale = (scale * zoom).coerceIn(1f, 4f)
                        offset = if (scale > 1f) offset + pan else Offset.Zero
                    }
                }.graphicsLayer(scaleX = scale, scaleY = scale, translationX = offset.x, translationY = offset.y),
                contentScale = ContentScale.Fit)
            IconButton(onDismiss, Modifier.align(Alignment.TopEnd).safeDrawingPadding().padding(16.dp)) {
                Text("✕", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
fun LoomiAvatar(name: String, url: String? = null): Unit {
    Box(Modifier.testTag("avatar")) {
        GradientAvatar(name, 48.dp)
        if (!url.isNullOrBlank()) LoomiImage(url, name, Modifier.matchParentSize().clip(CircleShape))
    }
}

@Composable
fun Notices(events: Flow<String>): Unit {
    val context = LocalContext.current
    LaunchedEffect(events) { events.collect { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() } }
}

@Preview @Composable
private fun GlassPreview() {
    FluentGlassTheme {
        GlassCard("两个人的小宇宙", "preview") {
            LoomiAvatar("恋")
            LoomiMarkdown("**今天**也想你了。", "sample")
        }
    }
}
