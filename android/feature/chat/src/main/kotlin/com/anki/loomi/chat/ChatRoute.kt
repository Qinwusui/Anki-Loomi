package com.anki.loomi.chat

import com.anki.loomi.designsystem.LocalDecisions
import com.anki.loomi.sync.ScheduleAction
import com.anki.loomi.sync.ChatSource
import com.anki.loomi.sync.ChatLifeTarget

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ReceiptLong
import androidx.compose.material.icons.automirrored.rounded.Reply
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.BorderStroke
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*
import com.anki.loomi.webrtc.SessionMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.koin.compose.viewmodel.koinViewModel
import java.io.File
import kotlin.math.roundToInt

/** 由应用宿主注入「一起听 / 一起看」媒体投影授权入口，避免 feature 模块直接持有 Activity。 */
val LocalStartCompanion: ProvidableCompositionLocal<(SessionMode, Boolean, Boolean) -> Unit> =
    staticCompositionLocalOf { { _, _, _ -> } }

/** 伴睡连接或通话中关闭录音入口。仅收到邀请时不影响原有操作。 */
val LocalSleepVoice: ProvidableCompositionLocal<Boolean> = compositionLocalOf { false }

/** 宿主传递一次性聊天草稿，AI 操作端不能触发发送。 */
val LocalLifeChatDraft: ProvidableCompositionLocal<((String) -> Unit)?> = compositionLocalOf { null }

/** 追加候选回复，保留当前输入及内嵌图片占位。 */
internal fun appendLifeText(draft: String, reply: String): String = when {
    reply.isBlank() -> draft
    draft.isEmpty() || draft.endsWith("\n") -> draft + reply.trim()
    else -> draft + "\n" + reply.trim()
}

/** 仅路由层依赖 ViewModel。[pendingCycle] 只交接一次，投屏时由 [hideCycleCards] 阻断展示和刷新。 */
@Composable
fun ChatRoute(
    requestCall: Boolean = false,
    consumed: () -> Unit = {},
    onBack: () -> Unit = {},
    pendingQuestionQuote: QuotedQuestion? = null,
    onPendingQuestionQuoteConsumed: () -> Unit = {},
    pendingPostQuote: QuotedPost? = null,
    onPendingPostQuoteConsumed: () -> Unit = {},
    pendingTransactionQuote: QuotedTransaction? = null,
    onPendingTransactionQuoteConsumed: () -> Unit = {},
    onOpenDailyQuestion: (String) -> Unit = {},
    onOpenPlazaPost: (String) -> Unit = {},
    onOpenFinanceTransaction: (String) -> Unit = {},
    pendingCycle: PendingCycleCard? = null,
    onPendingCycleConsumed: () -> Unit = {},
    hideCycleCards: Boolean = false,
    quoteMemory: ChatQuoteMemory? = null,
    pendingLifeText: String? = null,
    consumeLifeText: () -> Unit = {},
    openLife: ((ChatLifeTarget) -> Unit)? = null,
    commandContent: (@Composable (CommandForm, (Boolean) -> Unit) -> Unit)? = null,
    batchContent: (@Composable (String, () -> Unit) -> Unit)? = null,
): Unit {
    val vm = koinViewModel<ChatViewModel>()
    val searchAccess = LocalLock.current.searchAccess()
    SideEffect { vm.updateSearchAccess(searchAccess) }
    val state by vm.state.collectAsStateWithLifecycle()
    val draft by vm.draft.collectAsStateWithLifecycle()
    var later by remember(vm) { mutableStateOf(false) }
    LaunchedEffect(vm) { vm.checkRecovered() }
    if (!state.draftUnavailable && state.recoveredDraft && !later && LocalMember.current.writable && !hideCycleCards) {
        FluentSheet("已恢复一份聊天草稿", { later = true }) {
            Muted("仅本机。请先处理当前输入和引用，取回后仍需手动发送。")
            FluentButton("放入输入框", ButtonStyle.Primary, Modifier.testTag("chat.recovered.take"),
                enabled = draft.isBlank() && state.draftImages.isEmpty() && !state.preparingImages &&
                    state.pendingCycle == null && state.quote == null && state.quoteTx == null &&
                    state.quotePost == null && state.quoteQuestion == null && !state.scheduleBusy) {
                vm.takeRecovered(false)
            }
            Action("下次再说", "chat.recovered.later") { later = true }
            Action("删除恢复的副本", "chat.recovered.drop") { vm.takeRecovered(true) }
        }
    }
    Notices(vm.effects)
    val notice = LocalNoticeJump.current
    LaunchedEffect(notice?.seq) {
        if (notice != null) {
            vm.accept(Intent.Locate(notice.seq))
            notice.consumed()
        }
    }
    var resumed by remember(vm) { mutableStateOf(false) }
    // 只在可见聊天中刷新共同置顶和待接受邀请。
    LaunchedEffect(vm, resumed) {
        while (resumed) {
            vm.accept(Intent.Markers(MarkerAction.Tick))
            delay(30_000)
        }
    }
    LifecycleResumeEffect(vm, hideCycleCards) {
        resumed = true
        vm.mediaWindow(true)
        vm.accept(Intent.CycleActive(!hideCycleCards))
        onPauseOrDispose {
            resumed = false
            vm.mediaWindow(false)
            vm.accept(Intent.CycleActive(false))
        }
    }
    // 暂停只隐藏并停止读取，离开聊天才丢弃尚未发送的卡片，保留原文字草稿。
    DisposableEffect(vm, quoteMemory) {
        vm.restoreReferences(quoteMemory)
        onDispose {
            vm.accept(Intent.Search(false))
            vm.leaveComposer(quoteMemory)
            vm.accept(Intent.VisibleCycles(emptyList()))
            vm.accept(Intent.ClearCycle)
        }
    }
    LaunchedEffect(vm, pendingLifeText, state.cycleSending, state.draftUnavailable) {
        if (state.draftUnavailable) return@LaunchedEffect
        val text = pendingLifeText ?: return@LaunchedEffect
        if (state.cycleSending || !vm.awaitDraftReady()) return@LaunchedEffect
        vm.accept(Intent.Type(appendLifeText(vm.draft.value, text)))
        consumeLifeText()
    }
    LaunchedEffect(vm, pendingCycle, state.draftUnavailable) {
        if (state.draftUnavailable) return@LaunchedEffect
        pendingCycle ?: return@LaunchedEffect
        if (!vm.awaitDraftReady()) return@LaunchedEffect
        vm.accept(Intent.AttachCycle(pendingCycle))
        onPendingCycleConsumed()
    }
    LaunchedEffect(pendingQuestionQuote) {
        val question = pendingQuestionQuote ?: return@LaunchedEffect
        vm.accept(Intent.QuoteQuestion(question))
        onPendingQuestionQuoteConsumed()
    }
    LaunchedEffect(pendingPostQuote) {
        val post = pendingPostQuote ?: return@LaunchedEffect
        vm.accept(Intent.QuotePost(post))
        onPendingPostQuoteConsumed()
    }
    LaunchedEffect(pendingTransactionQuote) {
        val tx = pendingTransactionQuote ?: return@LaunchedEffect
        vm.accept(Intent.QuoteTransaction(tx))
        onPendingTransactionQuoteConsumed()
    }
    var batch by remember(vm, hideCycleCards) { mutableStateOf<String?>(null) }
    if (!hideCycleCards && LocalMember.current.writable) batch?.let { id ->
        ProtectedSheet(LockArea.Ledger, { batch = null }) {
            batchContent?.invoke(id) { batch = null }
        }
    }
    if (!hideCycleCards && LocalMember.current.writable) state.bot.form?.let { form ->
        val area = if (form is CommandForm.Budget) LockArea.Ledger else null
        ProtectedSheet(area, { vm.accept(Intent.Bot(BotEvent.FinishForm(false))) }) {
            key(form) { commandContent?.invoke(form) { saved -> vm.accept(Intent.Bot(BotEvent.FinishForm(saved))) } }
        }
    }
    CompositionLocalProvider(LocalCycleHidden provides (hideCycleCards || !resumed)) {
        ChatScreen(
            s = state,
            draft = draft,
            requestCall = requestCall,
            consumed = consumed,
            onBack = onBack,
            onOpenDailyQuestion = onOpenDailyQuestion,
            onOpenPlazaPost = onOpenPlazaPost,
            onOpenFinanceTransaction = onOpenFinanceTransaction,
            openLife = openLife,
            openBatch = if (batchContent == null) null else { id -> batch = id },
            send = vm::accept,
        )
    }
}

private enum class Sheet { Dial, Focus }
internal enum class Ambience { Rain, Fire }

private val EMOJIS = listOf("❤️", "🥰", "😘", "🫂", "💞", "✨", "🌙", "☕", "🍓", "🎉", "😭", "👍")
private val STICKERS = listOf("抱抱 🫂", "想你了 💞", "贴贴 🥰", "晚安 🌙", "辛苦啦 ☕", "买奶茶 🧋")

/** 极简沉浸聊天页：隐藏底栏、左侧返回、仅显示对方信息与通话/更多，支持失焦长按输入框底部录音。 */
@Composable
fun ChatScreen(
    s: State,
    draft: String = "",
    requestCall: Boolean = false,
    consumed: () -> Unit = {},
    onBack: () -> Unit = {},
    onOpenDailyQuestion: (String) -> Unit = {},
    onOpenPlazaPost: (String) -> Unit = {},
    onOpenFinanceTransaction: (String) -> Unit = {},
    openLife: ((ChatLifeTarget) -> Unit)? = null,
    openBatch: ((String) -> Unit)? = null,
    send: (Intent) -> Unit,
): Unit {
    val member = LocalMember.current
    var sheet by rememberSaveable { mutableStateOf<Sheet?>(null) }
    val voice = s.voiceText
    val translated = s.translation
    val visible = member.writable && !LocalCycleHidden.current
    if (translated != null && translated.target.owner == member.key && visible &&
        translated.target.source.message !in LocalDecisions.current?.invitations.orEmpty() &&
        remember(translated, s.items, voice) { translated.target.original(s.items, voice) == translated.original }) {
        TranslationSheet(translated, send)
    } else if (voice != null && voice.target.owner == member.key && visible) {
        VoiceTextSheet(voice, send)
    }
    val image = s.imageText
    if (image != null && image.target.owner == member.key && member.writable && !LocalCycleHidden.current) {
        ImageTextSheet(image, send)
    }
    if (s.creation.source != null && member.writable && !LocalCycleHidden.current) {
        CreationSheet(s.creation, openBatch, onOpenFinanceTransaction, openLife, send)
    }
    if (s.searching && member.paired) ChatSearchSheet(s.search, send)
    val gif = s.stars.gif
    if (s.stars.open && member.writable) {
        // 系统选择器会暂停宿主。仅隐藏内容，原会话的结果注册和待选凭证必须继续存活。
        key(member.key, gif) {
            if (gif == null) StarSheet(s.stars, send)
            else if (gif.owner == member.key) {
                GifPanel(gif, s.stars, visible, s.urgent && s.partnerFocus != null, send)
            }
        }
    }
    if (s.markers.open && member.writable && !LocalCycleHidden.current) MarkerSheet(s.markers, member.uid, s, send)
    var scheduleOpen by remember(member.key) { mutableStateOf(false) }
    if (scheduleOpen && member.writable) {
        ChatSchedules(s.schedules, s.scheduleBusy, s.scheduleSaved, { send(Intent.Schedule(it)) },
            s.schedulePreview, { send(Intent.SchedulePreview(it)) }) {
            if (!s.scheduleBusy) scheduleOpen = false
        }
    }
    var confirm by rememberSaveable { mutableStateOf(false) }
    var moreOpen by rememberSaveable { mutableStateOf(false) }
    var emojiOpen by rememberSaveable { mutableStateOf(false) }
    var fullEditorOpen by rememberSaveable { mutableStateOf(false) }
    var focusTitle by remember(member.key) { mutableStateOf("专心学习") }
    var focusMins by rememberSaveable { mutableStateOf(25) }
    var ambience by rememberSaveable { mutableStateOf(Ambience.Rain) }
    var previewPhoto by remember { mutableStateOf<File?>(null) }
    LaunchedEffect(s.recallTick) {
        if (s.recallTick > 0) previewPhoto = null
    }
    var selection by rememberSaveable(member.key, stateSaver = SelectionSaver) {
        mutableStateOf(MediaSelection())
    }
    var reactPickerTarget by rememberSaveable { mutableStateOf<String?>(null) }
    val tablet = LocalTablet.current
    val context = LocalContext.current
    val listState = rememberLazyListState()
    // 打开系统选择器时生命周期会暂停，私有卡片虽然隐藏，接收结果的注册必须保留。
    val receiptPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty() && member.writable && s.botComposerEnabled() && botInput(draft)?.acceptsReceipt == true) {
            send(Intent.Bot(BotEvent.Receipt(uris)))
        }
    }
    // 和相册选择器一样，系统相机返回前即使卡片暂时隐藏，也保持注册。
    val scanPhoto = rememberReceiptCamera(member.key) { uri ->
        val accept = member.writable && s.botComposerEnabled() && botInput(draft)?.acceptsReceipt == true &&
            !s.bot.scanning && s.bot.busy == null && s.bot.receiptCount < 4
        if (accept) send(Intent.Bot(BotEvent.Receipt(listOf(uri))))
        accept
    }
    val exposure = remember(member.key) { ExposedMessages() }
    val progressSink by rememberUpdatedState(send)
    LaunchedEffect(listState, member.key) {
        snapshotFlow { listState.isScrollInProgress }.collect { progressSink(Intent.Scrolling(it)) }
    }
    val hidden = LocalCycleHidden.current || !member.writable
    val cycles = remember(hidden, s.online, s.cycleLoading, s.cycleCards) {
        CycleHistoryUi(hidden, s.online, s.cycleLoading, s.cycleCards)
    }
    val pending = s.pendingCycle
    val cycle = remember(hidden, s.online, pending, s.cycleReady, s.cycleSending) {
        pending?.let {
            CycleDraftUi(it.card.takeIf { !hidden && s.online && s.cycleReady }, hidden, s.online, s.cycleSending)
        }
    }
    val canAct = member.writable && cycle == null
    // 把本次预览的令牌绑定到点击事件，撤权、切换或取消后不能将这次点击降级成普通消息。
    val submit: () -> Unit = {
        if (pending != null) send(Intent.SendCycle(pending.token))
        else send(Intent.Send(fullEditor = fullEditorOpen))
    }
    val latestItems by rememberUpdatedState(s.items)
    val latestSend by rememberUpdatedState(send)
    val quotedThumbnail = remember(s.quote) { s.quote?.let { summarizeBubbleQuote(it).second } }
    val latestQuotedThumbnail by rememberUpdatedState(quotedThumbnail)
    // 按列表实际可见范围请求小图。列表预组合、后台准备和上传进度变化不应触发下载。
    LaunchedEffect(listState, member.key) {
        snapshotFlow {
            buildSet {
                latestQuotedThumbnail?.let { add(it) }
                for (row in listState.layoutInfo.visibleItemsInfo) {
                    val item = latestItems.getOrNull(row.index) as? BubbleItem ?: continue
                    if (row.key == item.stableKey) addVisibleThumbnails(item)
                }
            }.toList()
        }.collect { if (it.isNotEmpty()) latestSend(Intent.VisibleThumbnails(it)) }
    }
    LaunchedEffect(listState) {
        snapshotFlow {
            listState.layoutInfo.visibleItemsInfo.mapNotNull { row ->
                val item = latestItems.getOrNull(row.index) as? BubbleItem
                item?.takeIf { it.stableKey == row.key && it.isCycleCard && !it.recalled }?.messageId
            }
        }.collect { latestSend(Intent.VisibleCycles(it)) }
    }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val startCompanion = LocalStartCompanion.current
    val voiceCtrl = remember { BottomVoiceController() }
    val recordPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) android.widget.Toast.makeText(context, "请授予麦克风权限后录音", android.widget.Toast.LENGTH_SHORT).show()
    }

    LaunchedEffect(requestCall) {
        if (requestCall) {
            sheet = Sheet.Dial
            consumed()
        }
    }
    /** 文档选择器无数量限制，超限时整批提示，避免静默丢失所选文件。 */
    fun selectDocuments(uris: List<Uri>, inline: Boolean): Unit {
        if (!canAct || uris.isEmpty()) return
        if (uris.any { it.scheme != "content" || it.authority == "${context.packageName}.fileprovider" }) {
            Toast.makeText(context, "无法读取所选文件，请重新选择", Toast.LENGTH_SHORT).show()
            return
        }
        val limit = if (inline) 9 - s.draftImages.size else 9
        if (uris.size > limit) {
            val hint = if (inline) "草稿最多 9 张图片，还可插入 ${limit.coerceAtLeast(0)} 张" else "每次最多选择 9 个附件"
            Toast.makeText(context, hint, Toast.LENGTH_SHORT).show()
            return
        }
        selection = MediaSelection(uris, inline)
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        selectDocuments(it, inline = false)
    }
    val mdImagePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        selectDocuments(it, inline = true)
    }
    var captureUri by rememberSaveable(member.key) { mutableStateOf<Uri?>(null) }
    val takePhoto = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        if (ok && canAct) captureUri?.let { selection = MediaSelection(listOf(it), forcedKind = "image") }
        captureUri = null
    }
    val takeVideo = rememberLauncherForActivityResult(ActivityResultContracts.CaptureVideo()) { ok ->
        if (ok && canAct) captureUri?.let { selection = MediaSelection(listOf(it), forcedKind = "video") }
        captureUri = null
    }
    fun newCaptureUri(ext: String): Uri {
        val dir = File(context.cacheDir, "capture").apply { mkdirs() }
        val file = File(dir, "cap_${System.currentTimeMillis()}.$ext")
        return FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file).also { captureUri = it }
    }
    var video by rememberSaveable { mutableStateOf(false) }
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        if (result.isNotEmpty() && result.values.all { it }) send(Intent.Dial(video))
    }
    val cameraPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) takePhoto.launch(newCaptureUri("jpg"))
    }
    val sleeping = LocalSleepVoice.current
    val videoCamPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        if (!sleeping && result.isNotEmpty() && result.values.all { it }) takeVideo.launch(newCaptureUri("mp4"))
    }

    if (s.noise) Noise(ambience)
    val showDuo = canAct && s.duo.visible && s.duo.view.state?.couple == member.pair.id
    if (canAct && s.duo.view.state?.couple == member.pair.id) FocusTargets(s.duo, send)
    val tools: @Composable () -> Unit = {
        if (showDuo) DuoCard(s.duo, member.uid, send)
        if (s.partnerFocus != null || s.mine) {
            val warning = LocalFluentPalette.current.warning
            GlassCard("", "focus.card", accentColor = warning) {
                if (s.mine) {
                    val label = if (s.duo.view.state?.mode == DuoMode.Together) "双人专注" else "我正在专注"
                    PillBadge("$label · ${s.mineFocusTitle.ifBlank { "专注中" }}", Tone.Warning)
                    FocusCountdown(s.duo.view, s.mineFocusEndsAt)
                    if (!s.duo.view.online && canAct) FluentButton("重新连接", ButtonStyle.Ghost,
                        Modifier.testTag("duo.reconnect")) { send(Intent.Duo(FocusAction.Refresh)) }
                }
                if (s.partnerFocus != null) {
                    Heading("对方正在专注 · " + s.partnerFocus)
                    if (s.duo.view.state?.mode != DuoMode.Together) FocusCountdown(s.duo.view, s.partnerFocusEndsAt)
                    Muted("普通消息将静默送达。")
                    if (canAct) FluentButton(if (s.urgent) "取消紧急穿透" else "紧急穿透",
                        ButtonStyle.Danger, Modifier.testTag("urgent"), Icons.Rounded.Bolt) {
                        if (s.urgent) send(Intent.Pierce) else confirm = true
                    }
                }
            }
        }
        if (s.tools || s.noise) {
            val p = LocalFluentPalette.current
            GlassCard("", "watch", overlay = Brush.linearGradient(listOf(p.secondary.copy(.2f), p.primary.copy(.18f)))) {
                Heading("伴奏白噪音")
                Actions {
                    Ambience.entries.forEach { kind ->
                        val active = s.noise && ambience == kind
                        val rain = kind == Ambience.Rain
                        FluentButton(if (rain) "雨声" else "壁炉", if (active) ButtonStyle.Primary else ButtonStyle.Ghost,
                            Modifier.testTag(if (rain) "noise" else "noise.fire"),
                            if (rain) Icons.Rounded.WaterDrop else Icons.Rounded.LocalFireDepartment) {
                            ambience = kind
                            if (!s.noise || active) send(Intent.Noise)
                        }
                    }
                }
            }
        }
        if (tablet) GlassCard("私密聊天", "chat.info") {
            Muted("支持左滑气泡快捷引用，点击气泡可复制或撤回。")
            PillBadge("Room + SQLCipher", Tone.Success, icon = Icons.Rounded.Lock)
        }
    }

    val media = s.media
    val loader = remember(media) { { id: String -> media[id] } }
    CompositionLocalProvider(LocalMediaLoader provides loader, LocalInlineProgress provides s.downloads) {
        Box(Modifier.fillMaxSize()) {
            Column(
                Modifier.fillMaxSize().testTag("chat").padding(horizontal = 19.dp)
                    .padding(top = 12.dp, bottom = LocalNavInset.current + 8.dp),
                Arrangement.spacedBy(10.dp),
            ) {
                // 极简标题栏：返回 + 对方头像/用户名/在线状态/对方状态 + 通话 & 更多
                val p = LocalFluentPalette.current
                val statusSummary = when {
                    s.partnerTyping -> "对方正在输入…"
                    s.partnerFocus != null -> "🔕 专注「${s.partnerFocus}」"
                    s.partnerStatusText.isNotBlank() -> s.partnerStatusText
                    else -> if (s.partnerOnline) "对方在线" else "对方离线"
                }
                Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                    if (!tablet) {
                        IconPill(Icons.AutoMirrored.Rounded.ArrowBack, "返回", "chat.back", onClick = onBack)
                    }
                    Box(Modifier.size(48.dp).clip(CircleShape)
                        .patAvatar(LocalMoment.current.takeIf { member.writable }, "chat.pat")) {
                        if (s.partnerAvatarFile != null) LoomiImage(s.partnerAvatarFile, member.partnerName, Modifier.fillMaxSize(), ContentScale.Crop)
                        else GradientAvatar(member.partnerName, 48.dp)
                    }
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                member.partnerName,
                                Modifier.weight(1f, fill = false).widthIn(max = 150.dp),
                                fontSize = 17.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Box(Modifier.size(8.dp).clip(CircleShape).background(if (s.partnerOnline) p.success else p.textSecondary.copy(.45f)))
                            Text(
                                if (s.partnerOnline) "在线" else "离线",
                                fontSize = 11.5.sp,
                                maxLines = 1,
                                softWrap = false,
                                color = if (s.partnerOnline) p.success else p.textSecondary,
                            )
                        }
                        Text(
                            statusSummary,
                            fontSize = 11.5.sp,
                            color = if (s.partnerTyping) p.primary else p.textSecondary,
                            fontWeight = if (s.partnerTyping) FontWeight.Medium else FontWeight.Normal,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (canAct) IconPill(Icons.Rounded.Schedule, "定时发送", "chat.scheduled") {
                        scheduleOpen = true
                        send(Intent.Schedule(ScheduleAction.Refresh))
                    }
                    if (canAct) IconPill(Icons.Rounded.Call, "通话", "dial") { sheet = Sheet.Dial }
                    Box {
                        IconPill(Icons.Rounded.MoreVert, "更多", "chat.more", moreOpen) { moreOpen = true }
                        if (moreOpen) {
                            ChatMoreGlassPopover(
                                draft = draft,
                                searching = s.searching,
                                mineFocus = s.mine,
                                partnerFocus = s.partnerFocus != null,
                                urgent = s.urgent,
                                toolsOpen = s.tools,
                                writable = canAct,
                                onDismiss = { moreOpen = false },
                                onCommands = {
                                    moreOpen = false
                                    send(Intent.Bot(BotEvent.Open(BotPage.Help)))
                                },
                                onMarkers = {
                                    moreOpen = false
                                    send(Intent.Markers(MarkerAction.Open()))
                                },
                                onGif = {
                                    moreOpen = false
                                    send(Intent.Stars(StarAction.Open(gif = true)))
                                },
                                onStars = {
                                    moreOpen = false
                                    send(Intent.Stars(StarAction.Open()))
                                },
                                onToggleSearch = {
                                    send(Intent.Search(!s.searching, ""))
                                    moreOpen = false
                                },
                                onToggleFocus = {
                                    moreOpen = false
                                    if (s.mine) send(Intent.Duo(FocusAction.Act(DuoAction.Stop, s.duo.view.state?.mine.orEmpty())))
                                    else sheet = Sheet.Focus
                                },
                                onStartCompanion = { mode ->
                                    moreOpen = false
                                    val blocked = s.partnerFocus != null && !s.urgent
                                    if (blocked) confirm = true
                                    else startCompanion(mode, s.partnerFocus != null, s.urgent)
                                },
                                onToggleTools = {
                                    send(Intent.Tools)
                                    moreOpen = false
                                },
                            )
                        }
                    }
                }

                ChatLocationStrip(s.myPresence, s.partnerPresence)
                if (canAct && !LocalCycleHidden.current) MarkerStrip(s.markers, member.uid, s, send)
                Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    if (tablet) Column(Modifier.weight(.88f).verticalScroll(rememberScrollState()),
                        Arrangement.spacedBy(14.dp)) { tools() }
                    Column(Modifier.weight(1.12f), Arrangement.spacedBy(8.dp)) {
                        if (!tablet && cycle == null && (showDuo || s.mine || s.partnerFocus != null || s.tools || s.noise)) {
                            Column(Modifier.heightIn(max = 220.dp).verticalScroll(rememberScrollState()),
                                Arrangement.spacedBy(8.dp)) { tools() }
                        }
                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            CompositionLocalProvider(LocalExposure provides exposure) {
                                MessageTimeline(
                                    pageReady = s.pageReady,
                                    initialUnread = s.initialUnread,
                                    canRead = member.writable && s.duo.targets == null && sheet == null && s.bot.page == null && !confirm && !moreOpen &&
                                        !fullEditorOpen && s.imageText == null && s.voiceText == null && s.translation == null && s.creation.source == null && !s.stars.open && !s.markers.open && previewPhoto == null && s.openedMedia == null &&
                                        reactPickerTarget == null && selection.uris.isEmpty() &&
                                        s.receipt == null && !LocalChatCovered.current && !requestCall &&
                                        !s.searching && s.targetSeq == 0L && LocalNoticeJump.current == null,
                                    items = s.items,
                                    cycles = cycles,
                                    media = s.media,
                                    reactions = s.reactions,
                                    myUid = member.uid,
                                    partnerName = member.partnerName,
                                    hasMore = s.hasMore,
                                    isAtBottom = s.isAtBottom,
                                    scrollToBottomTick = s.scrollToBottomTick,
                                    pendingScrollToKey = s.pendingScrollToKey,
                                    jumpToMsgKey = s.jumpToMsgKey,
                                    writable = canAct,
                                    listState = listState,
                                    onViewportBottom = { send(Intent.ViewportBottom(it)) },
                                    onLoadMore = { send(Intent.LoadMore) },
                                    onQuote = { send(Intent.Quote(it)) },
                                    onRecall = { send(Intent.Recall(it)) },
                                    onReact = { mid, em -> send(Intent.ReactMessage(mid, em)) },
                                    onOpenReactPicker = { reactPickerTarget = it },
                                    onRetry = { send(Intent.Retry(it)) },
                                    onOpenMedia = { send(Intent.Open(it)) },
                                    onJumpToQuote = { send(Intent.JumpToQuote(it)) },
                                    onClearHighlight = { send(Intent.ClearHighlight) },
                                    onClearPendingScroll = { send(Intent.ClearPendingScroll) },
                                    onPreviewPhoto = { previewPhoto = it },
                                    onMediaAction = send,
                                    onDismissIme = {
                                        focusManager.clearFocus()
                                        keyboard?.hide()
                                        emojiOpen = false
                                    },
                                    onOpenDailyQuestion = onOpenDailyQuestion,
                                    onOpenPlazaPost = onOpenPlazaPost,
                                    onOpenFinanceTransaction = onOpenFinanceTransaction,
                                )
                            }
                            ScrollToBottomFab(
                                visible = !s.isAtBottom || s.unreadCount > 0,
                                unreadCount = s.unreadCount,
                                modifier = Modifier.align(Alignment.BottomEnd).padding(end = 4.dp, bottom = 10.dp),
                                onClick = { send(Intent.ScrollToBottom) },
                            )
                        }
                        if (!hidden && cycle == null && !fullEditorOpen) BotDock(
                            s.bot, if (s.botComposerEnabled()) draft else "", member,
                            pickReceipt = { receiptPicker.launch(arrayOf("image/*")) }, scanPhoto = scanPhoto,
                        ) { send(Intent.Bot(it)) }
                        if (member.writable && s.draftUnavailable) {
                            var confirm by remember(member.key) { mutableStateOf(false) }
                            Muted("聊天草稿读取失败，原稿已保留。请检查剩余空间后重试。")
                            Row {
                                Action("重新读取", "draft.reload") { send(Intent.ReloadDraft(false)) }
                                Action("清除草稿", "draft.discard") { confirm = true }
                            }
                            if (confirm) FluentSheet("清除当前聊天草稿？", { confirm = false }) {
                                Muted("草稿文字和插图将无法找回。待发消息和备份恢复的待取副本会保留。")
                                Action("确认清除", "draft.discard.confirm") {
                                    confirm = false
                                    send(Intent.ReloadDraft(true))
                                }
                                Action("取消", "draft.discard.cancel") { confirm = false }
                            }
                        } else if (member.writable) ChatComposer(
                            draft = draft,
                            cycle = cycle,
                            onClearCycle = { send(Intent.ClearCycle) },
                            quote = s.quote,
                            quoteQuestion = s.quoteQuestion,
                            quotePost = s.quotePost,
                            quoteTx = s.quoteTx,
                            draftImages = s.draftImages,
                            preparingImages = s.preparingImages,
                            media = s.media,
                            urgent = s.urgent,
                            emojiOpen = emojiOpen,
                            focusTick = s.focusComposerTick,
                            voiceCtrl = voiceCtrl,
                            onRequestRecordPerm = { recordPerm.launch(Manifest.permission.RECORD_AUDIO) },
                            onToggleEmoji = { emojiOpen = !emojiOpen },
                            onCloseEmoji = { emojiOpen = false },
                            onExpandEditor = { emojiOpen = false; fullEditorOpen = true },
                            onType = { send(Intent.Type(it)) },
                            onSend = submit,
                            onNudge = { send(Intent.Nudge) },
                            onSticker = { send(Intent.Send(it)) },
                            onCancelQuote = { send(Intent.Quote(null)) },
                            onCancelQuestionQuote = { send(Intent.QuoteQuestion(null)) },
                            onCancelPostQuote = { send(Intent.QuotePost(null)) },
                            onCancelTransactionQuote = { send(Intent.QuoteTransaction(null)) },
                            onRemoveInlineImage = { send(Intent.RemoveInlineImage(it)) },
                            onRetryInlineImage = { send(Intent.RetryInlineImage(it)) },
                            onCameraPhoto = { cameraPerm.launch(Manifest.permission.CAMERA) },
                            onCameraVideo = { videoCamPerm.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)) },
                            onPickMedia = { picker.launch(arrayOf("*/*")) },
                            onPickMdImage = { mdImagePicker.launch(arrayOf("image/*")) },
                            onPreviewPhoto = { previewPhoto = it },
                            onSendVoice = { send(Intent.Attach(it, voice = true)) },
                        )
                    }
                }
            }
            // 同窗口底部毛玻璃录音对话框（失焦长按输入框时弹出）
            if (cycle == null) BottomVoiceRecordOverlay(voiceCtrl) { uri ->
                send(Intent.Attach(uri, voice = true))
            }
        }
    }
    if (canAct) {
        reactPickerTarget?.let { targetId ->
            val selected = s.reactions[targetId].orEmpty()
                .filter { it.userId == member.uid }
                .map { it.emoji }
                .toSet()
            FluentEmojiPickerSheet(
                title = "选择消息表情",
                selectedEmojis = selected,
                onSelect = { emoji ->
                    send(Intent.ReactMessage(targetId, emoji))
                    reactPickerTarget = null
                },
                onDismiss = { reactPickerTarget = null },
            )
        }
    }
    if (fullEditorOpen && member.writable) {
        FullScreenComposerDialog(
            draft = draft,
            cycle = cycle,
            onClearCycle = { send(Intent.ClearCycle) },
            quote = s.quote,
            quoteQuestion = s.quoteQuestion,
            quotePost = s.quotePost,
            quoteTx = s.quoteTx,
            draftImages = s.draftImages,
            preparingImages = s.preparingImages,
            media = s.media,
            urgent = s.urgent,
            onDismiss = { fullEditorOpen = false },
            onType = { send(Intent.Type(it)) },
            onPickMdImage = { mdImagePicker.launch(arrayOf("image/*")) },
            onRemoveInlineImage = { send(Intent.RemoveInlineImage(it)) },
            onRetryInlineImage = { send(Intent.RetryInlineImage(it)) },
            onCancelQuote = { send(Intent.Quote(null)) },
            onCancelQuestionQuote = { send(Intent.QuoteQuestion(null)) },
            onCancelPostQuote = { send(Intent.QuotePost(null)) },
            onCancelTransactionQuote = { send(Intent.QuoteTransaction(null)) },
            onClearDraft = { send(Intent.ClearDraft) },
            onPreviewPhoto = { previewPhoto = it },
            onSend = {
                submit()
                fullEditorOpen = false
            },
        )
    }
    // 保持在全屏编辑器上方；插图确认只写入草稿，发送附件才移交上传队列。
    if (canAct && selection.uris.isNotEmpty()) {
        MediaSelectionDialog(
            selection = selection,
            urgent = s.urgent,
            preparingImages = s.preparingImages,
            onConfirm = { picks ->
                if (selection.uris.isNotEmpty()) {
                    val inline = selection.inline
                    selection = MediaSelection()
                    send(if (inline) Intent.InsertImages(picks) else Intent.SendAttachments(picks))
                }
            },
            onDismiss = { selection = MediaSelection() },
        )
    }
    s.receipt?.let { ReceiptSheet(it) { send(Intent.Receipt(null)) } }
    previewPhoto?.let { FullscreenImageDialog(it) { previewPhoto = null } }
    s.openedMedia?.let { request ->
        key(request.file) {
            HoldMedia(request.file)
            val consumedMedia = { send(Intent.MediaConsumed) }
            when (request.kind) {
                "image" -> FullscreenImageDialog(request.file, consumedMedia)
                "video" -> FullscreenVideoDialog(request.file, consumedMedia)
                else -> OpenAttachment(request, consumedMedia)
            }
        }
    }
    if (canAct) when (sheet) {
        Sheet.Dial -> FluentSheet("通话与实时陪伴", { sheet = null }) {
            val p = LocalFluentPalette.current
            val blocked = s.partnerFocus != null && !s.urgent
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                    .background(Brush.linearGradient(listOf(p.primary.copy(.14f), p.loveAccent.copy(.12f))))
                    .border(1.dp, p.borderHighlight.copy(.35f), RoundedCornerShape(16.dp))
                    .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(Modifier.size(40.dp).clip(CircleShape)) {
                    if (s.partnerAvatarFile != null) LoomiImage(s.partnerAvatarFile, member.partnerName, Modifier.fillMaxSize(), ContentScale.Crop)
                    else GradientAvatar(member.partnerName, 40.dp)
                }
                Column(Modifier.weight(1f)) {
                    Heading(member.partnerName)
                    Muted(if (s.partnerOnline) "● 在线 · DTLS-SRTP 加密" else "● 当前离线")
                }
                PillBadge(if (blocked) "专注中" else "可连接", if (blocked) Tone.Warning else Tone.Success)
            }
            if (blocked) {
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                        .background(p.warning.copy(.10f)).padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Muted("对方正在专注「${s.partnerFocus}」", Modifier.weight(1f))
                    FluentButton("紧急穿透", ButtonStyle.Danger, Modifier.testTag("dial.urgent")) { confirm = true }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                listOf(false to ("语音通话" to "高清降噪 · 支持小窗"), true to ("视频通话" to "1080p 面对面")).forEach { (camera, texts) ->
                    Column(
                        Modifier.weight(1f).testTag("dial.$camera")
                            .clip(RoundedCornerShape(18.dp))
                            .background(p.cardSurface.copy(if (blocked) .45f else .82f))
                            .border(1.dp, p.borderHighlight.copy(.35f), RoundedCornerShape(18.dp))
                            .clickable(enabled = !blocked) {
                                video = camera
                                sheet = null
                                permissions.launch(if (camera) arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)
                                    else arrayOf(Manifest.permission.RECORD_AUDIO))
                            }
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(
                            Modifier.size(38.dp).clip(RoundedCornerShape(12.dp))
                                .background(Brush.linearGradient(listOf(p.primary, p.loveAccent))),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(if (camera) Icons.Rounded.Videocam else Icons.Rounded.Call, null, tint = Color.White, modifier = Modifier.size(20.dp))
                        }
                        Heading(texts.first)
                        Muted(texts.second)
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                listOf(
                    Triple(SessionMode.Listen, "🎧 一起听", "共享系统音频 · 可选开麦"),
                    Triple(SessionMode.Watch, "📺 一起看", "共享手机投屏 · 边看边聊"),
                ).forEach { (mode, title, desc) ->
                    Column(
                        Modifier.weight(1f).testTag("dial.${mode.wire}")
                            .clip(RoundedCornerShape(18.dp))
                            .background(p.cardSurface.copy(if (blocked) .45f else .82f))
                            .border(1.dp, p.borderHighlight.copy(.35f), RoundedCornerShape(18.dp))
                            .clickable(enabled = !blocked) {
                                sheet = null
                                startCompanion(mode, s.partnerFocus != null, s.urgent)
                            }
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(
                            Modifier.size(38.dp).clip(RoundedCornerShape(12.dp))
                                .background(Brush.linearGradient(listOf(p.secondary, p.primary))),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                if (mode == SessionMode.Listen) Icons.Rounded.Headphones else Icons.Rounded.Cast,
                                null, tint = Color.White, modifier = Modifier.size(20.dp),
                            )
                        }
                        Heading(title)
                        Muted(desc)
                    }
                }
            }
            FluentButton("睡眠陪伴 · 后台语音与起床留言", ButtonStyle.Tonal,
                Modifier.fillMaxWidth().testTag("dial.sleep"), enabled = s.partnerFocus == null) {
                sheet = null
                startCompanion(SessionMode.Sleep, false, false)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                FluentButton("🔊 默认免提", if (s.defaultSpeaker) ButtonStyle.Primary else ButtonStyle.Ghost) {
                    send(Intent.ToggleDefaultSpeaker)
                }
                FluentButton("🎧 仅音频接听", if (s.audioOnlyAnswer) ButtonStyle.Primary else ButtonStyle.Ghost) {
                    send(Intent.ToggleAudioOnlyAnswer)
                }
            }
            FluentButton("取消", ButtonStyle.Ghost, Modifier.fillMaxWidth()) { sheet = null }
        }
        Sheet.Focus -> FluentSheet("开启专注模式", { sheet = null }) {
            val panel = s.duo
            val state = panel.view.state
            val ready = canAct && panel.view.online && !panel.busy && focusTitle.isNotBlank() && focusTitle.length <= 80
            val latest = state?.finished
            if (latest != null) {
                if (latest.marked) Muted("上次专注已记入习惯")
                else FluentButton("上次专注 · 查看打卡", ButtonStyle.Ghost, Modifier.testTag("duo.last"),
                    enabled = canAct && panel.view.online && !panel.busy) {
                    sheet = null
                    send(Intent.Duo(FocusAction.Preview(latest.id)))
                }
            }
            Muted("开启后对方发送消息会看到你的专注状态，不被打扰")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("专心学习", "深度工作", "开会中", "准备答辩", "小憩片刻").forEach { preset ->
                    FluentButton(preset, if (focusTitle == preset) ButtonStyle.Primary else ButtonStyle.Ghost) {
                        focusTitle = preset
                    }
                }
            }
            FluentInput("专注事由", focusTitle, Modifier.testTag("focus.title")) { focusTitle = it }
            Muted("专注时长")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(15, 25, 45, 60).forEach { mins ->
                    FluentButton("${mins}分钟", if (focusMins == mins) ButtonStyle.Primary else ButtonStyle.Ghost) {
                        focusMins = mins
                    }
                }
            }
            if (!panel.view.online) FluentButton("联网刷新专注状态", ButtonStyle.Ghost,
                Modifier.testTag("duo.retry")) { send(Intent.Duo(FocusAction.Refresh)) }
            if (panel.view.missing) Muted("当前服务仅支持个人专注，升级后可邀请对方")
            if (state?.invite != null) Muted("开始个人专注将取消当前邀请")
            FluentButton("开始个人专注", ButtonStyle.Primary, Modifier.fillMaxWidth().testTag("focus.start"),
                enabled = ready && (panel.view.missing || state?.mode == DuoMode.Idle)) {
                send(Intent.Duo(FocusAction.Act(DuoAction.Start, state?.key.orEmpty(), focusTitle, focusMins)))
                sheet = null
            }
            if (state != null && state.invite == null) {
                if (state.active.isEmpty()) {
                    Muted("邀请有效 5 分钟，对方接受后一起计时")
                    FluentButton("邀请一起专注", ButtonStyle.Ghost, Modifier.fillMaxWidth().testTag("duo.invite"),
                        enabled = ready) {
                        send(Intent.Duo(FocusAction.Act(DuoAction.Invite, state.key, focusTitle, focusMins)))
                        sheet = null
                    }
                } else Muted("专注中不打扰，结束后请重新邀请")
            }
        }
        null -> Unit
    }
    if (confirm && s.partnerFocus != null && canAct) AlertDialog(onDismissRequest = { confirm = false },
        title = { Heading("确认紧急穿透？") },
        text = { Text("下一条消息或通话会打断对方的专注。") },
        confirmButton = {
            FluentButton("确认", ButtonStyle.Danger, Modifier.testTag("urgent.confirm")) {
                if (!s.urgent) send(Intent.Pierce)
                confirm = false
            }
        }, dismissButton = { Action("稍后再说", "urgent.cancel") { confirm = false } })
}

/** 独立消息列表容器：不接触输入框草稿，具备像素级锚定、分页加载与顶部悬浮日期胶囊。 */
@Composable
private fun MessageTimeline(
    pageReady: Boolean,
    initialUnread: Long,
    canRead: Boolean,
    items: List<ChatListItem>,
    cycles: CycleHistoryUi,
    media: Map<String, File>,
    reactions: Map<String, List<MessageReaction>>,
    myUid: String,
    partnerName: String,
    hasMore: Boolean,
    isAtBottom: Boolean,
    scrollToBottomTick: Int,
    pendingScrollToKey: String?,
    jumpToMsgKey: String?,
    writable: Boolean,
    listState: LazyListState,
    onViewportBottom: (Boolean) -> Unit,
    onLoadMore: () -> Unit,
    onQuote: (BubbleItem) -> Unit,
    onRecall: (String) -> Unit,
    onReact: (String, String) -> Unit,
    onOpenReactPicker: (String) -> Unit,
    onRetry: (String) -> Unit,
    onOpenMedia: (String) -> Unit,
    onJumpToQuote: (String) -> Unit,
    onClearHighlight: () -> Unit,
    onClearPendingScroll: () -> Unit,
    onPreviewPhoto: (File) -> Unit,
    onMediaAction: (Intent) -> Unit,
    onOpenDailyQuestion: (String) -> Unit,
    onOpenPlazaPost: (String) -> Unit,
    onOpenFinanceTransaction: (String) -> Unit,
    onDismissIme: () -> Unit,
) {
    // 只把用户手势触发的滚动视为收起输入法的信号；自动回底/锚定不得抢焦点或隐藏键盘。
    val programmaticScrolls = remember { intArrayOf(0) }
    suspend fun autoScroll(block: suspend () -> Unit) {
        programmaticScrolls[0]++
        try {
            block()
        } finally {
            programmaticScrolls[0]--
        }
    }
    suspend fun scrollToLatest() {
        autoScroll {
            if (listState.firstVisibleItemIndex > 8) listState.scrollToItem(0)
            else listState.animateScrollToItem(0)
        }
    }

    // 反向列表先将目标放在视口靠上位置，不让首帧的最新气泡推进阅读。
    var positioned by remember(listState) { mutableStateOf(false) }
    var locating by remember { mutableStateOf(false) }
    val exposure = LocalExposure.current
    if (exposure != null) ObserveReading(exposure, listState,
        canRead && positioned && !locating && jumpToMsgKey == null) { onMediaAction(Intent.Viewed(it)) }
    LaunchedEffect(pageReady, initialUnread, listState) {
        if (!pageReady || positioned) return@LaunchedEffect
        val index = items.indexOfFirst { it.covers(initialUnread) }
        if (index >= 0 && jumpToMsgKey == null && pendingScrollToKey == null && scrollToBottomTick == 0) {
            autoScroll { listState.scrollToItem(index, -(listState.layoutInfo.viewportSize.height * .65f).toInt()) }
        }
        withFrameNanos { }
        positioned = true
    }

    // 1. 监听是否处于列表底部（reverseLayout = true 时 index == 0 即最新底部）
    val atBottomNow by remember {
        derivedStateOf { listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset <= 12 }
    }
    LaunchedEffect(atBottomNow) { onViewportBottom(atBottomNow) }

    // 2. 分页预加载（滑近顶部即列表末尾时触发）
    val shouldLoadMore by remember(hasMore, items.size) {
        derivedStateOf {
            if (!hasMore || items.isEmpty()) false
            else (listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) >= items.size - 10
        }
    }
    LaunchedEffect(shouldLoadMore) { if (shouldLoadMore) onLoadMore() }

    // 3. 发送消息后确保滚动到底部；其余情况在顶部插入历史消息时保持像素锚定
    var prevTopKey by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(items.firstOrNull()?.stableKey, pendingScrollToKey, positioned) {
        if (!positioned || jumpToMsgKey != null) return@LaunchedEffect
        val first = items.firstOrNull()
        val oldKey = prevTopKey
        val newTopKey = first?.stableKey
        if (pendingScrollToKey != null && newTopKey == pendingScrollToKey) {
            scrollToLatest()
            onClearPendingScroll()
            prevTopKey = newTopKey
            return@LaunchedEffect
        }
        if (first is BubbleItem && first.mine && first.status == MsgStatus.Sending && oldKey != newTopKey) {
            scrollToLatest()
            prevTopKey = newTopKey
            return@LaunchedEffect
        }
        if (oldKey != null && newTopKey != null && oldKey != newTopKey) {
            // 有稳定 key 的 LazyColumn 自动保留历史锚点，不再二次加上新增条数。
            if (isAtBottom && !listState.isScrollInProgress) scrollToLatest()
        }
        prevTopKey = newTopKey
    }

    // 4. 用户主动发送或点击回底气泡时平滑滚到底部
    LaunchedEffect(scrollToBottomTick) {
        if (scrollToBottomTick > 0 && items.isNotEmpty()) {
            autoScroll { listState.animateScrollToItem(0) }
        }
    }

    // 5. 直接定位引用、通知或未读，避免中间画面推进累计已读。
    var highlightedKey by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(jumpToMsgKey) {
        val key = jumpToMsgKey ?: return@LaunchedEffect
        val idx = items.indexOfFirst { it.stableKey == key }
        locating = true
        try {
            if (idx >= 0) {
                autoScroll { listState.scrollToItem(idx, -(listState.layoutInfo.viewportSize.height * .55f).toInt()) }
                withFrameNanos { }
                highlightedKey = key
            }
        } finally {
            locating = false
            onClearHighlight()
        }
    }
    LaunchedEffect(highlightedKey) {
        if (highlightedKey != null) {
            delay(1300)
            highlightedKey = null
        }
    }

    // 6. 滚动时收起输入法并显示悬浮日期胶囊
    LaunchedEffect(listState.isScrollInProgress) {
        if (listState.isScrollInProgress && programmaticScrolls[0] == 0) onDismissIme()
    }
    var showDatePill by remember { mutableStateOf(false) }
    LaunchedEffect(listState.isScrollInProgress) {
        if (listState.isScrollInProgress && programmaticScrolls[0] == 0) {
            showDatePill = true
        } else if (showDatePill) {
            delay(1100)
            showDatePill = false
        }
    }
    val topDateLabel by remember(items) {
        derivedStateOf {
            val topVisibleIdx = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            when (val item = items.getOrNull(topVisibleIdx)) {
                is BubbleItem -> item.dateLabel
                is NudgeBannerItem -> item.dateLabel
                is DateDividerItem -> item.label
                null -> ""
            }
        }
    }

    Box(Modifier.fillMaxSize().pointerInput(Unit) {
        detectTapGestures { onDismissIme() }
    }) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().testTag("messages"),
            reverseLayout = true,
            contentPadding = PaddingValues(top = 8.dp, bottom = 6.dp),
        ) {
            items(
                items = items,
                key = { it.stableKey },
                contentType = { it.contentType },
            ) { item ->
                if (item is BubbleItem && !item.recalled) {
                    val area = if (item.quoteTx != null) LockArea.Ledger else item.chatCard?.protection()
                    if (needsUnlock(area)) return@items
                }
                when (item) {
                    is DateDividerItem -> if (item.stableKey.startsWith("unread_")) {
                        Row(Modifier.fillMaxWidth().padding(vertical = 12.dp).testTag("chat.unread.divider"),
                            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            val tint = LocalFluentPalette.current.primary
                            HorizontalDivider(Modifier.weight(1f), color = tint.copy(alpha = .26f))
                            Text(item.label, color = tint, fontSize = 12.sp)
                            HorizontalDivider(Modifier.weight(1f), color = tint.copy(alpha = .26f))
                        }
                    } else DateDividerRow(item.label)
                    is NudgeBannerItem -> NudgeBannerRow(item, partnerName)
                    is BubbleItem -> if (item.chatCard != null && (item.chatCard.kind != "reference" || item.chatCard.bot == BotIdentity.Zhang)) {
                        SharedBotCard(item.chatCard, item.messageId, item.timeText, item.stableKey == highlightedKey, Modifier.reportExposure(item))
                    } else ChatBubbleRow(
                        item = item,
                        cycles = cycles,
                        mediaFile = item.mediaId?.let { media[it] },
                        quoteMediaFile = item.quoteMediaId?.let { media[it] },
                        postQuoteMediaFile = item.quotePost?.mediaId?.takeIf { it.isNotBlank() }?.let { media[it] },
                        txReceiptMediaFile = item.quoteTx?.receiptMediaId?.takeIf { it.isNotBlank() }?.let { media[it] },
                        msgReactions = reactions[item.messageId].orEmpty(),
                        myUid = myUid,
                        writable = writable,
                        highlighted = item.stableKey == highlightedKey,
                        onQuote = onQuote,
                        onRecall = onRecall,
                        onReact = onReact,
                        onRetry = onRetry,
                        onOpenMedia = onOpenMedia,
                        onJumpToQuote = onJumpToQuote,
                        onPreviewPhoto = onPreviewPhoto,
                        onMediaAction = onMediaAction,
                        onOpenReactPicker = onOpenReactPicker,
                        onOpenDailyQuestion = onOpenDailyQuestion,
                        onOpenPlazaPost = onOpenPlazaPost,
                        onOpenFinanceTransaction = onOpenFinanceTransaction,
                    )
                }
            }
        }

        AnimatedVisibility(
            visible = showDatePill && topDateLabel.isNotBlank(),
            enter = fadeIn(tween(150)),
            exit = fadeOut(tween(300)),
            modifier = Modifier.align(Alignment.TopCenter).padding(top = 6.dp),
        ) {
            val p = LocalFluentPalette.current
            Box(
                Modifier.clip(CircleShape)
                    .background(p.acrylicSurface.copy(.88f))
                    .border(1.dp, p.borderHighlight.copy(.45f), CircleShape)
                    .padding(horizontal = 12.dp, vertical = 4.dp),
            ) {
                Text(topDateLabel, color = p.textSecondary, fontSize = 11.5.sp, fontWeight = FontWeight.Medium)
            }
        }
    }
}

@Composable
private fun DateDividerRow(label: String) {
    val p = LocalFluentPalette.current
    Box(Modifier.fillMaxWidth().padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
        Box(
            Modifier.clip(CircleShape)
                .background(p.acrylicSurface.copy(.64f))
                .border(1.dp, p.borderHighlight.copy(.35f), CircleShape)
                .padding(horizontal = 11.dp, vertical = 3.dp),
        ) {
            Text(label, color = p.textSecondary, fontSize = 11.sp, fontWeight = FontWeight.Medium)
        }
    }
}

/** Telegram 风格输入框右上方悬浮回底 / 未读消息气泡。 */
@Composable
private fun ScrollToBottomFab(
    visible: Boolean,
    unreadCount: Int,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(160)) + scaleIn(tween(160), initialScale = .8f),
        exit = fadeOut(tween(140)) + scaleOut(tween(140), targetScale = .8f),
        modifier = modifier,
    ) {
        val p = LocalFluentPalette.current
        Box(Modifier.testTag("chat.scrollBottom")) {
            GlassSurface(
                modifier = Modifier.size(44.dp).clickable(onClick = onClick),
                pill = true,
            ) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.KeyboardArrowDown, "回到底部", tint = p.primary, modifier = Modifier.size(24.dp))
                }
            }
            if (unreadCount > 0) {
                Box(
                    Modifier.align(Alignment.TopEnd).offset(x = 3.dp, y = (-5).dp)
                        .defaultMinSize(minWidth = 20.dp, minHeight = 20.dp)
                        .clip(CircleShape)
                        .background(p.loveAccent)
                        .padding(horizontal = 5.dp, vertical = 1.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        if (unreadCount > 99) "99+" else unreadCount.toString(),
                        color = Color.White,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }
    }
}

@Composable
private fun ChatComposer(
    draft: String,
    cycle: CycleDraftUi?,
    onClearCycle: () -> Unit,
    quote: BubbleItem?,
    quoteQuestion: QuotedQuestion?,
    quotePost: QuotedPost?,
    quoteTx: QuotedTransaction?,
    draftImages: List<DraftInlineImage>,
    preparingImages: Boolean,
    media: Map<String, File>,
    urgent: Boolean,
    emojiOpen: Boolean,
    focusTick: Int,
    voiceCtrl: BottomVoiceController,
    onRequestRecordPerm: () -> Unit,
    onToggleEmoji: () -> Unit,
    onCloseEmoji: () -> Unit,
    onExpandEditor: () -> Unit,
    onType: (String) -> Unit,
    onSend: () -> Unit,
    onNudge: () -> Unit,
    onSticker: (String) -> Unit,
    onCancelQuote: () -> Unit,
    onCancelQuestionQuote: () -> Unit,
    onCancelPostQuote: () -> Unit,
    onCancelTransactionQuote: () -> Unit,
    onRemoveInlineImage: (String) -> Unit,
    onRetryInlineImage: (String) -> Unit,
    onCameraPhoto: () -> Unit,
    onCameraVideo: () -> Unit,
    onPickMedia: () -> Unit,
    onPickMdImage: () -> Unit,
    onPreviewPhoto: (File) -> Unit,
    onSendVoice: (Uri) -> Unit,
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val p = LocalFluentPalette.current
    val keyboard = LocalSoftwareKeyboardController.current
    val member = LocalMember.current
    val sleeping = LocalSleepVoice.current
    val focusRequester = remember { FocusRequester() }
    var inputFocused by remember { mutableStateOf(false) }
    // 用户键入时保留输入法组合状态；选择指令补全时把光标放到已补全文字末尾。
    var editing by remember(member.key) { mutableStateOf(TextFieldValue(draft, TextRange(draft.length))) }
    val editor = if (draft == editing.text) editing else TextFieldValue(draft, TextRange(draft.length))
    SideEffect { if (editing != editor) editing = editor }
    var inputOriginInRoot by remember { mutableStateOf(Offset.Zero) }
    LaunchedEffect(focusTick) {
        // 先展示完整预览，附言可选；首次插入卡片不让软键盘遮住内容。
        if (focusTick > 0 && cycle == null) {
            onCloseEmoji()
            focusRequester.requestFocus()
            keyboard?.show()
        }
    }

    GlassSurface(Modifier.fillMaxWidth().testTag("composer")) {
        Column(Modifier.padding(10.dp), Arrangement.spacedBy(8.dp)) {
            if (cycle != null) {
                // 先测量输入与发送行，小屏键盘弹出时只压缩可滚动的预览区。
                Box(Modifier.weight(1f, fill = false)) {
                    CycleDraftPreview(cycle, "composer.cycle", onClearCycle)
                }
            } else if (quotePost != null) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    PlazaQuoteCard(
                        q = quotePost,
                        myUid = member.uid,
                        ink = p.textPrimary,
                        mediaFile = quotePost.mediaId.takeIf { it.isNotBlank() }?.let { media[it] },
                        modifier = Modifier.weight(1f).testTag("composer.quotePost"),
                    )
                    IconPill(Icons.Rounded.Close, "取消引用", "quote.post.cancel", onClick = onCancelPostQuote)
                }
            } else if (quoteTx != null) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FinanceQuoteCard(
                        q = quoteTx,
                        myUid = member.uid,
                        ink = p.textPrimary,
                        receiptFile = quoteTx.receiptMediaId.takeIf { it.isNotBlank() }?.let { media[it] },
                        modifier = Modifier.weight(1f).testTag("composer.quoteTx"),
                    )
                    IconPill(Icons.Rounded.Close, "取消引用", "quote.tx.cancel", onClick = onCancelTransactionQuote)
                }
            } else if (quoteQuestion != null) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DailyQuestionQuoteCard(
                        q = quoteQuestion,
                        myUid = member.uid,
                        ink = p.textPrimary,
                        modifier = Modifier.weight(1f).testTag("composer.quoteQuestion"),
                    )
                    IconPill(Icons.Rounded.Close, "取消引用", "quote.question.cancel", onClick = onCancelQuestionQuote)
                }
            } else quote?.let { q ->
                val (qSummary, qThumbId) = remember(q) { summarizeBubbleQuote(q) }
                val qFile = qThumbId?.let { media[it] }
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                        .background(p.cardSurface.copy(.72f))
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (qFile != null) {
                        LoomiImage(qFile, "引用图片", Modifier.size(26.dp).clip(RoundedCornerShape(6.dp)), ContentScale.Crop)
                    }
                    Text("回复：$qSummary", Modifier.weight(1f), fontSize = 12.sp, color = p.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    IconPill(Icons.Rounded.Close, "取消引用", "quote.cancel", onClick = onCancelQuote)
                }
            }
            if (draftImages.isNotEmpty()) {
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    draftImages.forEach { img ->
                        Box(Modifier.size(54.dp).clip(RoundedCornerShape(10.dp)).background(p.cardSurface.copy(.6f))) {
                            LoomiImage(
                                img.localFile,
                                img.token,
                                Modifier.fillMaxSize().testTag("md.preview.${img.token}").clickable { onPreviewPhoto(img.localFile) },
                                ContentScale.Crop,
                            )
                            if (img.uploading) {
                                Box(Modifier.fillMaxSize().background(Color.Black.copy(.45f)), Alignment.Center) {
                                    CircularProgressIndicator(Modifier.size(18.dp), color = Color.White, strokeWidth = 2.dp)
                                }
                            } else if (img.failed) {
                                Box(Modifier.fillMaxSize().background(Color(0x99C50F1F))
                                    .clickable { onRetryInlineImage(img.token) }, Alignment.Center) {
                                    Text("重试", color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                            Text(
                                img.token.removeSurrounding("[", "]"),
                                Modifier.align(Alignment.BottomStart).background(Color.Black.copy(.55f), RoundedCornerShape(topEnd = 6.dp))
                                    .padding(horizontal = 4.dp, vertical = 1.dp),
                                color = Color.White, fontSize = 9.sp,
                            )
                            Box(Modifier.align(Alignment.TopEnd).padding(2.dp).background(Color.Black.copy(.6f), CircleShape)
                                .testTag("md.remove.${img.token}").clickable { onRemoveInlineImage(img.token) }.padding(2.dp)) {
                                Icon(Icons.Rounded.Close, "移除插图", Modifier.size(11.dp), tint = Color.White)
                            }
                        }
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.weight(1f).onGloballyPositioned { inputOriginInRoot = it.positionInRoot() }) {
                    FluentInput(
                        label = when {
                            cycle != null -> "可附上一段文字"
                            sleeping -> "睡眠陪伴中 · 可发文字"
                            inputFocused -> "写给你 · / 指令 · @ 机器人"
                            draft.isNotBlank() || draftImages.isNotEmpty() -> "有草稿 · 失焦长按直接录音"
                            else -> "写给你 · 失焦长按直接录音"
                        },
                        value = editor,
                        modifier = Modifier.fillMaxWidth().focusRequester(focusRequester)
                            .onFocusChanged {
                                inputFocused = it.isFocused
                                if (it.isFocused) onCloseEmoji()
                            }
                            .testTag("chat.input"),
                        lines = 3,
                        onChange = { next ->
                            editing = next
                            if (draft != next.text) onType(next.text)
                        },
                    )
                    // 仅当输入框未获焦时拦截手势：轻点获焦打字，长按弹出底部录音对话框并支持拖拽锁定/取消
                    if (!inputFocused && cycle == null && !sleeping) {
                        Box(
                            Modifier.matchParentSize()
                                .pointerInput(Unit) {
                                    detectTapGestures { focusRequester.requestFocus() }
                                }
                                .pointerInput(Unit) {
                                    detectDragGesturesAfterLongPress(
                                        onDragStart = {
                                            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                                                onRequestRecordPerm()
                                                return@detectDragGesturesAfterLongPress
                                            }
                                            voiceCtrl.start(context, haptic)
                                        },
                                        onDrag = { change, _ ->
                                            change.consume()
                                            voiceCtrl.updatePointer(inputOriginInRoot + change.position, haptic)
                                        },
                                        onDragEnd = { voiceCtrl.finishDrag(context, haptic, onSendVoice) },
                                        onDragCancel = { voiceCtrl.discard() },
                                    )
                                },
                        )
                    }
                }
                val preparing = preparingImages || draftImages.any { it.uploading }
                if (cycle != null && !cycle.sending) {
                    IconPill(Icons.Rounded.OpenInFull, "全屏编辑卡片附言", "chat.expand", onClick = onExpandEditor)
                }
                // 卡片失效时销毁原点击节点，避免按下到抬手之间改为发送普通文字。
                if (cycle != null) CycleSendButton(cycle, "chat.send", onSend)
                else FluentButton(
                    when {
                        preparing -> "准备中"
                        urgent -> "紧急发送"
                        else -> "发送"
                    },
                    ButtonStyle.Primary,
                    modifier = Modifier.testTag("chat.send"),
                    enabled = !preparing && (draft.isNotBlank() || draftImages.isNotEmpty()),
                    onClick = onSend,
                )
            }
            if (cycle == null) Actions {
                LocalChatLinks.current?.let { links ->
                    IconPill(Icons.Rounded.Add, "引用应用内容", "chat.references", onClick = links.browse)
                }
                IconPill(Icons.Rounded.Favorite, "想你", "nudge.chat", onClick = onNudge)
                LocalDecisions.current?.launch?.invoke()
                IconPill(Icons.Rounded.SentimentSatisfiedAlt, "表情与贴纸", "emoji.open", emojiOpen, onToggleEmoji)
                IconPill(Icons.Rounded.PhotoCamera, "拍照", "cam.photo", onClick = onCameraPhoto)
                if (!sleeping) IconPill(Icons.Rounded.Videocam, "拍视频", "cam.video", onClick = onCameraVideo)
                IconPill(Icons.Rounded.AttachFile, "相册或文件", "attach", onClick = onPickMedia)
                IconPill(Icons.Rounded.Image, "Markdown 插图", "md.image", onClick = onPickMdImage)
                IconPill(Icons.Rounded.FormatBold, "加粗", "md.bold") { onType(draft + "**粗体**") }
                IconPill(Icons.Rounded.FormatItalic, "斜体", "md.italic") { onType(draft + "*斜体*") }
                IconPill(Icons.Rounded.FormatQuote, "引用段落", "md.quote") { onType(draft + "\n> ") }
                IconPill(Icons.Rounded.OpenInFull, "全屏 Markdown 编辑", "chat.expand", draft.isNotBlank() || draftImages.isNotEmpty(), onExpandEditor)
            }
            if (cycle == null) AnimatedVisibility(
                visible = emojiOpen,
                enter = expandVertically(tween(180)) + fadeIn(tween(140)),
                exit = shrinkVertically(tween(150)) + fadeOut(tween(120)),
            ) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    EMOJIS.forEach { em ->
                        Text(em, Modifier.clip(CircleShape).clickable { onType(draft + em) }.padding(6.dp, 4.dp), fontSize = 20.sp)
                    }
                    STICKERS.forEach { st ->
                        PillBadge(st, Tone.Love, Modifier.clip(CircleShape).clickable { onSticker(st) })
                    }
                }
            }
        }
    }
}

/** 从「此刻」触发的浪漫毛玻璃想你横幅：相邻同人连续点击自动折叠为 × N，点击可展开明细时间。 */
@Composable
private fun NudgeBannerRow(item: NudgeBannerItem, partnerName: String) {
    val p = LocalFluentPalette.current
    var expanded by remember(item.stableKey) { mutableStateOf(false) }
    val who = if (item.mine) "我" else partnerName
    Column(
        Modifier.fillMaxWidth().padding(vertical = 6.dp).reportExposure(item).testTag("nudge.banner"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            Modifier.clip(CircleShape)
                .background(Brush.linearGradient(listOf(p.loveAccent.copy(.18f), p.primary.copy(.16f))))
                .border(1.dp, p.loveAccent.copy(.38f), CircleShape)
                .clickable(enabled = item.count > 1) { expanded = !expanded }
                .padding(horizontal = 14.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text("💞 $who 想你了", color = p.textPrimary, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
            if (item.count > 1) {
                Text(
                    "× ${item.count}",
                    Modifier.clip(CircleShape).background(p.loveAccent).padding(horizontal = 7.dp, vertical = 1.dp),
                    color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold,
                )
            }
            Text(item.latestTimeText, color = p.textSecondary, fontSize = 11.sp)
        }
        if (expanded && item.timestamps.size > 1) {
            Text(
                item.timestamps.reversed().joinToString(" · "),
                color = p.textSecondary, fontSize = 11.sp,
            )
        }
    }
}

private val BUBBLE_REACTIONS = listOf("❤️", "🥰", "😂", "😮", "😢", "👍")

/** 单条消息气泡：支持左滑快捷引用、内联发送/已读图标、紧凑上下文菜单与跳转高亮。 */
@Composable
private fun ChatBubbleRow(
    item: BubbleItem,
    cycles: CycleHistoryUi,
    mediaFile: File?,
    quoteMediaFile: File?,
    postQuoteMediaFile: File?,
    txReceiptMediaFile: File?,
    msgReactions: List<MessageReaction>,
    myUid: String,
    writable: Boolean,
    highlighted: Boolean,
    onQuote: (BubbleItem) -> Unit,
    onRecall: (String) -> Unit,
    onReact: (String, String) -> Unit,
    onOpenReactPicker: (String) -> Unit,
    onRetry: (String) -> Unit,
    onOpenMedia: (String) -> Unit,
    onJumpToQuote: (String) -> Unit,
    onPreviewPhoto: (File) -> Unit,
    onMediaAction: (Intent) -> Unit,
    onOpenDailyQuestion: (String) -> Unit,
    onOpenPlazaPost: (String) -> Unit,
    onOpenFinanceTransaction: (String) -> Unit,
) {
    val p = LocalFluentPalette.current
    val config = LocalTheme.current
    val clipboard = LocalClipboardManager.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current

    val mine = item.mine
    val decision = LocalDecisions.current
    // 独立附件和共同决定卡片自行展示内容，消息外层只承载交互、时间和发送状态。
    val standaloneCard = !item.recalled && (item.chatCard != null || item.msgType in listOf("image", "video", "file") ||
        decision != null && item.messageId in decision.invitations)
    val radius = config.bubble.dp
    val tail = minOf(radius, 5.dp)
    val shape = RoundedCornerShape(radius, radius, if (mine) tail else radius, if (mine) radius else tail)
    val ink = if (mine && !item.stickerOnly && !standaloneCard) Color.White else p.textPrimary
    val fill = when {
        item.stickerOnly -> Modifier.background(p.acrylicSurface.copy(.42f)).border(1.dp, p.borderHighlight.copy(.35f), shape)
        mine -> Modifier.background(Brush.linearGradient(listOf(p.primary, p.secondary)))
        else -> Modifier.background(p.acrylicSurface.copy((config.tint + .12f).coerceAtMost(1f)))
            .border(1.dp, p.borderHighlight.copy(.45f), shape)
    }

    val swipePx = remember(item.stableKey) { Animatable(0f) }
    val maxSwipePx = with(density) { 64.dp.toPx() }
    val thresholdPx = with(density) { 42.dp.toPx() }
    var triggered by remember(item.stableKey) { mutableStateOf(false) }
    val owner = LocalMember.current.key
    val images = remember(item) { item.imageChoices() }
    var menuOpen by remember(owner, item.stableKey) { mutableStateOf(false) }
    var pressedImage by remember(owner, item.stableKey) { mutableStateOf<String?>(null) }
    val imageMenu: ((String) -> Unit)? = if (writable && images.isNotEmpty() && !LocalCycleHidden.current) {
        { id -> if (images.any { it.value == id }) { pressedImage = id; menuOpen = true } }
    } else null
    val highlightColor by animateColorAsState(
        targetValue = if (highlighted) p.primary.copy(.18f) else Color.Transparent,
        animationSpec = tween(250),
        label = "quoteHighlight",
    )

    val topPad = if (item.compactWithPrev) 2.dp else 8.dp
    val actionable = writable && !item.recalled && item.status != MsgStatus.Sending && item.transfer == null

    Box(
        Modifier.fillMaxWidth().background(highlightColor).padding(top = topPad, bottom = 2.dp),
    ) {
        // 引用提示不参与消息测量。只在图层读取滑动进度，避免反复重组富文本。
        if (actionable) {
            Box(
                Modifier.matchParentSize().padding(end = 8.dp),
                contentAlignment = Alignment.CenterEnd,
            ) {
                Icon(
                    Icons.AutoMirrored.Rounded.Reply, null, tint = p.primary,
                    modifier = Modifier.size(30.dp).graphicsLayer {
                        alpha = (-swipePx.value / thresholdPx).coerceIn(0f, 1f)
                    }.background(p.primary.copy(.18f), CircleShape).padding(6.dp),
                )
            }
        }

        Column(
            Modifier.fillMaxWidth()
                .offset { IntOffset(swipePx.value.roundToInt(), 0) }
                .then(if (actionable) Modifier.pointerInput(item.stableKey) {
                    detectHorizontalDragGestures(
                        onDragEnd = {
                            if (-swipePx.value >= thresholdPx) onQuote(item)
                            triggered = false
                            scope.launch { swipePx.animateTo(0f) }
                        },
                        onDragCancel = {
                            triggered = false
                            scope.launch { swipePx.animateTo(0f) }
                        },
                        onHorizontalDrag = { change, dragAmount ->
                            val next = (swipePx.value + dragAmount).coerceIn(-maxSwipePx, 0f)
                            if (next < 0f || swipePx.value < 0f) {
                                change.consume()
                                scope.launch { swipePx.snapTo(next) }
                                if (!triggered && -next >= thresholdPx) {
                                    triggered = true
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                }
                            }
                        },
                    )
                } else Modifier),
            horizontalAlignment = if (mine) Alignment.End else Alignment.Start,
        ) {
            Box(Modifier.fillMaxWidth(.86f), contentAlignment = if (mine) Alignment.CenterEnd else Alignment.CenterStart) {
                Column(horizontalAlignment = if (mine) Alignment.End else Alignment.Start) {
                    Box {
                        Column(
                            Modifier.reportExposure(item).testTag("message." + (item.messageId.ifBlank { item.stableKey }))
                                .then(if (standaloneCard) Modifier else Modifier.clip(shape).then(fill))
                                .combinedClickable(
                                    enabled = actionable || (item.status == MsgStatus.Failed && item.transfer == null),
                                    onLongClick = if (actionable) ({ pressedImage = null; menuOpen = true }) else null,
                                ) {
                                    if (item.status == MsgStatus.Failed) onRetry(item.stableKey)
                                    else { pressedImage = null; menuOpen = true }
                                }
                                .then(if (standaloneCard) Modifier else Modifier.padding(horizontal = 13.dp, vertical = 9.dp)),
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                        if (item.recalled) {
                            Text("消息已撤回", color = ink.copy(.75f), fontSize = 13.sp)
                        } else {
                            if (item.isCycleCard) CycleBubble(item.messageId, cycles, ink)
                            item.quotePost?.let { q ->
                                PlazaQuoteCard(
                                    q = q,
                                    myUid = myUid,
                                    ink = ink,
                                    mediaFile = postQuoteMediaFile.takeIf { q.mediaId.isNotBlank() },
                                    modifier = Modifier.testTag("msg.quotePost." + q.id),
                                    onClick = q.id.takeIf { it.isNotBlank() }?.let { id -> { onOpenPlazaPost(id) } },
                                )
                            }
                            item.quoteTx?.let { q ->
                                FinanceQuoteCard(
                                    q = q,
                                    myUid = myUid,
                                    ink = ink,
                                    receiptFile = txReceiptMediaFile.takeIf { q.receiptMediaId.isNotBlank() },
                                    modifier = Modifier.testTag("msg.quoteTx." + q.id),
                                    onClick = q.id.takeIf { it.isNotBlank() }?.let { id -> { onOpenFinanceTransaction(id) } },
                                )
                            }
                            if (item.quotePost == null && item.quoteTx == null) {
                                item.quoteQuestion?.let { q ->
                                    DailyQuestionQuoteCard(
                                        q = q,
                                        myUid = myUid,
                                        ink = ink,
                                        modifier = Modifier.testTag("msg.quoteQuestion." + q.id),
                                        onClick = q.id.takeIf { it.isNotBlank() }?.let { id -> { onOpenDailyQuestion(id) } },
                                    )
                                }
                                if (item.quoteQuestion == null) item.quotePreview?.let { qText ->
                                    Row(
                                        Modifier.clip(RoundedCornerShape(6.dp))
                                            .clickable(enabled = !item.quoteMsgId.isNullOrBlank()) {
                                                item.quoteMsgId?.let(onJumpToQuote)
                                            }
                                            .drawWithContent {
                                                drawContent()
                                                drawLine(ink.copy(.6f), Offset.Zero, Offset(0f, size.height), 2.dp.toPx())
                                            }.padding(start = 8.dp, top = 2.dp, bottom = 2.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        if (quoteMediaFile != null) {
                                            LoomiImage(quoteMediaFile, "引用图片", Modifier.size(28.dp).clip(RoundedCornerShape(6.dp)), ContentScale.Crop)
                                        }
                                        Text(qText, color = ink.copy(.85f), fontSize = 11.5.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                            if (item.chatCard != null) {
                                val card = item.chatCard
                                ReferenceCard(card.source, card.sourceId, card.title, card.body)
                            } else if (decision != null && item.messageId in decision.invitations) {
                                decision.invitation(item.messageId)
                            } else if (item.contentMd.isNotEmpty()) {
                                if (item.stickerOnly) {
                                    Text(item.contentMd, fontSize = 32.sp)
                                } else {
                                    val scheme = MaterialTheme.colorScheme
                                    MaterialTheme(colorScheme = scheme.copy(onSurface = ink, onBackground = ink, onSurfaceVariant = ink)) {
                                        CompositionLocalProvider(LocalContentColor provides ink) {
                                            BubbleMarkdown(item, onMediaAction, imageMenu)
                                        }
                                    }
                                }
                            }
                            if (item.msgType == "voice" || item.msgType == "sticker") item.mediaId?.let { id ->
                                if (mediaFile == null) {
                                    FluentButton(
                                        if (item.msgType == "voice") "加载语音…" else "加载图片…",
                                        ButtonStyle.Tonal,
                                        modifier = Modifier.testTag("media.$id"),
                                    ) { onOpenMedia(id) }
                                } else if (item.msgType == "voice") {
                                    VoiceWaveformPlayer(mediaFile, ink, p.primary)
                                } else {
                                    LoomiImage(
                                        mediaFile, "图片",
                                        Modifier.fillMaxWidth().heightIn(max = 220.dp).clip(RoundedCornerShape(12.dp))
                                            .clickable { onPreviewPhoto(mediaFile) },
                                        ContentScale.Crop,
                                    )
                                }
                            } else {
                                BubbleAttachments(item, ink, onMediaAction, imageMenu)
                            }
                        }

                        // 内联右下角时间 + 状态勾（Sending / Sent / Read / Failed）
                        Row(
                            // 极短文字也为气泡正文保留独立点击区域，防止图标的扩展触摸区抢占菜单。
                            Modifier.align(Alignment.End).then(if (mine) Modifier.widthIn(min = 68.dp) else Modifier),
                            horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(item.timeText, color = ink.copy(.72f), fontSize = 10.5.sp)
                            if (mine) {
                                when (item.status) {
                                    MsgStatus.Sending -> Icon(Icons.Rounded.Schedule, "发送中", Modifier.size(12.dp), tint = ink.copy(.72f))
                                    MsgStatus.Failed -> Icon(Icons.Rounded.ErrorOutline, "发送失败，点击重试", Modifier.size(13.dp), tint = p.danger)
                                    MsgStatus.Sent, MsgStatus.Read -> {
                                        val read = item.status == MsgStatus.Read
                                        Icon(if (read) Icons.Rounded.DoneAll else Icons.Rounded.Done,
                                            if (read) "已读" else "已发送",
                                            Modifier.size(16.dp).then(if (item.seq <= 0 || item.recalled) Modifier else
                                                Modifier.testTag("chat.receipt." + item.messageId)
                                                    .clickable { onMediaAction(Intent.Receipt(item)) }),
                                            tint = if (!read) ink.copy(.82f)
                                                else if (item.stickerOnly || standaloneCard) p.primary else Color(0xFFA5F3FC))
                                    }
                                }
                            }
                        }
                    }

                    if (menuOpen && actionable) {
                        MessageGlassMenuPopup(
                            mine = mine,
                            writable = writable,
                            item = item,
                            msgReactions = msgReactions,
                            myUid = myUid,
                            onDismiss = { menuOpen = false },
                            onReact = { id, emoji ->
                                onReact(id, emoji)
                                menuOpen = false
                            },
                            onOpenMoreReactions = {
                                menuOpen = false
                                onOpenReactPicker(item.messageId)
                            },
                            imageChoices = if (pressedImage == null) images else
                                listOfNotNull(images.firstOrNull { it.value == pressedImage }),
                            onTranslate = {
                                menuOpen = false
                                val target = TranslationTarget(owner, ChatSource(item.messageId, item.seq))
                                onMediaAction(Intent.Translate(TranslationAction.Start(target)))
                            },
                            onReadVoice = { id ->
                                menuOpen = false
                                val target = ChatVoice(owner, ChatSource(item.messageId, item.seq), id)
                                onMediaAction(Intent.Voice(VoiceAction.Read(target)))
                            },
                            onReadImage = { id ->
                                menuOpen = false
                                val target = ChatImage(owner, ChatSource(item.messageId, item.seq), id)
                                onMediaAction(Intent.Image(ImageAction.Read(target)))
                            },
                            onCreate = {
                                menuOpen = false
                                onMediaAction(Intent.Create(CreationAction.Open(ChatSource(item.messageId, item.seq))))
                            },
                            onMarker = {
                                menuOpen = false
                                onMediaAction(Intent.Markers(MarkerAction.Open(Marker(item.messageId, item.seq, 0))))
                            },
                            onStar = {
                                menuOpen = false
                                val gif = item.attachments.any { it.kind == "image" && it.mime.equals("image/gif", true) }
                                onMediaAction(Intent.Stars(StarAction.Open(ChatStar(item.messageId, item.seq, false, ""), gif)))
                            },
                            onCopy = {
                                clipboard.setText(AnnotatedString(item.contentMd))
                                menuOpen = false
                            },
                            onQuote = {
                                onQuote(item)
                                menuOpen = false
                            },
                            onRecall = {
                                onRecall(item.messageId)
                                menuOpen = false
                            },
                        )
                    }
                    }
                    if (!item.recalled && msgReactions.isNotEmpty()) {
                        val grouped = remember(msgReactions) { msgReactions.groupBy { it.emoji } }
                        FlowRow(
                            Modifier.padding(top = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            grouped.forEach { (emoji, list) ->
                                val active = list.any { it.userId == myUid }
                                Row(
                                    Modifier.clip(CircleShape)
                                        .background(if (active) p.primary.copy(.18f) else p.acrylicSurface.copy(.78f))
                                        .border(1.dp, if (active) p.primary else p.borderHighlight.copy(.45f), CircleShape)
                                        .clickable(enabled = writable && item.messageId.isNotBlank()) {
                                            onReact(item.messageId, emoji)
                                        }
                                        .padding(horizontal = 8.dp, vertical = 3.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                                ) {
                                    Text(emoji, fontSize = 12.sp)
                                    Text(
                                        list.size.toString(),
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (active) p.primary else p.textSecondary,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FullScreenComposerDialog(
    draft: String,
    cycle: CycleDraftUi?,
    onClearCycle: () -> Unit,
    quote: BubbleItem?,
    quoteQuestion: QuotedQuestion?,
    quotePost: QuotedPost?,
    quoteTx: QuotedTransaction?,
    draftImages: List<DraftInlineImage>,
    preparingImages: Boolean,
    media: Map<String, File>,
    urgent: Boolean,
    onDismiss: () -> Unit,
    onType: (String) -> Unit,
    onPickMdImage: () -> Unit,
    onRemoveInlineImage: (String) -> Unit,
    onRetryInlineImage: (String) -> Unit,
    onCancelQuote: () -> Unit,
    onCancelQuestionQuote: () -> Unit,
    onCancelPostQuote: () -> Unit,
    onCancelTransactionQuote: () -> Unit,
    onClearDraft: () -> Unit,
    onPreviewPhoto: (File) -> Unit,
    onSend: () -> Unit,
) {
    val p = LocalFluentPalette.current
    val member = LocalMember.current
    var modeIdx by rememberSaveable { mutableStateOf(0) } // 0=编辑, 1=预览
    var showEmojis by rememberSaveable { mutableStateOf(false) }
    val previewLoader: (String) -> File? = { key ->
        if (key.startsWith("local:")) {
            val tok = key.removePrefix("local:")
            draftImages.firstOrNull { it.token == tok }?.localFile
        } else {
            media[key] ?: draftImages.firstOrNull { it.mediaId == key }?.localFile
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        MicaBackdrop(Modifier.fillMaxSize()) {
            Column(
                Modifier.fillMaxSize().safeDrawingPadding().imePadding().padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    IconPill(Icons.Rounded.CloseFullscreen, "收起全屏", "chat.collapse", onClick = onDismiss)
                    Column(Modifier.weight(1f)) {
                        Heading("全屏输入 · Markdown")
                        Muted(if (cycle != null) "离开聊天后仅保留文字" else "草稿已自动保存 · 随时可继续编辑")
                    }
                    if (draft.isNotBlank() || draftImages.isNotEmpty()) {
                        Action(if (cycle != null) "清空附言" else "清空草稿", "draft.clear", onClick = onClearDraft)
                    }
                }

                FluentSegmentedControl(
                    options = listOf("编辑", "预览"),
                    selected = modeIdx,
                    tags = listOf("fullscreen.edit", "fullscreen.preview"),
                ) { modeIdx = it }

                if (quotePost != null) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PlazaQuoteCard(
                            q = quotePost,
                            myUid = member.uid,
                            ink = p.textPrimary,
                            mediaFile = quotePost.mediaId.takeIf { it.isNotBlank() }?.let { media[it] },
                            modifier = Modifier.weight(1f).testTag("fullscreen.quotePost"),
                        )
                        IconPill(Icons.Rounded.Close, "取消引用", "fullscreen.quote.post.cancel", onClick = onCancelPostQuote)
                    }
                } else if (quoteTx != null) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FinanceQuoteCard(
                            q = quoteTx,
                            myUid = member.uid,
                            ink = p.textPrimary,
                            receiptFile = quoteTx.receiptMediaId.takeIf { it.isNotBlank() }?.let { media[it] },
                            modifier = Modifier.weight(1f).testTag("fullscreen.quoteTx"),
                        )
                        IconPill(Icons.Rounded.Close, "取消引用", "fullscreen.quote.tx.cancel", onClick = onCancelTransactionQuote)
                    }
                } else if (quoteQuestion != null) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        DailyQuestionQuoteCard(
                            q = quoteQuestion,
                            myUid = member.uid,
                            ink = p.textPrimary,
                            modifier = Modifier.weight(1f).testTag("fullscreen.quoteQuestion"),
                        )
                        IconPill(Icons.Rounded.Close, "取消引用", "fullscreen.quote.question.cancel", onClick = onCancelQuestionQuote)
                    }
                } else quote?.let { q ->
                    val (qSummary, qThumbId) = remember(q) { summarizeBubbleQuote(q) }
                    val qFile = qThumbId?.let { media[it] }
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                            .background(p.cardSurface.copy(.75f)).padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (qFile != null) LoomiImage(qFile, "引用图片", Modifier.size(26.dp).clip(RoundedCornerShape(6.dp)), ContentScale.Crop)
                        Text("回复：$qSummary", Modifier.weight(1f), fontSize = 12.sp, color = p.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        IconPill(Icons.Rounded.Close, "取消引用", "fullscreen.quote.cancel", onClick = onCancelQuote)
                    }
                }

                if (draftImages.isNotEmpty()) {
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        draftImages.forEach { img ->
                            Box(Modifier.size(56.dp).clip(RoundedCornerShape(10.dp)).background(p.cardSurface.copy(.6f))) {
                                LoomiImage(
                                    img.localFile,
                                    img.token,
                                    Modifier.fillMaxSize().testTag("fullscreen.preview.${img.token}").clickable { onPreviewPhoto(img.localFile) },
                                    ContentScale.Crop,
                                )
                                if (img.uploading) {
                                    Box(Modifier.fillMaxSize().background(Color.Black.copy(.45f)), Alignment.Center) {
                                        CircularProgressIndicator(Modifier.size(18.dp), color = Color.White, strokeWidth = 2.dp)
                                    }
                                } else if (img.failed) {
                                    Box(Modifier.fillMaxSize().background(Color(0x99C50F1F))
                                        .clickable { onRetryInlineImage(img.token) }, Alignment.Center) {
                                        Text("重试", color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                    }
                                }
                                Text(
                                    img.token.removeSurrounding("[", "]"),
                                    Modifier.align(Alignment.BottomStart).background(Color.Black.copy(.55f), RoundedCornerShape(topEnd = 6.dp))
                                        .padding(horizontal = 4.dp, vertical = 1.dp),
                                    color = Color.White, fontSize = 9.sp,
                                )
                                Box(Modifier.align(Alignment.TopEnd).padding(2.dp).background(Color.Black.copy(.6f), CircleShape)
                                    .testTag("fullscreen.remove.${img.token}").clickable { onRemoveInlineImage(img.token) }.padding(2.dp)) {
                                    Icon(Icons.Rounded.Close, "移除插图", Modifier.size(11.dp), tint = Color.White)
                                }
                            }
                        }
                    }
                }

                if (modeIdx == 0) {
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        listOf(
                            "H1" to "# ",
                            "H2" to "## ",
                            "B" to "**粗体**",
                            "I" to "*斜体*",
                            ">" to "\n> ",
                            "•" to "\n- ",
                            "</>" to "\n```\n\n```\n",
                        ).forEach { (label, snippet) ->
                            Text(
                                label,
                                Modifier.clip(RoundedCornerShape(10.dp))
                                    .background(p.cardSurface.copy(.8f))
                                    .border(1.dp, p.borderHighlight.copy(.4f), RoundedCornerShape(10.dp))
                                    .clickable { onType(draft + snippet) }
                                    .padding(horizontal = 11.dp, vertical = 6.dp),
                                fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = p.textPrimary,
                            )
                        }
                        if (cycle == null) IconPill(Icons.Rounded.Image, "插图", "fullscreen.img", onClick = onPickMdImage)
                        IconPill(Icons.Rounded.SentimentSatisfiedAlt, "表情", "fullscreen.emoji", showEmojis) { showEmojis = !showEmojis }
                    }
                    if (showEmojis) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            EMOJIS.forEach { em ->
                                Text(em, Modifier.clip(CircleShape).clickable { onType(draft + em) }.padding(6.dp, 4.dp), fontSize = 20.sp)
                            }
                        }
                    }
                    GlassSurface(Modifier.weight(1f).fillMaxWidth()) {
                        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            if (cycle != null) CycleDraftPreview(cycle, "fullscreen.cycle", onClearCycle, compact = false)
                            Box {
                                if (draft.isEmpty()) {
                                    Text(
                                        if (cycle != null) "可附上一段文字" else "支持 Markdown 排版、图文混排与草稿自动保存…",
                                        color = p.textSecondary, fontSize = 14.sp, lineHeight = 22.sp,
                                    )
                                }
                                androidx.compose.foundation.text.BasicTextField(
                                    value = draft,
                                    onValueChange = onType,
                                    modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 280.dp).testTag("fullscreen.input"),
                                    textStyle = androidx.compose.ui.text.TextStyle(color = p.textPrimary, fontSize = 14.sp, lineHeight = 22.sp),
                                    cursorBrush = androidx.compose.ui.graphics.SolidColor(p.primary),
                                )
                            }
                        }
                    }
                } else {
                    CompositionLocalProvider(LocalMediaLoader provides previewLoader) {
                        GlassCard("实时效果预览", "fullscreen.preview.card", Modifier.weight(1f).fillMaxWidth()) {
                            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                                if (cycle != null) CycleDraftPreview(cycle, "fullscreen.cycle", onClearCycle, compact = false)
                                val md = previewDraftMarkdown(draft, draftImages)
                                if (md.isNotBlank()) LoomiMarkdown(md, "draft.preview")
                                else if (cycle == null) Muted("还没有输入内容")
                            }
                        }
                    }
                }

                val preparing = preparingImages || draftImages.any { it.uploading }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Muted(if (cycle != null) "日历卡片 · ${draft.length} 字" else "${draft.length} 字 · ${draftImages.size} 图", Modifier.weight(1f))
                    if (cycle != null) CycleSendButton(cycle, "fullscreen.send", onSend)
                    else FluentButton(
                        when {
                            preparing -> "准备图片中…"
                            urgent -> "紧急发送"
                            else -> "发送消息"
                        },
                        ButtonStyle.Primary,
                        modifier = Modifier.testTag("fullscreen.send"),
                        enabled = !preparing && (draft.isNotBlank() || draftImages.isNotEmpty()),
                        onClick = onSend,
                    )
                }
            }
        }
    }
}

@Composable
private fun ChatMoreGlassPopover(
    draft: String,
    searching: Boolean,
    mineFocus: Boolean,
    partnerFocus: Boolean,
    urgent: Boolean,
    toolsOpen: Boolean,
    writable: Boolean,
    onDismiss: () -> Unit,
    onCommands: () -> Unit,
    onMarkers: () -> Unit,
    onStars: () -> Unit,
    onGif: () -> Unit,
    onToggleSearch: () -> Unit,
    onToggleFocus: () -> Unit,
    onStartCompanion: (SessionMode) -> Unit,
    onToggleTools: () -> Unit,
) {
    val p = LocalFluentPalette.current
    val density = LocalDensity.current
    val xOffset = with(density) { 12.dp.roundToPx() }
    val yOffset = with(density) { 36.dp.roundToPx() }
    val borderBrush = Brush.verticalGradient(
        listOf(p.borderHighlight.copy(alpha = 0.72f), p.borderHighlight.copy(alpha = 0.18f)),
    )
    Popup(
        alignment = Alignment.TopEnd,
        offset = IntOffset(xOffset, yOffset),
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true),
    ) {
        Box(Modifier.padding(start = 18.dp, top = 8.dp, end = 12.dp, bottom = 18.dp)) {
            Surface(
                modifier = Modifier.width(268.dp),
                shape = RoundedCornerShape(22.dp),
                color = p.acrylicSurface.copy(alpha = if (p.dark) 0.90f else 0.92f),
                shadowElevation = 16.dp,
                border = BorderStroke(1.dp, borderBrush),
            ) {
                Column(
                    Modifier.verticalScroll(rememberScrollState()).padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (writable) {
                        val blocked = partnerFocus && !urgent
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            CompanionGlassTile(
                                icon = Icons.Rounded.Headphones,
                                title = "一起听",
                                subtitle = if (blocked) "对方专注中" else "共享音频",
                                tone = p.primary,
                                modifier = Modifier.weight(1f),
                                onClick = { onStartCompanion(SessionMode.Listen) },
                            )
                            CompanionGlassTile(
                                icon = Icons.Rounded.Cast,
                                title = "一起看",
                                subtitle = if (blocked) "对方专注中" else "共享投屏",
                                tone = p.secondary,
                                modifier = Modifier.weight(1f),
                                onClick = { onStartCompanion(SessionMode.Watch) },
                            )
                        }
                        HorizontalDivider(color = p.borderHighlight.copy(alpha = 0.28f))
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        val life = LocalLifeAI.current
                        if (writable) GlassPopoverActionRow(
                            icon = Icons.Rounded.AutoAwesome, label = "助手指令", tone = p.primary,
                            modifier = Modifier.testTag("chat.commands"), onClick = onCommands,
                        )
                        if (writable && life != null && botInput(draft) == null) {
                            GlassPopoverActionRow(
                                icon = Icons.Rounded.AutoAwesome,
                                label = if (draft.isBlank()) "AI 聊天助手" else "用 AI 编辑草稿",
                                tone = p.primary,
                                modifier = Modifier.testTag("chat.ai.draft"),
                                onClick = {
                                    onDismiss()
                                    life.open("chat", text = draft)
                                },
                            )
                        }
                        if (writable) GlassPopoverActionRow(
                            icon = Icons.Rounded.Notifications,
                            label = "置顶和提醒",
                            tone = p.primary,
                            modifier = Modifier.testTag("chat.markers.open"),
                            onClick = onMarkers,
                        )
                        if (writable) GlassPopoverActionRow(
                            icon = Icons.Rounded.Gif,
                            label = "GIF 制作与收藏",
                            tone = p.primary,
                            modifier = Modifier.testTag("chat.gif.open"),
                            onClick = onGif,
                        )
                        if (writable) GlassPopoverActionRow(
                            icon = Icons.Rounded.Star,
                            label = "聊天收藏",
                            tone = p.primary,
                            modifier = Modifier.testTag("chat.stars.open"),
                            onClick = onStars,
                        )
                        GlassPopoverActionRow(
                            icon = Icons.Rounded.Search,
                            label = if (searching) "关闭搜索" else "搜索消息",
                            tone = p.primary,
                            badge = if (searching) "进行中" else null,
                            modifier = Modifier.testTag("chat.search.open"),
                            onClick = onToggleSearch,
                        )
                        if (writable) {
                            GlassPopoverActionRow(
                                icon = Icons.Rounded.NotificationsOff,
                                label = if (mineFocus) "结束专注" else "开启专注",
                                tone = if (mineFocus) p.warning else p.loveAccent,
                                badge = if (mineFocus) "专注中" else null,
                                onClick = onToggleFocus,
                            )
                        }
                        GlassPopoverActionRow(
                            icon = Icons.Rounded.GraphicEq,
                            label = if (toolsOpen) "收起白噪音" else "白噪音伴奏",
                            tone = p.secondary,
                            badge = if (toolsOpen) "已展开" else null,
                            onClick = onToggleTools,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CompanionGlassTile(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String,
    tone: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val p = LocalFluentPalette.current
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        color = tone.copy(alpha = if (p.dark) 0.16f else 0.10f),
        border = BorderStroke(1.dp, tone.copy(alpha = 0.28f)),
        onClick = onClick,
    ) {
        Column(
            Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                Modifier.size(32.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(tone.copy(alpha = if (p.dark) 0.28f else 0.18f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, null, Modifier.size(18.dp), tint = tone)
            }
            Text(
                title,
                color = p.textPrimary,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                subtitle,
                color = p.textSecondary,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun GlassPopoverActionRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    tone: Color,
    badge: String? = null,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val p = LocalFluentPalette.current
    Row(
        modifier.fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            Modifier.size(30.dp)
                .clip(RoundedCornerShape(9.dp))
                .background(tone.copy(alpha = if (p.dark) 0.20f else 0.13f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, null, Modifier.size(17.dp), tint = tone)
        }
        Text(
            label,
            Modifier.weight(1f),
            color = p.textPrimary,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (badge != null) {
            Surface(
                shape = CircleShape,
                color = tone.copy(alpha = 0.14f),
                border = BorderStroke(1.dp, tone.copy(alpha = 0.30f)),
            ) {
                Text(
                    badge,
                    Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                    color = tone,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

@Composable
private fun MessageGlassMenuPopup(
    mine: Boolean,
    writable: Boolean,
    item: BubbleItem,
    msgReactions: List<MessageReaction>,
    myUid: String,
    onDismiss: () -> Unit,
    onReact: (String, String) -> Unit,
    onOpenMoreReactions: () -> Unit,
    imageChoices: List<IndexedValue<String>>,
    onReadImage: (String) -> Unit,
    onReadVoice: (String) -> Unit,
    onTranslate: () -> Unit,
    onCreate: () -> Unit,
    onMarker: () -> Unit,
    onStar: () -> Unit,
    onCopy: () -> Unit,
    onQuote: () -> Unit,
    onRecall: () -> Unit,
) {
    val p = LocalFluentPalette.current
    val density = LocalDensity.current
    val xOffset = with(density) { (if (mine) 16.dp else (-16).dp).roundToPx() }
    val yOffset = with(density) { (-6).dp.roundToPx() }
    val borderBrush = Brush.verticalGradient(
        listOf(p.borderHighlight.copy(alpha = 0.74f), p.borderHighlight.copy(alpha = 0.18f)),
    )
    Popup(
        alignment = if (mine) Alignment.TopEnd else Alignment.TopStart,
        offset = IntOffset(xOffset, yOffset),
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            horizontalAlignment = if (mine) Alignment.End else Alignment.Start,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (writable && !item.recalled && item.messageId.isNotBlank()) {
                Surface(
                    shape = CircleShape,
                    color = p.acrylicSurface.copy(alpha = if (p.dark) 0.92f else 0.94f),
                    shadowElevation = 12.dp,
                    border = BorderStroke(1.dp, borderBrush),
                ) {
                    Row(
                        Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BUBBLE_REACTIONS.forEach { emoji ->
                            val reacted = msgReactions.any { it.userId == myUid && it.emoji == emoji }
                            Box(
                                Modifier.clip(CircleShape)
                                    .background(if (reacted) p.primary.copy(alpha = 0.22f) else Color.Transparent)
                                    .border(
                                        1.dp,
                                        if (reacted) p.primary.copy(alpha = 0.55f) else Color.Transparent,
                                        CircleShape,
                                    )
                                    .clickable { onReact(item.messageId, emoji) }
                                    .padding(horizontal = 7.dp, vertical = 4.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(emoji, fontSize = 18.sp)
                            }
                        }
                        Box(
                            Modifier.testTag("react.more." + item.messageId)
                                .size(30.dp)
                                .clip(CircleShape)
                                .background(p.primary.copy(alpha = 0.14f))
                                .border(1.dp, p.primary.copy(alpha = 0.35f), CircleShape)
                                .clickable(onClick = onOpenMoreReactions),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(Icons.Rounded.Add, "更多表情", Modifier.size(16.dp), tint = p.primary)
                        }
                    }
                }
            }
            val life = LocalLifeAI.current
            val showCopy = item.contentMd.isNotBlank()
            // 只交接已发送文字的 ID，不转发引用卡片、撤回内容或本地附件。
            val eligible = writable && showCopy && !item.isCycleCard && !item.recalled &&
                item.status in listOf(MsgStatus.Sent, MsgStatus.Read) &&
                item.msgType in listOf("markdown", "text") &&
                item.messageId !in LocalDecisions.current?.invitations.orEmpty()
            val showQuote = item.messageId.isNotBlank()
            val showRecall = mine && item.messageId.isNotBlank()
            if (showCopy || showQuote || showRecall) {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = p.acrylicSurface.copy(alpha = if (p.dark) 0.92f else 0.94f),
                    shadowElevation = 14.dp,
                    border = BorderStroke(1.dp, borderBrush),
                ) {
                    Column(
                        Modifier.widthIn(min = 172.dp, max = 216.dp)
                            .verticalScroll(rememberScrollState()).padding(6.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        if (showCopy) {
                            MessageGlassActionItem(
                                icon = Icons.Rounded.ContentCopy,
                                label = "复制",
                                tint = p.primary,
                                onClick = onCopy,
                            )
                        }
                        if (showQuote && item.seq > 0 && writable && !item.recalled) {
                            if (!LocalCycleHidden.current && !item.isCycleCard && item.chatCard == null &&
                                item.msgType != "system") {
                                if (item.messageId !in LocalDecisions.current?.invitations.orEmpty()) {
                                    val direction = remember(item) { item.translationBody()?.suggestTranslation() }
                                    if (direction != null) {
                                        TranslateButton(direction, "chat.translate.${item.messageId}", onTranslate)
                                    }
                                }
                                item.voiceId()?.let { id ->
                                    MessageGlassActionItem(
                                        icon = Icons.Rounded.Mic,
                                        label = "语音转文字",
                                        tint = p.primary,
                                        modifier = Modifier.testTag("chat.voiceText.${item.messageId}"),
                                        onClick = { onReadVoice(id) },
                                    )
                                }
                                for ((index, id) in imageChoices) {
                                    val suffix = if (imageChoices.size > 1) ".${index + 1}" else ""
                                    MessageGlassActionItem(
                                        icon = Icons.Rounded.Image,
                                        label = if (imageChoices.size > 1) "识别第${index + 1}张文字" else "识别图片文字",
                                        tint = p.primary,
                                        modifier = Modifier.testTag("chat.imageText.${item.messageId}$suffix"),
                                        onClick = { onReadImage(id) },
                                    )
                                }
                                MessageGlassActionItem(
                                    icon = Icons.Rounded.Add,
                                    label = "创建或查看事项",
                                    tint = p.primary,
                                    modifier = Modifier.testTag("chat.create." + item.messageId),
                                    onClick = onCreate,
                                )
                            }
                            MessageGlassActionItem(
                                icon = Icons.Rounded.Notifications,
                                label = "置顶和提醒",
                                tint = p.primary,
                                modifier = Modifier.testTag("chat.marker." + item.messageId),
                                onClick = onMarker,
                            )
                            MessageGlassActionItem(
                                icon = Icons.Rounded.Star,
                                label = "收藏",
                                tint = p.primary,
                                modifier = Modifier.testTag("chat.star." + item.messageId),
                                onClick = onStar,
                            )
                        }
                        if (showQuote) {
                            MessageGlassActionItem(
                                icon = Icons.AutoMirrored.Rounded.Reply,
                                label = "引用回复",
                                tint = p.secondary,
                                modifier = Modifier.testTag("quote." + item.messageId),
                                onClick = onQuote,
                            )
                        }
                        if (life != null && eligible && showQuote) {
                            MessageGlassActionItem(
                                icon = Icons.Rounded.AutoAwesome,
                                label = "AI 聊天助手",
                                tint = p.primary,
                                modifier = Modifier.testTag("chat.ai." + item.messageId),
                                onClick = {
                                    onDismiss()
                                    life.open("chat", ids = listOf(item.messageId))
                                },
                            )
                            MessageGlassActionItem(
                                icon = Icons.AutoMirrored.Rounded.ReceiptLong,
                                label = "识别账单",
                                tint = p.primary,
                                modifier = Modifier.testTag("chat.receipt." + item.messageId),
                                onClick = {
                                    onDismiss()
                                    life.open("receipt", ids = listOf(item.messageId))
                                },
                            )
                        }
                        if (showRecall) {
                            if (showCopy || showQuote) {
                                HorizontalDivider(
                                    Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                    color = p.borderHighlight.copy(alpha = 0.24f),
                                )
                            }
                            MessageGlassActionItem(
                                icon = Icons.Rounded.Undo,
                                label = "撤回",
                                tint = p.danger,
                                labelColor = p.danger,
                                modifier = Modifier.testTag("recall." + item.messageId),
                                onClick = onRecall,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MessageGlassActionItem(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    tint: Color,
    modifier: Modifier = Modifier,
    labelColor: Color = LocalFluentPalette.current.textPrimary,
    onClick: () -> Unit,
) {
    Row(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            Modifier.size(28.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(tint.copy(alpha = 0.14f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, null, Modifier.size(16.dp), tint = tint)
        }
        Text(
            label,
            color = labelColor,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 聊天页头部双端状态条：离我最近的城市与天气、双方的粗略/精细距离。 */
@Composable
private fun ChatLocationStrip(mine: Presence?, other: Presence?) {
    // 离线时也在时间边界收起旧位置，不依赖收到下一条推送。
    val member = LocalMember.current
    val clock by produceState(now(), mine?.sampledAt, other?.sampledAt) {
        value = now()
        val times = listOfNotNull(mine?.sampledAt, other?.sampledAt)
            .flatMap { listOf(it + 120, it + 900) }.distinct().sorted()
        for (deadline in times) {
            if (deadline > value) delay((deadline - value) * 1000)
            value = now()
        }
    }
    val my = mine?.takeIf { member.writable }?.visibleLocation(clock)
    val partner = other?.takeIf { member.writable }?.visibleLocation(clock)
    val p = LocalFluentPalette.current
    val shape = RoundedCornerShape(13.dp)
    Row(
        Modifier.fillMaxWidth().testTag("chat.locationStrip")
            .clip(shape).background(p.acrylicSurface.copy(.55f))
            .border(1.dp, p.borderHighlight.copy(.35f), shape)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            locationSideLabel("我", my),
            Modifier.weight(1f),
            color = p.textSecondary,
            fontSize = 10.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            if (listOfNotNull(my, partner).any { it.locationMode != "off" && clock - it.sampledAt >= 120 })
                "位置已过时" else distanceLabel(my, partner),
            color = p.primary,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
        Text(
            locationSideLabel("TA", partner),
            Modifier.weight(1f),
            color = p.textSecondary,
            fontSize = 10.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.End,
        )
    }
}

private fun locationSideLabel(prefix: String, presence: Presence?): String {
    if (presence == null || presence.locationMode == "off") return "$prefix · 未共享"
    return "$prefix · ${cityLabel(presence)} ${weatherLabel(presence)}"
}

/** 每日一问引用卡：标题完整展示，双方答案各最多两行；气泡中点击可跳回原问题。 */
@Composable
private fun DailyQuestionQuoteCard(
    q: QuotedQuestion,
    myUid: String,
    ink: Color,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
) {
    val partnerName = LocalPartnerName.current.ifBlank { "TA" }
    val clickModifier = if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier
    Column(
        modifier.fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(ink.copy(alpha = .10f))
            .then(clickModifier)
            .drawWithContent {
                drawContent()
                drawLine(ink.copy(alpha = .62f), Offset.Zero, Offset(0f, size.height), 2.dp.toPx())
            }
            .padding(start = 8.dp, top = 4.dp, bottom = 4.dp, end = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text("每日一问", color = ink.copy(alpha = .64f), fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
        Text(q.title, color = ink, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        q.answers.forEach { answer ->
            val author = if (answer.authorId == myUid) "我" else partnerName
            Text(
                "$author：${answer.content}",
                color = ink.copy(alpha = .82f),
                fontSize = 11.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (onClick != null) {
            Text("查看原问题 ›", color = ink.copy(alpha = .58f), fontSize = 9.5.sp)
        }
    }
}

/** 甜蜜广场说说引用卡：作者、完整标题、两行摘要与首图缩略图。 */
@Composable
private fun PlazaQuoteCard(
    q: QuotedPost,
    myUid: String,
    ink: Color,
    mediaFile: File?,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
) {
    val partnerName = LocalPartnerName.current.ifBlank { "TA" }
    val author = if (q.authorId == myUid) "我" else partnerName
    val hasImage = q.mediaId.isNotBlank() || mediaFile != null
    val excerpt = when {
        q.excerpt.isNotBlank() -> q.excerpt
        q.title.isBlank() && hasImage -> "[图片]"
        q.title.isBlank() -> "（无内容）"
        else -> ""
    }
    val clickModifier = if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier
    Column(
        modifier.fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(ink.copy(alpha = .10f))
            .then(clickModifier)
            .drawWithContent {
                drawContent()
                drawLine(ink.copy(alpha = .62f), Offset.Zero, Offset(0f, size.height), 2.dp.toPx())
            }
            .padding(start = 8.dp, top = 4.dp, bottom = 4.dp, end = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text("甜蜜广场 · $author", color = ink.copy(alpha = .64f), fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (q.title.isNotBlank()) Text(q.title, color = ink, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                if (excerpt.isNotBlank()) {
                    Text(excerpt, color = ink.copy(alpha = .82f), fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                if (onClick != null) {
                    Text("查看原说说 ›", color = ink.copy(alpha = .58f), fontSize = 9.5.sp)
                }
            }
            if (mediaFile != null) {
                LoomiImage(mediaFile, "说说首图", Modifier.size(52.dp).clip(RoundedCornerShape(7.dp)), ContentScale.Crop)
            } else if (hasImage) {
                Box(
                    Modifier.size(52.dp).clip(RoundedCornerShape(7.dp)).background(ink.copy(alpha = .12f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Rounded.Image, null, Modifier.size(20.dp), tint = ink.copy(alpha = .55f))
                }
            }
        }
    }
}

/** 账本流水引用卡：类型、分类、金额、账户、日期、操作人、备注与凭证缩略图。 */
@Composable
private fun FinanceQuoteCard(
    q: QuotedTransaction,
    myUid: String,
    ink: Color,
    receiptFile: File?,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
) {
    val partnerName = LocalPartnerName.current.ifBlank { "TA" }
    if (needsUnlock(LockArea.Ledger)) return
    val operator = if (q.operatorId == myUid) "我" else partnerName
    val category = q.category.ifBlank { q.accountName }
    val meta = listOf(q.accountName, transactionDateLabel(q.occurredAt), "操作人 $operator")
        .filter { it.isNotBlank() }.joinToString(" · ")
    val hasReceipt = q.receiptMediaId.isNotBlank() || receiptFile != null
    val clickModifier = if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier
    Column(
        modifier.fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(ink.copy(alpha = .10f))
            .then(clickModifier)
            .drawWithContent {
                drawContent()
                drawLine(ink.copy(alpha = .62f), Offset.Zero, Offset(0f, size.height), 2.dp.toPx())
            }
            .padding(start = 8.dp, top = 4.dp, bottom = 4.dp, end = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text("账本流水", color = ink.copy(alpha = .64f), fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        listOf(transactionTypeLabel(q.txType), category).filter { it.isNotBlank() }.joinToString(" · ").ifBlank { "流水" },
                        Modifier.weight(1f),
                        color = ink,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(transactionAmountLabel(q), color = ink, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                }
                if (meta.isNotBlank()) {
                    Text(meta, color = ink.copy(alpha = .74f), fontSize = 10.5.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                if (q.toAccountName.isNotBlank()) {
                    Text("转入 ${q.toAccountName}", color = ink.copy(alpha = .74f), fontSize = 10.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (q.note.isNotBlank()) {
                    Text(q.note, color = ink.copy(alpha = .82f), fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                if (onClick != null) {
                    Text("查看原流水 ›", color = ink.copy(alpha = .58f), fontSize = 9.5.sp)
                }
            }
            if (receiptFile != null) {
                LoomiImage(receiptFile, "凭证缩略图", Modifier.size(52.dp).clip(RoundedCornerShape(7.dp)), ContentScale.Crop)
            } else if (hasReceipt) {
                Box(
                    Modifier.size(52.dp).clip(RoundedCornerShape(7.dp)).background(ink.copy(alpha = .12f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.AutoMirrored.Rounded.ReceiptLong, null, Modifier.size(20.dp), tint = ink.copy(alpha = .55f))
                }
            }
        }
    }
}

@Preview @Composable
private fun ChatPreview() {
    FluentGlassTheme { ChatScreen(State()) {} }
}
