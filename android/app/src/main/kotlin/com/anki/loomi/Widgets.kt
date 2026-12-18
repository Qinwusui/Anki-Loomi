package com.anki.loomi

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
import com.anki.loomi.sync.Sync
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/** 锁屏外仅显示相恋纪念、见面计划与伴侣城市/天气/电量概况，不暴露聊天或精确坐标。 */
class IslandWidget(private val wide: Boolean) : GlanceAppWidget(), KoinComponent {
    private val sync: Sync by inject()
    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val sp = context.getSharedPreferences("loomi_widget", Context.MODE_PRIVATE)
        val member = sync.member.value
        val pair = member.pair
        // 进程冷启动时配对可能尚未恢复，旧组件点击也必须绑定原配对。
        val owner = if (member.paired) member.key else sp.getString("owner", "").orEmpty()
        val loveStart = pair.loveStartDate.ifBlank { sp.getString("love_start_date", "").orEmpty() }
        val nextMeet = pair.nextMeetingDate.ifBlank { sp.getString("next_meeting_date", "").orEmpty() }
        val meetNote = pair.nextMeetingNote.ifBlank { sp.getString("next_meeting_note", "").orEmpty() }
        val partnerName = pair.partnerNickname.ifBlank { sp.getString("partner_name", "伴侣").orEmpty() }
        val status = sync.widgetCity.value?.takeIf { member.writable && it.coupleId == pair.id }
        val partnerCity = status?.city.orEmpty()
        val partnerWeather = status?.weatherSummary.orEmpty()
        val partnerTemp = status?.tempC ?: 0.0
        val partnerBattery = sp.getInt("partner_battery", 0)

        val days = try { ChronoUnit.DAYS.between(LocalDate.parse(loveStart), LocalDate.now()) + 1 }
            catch (_: java.time.DateTimeException) { null }
        val meetDays = try {
            nextMeet.takeIf { it.isNotBlank() }?.let { ChronoUnit.DAYS.between(LocalDate.now(), LocalDate.parse(it)) }
        } catch (_: java.time.DateTimeException) { null }

        provideContent {
            Row(
                GlanceModifier.fillMaxSize().background(Color(0xFFFFF0F6)).cornerRadius(20.dp).padding(16.dp)
                    .clickable(actionStartActivity<MainActivity>()),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(GlanceModifier.defaultWeight(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "恋屿 · $partnerName",
                        style = TextStyle(color = ColorProvider(Color(0xFFD9468F)), fontSize = 13.sp, fontWeight = FontWeight.Bold),
                    )
                    Spacer(GlanceModifier.height(4.dp))
                    Text(
                        days?.let { "相恋 $it 天" } ?: "打开小岛",
                        modifier = if (days == null || owner.isBlank()) GlanceModifier else GlanceModifier.clickable(
                            actionStartActivity(dateIntent(Intent(context, MainActivity::class.java), owner))
                        ),
                        style = TextStyle(color = ColorProvider(Color(0xFF1B1E24)), fontSize = 22.sp, fontWeight = FontWeight.Bold),
                    )
                    Spacer(GlanceModifier.height(4.dp))
                    val sub = when {
                        meetDays != null && meetDays >= 0 -> "距下次见面 $meetDays 天" + if (meetNote.isNotBlank()) " · $meetNote" else ""
                        loveStart.isNotBlank() -> "始于 $loveStart"
                        else -> "记录我们的日常"
                    }
                    Text(sub, style = TextStyle(color = ColorProvider(Color(0xFF5A6475)), fontSize = 11.sp))
                }
                if (wide) {
                    Spacer(GlanceModifier.width(12.dp))
                    Column(
                        GlanceModifier.background(Color(0xFFFFFFFF)).cornerRadius(14.dp).padding(10.dp),
                        horizontalAlignment = Alignment.End,
                    ) {
                        Text(
                            partnerCity.ifBlank { "城市未共享" },
                            style = TextStyle(color = ColorProvider(Color(0xFF1B1E24)), fontSize = 12.sp, fontWeight = FontWeight.Bold),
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
                                style = TextStyle(color = ColorProvider(Color(0xFF107C10)), fontSize = 11.sp, fontWeight = FontWeight.Medium),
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
