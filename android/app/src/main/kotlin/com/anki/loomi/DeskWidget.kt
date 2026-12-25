package com.anki.loomi

import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.createBitmap
import androidx.glance.*
import androidx.glance.action.clickable
import androidx.glance.appwidget.*
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.layout.*
import androidx.glance.text.*
import androidx.glance.unit.ColorProvider
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.Sync
import com.anki.loomi.sync.safely
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.isActive
import kotlinx.coroutines.ensureActive
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

internal const val DESK_TARGET = "com.anki.loomi.desk"

/** 桌面只预选编辑器。外部 Intent 无法代替用户确认，也不传递文字、笔迹或令牌。 */
internal enum class DeskMode(val title: String) { Text("文字"), Ink("手绘"), Nudge("想你") }

internal fun deskIntent(context: Context, target: String, mode: DeskMode): Intent =
    Intent(context, MainActivity::class.java).setAction("$DESK_TARGET.${mode.name}")
        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        .putExtra(DESK_TARGET, target)

internal data class DeskLaunch(val target: String, val mode: DeskMode)

/** 只识别已知入口，打开前还需用实时身份比对 target。 */
internal fun Intent.deskLaunch(): DeskLaunch? {
    val owner = getStringExtra(DESK_TARGET)?.takeIf { it.isNotBlank() } ?: return null
    val mode = DeskMode.entries.firstOrNull { action == "$DESK_TARGET.${it.name}" } ?: return null
    return DeskLaunch(owner, mode)
}

/** 系统桌面缓存的内容始终是经过可见性过滤的投影。 */
internal data class DeskFrame(val target: String = "", val label: String = "打开恋屿", val note: DeskNote? = null)

private data class DeskTrigger(val member: Membership, val session: String, val online: Boolean,
    val version: Long, val slot: Long)

/** Android 桌面适配器。Glance 活跃会话通过状态流获取最新内容，休眠会话由 updateAll 唤醒。 */
internal fun createDeskWidgets(context: Context, sync: Sync, api: Api): DeskWidgets {
    val name = ComponentName(context, DeskReceiver::class.java)
    return DeskWidgets(sync, api, {
        context.getSystemService(AppWidgetManager::class.java).getAppWidgetIds(name).isNotEmpty()
    }) { DeskWidget().updateAll(context) }
}

/** 生命周期由应用进程管理。账户、权限、静音边界、重连和撤回都会取消旧请求。 */
internal class DeskWidgets(
    private val sync: Sync,
    private val api: Api,
    private val installed: () -> Boolean,
    private val update: suspend (DeskFrame) -> Unit,
) {
    private val current = MutableStateFlow(DeskFrame())
    val frame: StateFlow<DeskFrame> = current.asStateFlow()

    /** 仅在宿主已安装组件时读取便签；系统刷新和用户操作均可使投影失效。 */
    suspend fun run(): Unit {
        val clock = flow {
            while (currentCoroutineContext().isActive) {
                val time = now()
                // 按当地半小时边界触发，兼容偏移包含 15 分钟的设备时区。
                val offset = ZoneId.systemDefault().rules.getOffset(Instant.ofEpochSecond(time)).totalSeconds
                emit((time + offset) / 1800)
                delay((60 - time % 60) * 1000)
            }
        }
        combine(sync.member, api.sessions, api.cardOnline, sync.deskChanges, clock) { member, login, online, version, slot ->
            val sid = login?.takeIf { it.user.id == member.uid && member.writable }?.sessionId.orEmpty()
            DeskTrigger(member, sid, online, version, slot)
        }.distinctUntilChangedBy { listOf(it.member.key, it.session, it.online, it.version, it.slot, ZoneId.systemDefault()) }
            .combine(DeviceLock.state.map { it.widgets }.distinctUntilChanged()) { trigger, show -> trigger to show }
            .collectLatest { (trigger, show) ->
                current.value = DeskFrame()
                safely {
                    if (!installed()) return@safely
                    // 先覆盖桌面宿主的旧视图，再等待数据库和网络。
                    update(current.value)
                    if (show) refresh(trigger)
                }
            }
    }

    private suspend fun show(frame: DeskFrame): Unit {
        currentCoroutineContext().ensureActive()
        if (!DeviceLock.state.value.widgets) return
        current.value = frame
        update(frame)
    }

    private suspend fun refresh(trigger: DeskTrigger): Unit {
        val (member, sid, online, version, slot) = trigger
        val target = deskTarget(member, sid)
        if (target.isBlank() || !sync.deskAllowed(member, sid)) return
        val local = sync.deskLocal(member, sid)
        val prefs = local.settings
        val zone = ZoneId.systemDefault()
        val time = now()
        if (!prefs.hours.enabled) return show(DeskFrame(label = "桌面传情已关闭"))
        if (!prefs.hours.permits(time, time, zone)) return show(DeskFrame(label = "安静时段"))
        show(DeskFrame(target, if (online) "恋屿 · 传情" else "离线 · 打开草稿"))
        if (!online) return
        val before = local.rotation.cursor(slot)
        val result = sync.deskRequest(member, sid, DeskRequest(member.pair.id, DeskOp.Rotate, before = before))
        val row = result.rows.singleOrNull()?.takeIf { it.active } ?: return
        val latest = sync.deskLocal(member, sid) {
            if (it.settings == prefs && version == sync.deskChanges.value)
                it.copy(rotation = DeskRotation(slot, before, row.seq)) else it
        }
        if (!api.cardOnline.first() || version != sync.deskChanges.value || latest.settings != prefs ||
            !sync.deskAllowed(member, sid)) return
        val visible = prefs.preview(target, sync.member.value, sid, true, now(), ZoneId.systemDefault(), row)
        show(DeskFrame(target, if (visible == null) "有便签 · 正文已隐藏" else "恋屿 · 传情", visible))
    }
}

/** 手绘只在可见时渲染到内存，限制为 240×96，避免桌面 Binder 大包。 */
private fun drawing(ink: List<List<Int>>): Bitmap {
    val image = createBitmap(240, 96)
    val canvas = Canvas(image)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.DKGRAY
        strokeWidth = 3f
        strokeCap = Paint.Cap.ROUND
    }
    for (stroke in ink) {
        var last = stroke.first()
        canvas.drawPoint(2f + last / 1001 * .235f, 2f + last % 1001 * .091f, paint)
        for (point in stroke) {
            canvas.drawLine(2f + last / 1001 * .235f, 2f + last % 1001 * .091f,
                2f + point / 1001 * .235f, 2f + point % 1001 * .091f, paint)
            last = point
        }
    }
    return image
}

/** 独立组件保留原有两种纪念与城市入口。 */
class DeskWidget : GlanceAppWidget(), KoinComponent {
    private val widgets: DeskWidgets by inject()
    override suspend fun provideGlance(context: Context, id: GlanceId): Unit {
        provideContent {
            val lock by DeviceLock.state.collectAsState()
            val stored by widgets.frame.collectAsState()
            val activeFestival by FestivalRuntime.active.collectAsState()
            val frame = if (lock.widgets) stored else DeskFrame(label = "解锁恋屿")
            val row = frame.note
            val color = ColorProvider(
                when (activeFestival?.id) {
                    FestivalId.Christmas -> Color(0xFFC42838)
                    FestivalId.NewYear -> Color(0xFFC8284B)
                    FestivalId.Valentines -> Color(0xFFD6296C)
                    FestivalId.SpringFestival -> Color(0xFFC81D25)
                    null -> Color(0xFF812E5D)
                },
            )
            val surface = when (activeFestival?.id) {
                FestivalId.Christmas -> Color(0xFFFBF1EC)
                FestivalId.NewYear -> Color(0xFFFFF5E8)
                FestivalId.Valentines -> Color(0xFFFFF0F5)
                FestivalId.SpringFestival -> Color(0xFFFFF4E6)
                null -> Color(0xFFFFF0F6)
            }
            val open = deskIntent(context, frame.target, DeskMode.Text)
            Column(GlanceModifier.fillMaxSize().background(surface).cornerRadius(20.dp)
                .padding(10.dp).clickable(actionStartActivity(open)),
                verticalAlignment = Alignment.CenterVertically) {
                if (row != null && row.ink.isNotEmpty()) {
                    Image(ImageProvider(drawing(row.ink)), "手绘便签", GlanceModifier.fillMaxWidth().height(44.dp))
                } else Text(row?.text ?: frame.label, style = TextStyle(color, 15.sp), maxLines = 2)
                if (frame.target.isNotBlank()) Row(GlanceModifier.fillMaxWidth()) {
                    DeskMode.entries.forEach { mode ->
                        Text(mode.title, modifier = GlanceModifier.defaultWeight()
                            .clickable(actionStartActivity(deskIntent(context, frame.target, mode))).padding(vertical = 14.dp),
                            style = TextStyle(color, 14.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center))
                    }
                }
            }
        }
    }
}

/** 宿主更新和首次固定均重新校验当前配对。 */
class DeskReceiver : GlanceAppWidgetReceiver(), KoinComponent {
    override val glanceAppWidget: GlanceAppWidget = DeskWidget()
    private val sync: Sync by inject()
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray): Unit {
        sync.deskChanged()
        super.onUpdate(context, appWidgetManager, appWidgetIds)
    }
}
