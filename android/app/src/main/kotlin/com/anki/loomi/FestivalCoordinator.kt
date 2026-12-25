package com.anki.loomi

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.core.content.ContextCompat
import androidx.glance.appwidget.updateAll
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.anki.loomi.model.ActiveFestival
import com.anki.loomi.model.FestivalConfig
import com.anki.loomi.model.FestivalId
import com.anki.loomi.model.FestivalSchedule
import com.anki.loomi.model.FestivalStore
import com.anki.loomi.model.LoomiLogger
import com.anki.loomi.model.defaultFestivalConfig
import com.anki.loomi.model.withBuiltInDefaults
import com.anki.loomi.network.Api
import com.anki.loomi.sync.safely
import com.anki.loomi.webrtc.Calls
import com.anki.loomi.webrtc.Phase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** 供通知栏与桌面小组件读取当前生效的节日主题状态。 */
object FestivalRuntime {
    private val mutableActive = MutableStateFlow<ActiveFestival?>(null)
    val active: StateFlow<ActiveFestival?> = mutableActive.asStateFlow()

    internal fun set(value: ActiveFestival?): Unit {
        mutableActive.value = value
    }

    /** 根据当前节日返回通知栏小图标资源。 */
    fun notificationIcon(): Int = when (active.value?.id) {
        FestivalId.Christmas -> R.drawable.ic_island_christmas
        FestivalId.NewYear -> R.drawable.ic_island_new_year
        FestivalId.Valentines -> R.drawable.ic_island_valentines
        FestivalId.SpringFestival -> R.drawable.ic_island_spring_festival
        null -> R.drawable.ic_island
    }
}

/** 负责通过 activity-alias 安全切换桌面启动图标，始终先启用目标再禁用其余入口。 */
class LauncherIconController(private val context: Context) {
    private data class AliasSpec(val className: String, val defaultEnabled: Boolean)

    private val aliases: List<AliasSpec> = listOf(
        AliasSpec(DEFAULT_ALIAS, defaultEnabled = true),
        AliasSpec(CHRISTMAS_ALIAS, defaultEnabled = false),
        AliasSpec(NEW_YEAR_ALIAS, defaultEnabled = false),
        AliasSpec(VALENTINES_ALIAS, defaultEnabled = false),
        AliasSpec(SPRING_FESTIVAL_ALIAS, defaultEnabled = false),
    )

    /** 将桌面入口切换到与 [festival] 匹配的别名；状态已一致时不做任何写入。 */
    fun applyIcon(festival: ActiveFestival?): Boolean {
        val pm = context.packageManager
        val pkg = context.packageName
        val targetAlias = when (festival?.id) {
            FestivalId.Christmas -> CHRISTMAS_ALIAS
            FestivalId.NewYear -> NEW_YEAR_ALIAS
            FestivalId.Valentines -> VALENTINES_ALIAS
            FestivalId.SpringFestival -> SPRING_FESTIVAL_ALIAS
            null -> DEFAULT_ALIAS
        }
        val alreadyAligned = aliases.all { spec ->
            val enabled = isAliasEnabled(pm, ComponentName(pkg, spec.className), spec.defaultEnabled)
            if (spec.className == targetAlias) enabled else !enabled
        }
        if (alreadyAligned) return false

        // 先启用目标入口，再禁用所有其他入口，确保交接期绝不出现零图标或双图标。
        pm.setComponentEnabledSetting(
            ComponentName(pkg, targetAlias),
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
            PackageManager.DONT_KILL_APP,
        )
        for (spec in aliases) {
            if (spec.className == targetAlias) continue
            pm.setComponentEnabledSetting(
                ComponentName(pkg, spec.className),
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP,
            )
        }
        return true
    }

    private fun isAliasEnabled(pm: PackageManager, comp: ComponentName, defaultEnabled: Boolean): Boolean =
        when (pm.getComponentEnabledSetting(comp)) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED -> false
            else -> defaultEnabled
        }

    companion object {
        const val DEFAULT_ALIAS: String = "com.anki.loomi.LauncherDefault"
        const val CHRISTMAS_ALIAS: String = "com.anki.loomi.LauncherChristmas"
        const val NEW_YEAR_ALIAS: String = "com.anki.loomi.LauncherNewYear"
        const val VALENTINES_ALIAS: String = "com.anki.loomi.LauncherValentines"
        const val SPRING_FESTIVAL_ALIAS: String = "com.anki.loomi.LauncherSpringFestival"
    }
}

/**
 * 协调服务端节日规则拉取、离线本地窗口计算、前后台安全换标、桌面小组件刷新与 WorkManager 定时巡检。
 */
class FestivalCoordinator(
    private val app: Application,
    private val store: FestivalStore,
    private val api: Api,
    private val calls: Calls,
    private val icons: LauncherIconController,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val clock: () -> LocalDate = { LocalDate.now() },
    private val epochMillis: () -> Long = { System.currentTimeMillis() },
) {
    private val today = MutableStateFlow(clock())
    private val mutableActive = MutableStateFlow(FestivalSchedule.resolve(defaultFestivalConfig(), today.value))
    val active: StateFlow<ActiveFestival?> = mutableActive.asStateFlow()

    private val foregroundCount = AtomicInteger(0)
    @Volatile private var lastRefreshMillis: Long = 0L
    @Volatile private var started: Boolean = false
    private var receiverRegistered: Boolean = false

    /** 仅在无前台界面、无活跃通话且无屏幕共享服务时才允许切换桌面图标。 */
    fun canSwitchLauncherIcon(): Boolean =
        foregroundCount.get() <= 0 && calls.state.value.phase == Phase.Idle && !MediaShareService.isRunning

    /** 测试与宿主可见性辅助：仅用于校验后台切换门禁。 */
    internal fun setForegroundForTest(inForeground: Boolean): Unit {
        foregroundCount.set(if (inForeground) 1 else 0)
    }

    /** 在进程启动时注册监听并开始维护节日状态与后台巡检计划。 */
    fun start(): Unit {
        if (started) return
        started = true
        registerLifecycleCallbacks()
        registerTimeReceiver()
        FestivalRuntime.set(mutableActive.value)

        scope.launch {
            var lastId: FestivalId? = mutableActive.value?.id
            combine(store.festivalConfig, today) { cfg, day ->
                val effective = cfg.withBuiltInDefaults()
                effective to FestivalSchedule.resolve(effective, day)
            }.distinctUntilChanged().collect { (cfg, resolved) ->
                mutableActive.value = resolved
                FestivalRuntime.set(resolved)
                scheduleWork(cfg)
                if (resolved?.id != lastId) {
                    lastId = resolved?.id
                    refreshWidgets()
                }
                reconcileLauncherIconIfSafe()
            }
        }
        scope.launch {
            calls.state.collect { call ->
                if (call.phase == Phase.Idle && canSwitchLauncherIcon()) {
                    reconcileLauncherIconIfSafe()
                }
            }
        }
        scope.launch {
            while (isActive) {
                val nowInstant = Instant.ofEpochMilli(epochMillis())
                val zone = ZoneId.systemDefault()
                val nextMidnight = clock().plusDays(1).atStartOfDay(zone).toInstant()
                val waitMs = Duration.between(nowInstant, nextMidnight).toMillis().coerceIn(60_000L, 86_400_000L)
                delay(waitMs + 1000L)
                today.value = clock()
            }
        }
        scope.launch(io) {
            refreshFromServer(force = true)
        }
    }

    /** 从服务端免登录拉取最新节日规则并缓存；失败时保留现有缓存或离线回退规则。 */
    suspend fun refreshFromServer(force: Boolean = false): Unit {
        val nowMs = epochMillis()
        if (!force && lastRefreshMillis > 0L && nowMs - lastRefreshMillis < REFRESH_INTERVAL_MS) return
        lastRefreshMillis = nowMs
        try {
            val remote = api.festivalTheme()
            if (remote.festivals.isNotEmpty()) {
                val merged = remote.withBuiltInDefaults()
                store.saveFestivalConfig(merged)
                scheduleWork(merged)
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            LoomiLogger.warn(error)
        }
        today.value = clock()
        val cfg = runCatching { store.festivalConfig.first() }.getOrDefault(defaultFestivalConfig()).withBuiltInDefaults()
        val resolved = FestivalSchedule.resolve(cfg, today.value)
        mutableActive.value = resolved
        FestivalRuntime.set(resolved)
        reconcileLauncherIconIfSafe()
    }

    /** 若满足安全切换条件，则按当前节日静默切换桌面启动图标。 */
    fun reconcileLauncherIconIfSafe(): Boolean {
        if (!canSwitchLauncherIcon()) return false
        return try {
            icons.applyIcon(mutableActive.value)
        } catch (error: RuntimeException) {
            LoomiLogger.warn(error)
            false
        }
    }

    /** 刷新三类桌面小组件以同步当前节日主题配色。 */
    internal suspend fun refreshWidgets(): Unit {
        safely {
            IslandWidget(false).updateAll(app)
            IslandWidget(true).updateAll(app)
            DeskWidget().updateAll(app)
        }
    }

    /** 注册每日定期巡检与下一个节日边界日的精确一次性唤醒。 */
    internal fun scheduleWork(config: FestivalConfig): Unit {
        runCatching {
            val manager = WorkManager.getInstance(app)
            val daily = PeriodicWorkRequestBuilder<FestivalSyncWorker>(12, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.NOT_REQUIRED).build())
                .build()
            manager.enqueueUniquePeriodicWork(DAILY_WORK, ExistingPeriodicWorkPolicy.KEEP, daily)

            val nextDate = FestivalSchedule.nextTransitionDate(config, clock()) ?: return@runCatching
            val zone = ZoneId.systemDefault()
            val target = nextDate.atTime(0, 1).atZone(zone).toInstant()
            val delayMs = Duration.between(Instant.ofEpochMilli(epochMillis()), target).toMillis().coerceAtLeast(60_000L)
            val boundary = OneTimeWorkRequestBuilder<FestivalSyncWorker>()
                .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                .build()
            manager.enqueueUniqueWork(BOUNDARY_WORK, ExistingWorkPolicy.REPLACE, boundary)
        }
    }

    private fun registerLifecycleCallbacks(): Unit {
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity): Unit {
                foregroundCount.incrementAndGet()
            }

            override fun onActivityStopped(activity: Activity): Unit {
                val remaining = foregroundCount.decrementAndGet().coerceAtLeast(0)
                if (remaining == 0 && !activity.isChangingConfigurations) {
                    reconcileLauncherIconIfSafe()
                }
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?): Unit = Unit
            override fun onActivityResumed(activity: Activity): Unit = Unit
            override fun onActivityPaused(activity: Activity): Unit = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle): Unit = Unit
            override fun onActivityDestroyed(activity: Activity): Unit = Unit
        })
    }

    private fun registerTimeReceiver(): Unit {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_DATE_CHANGED)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent): Unit {
                today.value = clock()
            }
        }
        runCatching {
            ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            receiverRegistered = true
        }
    }

    companion object {
        private const val REFRESH_INTERVAL_MS: Long = 15L * 60L * 1000L
        const val DAILY_WORK: String = "loomi.festival.daily"
        const val BOUNDARY_WORK: String = "loomi.festival.boundary"
    }
}
