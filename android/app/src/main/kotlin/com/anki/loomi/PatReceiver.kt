package com.anki.loomi

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import androidx.core.content.ContextCompat
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.network.LivePat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** 接收前后分别确认账号、活跃配对和原连接。任何网络中断、过期或拒绝均静默丢弃。 */
internal suspend fun acceptPat(api: Api, pat: LivePat, elapsed: () -> Long, membership: () -> Membership): Boolean {
    suspend fun current(): Boolean {
        val login = api.sessions.first()
        val who = membership()
        return pat.current() && login?.sessionId == pat.session && login.user.id == who.uid &&
            who.writable && who.pair.id == pat.couple && who.pair.partnerId == pat.sender
    }
    return withTimeoutOrNull(3000) {
        if (!current()) return@withTimeoutOrNull false
        val started = elapsed()
        val reply = api.moment(pat.session, MomentRequest(pat.couple, MomentOp.Claim, ticket = pat.ticket))
        // 服务端时间精确到秒，保守扣除不足一秒的部分和整个往返耗时。
        val left = reply.patExpires - reply.now
        reply.pat == PatResult.Accepted && left in 2L..5L && current() && elapsed() - started < (left - 1) * 1000
    } == true
}

/** 静音、勿扰和无法确认的系统状态均不打扰。 */
internal fun patAudible(ringer: Int, filter: Int): Boolean =
    (ringer == AudioManager.RINGER_MODE_NORMAL || ringer == AudioManager.RINGER_MODE_VIBRATE) &&
        filter == NotificationManager.INTERRUPTION_FILTER_ALL

/** 进程同步宿主只监听实时许可，不申请通知权限、不发系统通知、不读聊天历史。 */
@Suppress("DEPRECATION")
internal suspend fun receivePats(context: Context, api: Api, membership: () -> Membership): Unit {
    val audio = context.getSystemService(AudioManager::class.java)
    val notifications = context.getSystemService(NotificationManager::class.java)
    val vibrator = context.getSystemService(Vibrator::class.java)
    val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION).build()
    api.pats.collect { pat ->
        try {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.VIBRATE) != PackageManager.PERMISSION_GRANTED ||
                !vibrator.hasVibrator() || !patAudible(audio.ringerMode, notifications.currentInterruptionFilter)) return@collect
            if (acceptPat(api, pat, SystemClock::elapsedRealtime, membership) && patAudible(audio.ringerMode, notifications.currentInterruptionFilter)) {
                vibrator.vibrate(VibrationEffect.createOneShot(45L, 65), attributes)
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { /* 实时提示无重试，票据与原文均不写日志。 */ }
    }
}
