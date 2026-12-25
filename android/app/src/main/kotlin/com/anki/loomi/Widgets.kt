package com.anki.loomi

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import android.content.Context
import android.content.Intent
import androidx.glance.appwidget.action.actionStartActivity
import com.anki.loomi.sync.dateIntent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.*
import androidx.glance.action.actionStartActivity
import androidx.glance.action.clickable
import androidx.glance.appwidget.*
import androidx.glance.layout.*
import androidx.glance.text.*
import androidx.glance.unit.ColorProvider
import com.anki.loomi.model.FestivalId
import com.anki.loomi.sync.Sync
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/** 锁屏外仅显示相恋纪念、见面计划与伴侣城市/天气/电量概况，不暴露聊天或精确坐标。 */
class IslandWidget(private val wide: Boolean) : GlanceAppWidget(), KoinComponent {
    private val sync: Sync by inject()
    override suspend fun provideGlance(context: Context, id: GlanceId) {
        provideContent {
            // 冷启动与退出期间只展示占位。旧偏好不参与身份、日期、备注或电量恢复。
            val current by sync.member.collectAsState()
            val city by sync.widgetCity.collectAsState()
            val lock by DeviceLock.state.collectAsState()
            val activeFestival by FestivalRuntime.active.collectAsState()
            val surfaceBg = when (activeFestival?.id) {
                FestivalId.Christmas -> Color(0xFFFBF1EC)
                FestivalId.NewYear -> Color(0xFFFFF5E8)
                FestivalId.Valentines -> Color(0xFFFFF0F5)
                FestivalId.SpringFestival -> Color(0xFFFFF4E6)
                null -> Color(0xFFFFF0F6)
            }
            val accentColor = when (activeFestival?.id) {
                FestivalId.Christmas -> Color(0xFFC42838)
                FestivalId.NewYear -> Color(0xFFC8284B)
                FestivalId.Valentines -> Color(0xFFD6296C)
                FestivalId.SpringFestival -> Color(0xFFC81D25)
                null -> Color(0xFFD9468F)
            }
            val titleInk = when (activeFestival?.id) {
                FestivalId.Christmas -> Color(0xFF292E38)
                FestivalId.NewYear -> Color(0xFF282530)
                FestivalId.Valentines -> Color(0xFF2D2028)
                FestivalId.SpringFestival -> Color(0xFF2B2120)
                null -> Color(0xFF1B1E24)
            }
            val subInk = when (activeFestival?.id) {
                FestivalId.Christmas -> Color(0xFF1E6B4B)
                FestivalId.NewYear -> Color(0xFFB57C18)
                FestivalId.Valentines -> Color(0xFFC27488)
                FestivalId.SpringFestival -> Color(0xFFC98A16)
                null -> Color(0xFF5A6475)
            }
            val cardSurface = when (activeFestival?.id) {
                FestivalId.Christmas -> Color(0xFFFFFBF8)
                FestivalId.NewYear -> Color(0xFFFFFCF7)
                FestivalId.Valentines -> Color(0xFFFFFAFC)
                FestivalId.SpringFestival -> Color(0xFFFFFBF5)
                null -> Color(0xFFFFFFFF)
            }
            if (!lock.widgets) {
                Box(GlanceModifier.fillMaxSize().background(surfaceBg)
                    .clickable(actionStartActivity<MainActivity>()), contentAlignment = Alignment.Center) {
                    Text("解锁恋屿")
                }
                return@provideContent
            }
            val member = current.takeIf { it.writable }
            val pair = member?.pair
            val owner = member?.key.orEmpty()
            val loveStart = pair?.loveStartDate.orEmpty()
            val nextMeet = pair?.nextMeetingDate.orEmpty()
            val partnerName = member?.partnerName ?: "伴侣"
            val headerText = when (activeFestival?.id) {
                FestivalId.Christmas -> "恋屿 · 圣诞 · $partnerName"
                FestivalId.NewYear -> "恋屿 · 元旦 · $partnerName"
                FestivalId.Valentines -> "恋屿 · 情人节 · $partnerName"
                FestivalId.SpringFestival -> "恋屿 · 春节 · $partnerName"
                null -> "恋屿 · $partnerName"
            }
            val status = city?.takeIf { it.coupleId == pair?.id }
            val partnerCity = status?.city.orEmpty()
            val partnerWeather = status?.weatherSummary.orEmpty()
            val partnerTemp = status?.tempC ?: 0.0
            val partnerBattery = status?.batteryPct ?: 0

            val days = try { ChronoUnit.DAYS.between(LocalDate.parse(loveStart), LocalDate.now()) + 1 }
                catch (_: java.time.DateTimeException) { null }
            val meetDays = try {
                nextMeet.takeIf { it.isNotBlank() }?.let { ChronoUnit.DAYS.between(LocalDate.now(), LocalDate.parse(it)) }
            } catch (_: java.time.DateTimeException) { null }

            Row(
                GlanceModifier.fillMaxSize().background(surfaceBg).cornerRadius(20.dp).padding(16.dp)
                    .clickable(actionStartActivity<MainActivity>()),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(GlanceModifier.defaultWeight(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        headerText,
                        style = TextStyle(color = ColorProvider(accentColor), fontSize = 13.sp, fontWeight = FontWeight.Bold),
                    )
                    Spacer(GlanceModifier.height(4.dp))
                    Text(
                        days?.let { "相恋 $it 天" } ?: "打开小岛",
                        modifier = if (days == null || owner.isBlank()) GlanceModifier else GlanceModifier.clickable(
                            actionStartActivity(dateIntent(Intent(context, MainActivity::class.java), owner))
                        ),
                        style = TextStyle(color = ColorProvider(titleInk), fontSize = 22.sp, fontWeight = FontWeight.Bold),
                    )
                    Spacer(GlanceModifier.height(4.dp))
                    val sub = when {
                        meetDays != null && meetDays >= 0 -> "距下次见面 $meetDays 天"
                        loveStart.isNotBlank() -> "始于 $loveStart"
                        else -> "记录我们的日常"
                    }
                    Text(sub, style = TextStyle(color = ColorProvider(subInk), fontSize = 11.sp))
                }
                if (wide) {
                    Spacer(GlanceModifier.width(12.dp))
                    Column(
                        GlanceModifier.background(cardSurface).cornerRadius(14.dp).padding(10.dp),
                        horizontalAlignment = Alignment.End,
                    ) {
                        Text(
                            partnerCity.ifBlank { "城市未共享" },
                            style = TextStyle(color = ColorProvider(titleInk), fontSize = 12.sp, fontWeight = FontWeight.Bold),
                        )
                        if (partnerWeather.isNotBlank()) {
                            Text(
                                "$partnerWeather ${partnerTemp.toInt()}°C",
                                style = TextStyle(color = ColorProvider(Color(0xFF5A6475)), fontSize = 11.sp),
                            )
                        }
                        if (partnerBattery > 0) {
                            Text(
                                "电量 $partnerBattery%",
                                style = TextStyle(color = ColorProvider(Color(0xFF1E6B4B)), fontSize = 11.sp, fontWeight = FontWeight.Medium),
                            )
                        }
                    }
                }
            }
        }
    }
}

class SmallReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = IslandWidget(false)
}

class WideReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = IslandWidget(true)
}
