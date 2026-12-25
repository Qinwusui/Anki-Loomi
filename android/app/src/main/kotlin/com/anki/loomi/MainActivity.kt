package com.anki.loomi

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalAutofillManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.Role
import androidx.core.content.edit
import androidx.core.view.WindowCompat
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Process
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.currentStateAsState
import com.anki.loomi.update.*
import com.anki.loomi.settings.LocalUpdateCard
import com.anki.loomi.settings.LocalBackupSheet
import android.widget.Toast
import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.lifecycle.lifecycleScope
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.*
import androidx.navigation3.ui.NavDisplay
import com.anki.loomi.auth.AuthRoute
import com.anki.loomi.auth.GenderGate
import com.anki.loomi.settings.MyRoute
import com.anki.loomi.home.HomeRoute
import com.anki.loomi.home.LocalOpenDesk
import com.anki.loomi.sync.safely
import java.time.ZoneId
import com.anki.loomi.chat.ChatRoute
import com.anki.loomi.chat.ReferenceHost
import com.anki.loomi.decision.DecisionHost
import com.anki.loomi.chat.ChatQuoteMemory
import com.anki.loomi.chat.LocalStartCompanion
import com.anki.loomi.chat.LocalSleepVoice
import com.anki.loomi.chat.WakeMessage
import com.anki.loomi.plaza.PlazaRoute
import com.anki.loomi.finance.FinanceRoute
import com.anki.loomi.finance.BudgetCommandRoute
import com.anki.loomi.anniversary.LifeCommandRoute
import com.anki.loomi.finance.travelBudgets
import com.anki.loomi.anniversary.AnniversaryRoute
import com.anki.loomi.anniversary.LifeHomeRoute
import com.anki.loomi.movie.MovieRoute
import com.anki.loomi.finance.ChatBillRoute
import com.anki.loomi.finance.CheckoutRoute
import com.anki.loomi.sync.DATE_TARGET
import com.anki.loomi.sync.ChatLifeTarget
import com.anki.loomi.settings.SettingsRoute
import com.anki.loomi.network.Api
import com.anki.loomi.sync.Sync
import com.anki.loomi.sync.DownloadFolder
import com.anki.loomi.sync.Reporter
import com.anki.loomi.webrtc.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import com.anki.loomi.sync.safely
import org.koin.android.ext.android.inject
import java.io.File

class MainActivity : ComponentActivity() {
    private val updates: UpdateClient by inject()
    private val prefs: PreferencesStore by inject()
    private val sync: Sync by inject()
    private val mediaIO: CoroutineDispatcher by inject()
    private val reporter: Reporter by inject()
    private val api: Api by inject()
    private val calls: Calls by inject()
    private val festival: FestivalCoordinator by inject()

    private val chatAlerts: ChatAlerts by inject()
    private var deskRequest by mutableStateOf<DeskLaunch?>(null)
    private var dateTarget by mutableStateOf<String?>(null)
    private var chatTarget by mutableStateOf<String?>(null)
    private var noticeSeq by mutableLongStateOf(0L)
    private var noticeOwner by mutableStateOf<String?>(null)

    private val protection = LockHost(this) {
        val call by calls.state.collectAsStateWithLifecycle()
        if (call.phase != Phase.Idle) Action("挂断", "lock.hang") { calls.hangUp() }
    }

    /** 所有系统文件选择、拍照和导出均在返回后按原会话交付结果。 */
    @Suppress("DEPRECATION")
    @Deprecated("系统入口，由 ActivityResultRegistry 调用")
    override fun startActivityForResult(intent: Intent, requestCode: Int, options: Bundle?): Unit {
        protection.launch(requestCode) { systemCode ->
            super.startActivityForResult(intent, systemCode, options)
        }
    }

    @Suppress("DEPRECATION")
    @Deprecated("系统入口，验证后交给 ActivityResultRegistry")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Unit {
        val handled = protection.result(requestCode, resultCode) { registryCode ->
            super.onActivityResult(registryCode, resultCode, data)
        }
        if (!handled) {
            super.onActivityResult(requestCode, resultCode, data)
        }
    }

    override fun onDestroy(): Unit {
        protection.destroy()
        super.onDestroy()
    }

    /** 已运行的页面直接接收点击，新建页面则等配对恢复后再消费目标。 */
    override fun onNewIntent(intent: Intent): Unit {
        super.onNewIntent(intent)
        protection.start()
        deskRequest = intent.deskLaunch()
        if (deskRequest != null) {
            dateTarget = null
            chatTarget = null
            noticeOwner = null
            noticeSeq = 0L
            return
        }
        intent.getStringExtra(DATE_TARGET)?.let {
            chatTarget = null
            noticeSeq = 0L
            noticeOwner = null
            dateTarget = it
            return
        }
        intent.getStringExtra(CHAT_TARGET)?.let {
            dateTarget = null
            noticeOwner = it
            noticeSeq = intent.getLongExtra(CHAT_SEQ, 0L)
            chatTarget = it
        }
    }

    override fun onSaveInstanceState(outState: Bundle): Unit {
        super.onSaveInstanceState(outState)
        protection.save(outState)
        outState.putString(DESK_TARGET, deskRequest?.target)
        outState.putString("deskMode", deskRequest?.mode?.name)
        outState.putString(DATE_TARGET, dateTarget)
        outState.putString(CHAT_TARGET, chatTarget)
        outState.putLong(CHAT_SEQ, noticeSeq)
        outState.putString("noticeOwner", noticeOwner)
    }

    /** 只在可见窗口发起麦克风服务，已连接的语音由服务接管。 */
    override fun onStart(): Unit {
        protection.start()
        super.onStart()
        SleepVoiceHost.visible = true
    }

    override fun onStop(): Unit {
        protection.stop()
        SleepVoiceHost.visible = false
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        protection.restore(savedInstanceState)
        protection.window(DeviceLock.state.value)
        lifecycleScope.launch {
            DeviceLock.state.collect { state ->
                protection.window(state)
                if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) protection.updatePicker()
            }
        }
        deskRequest = if (savedInstanceState == null) intent.deskLaunch() else {
            val mode = DeskMode.entries.find { it.name == savedInstanceState.getString("deskMode") }
            val target = savedInstanceState.getString(DESK_TARGET)
            if (mode != null && target != null) DeskLaunch(target, mode) else null
        }
        dateTarget = if (savedInstanceState == null) intent.getStringExtra(DATE_TARGET)
            else savedInstanceState.getString(DATE_TARGET)
        chatTarget = if (savedInstanceState == null) intent.getStringExtra(CHAT_TARGET)
            else savedInstanceState.getString(CHAT_TARGET)
        noticeSeq = savedInstanceState?.getLong(CHAT_SEQ) ?: intent.getLongExtra(CHAT_SEQ, 0L)
        noticeOwner = if (savedInstanceState == null) chatTarget else savedInstanceState.getString("noticeOwner")
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
        )
        if (Build.VERSION.SDK_INT >= 29) {
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }
        setContent {
            val theme by prefs.theme.collectAsStateWithLifecycle(ThemeConfig())
            val activeFestival by festival.active.collectAsStateWithLifecycle()
            val actual by DeviceLock.state.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.CREATED)
            val state = protection.display(actual)
            val pages = rememberSaveableStateHolder()
            val call by calls.state.collectAsStateWithLifecycle()
            // 挂断后的前台服务清理不能随锁页暂停。
            DisposableEffect(calls) {
                calls.setOnSessionEnded { MediaShareService.stop(this@MainActivity) }
                onDispose { calls.setOnSessionEnded {} }
            }
            if (state.locked) {
                FluentGlassTheme(theme, activeFestival) {
                    LockScreen(LockArea.App, protection::unlock, {
                        if (call.phase != Phase.Idle) Action("挂断", "lock.hang") { calls.hangUp() }
                    })
                }
            } else CompositionLocalProvider(
                LocalLock provides state,
                LocalUnlock provides protection::unlock,
                LocalPickerScope provides protection::register,
                LocalConfigureLock provides protection::configure,
            ) {
                pages.SaveableStateProvider("main") {
                    UnlockedContent(covered = actual != state, theme = theme, activeFestival = activeFestival)
                }
            }
        }
    }

    @Composable
    /** 选择器被安全窗口遮住时不消费深链、不标记已读，验证完成再处理。 */
    private fun UnlockedContent(covered: Boolean, theme: ThemeConfig, activeFestival: ActiveFestival?): Unit {
            val privacy by prefs.privacy.collectAsStateWithLifecycle(Privacy())
            val member by sync.member.collectAsStateWithLifecycle()
            val call by calls.state.collectAsStateWithLifecycle()
            val session by api.sessions.collectAsStateWithLifecycle(null)
            val calling = call.phase != Phase.Idle
            LaunchedEffect(calling) { updates.setInCall(calling) }
            LaunchedEffect(updates) {
                api.sessions.map { it?.sessionId }.distinctUntilChanged().drop(1).filterNotNull()
                    .collect { updates.login() }
            }
            val avatarOwner = remember(session?.sessionId, member.key) { session?.sessionId to member.key }
            var myAvatarFile by remember(avatarOwner) { mutableStateOf<File?>(null) }
            var partnerAvatarFile by remember(avatarOwner) { mutableStateOf<File?>(null) }
            val myAvatarId = session?.user?.avatarUrl.orEmpty()
            val partnerAvatarId = member.partnerAvatar
            // 两个头像由当前导航宿主持有，切换标签期间也会从同一文件重新解码。
            DisposableEffect(myAvatarFile, partnerAvatarFile) {
                val mine = myAvatarFile?.let(MediaUse::pin)
                val partner = partnerAvatarFile?.let(MediaUse::pin)
                onDispose { mine?.close(); partner?.close() }
            }
            LaunchedEffect(avatarOwner, myAvatarId) {
                myAvatarFile = if (myAvatarId.isBlank()) null
                else try { sync.cache.download(member, DownloadFolder.Avatar, myAvatarId) }
                catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { null }
            }
            LaunchedEffect(avatarOwner, partnerAvatarId) {
                partnerAvatarFile = if (partnerAvatarId.isBlank()) null
                else try { sync.cache.download(member, DownloadFolder.Avatar, partnerAvatarId) }
                catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { null }
            }
            val scope = rememberCoroutineScope()
            var sleepPrompt by remember(member.key, member.writable, session?.sessionId, calling) { mutableStateOf(false) }
            var pendingMode by remember { mutableStateOf(SessionMode.Listen) }
            var pendingFocused by remember { mutableStateOf(false) }
            var pendingUrgent by remember { mutableStateOf(false) }

            val projectionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
                val data = res.data
                if (res.resultCode == RESULT_OK && data != null) {
                    scope.launch {
                        val ready = MediaShareService.startAndAwaitReady(this@MainActivity)
                        if (!ready) {
                            Toast.makeText(this@MainActivity, "无法启动媒体共享前台服务", Toast.LENGTH_SHORT).show()
                            return@launch
                        }
                        val mgr = getSystemService(MediaProjectionManager::class.java)
                        val projection = runCatching { mgr.getMediaProjection(res.resultCode, data) }.getOrNull()
                        if (projection == null) {
                            MediaShareService.stop(this@MainActivity)
                            Toast.makeText(this@MainActivity, "系统未授予音频或屏幕共享权限", Toast.LENGTH_SHORT).show()
                            return@launch
                        }
                        calls.startCompanion(pendingMode, projection, pendingFocused, pendingUrgent)
                    }
                }
            }

            val companionMicPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
                if (!granted) {
                    Toast.makeText(this@MainActivity, "需要麦克风权限以支持随时开麦语音", Toast.LENGTH_SHORT).show()
                    return@rememberLauncherForActivityResult
                }
                if (pendingMode == SessionMode.Listen && Build.VERSION.SDK_INT < 29) {
                    calls.startCompanion(SessionMode.Listen, null, pendingFocused, pendingUrgent)
                } else {
                    val mgr = getSystemService(MediaProjectionManager::class.java)
                    projectionLauncher.launch(mgr.createScreenCaptureIntent())
                }
            }

            fun launchCompanion(mode: SessionMode, focused: Boolean, urgent: Boolean) {
                // 睡眠陪伴不得进入投屏或系统音频授权链路。
                if (mode == SessionMode.Sleep) {
                    if (!calling && !focused && member.writable) sleepPrompt = true
                    return
                }
                pendingMode = mode
                pendingFocused = focused
                pendingUrgent = urgent
                companionMicPerm.launch(Manifest.permission.RECORD_AUDIO)
            }
            LifecycleResumeEffect(reporter) {
                updates.foreground()
                reporter.foreground(true)
                scope.launch { festival.refreshFromServer() }
                onPauseOrDispose { reporter.foreground(false) }
            }
            LifecycleResumeEffect(privacy.keepAlive, member.paired) {
                if (privacy.keepAlive && member.paired)
                    startForegroundService(Intent(this@MainActivity, KeepAliveService::class.java))
                onPauseOrDispose {}
            }
            // Android 13 及以上首次配对后请求通知权限，拒绝后不反复打扰。
            val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
            LaunchedEffect(member.paired) {
                if (member.paired && Build.VERSION.SDK_INT >= 33) {
                    val prompts = getPreferences(MODE_PRIVATE)
                    if (!prompts.getBoolean("chatNotificationsAsked", false)) {
                        prompts.edit { putBoolean("chatNotificationsAsked", true) }
                        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                            notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    }
                }
            }
            LaunchedEffect(member.key) {
                api.events.filter { it.type == "chat.urgent" && it.couple_id == member.pair.id &&
                    it.user_id == member.pair.partnerId }.collect {
                    Toast.makeText(this@MainActivity, "对方有急事，请查看私语", Toast.LENGTH_SHORT).show()
                }
            }
            FluentGlassTheme(theme, activeFestival) {
                var minimizedCall by rememberSaveable(call.sleepId) { mutableStateOf(false) }
                val reading by sync.reading.collectAsStateWithLifecycle()
                val target = if (!covered && noticeOwner == member.key && noticeSeq > 0) NoticeJump(noticeSeq) {
                    noticeSeq = 0L
                    noticeOwner = null
                } else null
                val sid = session?.sessionId.orEmpty()
                val sharing = call.mode == SessionMode.Watch && call.isHost && call.phase != Phase.Idle
                val canOpenDesk = member.uid == session?.user?.id && member.writable && !sharing
                var desk by remember(member.key, sid, canOpenDesk) { mutableStateOf(false) }
                var deskMode by remember(member.key, sid, canOpenDesk) { mutableStateOf<DeskMode?>(null) }
                // 冷启动等待登录与配对恢复，随后按会话、配对和此刻的安静时段再次验证。
                LaunchedEffect(deskRequest, member.key, sid, canOpenDesk, covered) {
                    if (covered) return@LaunchedEffect
                    val request = deskRequest ?: return@LaunchedEffect
                    if (member.uid.isBlank() || sid.isBlank()) return@LaunchedEffect
                    if (!desk && canOpenDesk && request.target == deskTarget(member, sid)) safely {
                        val hours = sync.deskLocal(member, sid).settings.hours
                        val time = now()
                        if (hours.permits(time, time, ZoneId.systemDefault())) {
                            deskMode = request.mode
                            desk = true
                        }
                    }
                    deskRequest = null
                }
                CompositionLocalProvider(
                    LocalMoment provides if (canOpenDesk && sid.isNotBlank()) key(member.key, sid) {
                        rememberMoments(sync, api, member, sid)
                    } else null,
                    LocalOpenDesk provides if (canOpenDesk) ({ deskMode = null; desk = true }) else null,
                    LocalChatCovered provides (covered || (calling && !minimizedCall)),
                    LocalNoticeJump provides target,
                    LocalChatUnread provides if (reading.owner == member.key) reading.count else 0,
                    LocalBackupSheet provides { close ->
                        if (member.writable && member.uid == session?.user?.id && sid.isNotBlank() && !sharing)
                            BackupRoute(member, sid, protection::registerAreas, close)
                        else LaunchedEffect(Unit) { close() }
                    },
                    LocalUpdateCard provides {
                        val progress by updates.state.collectAsStateWithLifecycle()
                        AboutUpdates(updates.running, updates.installId, updates.lastCheck, progress, updates::check)
                    },
                    LocalMember provides member,
                    LocalMediaIO provides mediaIO,
                    LocalUserName provides session?.user?.nickname.orEmpty().ifBlank { "我" },
                    LocalPartnerName provides member.partnerName,
                    LocalMyAvatarFile provides myAvatarFile,
                    LocalPartnerAvatarFile provides partnerAvatarFile,
                    LocalContentColor provides MaterialTheme.colorScheme.onSurface,
                    LocalSleepVoice provides (call.mode == SessionMode.Sleep && call.phase != Phase.Ringing),
                    LocalStartCompanion provides ::launchCompanion,
                ) {
                    val light = !LocalFluentPalette.current.dark
                    SideEffect {
                        val bars = WindowCompat.getInsetsController(window, window.decorView)
                        bars.isAppearanceLightStatusBars = light
                        bars.isAppearanceLightNavigationBars = light
                    }
                    Column(Modifier.fillMaxSize()) {
                        if (member.pair.status == "cooling_off")
                            Text("24 小时冷静期 · 记录只读，可在设置中撤销", Modifier.statusBarsPadding().padding(12.dp))
                        val active = session
                        key(active?.sessionId, member.key) {
                            val quotes = remember(member.writable) { ChatQuoteMemory() }
                            when {
                                active == null -> Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) { AuthRoute {} }
                                !active.user.hasGender -> Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
                                    GenderGate(active.sessionId)
                                }
                                member.uid != active.user.id -> Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) { Connecting(api::logout) }
                                !member.paired -> UnpairedAccount(active)
                                else -> DecisionHost(active.sessionId, member, call.mode == SessionMode.Watch && call.isHost && call.phase != Phase.Idle) {
                                    Dashboard(
                                        lifeSession = active.sessionId.takeIf {
                                            member.writable && !(call.mode == SessionMode.Watch && call.isHost && call.phase != Phase.Idle)
                                        },
                                        onInChatChanged = chatAlerts::chatVisible,
                                        dateTarget = dateTarget.takeUnless { covered },
                                        onDateHandled = { dateTarget = null },
                                        notificationTarget = chatTarget.takeUnless { covered },
                                        onNotificationHandled = { chatTarget = null },
                                    ) { tab, back, dial, consumed, links ->
                                    val references = LocalChatLinks.current
                                    when (tab) {
                                        Tab.Home -> HomeRoute(
                                            onOpenChat = links.openChat,
                                            dailyTargetId = links.dailyTargetId,
                                            dailyTargetTick = links.dailyTargetTick,
                                            onDailyTargetConsumed = links.consumeDailyTarget,
                                            onQuoteToChat = { question ->
                                                val legacy = { links.openQuestionQuote(question) }
                                                references?.quoteOrLegacy("question", question.id, legacy) ?: legacy()
                                            },
                                        )
                                        Tab.Chat -> ChatRoute(
                                            dial, consumed, back,
                                            pendingLifeText = links.pendingLifeText,
                                            consumeLifeText = links.consumeLifeText,
                                            pendingQuestionQuote = links.pendingQuestionQuote,
                                            onPendingQuestionQuoteConsumed = links.consumeQuestionQuote,
                                            pendingPostQuote = links.pendingPostQuote,
                                            onPendingPostQuoteConsumed = links.consumePostQuote,
                                            pendingTransactionQuote = links.pendingTransactionQuote,
                                            onPendingTransactionQuoteConsumed = links.consumeTransactionQuote,
                                            onOpenDailyQuestion = links.openDailyQuestion,
                                            onOpenPlazaPost = links.openPlazaPost,
                                            onOpenFinanceTransaction = links.openFinanceTransaction,
                                            pendingCycle = links.pendingCycle,
                                            onPendingCycleConsumed = links.consumeCycle,
                                            hideCycleCards = call.mode == SessionMode.Watch && call.isHost && call.phase != Phase.Idle,
                                            quoteMemory = quotes,
                                            openLife = links.openLifeTarget,
                                            commandContent = { form, finish ->
                                                when (form) {
                                                    is CommandForm.Budget -> BudgetCommandRoute(form, finish)
                                                    is CommandForm.Calendar, is CommandForm.Product ->
                                                        LifeCommandRoute(form, active.sessionId, finish)
                                                }
                                            },
                                            batchContent = { id, close -> ChatBillRoute(id, close) },
                                        )
                                        Tab.Plaza -> PlazaRoute(
                                            targetPostId = links.plazaTargetId,
                                            targetPostTick = links.plazaTargetTick,
                                            onPostTargetConsumed = links.consumePlazaTarget,
                                            onReplyToChat = { post ->
                                                val legacy = { links.openPostQuote(post) }
                                                references?.quoteOrLegacy("post", post.id, legacy) ?: legacy()
                                            },
                                        )
                                        Tab.Finance -> if (!needsUnlock(LockArea.Ledger)) {
                                            PickerScope(LockArea.Ledger)
                                            FinanceRoute(
                                                targetTransactionId = links.financeTargetId,
                                                targetTransactionTick = links.financeTargetTick,
                                                onTransactionTargetConsumed = links.consumeFinanceTarget,
                                                onQuoteToChat = { tx ->
                                                    val legacy = { links.openTransactionQuote(tx) }
                                                    references?.quoteOrLegacy("transaction", tx.id, legacy) ?: legacy()
                                                },
                                            )
                                        }
                                        Tab.Life -> if (call.mode == SessionMode.Watch && call.isHost && call.phase != Phase.Idle) {
                                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                                Muted("正在共享屏幕，结束共享后可查看生活日历")
                                            }
                                        } else LifeHomeRoute(links.openAnniversary, links.openChat, links.openFinance,
                                            active.sessionId, active.user.gender == "female",
                                            checkout = { rows, back ->
                                                ProtectedSheet(LockArea.Ledger, back) {
                                                    CheckoutRoute(rows, active.sessionId, back, links.openFinanceTransaction)
                                                }
                                            },
                                            openTransaction = links.openFinanceTransaction, budgets = ::travelBudgets,
                                            movie = { close ->
                                                ProtectedSheet(LockArea.Album, close) { MovieRoute(active.sessionId, close) }
                                            },
                                            linked = links.lifeTarget, closeLinked = links.closeLifeTarget)
                                        Tab.Anniversary -> AnniversaryRoute(back)
                                        Tab.Me -> {
                                            // 一起看可以最小化，投屏发起方不能把私人日历和编辑弹窗投给对方。
                                            if (call.mode == SessionMode.Watch && call.isHost && call.phase != Phase.Idle) {
                                                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                                    Muted("正在共享屏幕，结束共享后可查看「我的」")
                                                }
                                            } else MyRoute(active, LocalOpenSettings.current, onCard = links.openCycle)
                                        }
                                        Tab.Settings -> SettingsRoute(back)
                                    }
                                    }
                                }
                            }
                        }
                    }
                    val sleep = call.takeIf { it.mode == SessionMode.Sleep }
                    var wake by remember(member.key, sid, canOpenDesk) { mutableStateOf(false) }
                    val fullSleep = sleep != null && !(minimizedCall && sleep.phase == Phase.Connected)
                    if ((sleepPrompt || fullSleep) && canOpenDesk) key(member.key, sid, sleep?.sleepId) {
                        SleepPanel(sleep, grant = {
                            sleepPrompt = false
                            if (sleep == null) calls.sleep.invite(member, sid)
                            else calls.sleep.accept(sleep.sleepId, member, sid)
                        }, end = {
                            sleepPrompt = false
                            if (sleep != null && calls.state.value.sleepId == sleep.sleepId) calls.hangUp()
                        }, mute = calls::toggleMute, minimize = { minimizedCall = true },
                            timer = { minutes -> sleep?.let { calls.sleep.timer(it.sleepId, minutes) } },
                            wake = { wake = true })
                    } else if (!fullSleep && (calling || call.error.isNotEmpty())) {
                        CallPanel(call, calls, minimizedCall) { minimizedCall = it }
                    }
                    // 留言独立于通话生命期，定时挂断不会丢掉正在编辑的文字。
                    if (wake && canOpenDesk) key(member.key, sid) {
                        WakeMessage({ action -> sync.scheduled.update(member.key, sid, action) }) { wake = false }
                    }
                    if (desk && canOpenDesk) key(member.key, sid, deskMode) {
                        DeskRoute(sync, api, member, sid, deskMode) { desk = false }
                    }
                    if (!calling && !covered) UpdateHost()
                }
            }
    }
    /** 同一版本只自动拉起一次系统安装器，拒绝或取消后等待用户重试。 */
    @Composable
    private fun UpdateHost(): Unit {
        val state by updates.state.collectAsStateWithLifecycle()
        val lifecycleState by lifecycle.currentStateAsState()
        var requested by rememberSaveable { mutableLongStateOf(0L) }
        var waiting by rememberSaveable { mutableLongStateOf(0L) }
        fun install() {
            requested = state.version
            waiting = if (packageManager.canRequestPackageInstalls()) 0L else state.version
            updates.install(this@MainActivity) { requested = 0L }
        }
        LaunchedEffect(state.phase, state.visible, state.version, lifecycleState) {
            if (state.visible && state.phase == UpdatePhase.INSTALL && lifecycleState == Lifecycle.State.RESUMED &&
                (requested != state.version || waiting == state.version && packageManager.canRequestPackageInstalls())) {
                install()
            }
        }
        UpdateDialog(state, updates::check, updates::download, ::install, {
            startActivity(Intent(this, RestartActivity::class.java).putExtra("previous", Process.myPid()))
        }, updates::dismiss)
    }
}

/** 未配对也能管理自己的资料和日历。返回顺序为设置、我的、配对页。 */
@Composable
private fun UnpairedAccount(session: Session) {
    var page by rememberSaveable(session.sessionId) { mutableStateOf<Tab?>(null) }
    val width = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() }
    fun back() { page = if (page == Tab.Settings) Tab.Me else null }
    BackHandler(page != null) { back() }
    CompositionLocalProvider(LocalTablet provides (width >= 720.dp)) {
        MicaBackdrop(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
                when {
                    page == Tab.Me -> MyRoute(session, { page = Tab.Settings }, ::back)
                    page == Tab.Settings -> SettingsRoute(::back)
                    else -> AuthRoute { page = Tab.Me }
                }
            }
        }
    }
}

/** 已有会话时等待配对查询，避免瞬间显示登录表单或串号。 */
@Composable
private fun Connecting(logout: suspend () -> Unit) {
    val scope = rememberCoroutineScope()
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator()
            Text("正在同步配对信息…")
            Muted("联网核实配对后，可在传情页恢复本机草稿", Modifier.testTag("connecting.desk"))
            Action("退出登录", "connecting.logout") { scope.launch { safely { logout() } } }
        }
    }
}

/** 设置是独立目的地，始终叠在当前主页面上。 */
internal enum class Tab(val label: String, val icon: ImageVector) {
    Home("此刻", Icons.Rounded.Home), Chat("聊天", Icons.Rounded.ChatBubble),
    Plaza("广场", Icons.Rounded.AutoAwesome), Finance("账本", Icons.Rounded.AccountBalanceWallet),
    Life("生活", Icons.Rounded.CalendarMonth), Anniversary("纪念", Icons.Rounded.Favorite), Me("我的", Icons.Rounded.Person),
    Settings("设置", Icons.Rounded.Settings);

    fun iconFor(festival: ActiveFestival?): ImageVector = when (festival?.id) {
        FestivalId.Christmas -> when (this) {
            Home -> ChristmasIcons.SnowCabin
            Chat -> ChristmasIcons.FestiveChat
            Plaza -> ChristmasIcons.StarSparkle
            Finance -> ChristmasIcons.GiftBox
            Life -> ChristmasIcons.PineTree
            Anniversary -> ChristmasIcons.HollyHeart
            Me -> ChristmasIcons.SantaHat
            Settings -> ChristmasIcons.SnowflakeGear
        }
        FestivalId.NewYear -> when (this) {
            Home -> NewYearIcons.ClockTower
            Chat -> NewYearIcons.FestiveChat
            Plaza -> NewYearIcons.FireworkBurst
            Finance -> NewYearIcons.LuckyPouch
            Life -> NewYearIcons.NewCalendar
            Anniversary -> NewYearIcons.FireworkHeart
            Me -> NewYearIcons.StarCrown
            Settings -> NewYearIcons.CompassStar
        }
        FestivalId.Valentines -> when (this) {
            Home -> ValentinesIcons.LoveCabin
            Chat -> ValentinesIcons.LoveLetter
            Plaza -> ValentinesIcons.RoseBloom
            Finance -> ValentinesIcons.LoveGift
            Life -> ValentinesIcons.HeartCalendar
            Anniversary -> ValentinesIcons.DoubleHeart
            Me -> ValentinesIcons.CupidHeart
            Settings -> ValentinesIcons.HeartFlowerGear
        }
        FestivalId.SpringFestival -> when (this) {
            Home -> SpringFestivalIcons.PavilionHome
            Chat -> SpringFestivalIcons.FestiveChat
            Plaza -> SpringFestivalIcons.LanternGlow
            Finance -> SpringFestivalIcons.RedEnvelope
            Life -> SpringFestivalIcons.CloudCalendar
            Anniversary -> SpringFestivalIcons.KnotHeart
            Me -> SpringFestivalIcons.ChineseKnot
            Settings -> SpringFestivalIcons.FuGear
        }
        null -> icon
    }
}

/** 手机底栏与平板侧栏共用五项，聊天和设置仍为独立页面。 */
internal val mainTabs = listOf(Tab.Home, Tab.Plaza, Tab.Finance, Tab.Life, Tab.Me)

internal fun destinations(active: Tab, settings: Boolean): List<Tab> = buildList {
    add(Tab.Home)
    if (active == Tab.Anniversary) add(Tab.Life)
    if (active != Tab.Home) add(active)
    if (settings) add(Tab.Settings)
}

/** [openChat] 直接进入聊天，各引用入口另行传递引用内容和回跳位置。 */
internal data class CrossTabLinks(
    val openChat: () -> Unit,
    val openAnniversary: () -> Unit,
    val openFinance: () -> Unit,
    val pendingCycle: PendingCycleCard? = null,
    val consumeCycle: () -> Unit,
    val openCycle: (PendingCycleCard) -> Unit,
    val lifeTarget: ChatLifeTarget? = null,
    val openLifeTarget: (ChatLifeTarget) -> Unit,
    val closeLifeTarget: () -> Unit,
    val pendingLifeText: String? = null,
    val consumeLifeText: () -> Unit = {},
    val pendingQuestionQuote: QuotedQuestion? = null,
    val pendingPostQuote: QuotedPost? = null,
    val pendingTransactionQuote: QuotedTransaction? = null,
    val dailyTargetId: String? = null,
    val dailyTargetTick: Int = 0,
    val plazaTargetId: String? = null,
    val plazaTargetTick: Int = 0,
    val financeTargetId: String? = null,
    val financeTargetTick: Int = 0,
    val consumeQuestionQuote: () -> Unit = {},
    val consumePostQuote: () -> Unit = {},
    val consumeTransactionQuote: () -> Unit = {},
    val consumeDailyTarget: () -> Unit = {},
    val consumePlazaTarget: () -> Unit = {},
    val consumeFinanceTarget: () -> Unit = {},
    val openQuestionQuote: (QuotedQuestion) -> Unit = {},
    val openPostQuote: (QuotedPost) -> Unit = {},
    val openTransactionQuote: (QuotedTransaction) -> Unit = {},
    val openDailyQuestion: (String) -> Unit = {},
    val openPlazaPost: (String) -> Unit = {},
    val openFinanceTransaction: (String) -> Unit = {},
)

/** 使用 Nav3 的预测返回。切换到设置时保留原条目及其 ViewModel。 */
@Composable
internal fun Dashboard(
    onInChatChanged: (Boolean) -> Unit = {},
    notificationTarget: String? = null,
    onNotificationHandled: () -> Unit = {},
    lifeSession: String? = null,
    dateTarget: String? = null,
    onDateHandled: () -> Unit = {},
    content: @Composable (Tab, () -> Unit, Boolean, () -> Unit, CrossTabLinks) -> Unit,
) {
    val width = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() }
    val tablet = width >= 720.dp
    var current by rememberSaveable { mutableStateOf(Tab.Home) }
    var previousTab by rememberSaveable { mutableStateOf(Tab.Home) }
    var settings by rememberSaveable { mutableStateOf(false) }
    var dial by rememberSaveable { mutableStateOf(false) }
    // 只在当前会话内交给聊天编辑器，不写入 SavedState，也不自动发送。
    var lifeTarget by remember(lifeSession) { mutableStateOf<ChatLifeTarget?>(null) }
    var pendingLifeText by remember(lifeSession) { mutableStateOf<String?>(null) }
    var pendingQuestionQuote by remember { mutableStateOf<QuotedQuestion?>(null) }
    var pendingPostQuote by remember { mutableStateOf<QuotedPost?>(null) }
    var pendingTransactionQuote by remember { mutableStateOf<QuotedTransaction?>(null) }
    // 只做页面间的一次性交接。卡片和预览凭据绝不写入 SavedState。
    var pendingCycle by remember { mutableStateOf<PendingCycleCard?>(null) }
    var dailyTargetId by remember { mutableStateOf<String?>(null) }
    var dailyTargetTick by remember { mutableIntStateOf(0) }
    var plazaTargetId by remember { mutableStateOf<String?>(null) }
    var plazaTargetTick by remember { mutableIntStateOf(0) }
    var financeTargetId by remember { mutableStateOf<String?>(null) }
    var financeTargetTick by remember { mutableIntStateOf(0) }
    // 切到后台后即使最后一页是聊天，也要恢复系统提醒。
    if (current == Tab.Chat && !settings) {
        LifecycleResumeEffect(Unit) {
            onInChatChanged(true)
            onPauseOrDispose { onInChatChanged(false) }
        }
    }
    val stack = destinations(current, settings)
    val activeTab = if (current == Tab.Anniversary) Tab.Life else current
    val floating = !tablet && !settings && current != Tab.Chat && !WindowInsets.isImeVisible
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val toolbar = LocalTextToolbar.current
    val autofill = LocalAutofillManager.current

    // 在聊天输入框移出组合前结束系统编辑会话，保留 ViewModel 中的草稿。
    fun select(tab: Tab) {
        if (tab != Tab.Life) lifeTarget = null
        if (tab != Tab.Chat) pendingCycle = null
        if (stack.last() == Tab.Chat && tab != Tab.Chat) {
            focus.clearFocus(force = true)
            toolbar.hide()
            autofill?.cancel()
            keyboard?.hide()
        }
        if (tab == Tab.Chat && current != Tab.Chat) {
            previousTab = current
        }
        settings = tab == Tab.Settings
        if (!settings) current = tab
    }
    val owner = LocalMember.current.key
    LaunchedEffect(notificationTarget) {
        if (notificationTarget != null) {
            if (notificationTarget == owner) select(Tab.Chat)
            onNotificationHandled()
        }
    }
    // 外部入口只能选中已配对的同一账号。失效请求也要消费，切号后不能重放。
    LaunchedEffect(dateTarget) {
        if (dateTarget != null) {
            if (dateTarget == owner && dateTarget.isNotBlank()) select(Tab.Anniversary)
            onDateHandled()
        }
    }
    fun back() {
        if (settings) select(current)
        else if (current == Tab.Anniversary) select(Tab.Life)
        else if (current == Tab.Chat) select(previousTab)
        else select(Tab.Home)
    }
    fun openQuestionQuote(question: QuotedQuestion) {
        pendingQuestionQuote = question
        pendingPostQuote = null
        pendingTransactionQuote = null
        select(Tab.Chat)
    }
    fun openPostQuote(post: QuotedPost) {
        pendingQuestionQuote = null
        pendingPostQuote = post
        pendingTransactionQuote = null
        select(Tab.Chat)
    }
    fun openTransactionQuote(transaction: QuotedTransaction) {
        pendingQuestionQuote = null
        pendingPostQuote = null
        pendingTransactionQuote = transaction
        select(Tab.Chat)
    }
    fun openDailyQuestion(id: String) {
        dailyTargetId = id
        dailyTargetTick += 1
        select(Tab.Home)
    }
    fun openPlazaPost(id: String) {
        plazaTargetId = id
        plazaTargetTick += 1
        select(Tab.Plaza)
    }
    fun openFinanceTransaction(id: String) {
        financeTargetId = id
        financeTargetTick += 1
        select(Tab.Finance)
    }
    val links = CrossTabLinks(
        openChat = { select(Tab.Chat) },
        openAnniversary = { select(Tab.Anniversary) },
        openFinance = { select(Tab.Finance) },
        pendingCycle = pendingCycle,
        consumeCycle = { pendingCycle = null },
        openCycle = { card ->
            pendingCycle = card
            select(Tab.Chat)
        },
        pendingLifeText = pendingLifeText,
        consumeLifeText = { pendingLifeText = null },
        pendingQuestionQuote = pendingQuestionQuote,
        pendingPostQuote = pendingPostQuote,
        pendingTransactionQuote = pendingTransactionQuote,
        dailyTargetId = dailyTargetId,
        dailyTargetTick = dailyTargetTick,
        plazaTargetId = plazaTargetId,
        plazaTargetTick = plazaTargetTick,
        financeTargetId = financeTargetId,
        financeTargetTick = financeTargetTick,
        consumeQuestionQuote = { pendingQuestionQuote = null },
        consumePostQuote = { pendingPostQuote = null },
        consumeTransactionQuote = { pendingTransactionQuote = null },
        consumeDailyTarget = { dailyTargetId = null },
        consumePlazaTarget = { plazaTargetId = null },
        consumeFinanceTarget = { financeTargetId = null },
        openQuestionQuote = ::openQuestionQuote,
        openPostQuote = ::openPostQuote,
        openTransactionQuote = ::openTransactionQuote,
        openDailyQuestion = ::openDailyQuestion,
        openPlazaPost = ::openPlazaPost,
        openFinanceTransaction = ::openFinanceTransaction,
        lifeTarget = lifeTarget,
        openLifeTarget = { target ->
            if (!lifeSession.isNullOrBlank() && target.owner == owner) {
                lifeTarget = target
                select(Tab.Life)
            }
        },
        closeLifeTarget = { lifeTarget = null },
    )

    LifeHost(lifeSession, onChatDraft = { text ->
        pendingLifeText = text
        select(Tab.Chat)
    }) {
    CompositionLocalProvider(LocalTablet provides tablet, LocalOpenSettings provides { select(Tab.Settings) }) {
        Row(Modifier.fillMaxSize()) {
            if (tablet) TabletRail(if (settings) Tab.Settings else activeTab, ::select) { select(Tab.Chat); dial = true }
            Box(Modifier.weight(1f).fillMaxHeight()) {
                NavDisplay(backStack = stack, onBack = { back() },
                    // 普通切页不交叉淡化，预测返回只移动上层，不改变其透明度。
                    transitionSpec = { EnterTransition.None togetherWith ExitTransition.None },
                    popTransitionSpec = { EnterTransition.None togetherWith ExitTransition.None },
                    predictivePopTransitionSpec = { edge ->
                        EnterTransition.None togetherWith slideOutHorizontally { widthPx ->
                            if (edge == BackEventCompat.EDGE_LEFT) widthPx else -widthPx
                        }
                    },
                    entryDecorators = listOf(rememberSaveableStateHolderNavEntryDecorator(),
                        rememberViewModelStoreNavEntryDecorator()),
                    entryProvider = { tab ->
                        NavEntry(tab) {
                            val inset = if (!tablet && tab != Tab.Settings && tab != Tab.Chat && !WindowInsets.isImeVisible) 75.dp else 0.dp
                            CompositionLocalProvider(LocalNavInset provides inset) {
                                MicaBackdrop(Modifier.fillMaxSize()) {
                                    Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
                                        ReferenceHost(
                                            lifeSession, tab == Tab.Chat, links.openChat, { select(Tab.Me) },
                                            links.openPlazaPost, links.openDailyQuestion, links.openFinanceTransaction,
                                        ) {
                                            content(tab, ::back, dial, { dial = false }, links)
                                        }
                                    }
                                }
                            }
                        }
                    })
                if (floating) GlassSurface(Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(14.dp)
                    .fillMaxWidth().height(61.dp).testTag("nav.capsule"), pill = true) {
                    Row(Modifier.fillMaxSize().padding(6.dp)) {
                        mainTabs.forEach { tab ->
                            Destination(tab, tab == activeTab, Modifier.weight(1f).fillMaxHeight()) { select(tab) }
                        }
                    }
                }
            }
        }
    }
    }
}

/** 窄横屏可滚动，避免裁掉底部快捷操作。 */
@Composable
private fun TabletRail(current: Tab, select: (Tab) -> Unit, call: () -> Unit) {
    GlassSurface(Modifier.safeDrawingPadding().padding(start = 10.dp, top = 10.dp, bottom = 10.dp)
        .width(80.dp).fillMaxHeight().testTag("nav.rail")) {
        Column(Modifier.fillMaxSize().padding(vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(vertical = 8.dp),
                Arrangement.spacedBy(6.dp)) {
                mainTabs.forEach { tab ->
                    Destination(tab, tab == current, Modifier.width(62.dp).height(56.dp)) { select(tab) }
                }
            }
            IconPill(Icons.Rounded.Call, "通话", "nav.Call", onClick = call)
        }
    }
}

/** 手机与平板复用标签和选中语义。 */
@Composable
private fun Destination(tab: Tab, active: Boolean, modifier: Modifier, click: () -> Unit) {
    val p = LocalFluentPalette.current
    val rail = LocalTablet.current
    val color = if (active) p.primary else p.textSecondary
    Column(modifier.testTag("nav." + tab.name).clip(RoundedCornerShape(if (rail) 14.dp else 999.dp))
        .background(if (active) p.primary.copy(if (rail) .16f else .18f) else Color.Transparent)
        .selectable(active, role = Role.Tab, onClick = click),
        Arrangement.spacedBy(2.dp, Alignment.CenterVertically), Alignment.CenterHorizontally) {
        Box {
            Icon(tab.iconFor(LocalFestival.current), null, Modifier.size(21.dp), tint = color)
            if (tab == Tab.Home && !active && LocalChatUnread.current > 0)
                Box(Modifier.align(Alignment.TopEnd).offset(x = 4.dp).size(8.dp)
                    .background(p.danger, CircleShape).testTag("nav.home.unread"))
        }
        Text(tab.label, color = color, fontSize = 11.sp, lineHeight = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

@Preview @Composable
private fun CapsulePreview() {
    FluentGlassTheme { Dashboard { _, _, _, _, _ -> FluentTopBar("此刻", "异地空间站") } }
}
