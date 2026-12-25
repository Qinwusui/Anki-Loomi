package com.anki.loomi

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.anki.loomi.model.FestivalSchedule
import com.anki.loomi.model.FestivalStore
import com.anki.loomi.model.LoomiLogger
import com.anki.loomi.model.defaultFestivalConfig
import com.anki.loomi.model.withBuiltInDefaults
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.time.LocalDate

/** 后台定时与窗口边界巡检任务：刷新服务端节日规则、同步小组件并在安全时切换桌面图标。 */
class FestivalSyncWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params), KoinComponent {
    private val coordinator: FestivalCoordinator by inject()
    private val store: FestivalStore by inject()

    override suspend fun doWork(): Result {
        return try {
            coordinator.refreshFromServer(force = true)
            val cfg = runCatching { store.festivalConfig.first() }.getOrDefault(defaultFestivalConfig()).withBuiltInDefaults()
            val active = FestivalSchedule.resolve(cfg, LocalDate.now())
            FestivalRuntime.set(active)
            coordinator.refreshWidgets()
            coordinator.reconcileLauncherIconIfSafe()
            coordinator.scheduleWork(cfg)
            Result.success()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            LoomiLogger.warn(error)
            Result.success()
        }
    }
}
