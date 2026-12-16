package com.anki.loomi.designsystem

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.BasicSecureTextField
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.*
import java.io.File

enum class Tone { Primary, Love, Success, Warning, Danger }
enum class ButtonStyle { Primary, Love, Danger, Ghost, Tonal }

/** 由导航宿主提供窗口及当前用户信息。 */
val LocalTablet: ProvidableCompositionLocal<Boolean> = compositionLocalOf { false }
val LocalUserName: ProvidableCompositionLocal<String> = compositionLocalOf { "我" }
val LocalPartnerName: ProvidableCompositionLocal<String> = compositionLocalOf { "伴侣" }
val LocalOpenSettings: ProvidableCompositionLocal<() -> Unit> = staticCompositionLocalOf { {} }
val LocalNavInset: ProvidableCompositionLocal<Dp> = compositionLocalOf { 0.dp }

/** 单栏依次展示两组，宽屏各自滚动。 */
@Composable
fun FluentPage(tag: String, top: @Composable () -> Unit,
    master: LazyListScope.() -> Unit, detail: LazyListScope.() -> Unit,
    listState: LazyListState = rememberLazyListState(),
    detailState: LazyListState = rememberLazyListState()): Unit {
    val padding = PaddingValues(start = 19.dp, end = 19.dp, top = 14.dp, bottom = 19.dp + LocalNavInset.current)
    val gap = Arrangement.spacedBy(14.dp)
    Column(Modifier.fillMaxSize().testTag(tag)) {
        Box(Modifier.padding(start = 19.dp, end = 19.dp, top = 14.dp)) { top() }
        if (LocalTablet.current) {
            Row(Modifier.fillMaxSize()) {
                LazyColumn(Modifier.weight(1.12f).testTag("$tag.master"), state = listState,
                    contentPadding = PaddingValues(19.dp, 14.dp, 7.dp, 19.dp), verticalArrangement = gap, content = master)
                LazyColumn(Modifier.weight(.88f).testTag("$tag.detail"), state = detailState,
                    contentPadding = PaddingValues(7.dp, 14.dp, 19.dp, 19.dp), verticalArrangement = gap, content = detail)
            }
        } else {
            LazyColumn(Modifier.fillMaxSize().testTag("$tag.list"), state = listState, contentPadding = padding, verticalArrangement = gap) {
                master()
                detail()
            }
        }
    }
}

/** 页面标题只展示业务操作，个人头像与设置入口由「我的」统一提供。 */
@Composable
fun FluentTopBar(title: String, subtitle: String, modifier: Modifier = Modifier,
    leading: @Composable () -> Unit = {}, showAvatar: Boolean = false,
    trailing: @Composable RowScope.() -> Unit = {}): Unit {
    Row(modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
        leading()
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 20.sp, lineHeight = 25.sp, fontWeight = FontWeight.Bold)
            if (subtitle.isNotBlank()) Muted(subtitle)
        }
        trailing()
        if (showAvatar) GradientAvatar(LocalUserName.current, 40.dp,
            Modifier.testTag("avatar").semantics { contentDescription = "打开设置" },
            LocalOpenSettings.current, image = LocalMyAvatarFile.current)
    }
}

/** 圆形头像：优先渲染用户自定义头像文件，否则显示姓名首字或心形渐变徽章。 */
@Composable
fun GradientAvatar(
    name: String,
    size: Dp,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    image: File? = null,
): Unit {
    val p = LocalFluentPalette.current
    Box(modifier.size(size).clip(CircleShape)
        .background(Brush.linearGradient(listOf(p.primary, p.loveAccent)))
        .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier),
        contentAlignment = Alignment.Center) {
        if (image != null && image.exists()) {
            LoomiImage(image, name, Modifier.fillMaxSize(), ContentScale.Crop)
        } else if (name.isBlank()) Icon(Icons.Rounded.Favorite, null, tint = Color.White)
        else Text(name.substring(0, name.offsetByCodePoints(0, 1)), color = Color.White,
            fontWeight = FontWeight.Bold, fontSize = (size.value * .38f).sp)
    }
}

/** 文本与图标共享同一语义色。 */
@Composable
fun PillBadge(text: String, tone: Tone, modifier: Modifier = Modifier,
    icon: ImageVector? = null): Unit {
    val p = LocalFluentPalette.current
    val color = when (tone) {
        Tone.Primary -> p.primary
        Tone.Love -> p.loveAccent
        Tone.Success -> p.success
        Tone.Warning -> p.warning
        Tone.Danger -> p.danger
    }
    Row(modifier.background(color.copy(when (tone) {
        Tone.Primary -> .13f
        Tone.Warning -> .16f
        Tone.Love, Tone.Success, Tone.Danger -> .15f
    }), CircleShape).padding(horizontal = 9.dp, vertical = 3.dp),
        Arrangement.spacedBy(4.dp), Alignment.CenterVertically) {
        if (icon != null) Icon(icon, null, Modifier.size(13.dp), tint = color)
        Text(text, color = color, fontSize = 11.sp, lineHeight = 17.sp, fontWeight = FontWeight.SemiBold)
    }
}

/** 只在显式启用的页面及其弹层中让文字按钮使用毛玻璃胶囊。 */
private val LocalGlassButtons = staticCompositionLocalOf { false }

/** [content] 内的 FluentButton 和 Action 共享胶囊外观，离开页面后恢复原有风格。 */
@Composable
fun GlassPillButtons(content: @Composable () -> Unit): Unit {
    CompositionLocalProvider(LocalGlassButtons provides true, content = content)
}

/** 通用渐变与弱强调按钮。 */
@Composable
fun FluentButton(label: String, style: ButtonStyle, modifier: Modifier = Modifier,
    icon: ImageVector? = null, enabled: Boolean = true, onClick: () -> Unit): Unit {
    val p = LocalFluentPalette.current
    if (LocalGlassButtons.current) {
        val accent = when (style) {
            ButtonStyle.Danger -> p.danger
            ButtonStyle.Love -> p.loveAccent
            ButtonStyle.Primary, ButtonStyle.Tonal, ButtonStyle.Ghost -> p.primary
        }
        val strength = when (style) {
            ButtonStyle.Primary, ButtonStyle.Love -> .24f
            ButtonStyle.Tonal, ButtonStyle.Danger -> .13f
            ButtonStyle.Ghost -> .05f
        }
        val overlay = remember(accent, enabled, strength) { SolidColor(accent.copy(if (enabled) strength else .04f)) }
        // 点击区域与语义同属外层，背景跟随实际尺寸。禁用时只改变颜色，避免裁剪层随状态切换。
        Box(
            modifier = modifier
                .clip(CircleShape)
                .clickable(enabled, role = Role.Button, onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            GlassSurface(Modifier.matchParentSize(), pill = true, overlay = overlay) {}
            ButtonLabel(label, icon, if (enabled) accent else p.textSecondary.copy(.58f))
        }
        return
    }
    val fill = when (style) {
        ButtonStyle.Primary -> Brush.linearGradient(listOf(p.primary, p.secondary))
        ButtonStyle.Love -> Brush.linearGradient(listOf(p.loveAccent, Color(0xFFFF7A9F)))
        ButtonStyle.Danger -> SolidColor(p.danger)
        ButtonStyle.Ghost -> SolidColor(p.textPrimary.copy(.08f))
        ButtonStyle.Tonal -> SolidColor(p.primary.copy(.13f))
    }
    val ink = when (style) {
        ButtonStyle.Tonal -> p.primary
        ButtonStyle.Ghost -> p.textPrimary
        ButtonStyle.Primary, ButtonStyle.Love, ButtonStyle.Danger -> Color.White
    }
    ButtonLabel(label, icon, ink, modifier.alpha(if (enabled) 1f else .48f).clip(CircleShape).background(fill)
        .clickable(enabled, role = Role.Button, onClick = onClick))
}

/** 两种按钮沿用相同的图标、文字、最小高度与内边距。 */
@Composable
private fun ButtonLabel(label: String, icon: ImageVector?, ink: Color, modifier: Modifier = Modifier) {
    Row(modifier.heightIn(min = 36.dp).padding(horizontal = 12.dp, vertical = 7.dp),
        Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally), Alignment.CenterVertically) {
        if (icon != null) Icon(icon, null, Modifier.size(16.dp), tint = ink)
        Text(label, color = ink, fontSize = 12.5.sp, lineHeight = 19.sp, fontWeight = FontWeight.SemiBold)
    }
}

/** 毛玻璃主题着色图标按钮：半透明磨砂底 + 主题色微光与高光描边，图标默认随主题色着色。 */
@Composable
fun IconPill(icon: ImageVector, label: String, tag: String, active: Boolean = false,
    onClick: () -> Unit): Unit {
    val p = LocalFluentPalette.current
    val fill = Brush.linearGradient(
        listOf(
            p.acrylicSurface.copy(if (active) .86f else .56f),
            p.primary.copy(if (active) .24f else .10f),
        ),
    )
    val rim = Brush.verticalGradient(
        listOf(
            p.borderHighlight.copy(if (active) .75f else .55f),
            p.primary.copy(if (active) .45f else .22f),
        ),
    )
    Box(
        Modifier.testTag(tag).size(38.dp)
            .shadow(if (active) 5.dp else 3.dp, CircleShape, false, p.primary.copy(.22f), p.primary.copy(.14f))
            .clip(CircleShape)
            .background(fill)
            .border(1.dp, rim, CircleShape)
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, label, Modifier.size(19.dp), tint = if (active) p.loveAccent else p.primary)
    }
}

/** 滑块相对可用宽度定位，标签独立提供选中语义。 */
@Composable
fun FluentSegmentedControl(options: List<String>, selected: Int, modifier: Modifier = Modifier,
    tags: List<String> = options, onSelect: (Int) -> Unit): Unit {
    val p = LocalFluentPalette.current
    BoxWithConstraints(modifier.clip(CircleShape).background(p.textPrimary.copy(.065f)).padding(4.dp)) {
        val width = maxWidth / options.size
        val x by animateDpAsState(width * selected, label = "segment")
        Box(Modifier.matchParentSize().offset { IntOffset(x.roundToPx(), 0) }.wrapContentWidth(Alignment.Start)
            .width(width).background(p.acrylicSurface.copy(.94f), CircleShape))
        Row(Modifier.fillMaxWidth().selectableGroup()) {
            options.forEachIndexed { i, label ->
                Box(Modifier.weight(1f).testTag(tags[i]).clip(CircleShape)
                    .selectable(i == selected, role = Role.Tab) { onSelect(i) }.padding(vertical = 9.dp),
                    contentAlignment = Alignment.Center) {
                    Text(label, fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold,
                        color = if (i == selected) p.primary else p.textSecondary)
                }
            }
        }
    }
}

/** 受控文本框。密码使用安全输入组件，避免将密码写入可保存状态。 */
@Composable
fun FluentInput(label: String, value: String, modifier: Modifier = Modifier, secret: Boolean = false,
    lines: Int = 1, trailing: (@Composable () -> Unit)? = null, onChange: (String) -> Unit): Unit {
    val p = LocalFluentPalette.current
    val shape = RoundedCornerShape(16.dp)
    val style = TextStyle(color = p.textPrimary, fontSize = 13.sp, lineHeight = 20.sp)
    val field = modifier.fillMaxWidth().clip(shape).background(p.cardSurface.copy(.78f))
        .border(1.dp, p.borderHighlight.copy(.45f), shape)
        .semantics { contentDescription = label }.padding(12.dp, 10.dp)
    val decorate: @Composable (@Composable () -> Unit) -> Unit = { inner ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                if (value.isEmpty()) Text(label, color = p.textSecondary, style = style)
                inner()
            }
            trailing?.invoke()
        }
    }
    if (secret) {
        val state = remember { TextFieldState(value) }
        val callback by rememberUpdatedState(onChange)
        LaunchedEffect(state) { snapshotFlow { state.text.toString() }.collect { callback(it) } }
        LaunchedEffect(value) {
            if (value.isEmpty() && state.text.isNotEmpty()) state.setTextAndPlaceCursorAtEnd("")
        }
        BasicSecureTextField(state, modifier = field, textStyle = style, cursorBrush = SolidColor(p.primary),
            decorator = { decorate(it) })
    } else {
        BasicTextField(value, onChange, field, textStyle = style, singleLine = lines == 1, maxLines = lines,
            cursorBrush = SolidColor(p.primary), decorationBox = decorate)
    }
}

/**
 * 默认允许下滑收起和表单滚动。关闭 [sheetGesturesEnabled] 时由内容处理拖动，
 * 内容需要适配可用高度。关闭按钮、遮罩和系统返回仍调用 [onDismiss]。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FluentSheet(title: String, onDismiss: () -> Unit, modifier: Modifier = Modifier,
    sheetGesturesEnabled: Boolean = true,
    content: @Composable ColumnScope.() -> Unit): Unit {
    val shape = RoundedCornerShape(topStart = 23.dp, topEnd = 23.dp)
    ModalBottomSheet(onDismissRequest = onDismiss, shape = shape, dragHandle = null,
        sheetGesturesEnabled = sheetGesturesEnabled,
        sheetState = rememberBottomSheetState(SheetValue.Hidden, setOf(SheetValue.Hidden, SheetValue.Expanded)),
        containerColor = Color.Transparent, contentColor = LocalFluentPalette.current.textPrimary) {
        GlassSurface(modifier.fillMaxWidth(), shape = shape) {
            val scroll = if (sheetGesturesEnabled) Modifier.verticalScroll(rememberScrollState()) else Modifier
            Column(scroll.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Heading(title, Modifier.weight(1f))
                    IconPill(Icons.Rounded.Close, "关闭", "sheet.close", onClick = onDismiss)
                }
                content()
            }
        }
    }
}

/** 卡片标题、说明和数字层级（显式保留 includeFontPadding 以兼容 MiSans 避免顶部裁切）。 */
@Suppress("DEPRECATION")
private val safePlatform = PlatformTextStyle(includeFontPadding = true)

@Composable
fun Heading(text: String, modifier: Modifier = Modifier): Unit =
    Text(text, modifier, style = TextStyle(fontWeight = FontWeight.Bold, fontSize = 14.5.sp, lineHeight = 23.sp, platformStyle = safePlatform))

@Composable
fun Muted(text: String, modifier: Modifier = Modifier): Unit =
    Text(text, modifier, style = TextStyle(color = LocalFluentPalette.current.textSecondary, fontSize = 12.sp, lineHeight = 19.sp, platformStyle = safePlatform))

@Composable
fun BigMetric(text: String, modifier: Modifier = Modifier, color: Color = LocalFluentPalette.current.primary): Unit =
    Text(text, modifier, style = TextStyle(color = color, fontWeight = FontWeight.Bold, fontSize = 28.sp, lineHeight = 34.sp, platformStyle = safePlatform))

/** 微软 Fluent 细轨圆形滑块，对齐 HTML 原型手感。 */
@Composable
fun FluentSlider(
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    modifier: Modifier = Modifier,
    onChange: (Float) -> Unit,
): Unit {
    val p = LocalFluentPalette.current
    val span = (range.endInclusive - range.start).coerceAtLeast(1e-4f)
    val fraction = ((value - range.start) / span).coerceIn(0f, 1f)
    var widthPx by remember { mutableStateOf(1f) }
    val latestOnChange by rememberUpdatedState(onChange)

    fun updateByX(x: Float) {
        val ratio = (x / widthPx.coerceAtLeast(1f)).coerceIn(0f, 1f)
        latestOnChange(range.start + span * ratio)
    }

    Box(
        modifier.fillMaxWidth().height(32.dp)
            .onSizeChanged { widthPx = it.width.toFloat() }
            .pointerInput(range) {
                detectTapGestures { offset -> updateByX(offset.x) }
            }
            .pointerInput(range) {
                detectHorizontalDragGestures { change, _ ->
                    change.consume()
                    updateByX(change.position.x)
                }
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(Modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(p.textPrimary.copy(.10f)))
        Box(Modifier.fillMaxWidth(fraction).height(6.dp).clip(CircleShape)
            .background(Brush.horizontalGradient(listOf(p.primary, p.loveAccent))))
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val thumbSize = 20.dp
            val travel = (maxWidth - thumbSize).coerceAtLeast(0.dp)
            Box(
                Modifier.offset(x = travel * fraction).size(thumbSize)
                    .shadow(4.dp, CircleShape, false, Color.Black.copy(.2f), Color.Black.copy(.2f))
                    .clip(CircleShape).background(Color.White)
                    .border(2.dp, p.primary, CircleShape),
            )
        }
    }
}

@Preview @Composable
private fun ControlsPreview() {
    FluentGlassTheme {
        HeroGlassCard("preview") {
            FluentTopBar("此刻", "异地空间站")
            BigMetric("528 天")
            PillBadge("双方已解锁", Tone.Success)
            FluentSegmentedControl(listOf("登录", "注册", "找回"), 0) {}
            FluentInput("邮箱", "") {}
            FluentButton("想你", ButtonStyle.Love, icon = Icons.Rounded.Favorite) {}
        }
    }
}
