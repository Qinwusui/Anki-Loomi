package com.anki.loomi.designsystem

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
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
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.*
import com.anki.loomi.model.FestivalId
import java.io.File

enum class Tone { Primary, Love, Success, Warning, Danger }
enum class ButtonStyle { Primary, Love, Danger, Ghost, Tonal }

/** 由导航宿主提供窗口及当前用户信息。 */
val LocalTablet: ProvidableCompositionLocal<Boolean> = compositionLocalOf { false }
val LocalUserName: ProvidableCompositionLocal<String> = compositionLocalOf { "我" }
val LocalPartnerName: ProvidableCompositionLocal<String> = compositionLocalOf { "伴侣" }
val LocalOpenSettings: ProvidableCompositionLocal<() -> Unit> = staticCompositionLocalOf { {} }
val LocalNavInset: ProvidableCompositionLocal<Dp> = compositionLocalOf { 0.dp }

/** 使用原有页面入口，单栏依次展示两组内容，宽屏保留各自的滚动位置。 */
@Composable
fun FluentPage(tag: String, top: @Composable () -> Unit,
    master: LazyListScope.() -> Unit, detail: LazyListScope.() -> Unit,
    listState: LazyListState = rememberLazyListState(),
    detailState: LazyListState = rememberLazyListState()): Unit =
    FluentPage(tag, top, master, detail, listState, detailState, refreshing = false)

/**
 * 页面标题与滚动内容分离，双栏的任一列表滚到顶部后都可下拉刷新页面。
 *
 * @param tag 页面索引，列表和刷新容器会使用派生索引。
 * @param top 固定在滚动内容上方的标题区。
 * @param master 单栏首组或宽屏左栏内容。
 * @param detail 单栏次组或宽屏右栏内容。
 * @param listState 单栏或宽屏左栏的滚动状态。
 * @param detailState 宽屏右栏的独立滚动状态。
 * @param refreshing 由调用方提供的刷新状态。
 * @param onRefresh 下拉或无障碍刷新回调，空值时按原布局展示列表。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FluentPage(
    tag: String,
    top: @Composable () -> Unit,
    master: LazyListScope.() -> Unit,
    detail: LazyListScope.() -> Unit,
    listState: LazyListState = rememberLazyListState(),
    detailState: LazyListState = rememberLazyListState(),
    refreshing: Boolean = false,
    onRefresh: (() -> Unit)? = null,
): Unit {
    val padding = PaddingValues(start = 19.dp, end = 19.dp, top = 14.dp, bottom = 19.dp + LocalNavInset.current)
    val gap = Arrangement.spacedBy(14.dp)
    Column(Modifier.fillMaxSize().testTag(tag)) {
        Box(Modifier.padding(start = 19.dp, end = 19.dp, top = 14.dp)) { top() }
        val lists: @Composable () -> Unit = {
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
        if (onRefresh == null) {
            lists()
        } else {
            // 两栏共享页面刷新指示器，各自作为独立的嵌套滚动子节点。
            PullToRefreshBox(
                isRefreshing = refreshing,
                onRefresh = onRefresh,
                modifier = Modifier.fillMaxSize().testTag("$tag.refresh").semantics {
                    if (!refreshing) {
                        customActions = listOf(CustomAccessibilityAction("刷新") {
                            onRefresh()
                            true
                        })
                    }
                },
            ) { lists() }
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
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(title, fontSize = 20.sp, lineHeight = 25.sp, fontWeight = FontWeight.Bold)
                LocalFestival.current?.id?.let { festivalId ->
                    Icon(
                        imageVector = festivalId.emblemIcon(),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = LocalFluentPalette.current.primary.copy(alpha = 0.82f),
                    )
                }
            }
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
    val festivalId = LocalFestival.current?.id
    Box(
        modifier.size(size)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier),
    ) {
        Box(
            Modifier.matchParentSize().clip(CircleShape)
                .background(Brush.linearGradient(listOf(p.primary, p.loveAccent))),
            contentAlignment = Alignment.Center,
        ) {
            if (image != null && image.exists()) {
                LoomiImage(image, name, Modifier.fillMaxSize(), ContentScale.Crop)
            } else if (name.isBlank()) Icon(Icons.Rounded.Favorite, null, tint = Color.White)
            else Text(name.substring(0, name.offsetByCodePoints(0, 1)), color = Color.White,
                fontWeight = FontWeight.Bold, fontSize = (size.value * .38f).sp)
        }
        if (festivalId != null) {
            FestivalAvatarOverlay(
                festivalId = festivalId,
                modifier = Modifier.align(Alignment.TopEnd)
                    .size(size * 0.48f)
                    .offset(x = size * 0.12f, y = -(size * 0.18f)),
            )
        }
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

/** 保留已有按钮分组入口，外观由各按钮的动作层级决定。 */
@Composable
fun GlassPillButtons(content: @Composable () -> Unit): Unit = content()

/**
 * 文字或图文操作按钮。主操作使用柔和微光，次级操作使用轻量底色，幽灵按钮只呈现内容。
 *
 * @param label 按钮的可见文字与无障碍名称。
 * @param style 动作层级和语义配色。
 * @param modifier 外部修饰符，可提供稳定且唯一的业务测试索引。
 * @param icon 可选的装饰图标。
 * @param enabled 是否允许触发操作。
 * @param onClick 点击时执行的操作。
 */
@Composable
fun FluentButton(label: String, style: ButtonStyle, modifier: Modifier = Modifier,
    icon: ImageVector? = null, enabled: Boolean = true, onClick: () -> Unit): Unit {
    val p = LocalFluentPalette.current
    val accent = when (style) {
        ButtonStyle.Danger -> p.danger
        ButtonStyle.Love -> p.loveAccent
        ButtonStyle.Primary, ButtonStyle.Tonal, ButtonStyle.Ghost -> p.primary
    }
    val ink = when (style) {
        ButtonStyle.Primary, ButtonStyle.Love -> p.textPrimary
        ButtonStyle.Tonal, ButtonStyle.Danger, ButtonStyle.Ghost -> accent
    }
    val emphasis = when (style) {
        ButtonStyle.Primary, ButtonStyle.Love -> {
            val glow = remember(accent, enabled) {
                Brush.verticalGradient(listOf(
                    accent.copy(alpha = if (enabled) .32f else .08f),
                    accent.copy(alpha = if (enabled) .18f else .04f),
                ))
            }
            Modifier.background(glow).border(.5.dp, p.borderHighlight.copy(alpha = .58f), CircleShape)
        }
        ButtonStyle.Tonal, ButtonStyle.Danger -> Modifier
            .background(accent.copy(alpha = if (enabled) .10f else .04f))
            .border(.5.dp, accent.copy(alpha = if (enabled) .22f else .09f), CircleShape)
        ButtonStyle.Ghost -> Modifier
    }
    Box(
        modifier = modifier
            .semantics { contentDescription = label }
            .clip(CircleShape)
            .then(emphasis)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        ButtonLabel(label, icon, if (enabled) ink else p.textSecondary.copy(.58f))
    }
}

/** 胶囊按钮采用统一的图标、文字、最小高度与内边距。 */
@Composable
private fun ButtonLabel(label: String, icon: ImageVector?, ink: Color, modifier: Modifier = Modifier) {
    Row(modifier.heightIn(min = 36.dp).padding(horizontal = 12.dp, vertical = 7.dp),
        Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally), Alignment.CenterVertically) {
        if (icon != null) Icon(icon, null, Modifier.size(16.dp), tint = ink)
        Text(label, color = ink, fontSize = 12.5.sp, lineHeight = 19.sp, fontWeight = FontWeight.SemiBold)
    }
}

/**
 * 轻量圆形图标按钮，激活时显示淡主题底色，禁用时降低图标透明度。
 *
 * @param icon 操作图标。
 * @param label 供无障碍服务朗读的操作名称。
 * @param tag 稳定的测试索引。
 * @param modifier 外部布局修饰符，默认触控区为 40dp。
 * @param active 是否显示激活底色。
 * @param tint 图标语义色，空值使用主题强调色。
 * @param enabled 是否允许触发操作。
 * @param onClick 点击时执行的操作。
 */
@Composable
fun FluentIconButton(
    icon: ImageVector,
    label: String,
    tag: String,
    modifier: Modifier = Modifier,
    active: Boolean = false,
    tint: Color? = null,
    enabled: Boolean = true,
    onClick: () -> Unit,
): Unit {
    val p = LocalFluentPalette.current
    val ink = tint ?: p.primary
    val background = if (active) {
        Modifier.background(p.primary.copy(alpha = if (enabled) .09f else .04f))
    } else Modifier
    Box(
        modifier.testTag(tag).size(40.dp).clip(CircleShape)
            .then(background)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, label, Modifier.size(20.dp), tint = if (enabled) ink else ink.copy(alpha = ink.alpha * .38f))
    }
}

/**
 * 兼容已有调用的图标胶囊，使用半透明底色和一层细高光边。
 *
 * @param icon 操作图标。
 * @param label 供无障碍服务朗读的操作名称。
 * @param tag 稳定的测试索引。
 * @param active 是否使用强调色图标和底色。
 * @param onClick 点击时执行的操作。
 */
@Composable
fun IconPill(icon: ImageVector, label: String, tag: String, active: Boolean = false,
    onClick: () -> Unit): Unit {
    val p = LocalFluentPalette.current
    val fill = if (active) p.primary.copy(alpha = .12f) else p.acrylicSurface.copy(alpha = .56f)
    Box(
        Modifier.testTag(tag).size(38.dp)
            .clip(CircleShape)
            .background(fill)
            .border(.5.dp, p.borderHighlight.copy(alpha = .50f), CircleShape)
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
    lines: Int = 1, trailing: (@Composable () -> Unit)? = null, enabled: Boolean = true,
    onChange: (String) -> Unit): Unit {
    InputField(label, value, modifier, secret, lines, trailing, enabled, onChange, null, null)
}

/** 指令补全需要显式控制光标；纯文本输入仍使用原有 String 重载。 */
@Composable
fun FluentInput(label: String, value: TextFieldValue, modifier: Modifier = Modifier, lines: Int = 1,
    enabled: Boolean = true, onChange: (TextFieldValue) -> Unit): Unit {
    InputField(label, value.text, modifier, false, lines, null, enabled, {}, value, onChange)
}

@Composable
private fun InputField(label: String, value: String, modifier: Modifier, secret: Boolean, lines: Int,
    trailing: (@Composable () -> Unit)?, enabled: Boolean, onChange: (String) -> Unit,
    editor: TextFieldValue?, onSelectionChange: ((TextFieldValue) -> Unit)?) {
    val p = LocalFluentPalette.current
    val shape = RoundedCornerShape(16.dp)
    val style = TextStyle(color = if (enabled) p.textPrimary else p.textSecondary.copy(.6f), fontSize = 13.sp, lineHeight = 20.sp)
    val field = modifier.fillMaxWidth().clip(shape).background(p.cardSurface.copy(if (enabled) .78f else .42f))
        .border(1.dp, p.borderHighlight.copy(if (enabled) .45f else .22f), shape)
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
        BasicSecureTextField(state, modifier = field, enabled = enabled, textStyle = style, cursorBrush = SolidColor(p.primary),
            decorator = { decorate(it) })
    } else if (editor != null && onSelectionChange != null) {
        BasicTextField(editor, onSelectionChange, field, enabled = enabled, textStyle = style, singleLine = lines == 1, maxLines = lines,
            cursorBrush = SolidColor(p.primary), decorationBox = decorate)
    } else {
        BasicTextField(value, onChange, field, enabled = enabled, textStyle = style, singleLine = lines == 1, maxLines = lines,
            cursorBrush = SolidColor(p.primary), decorationBox = decorate)
    }
}

/** 保留原有底部弹层入口与尾随内容参数。 */
@Composable
fun FluentSheet(title: String, onDismiss: () -> Unit, modifier: Modifier = Modifier,
    sheetGesturesEnabled: Boolean = true,
    content: @Composable ColumnScope.() -> Unit): Unit =
    FluentSheet(title, onDismiss, modifier, sheetGesturesEnabled, onBack = null, content = content)

/**
 * 毛玻璃底部弹层。默认允许下滑收起和表单滚动，关闭手势时由内容适配可用高度。
 *
 * @param title 弹层标题。
 * @param onDismiss 关闭按钮、遮罩与系统返回的回调。
 * @param modifier 应用于玻璃容器的布局修饰符。
 * @param sheetGesturesEnabled 是否由弹层处理手势和表单滚动。
 * @param onBack 标题栏返回按钮的回调，空值时隐藏按钮。
 * @param headerActions 放在标题与关闭按钮之间的操作。
 * @param backTag 返回按钮的业务索引。
 * @param backEnabled 写入期间可停用标题栏返回。
 * @param content 弹层正文。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FluentSheet(
    title: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    sheetGesturesEnabled: Boolean = true,
    onBack: (() -> Unit)? = null,
    headerActions: @Composable RowScope.() -> Unit = {},
    backTag: String = "sheet.back",
    backEnabled: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
): Unit {
    val shape = RoundedCornerShape(topStart = 23.dp, topEnd = 23.dp)
    ModalBottomSheet(onDismissRequest = onDismiss, shape = shape, dragHandle = null,
        sheetGesturesEnabled = sheetGesturesEnabled,
        sheetState = rememberBottomSheetState(SheetValue.Hidden, setOf(SheetValue.Hidden, SheetValue.Expanded)),
        containerColor = Color.Transparent, contentColor = LocalFluentPalette.current.textPrimary) {
        GlassSurface(modifier.fillMaxWidth(), shape = shape) {
            FluentSheetBody(title, onDismiss, sheetGesturesEnabled, onBack, headerActions, backTag, backEnabled, content)
        }
    }
}

/** 弹层正文与标题栏共用一套内边距和滚动行为，也供静态预览使用。 */
@Composable
private fun FluentSheetBody(
    title: String,
    onDismiss: () -> Unit,
    sheetGesturesEnabled: Boolean,
    onBack: (() -> Unit)?,
    headerActions: @Composable RowScope.() -> Unit,
    backTag: String = "sheet.back",
    backEnabled: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
): Unit {
    val scroll = if (sheetGesturesEnabled) Modifier.verticalScroll(rememberScrollState()) else Modifier
    Column(scroll.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (onBack != null) {
                FluentIconButton(Icons.AutoMirrored.Rounded.ArrowBack, "返回", backTag, enabled = backEnabled, onClick = onBack)
            }
            Heading(title, Modifier.weight(1f))
            headerActions()
            FluentIconButton(Icons.Rounded.Close, "关闭", "sheet.close", onClick = onDismiss)
        }
        content()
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
/** 微软 Fluent 细轨圆形滑块，兼容既有四参数位置调用。 */
@Composable
fun FluentSlider(
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    modifier: Modifier = Modifier,
    onChange: (Float) -> Unit,
): Unit = FluentSlider(value, range, modifier, enabled = true, onChange = onChange)

/** 支持禁用状态的 Fluent 细轨圆形滑块。 */
@Composable
fun FluentSlider(
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    modifier: Modifier,
    enabled: Boolean,
    onChange: (Float) -> Unit,
): Unit {
    val p = LocalFluentPalette.current
    val span = (range.endInclusive - range.start).coerceAtLeast(1e-4f)
    val fraction = ((value - range.start) / span).coerceIn(0f, 1f)
    var widthPx by remember { mutableStateOf(1f) }
    val latestOnChange by rememberUpdatedState(onChange)

    fun updateByX(x: Float) {
        if (!enabled) return
        val ratio = (x / widthPx.coerceAtLeast(1f)).coerceIn(0f, 1f)
        latestOnChange(range.start + span * ratio)
    }

    val gestures = if (enabled) {
        Modifier.pointerInput(range) {
            detectTapGestures { offset -> updateByX(offset.x) }
        }.pointerInput(range) {
            detectHorizontalDragGestures { change, _ ->
                change.consume()
                updateByX(change.position.x)
            }
        }
    } else Modifier

    Box(
        modifier.fillMaxWidth().height(32.dp)
            .onSizeChanged { widthPx = it.width.toFloat() }
            .then(gestures),
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(Modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(p.textPrimary.copy(.10f)))
        Box(Modifier.fillMaxWidth(fraction).height(6.dp).clip(CircleShape)
            .background(Brush.horizontalGradient(listOf(p.primary.copy(if (enabled) 1f else .38f), p.loveAccent.copy(if (enabled) 1f else .38f)))))
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val thumbSize = 20.dp
            val travel = (maxWidth - thumbSize).coerceAtLeast(0.dp)
            Box(
                Modifier.offset(x = travel * fraction).size(thumbSize)
                    .shadow(if (enabled) 4.dp else 0.dp, CircleShape, false, Color.Black.copy(.2f), Color.Black.copy(.2f))
                    .clip(CircleShape).background(if (enabled) Color.White else p.cardSurface)
                    .border(2.dp, p.primary.copy(if (enabled) 1f else .4f), CircleShape),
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

@Preview(widthDp = 340, heightDp = 240)
@Composable
private fun FluentActionButtonsPreview(): Unit {
    FluentGlassTheme {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FluentButton("保存", ButtonStyle.Primary) {}
                FluentButton("想你", ButtonStyle.Love, icon = Icons.Rounded.Favorite) {}
                FluentButton("取消", ButtonStyle.Ghost) {}
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FluentButton("复制", ButtonStyle.Tonal) {}
                FluentButton("删除", ButtonStyle.Danger) {}
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FluentIconButton(Icons.Rounded.MoreHoriz, "更多操作", "preview.more") {}
                FluentIconButton(Icons.Rounded.Favorite, "收藏", "preview.favorite", active = true) {}
                IconPill(Icons.Rounded.Edit, "编辑", "preview.edit") {}
            }
        }
    }
}

@Preview(widthDp = 360, heightDp = 240)
@Composable
private fun FluentPagePreview(): Unit {
    FluentGlassTheme {
        FluentPage(
            tag = "preview.page",
            top = { FluentTopBar("收藏", "最近保存") },
            master = { item { Heading("相册") } },
            detail = { item { Muted("没有更多收藏") } },
            onRefresh = {},
        )
    }
}

@Preview(widthDp = 360, heightDp = 180)
@Composable
private fun FluentSheetPreview(): Unit {
    FluentGlassTheme {
        GlassSurface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(topStart = 23.dp, topEnd = 23.dp)) {
            FluentSheetBody("编辑收藏", {}, true, {}, {
                FluentIconButton(Icons.Rounded.Edit, "编辑", "preview.sheet.edit") {}
            }) { Muted("在这里修改收藏信息") }
        }
    }
}
