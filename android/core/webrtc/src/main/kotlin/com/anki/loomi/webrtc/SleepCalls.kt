package com.anki.loomi.webrtc

import com.anki.loomi.model.Membership
import com.anki.loomi.model.Signal
import com.anki.loomi.model.codec
import com.anki.loomi.network.VoiceLine
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement

/** 前台通知与麦克风授权同时有效才能打开媒体。 */
enum class VoiceStatus { Starting, Ready, Failed }

/** 由应用进程托管，不能持有 Activity。 */
interface SleepForeground {
    /** [end] 由通知挂断或服务销毁调用。 */
    fun start(id: String, end: (String) -> Unit): Boolean
    fun status(id: String): VoiceStatus
    fun stop(id: String): Unit
}

/** 只允许收发音频，不接受系统投屏、摄像头或文件录音。 */
internal interface SleepMedia {
    var call: Call
    fun open(offer: String?): Unit
    fun answer(sdp: String): Unit
    fun ice(signal: Signal): Unit
    fun release(error: String): Unit
}

@Serializable private enum class Step { Invite, Accept, Selected, Ready, Offer, Answer, Ice, Pulse, Leave }

/** 旧版 Signal 看不到 call_id 和 kind。设备回执为本次随机数，绝不外发登录凭据。 */
@Serializable private class Packet(
    val sleep: Step,
    val pair: String,
    val invitation: String,
    val receiver: String = "",
    val sdp: String = "",
    val candidate: String = "",
    val mid: String = "",
    val index: Int = 0,
)

private enum class Stage { Waiting, Ringing, Accepted, Selected, Starting, Ready, Negotiating, Answered }

/** 每端独立的本地编号也绑定权限回调与通知，即使对方重放邀请码也不能复用。 */
private class Round(val invitation: String, val host: Boolean, val began: Long) {
    val id: String = UUID.randomUUID().toString()
    var receiver = ""
    var stage = if (host) Stage.Waiting else Stage.Ringing
    var started = 0L
    var heard = began
    var sent = began
    var timer: Job? = null
    var renewal: Job? = null
}

private const val FAILED = "无法保持麦克风和常驻通知，请检查权限并在前台重试"
private const val LOST = "睡眠陪伴连接中断，已结束语音"

/** 主线程串行处理，连接宿主取消会同时撤销同意、计时、服务和原生音轨。 */
class SleepCalls internal constructor(private val media: SleepMedia, private val elapsed: () -> Long) {
    private lateinit var line: VoiceLine
    private lateinit var service: SleepForeground
    private var scope: CoroutineScope? = null
    private var round: Round? = null
    private val seen = linkedSetOf<String>()
    internal val active: Boolean get() = round != null

    /** 每条认证连接只安装一次，旧连接退出后再安装新连接。 */
    suspend fun listen(connection: VoiceLine, foreground: SleepForeground, focused: () -> Boolean): Unit = coroutineScope {
        line = connection
        service = foreground
        scope = this
        try {
            line.events.collect { data ->
                if (!line.current()) return@collect
                val packet = try { codec.decodeFromJsonElement<Packet>(data) }
                catch (_: IllegalArgumentException) { return@collect }
                if (packet.pair != line.member.pair.id || packet.invitation.length != 36) return@collect
                if (packet.sleep == Step.Invite) {
                    if (packet.receiver.isNotEmpty() || !seen.add(packet.invitation)) return@collect
                    if (seen.size > 128) seen.remove(seen.first())
                    if (media.call.phase == Phase.Idle && !focused()) begin(packet.invitation, false)
                } else {
                    val current = round ?: return@collect
                    if (current.invitation == packet.invitation && valid(current)) receive(current, packet)
                }
            }
        } finally {
            scope = null
            end(notify = false)
        }
    }

    /** 发起者已在本机确认本次邀请及后台使用麦克风。 */
    fun invite(member: Membership, login: String): Unit {
        if (media.call.phase != Phase.Idle) return
        if (scope == null || !line.belongs(member, login)) {
            media.call = Call(error = "请确认双方已配对并在线。旧服务端需升级后才能开启睡眠陪伴。")
            return
        }
        send(begin(UUID.randomUUID().toString(), true), Step.Invite)
    }

    /** 权限回调必须仍对应本人看到的这一次来电。 */
    fun accept(id: String, member: Membership, login: String): Unit {
        val current = round ?: return
        if (id != current.id || current.stage != Stage.Ringing || !line.belongs(member, login) || !valid(current)) return
        current.stage = Stage.Accepted
        current.receiver = id
        media.call = media.call.copy(phase = Phase.Connecting, notice = "等待对方确认连接")
        send(current, Step.Accept)
    }

    private fun begin(invitation: String, host: Boolean): Round {
        val current = Round(invitation, host, elapsed())
        round = current
        media.call = Call(if (host) Phase.Connecting else Phase.Ringing, SessionMode.Sleep, host,
            notice = if (host) "等待对方同意，请保持应用在前台" else "", sleepId = current.id)
        current.timer = scope?.launch {
            while (isActive && round === current) {
                delay(500)
                if (round !== current || !valid(current)) break
                if (current.stage == Stage.Starting && service.status(current.id) == VoiceStatus.Ready) {
                    media.call = media.call.copy(notice = "正在连接语音")
                    if (current.host) {
                        current.stage = Stage.Negotiating
                        media.open(null)
                    } else {
                        current.stage = Stage.Ready
                        send(current, Step.Ready)
                    }
                }
                if (media.call.phase == Phase.Connected && elapsed() - current.sent >= 5000) {
                    current.sent = elapsed()
                    send(current, Step.Pulse)
                }
            }
        }
        return current
    }

    /** 采用含休眠时间的单调时钟，超时后的迟到消息不能唤醒麦克风。 */
    private fun valid(current: Round): Boolean {
        if (round !== current) return false
        val now = elapsed()
        val call = media.call
        val error = when {
            !line.current() -> LOST
            call.phase != Phase.Connected && now - current.began >= 60000 -> "连接超时，请确认双方在线且已更新应用"
            call.endAt > 0 && now >= call.endAt -> ""
            call.phase == Phase.Connected && now - current.heard >= 20000 -> LOST
            current.stage == Stage.Starting && now - current.started >= 5000 -> FAILED
            current.stage >= Stage.Starting && service.status(current.id) == VoiceStatus.Failed -> FAILED
            else -> return true
        }
        end(error)
        return false
    }

    /** 异步获取 ICE 配置后，在实际创建音轨前重验。 */
    internal fun authorized(id: String): Boolean {
        val current = round ?: return false
        return current.id == id && current.stage >= Stage.Negotiating && valid(current) &&
            service.status(id) == VoiceStatus.Ready
    }

    /** 原生回调可能排在超时任务之前，必须在修改阶段前重验期限及双方协商。 */
    internal fun connected(id: String): Boolean {
        val current = round ?: return false
        if (current.id != id || current.stage != Stage.Answered || !authorized(id)) return false
        if (media.call.phase == Phase.Connecting) {
            current.heard = elapsed()
            media.call = media.call.copy(phase = Phase.Connected)
        }
        return true
    }

    private fun start(current: Round): Unit {
        current.stage = Stage.Starting
        current.started = elapsed()
        current.heard = elapsed()
        media.call = media.call.copy(notice = "正在准备常驻通知")
        if (!service.start(current.id) { error -> if (round === current) end(error) }) return end(FAILED)
        // 只有双方同意后才允许续期，换连接、撤回或退出后取消该连接的续期任务。
        current.renewal = scope?.launch {
            try {
                line.maintain()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (round === current) end(LOST)
            }
        }
    }

    private fun receive(current: Round, packet: Packet): Unit {
        val selected = current.receiver.isNotEmpty() && packet.receiver == current.receiver
        when (packet.sleep) {
            Step.Invite -> return
            Step.Accept -> if (current.stage == Stage.Waiting && packet.receiver.length == 36) {
                current.receiver = packet.receiver
                current.stage = Stage.Selected
                send(current, Step.Selected)
            }
            Step.Selected -> if (!current.host && current.stage <= Stage.Accepted) {
                // 同一账号在多台设备同时接听时，只有被选中的一台能启动服务。
                if (selected && current.stage == Stage.Accepted) start(current) else end(notify = false)
            }
            Step.Ready -> if (selected && current.stage == Stage.Selected) start(current)
            Step.Offer -> if (selected && current.stage == Stage.Ready && packet.sdp.isNotBlank()) {
                current.stage = Stage.Negotiating
                current.heard = elapsed()
                media.open(packet.sdp)
            }
            Step.Answer -> if (selected && current.host && current.stage == Stage.Negotiating && packet.sdp.isNotBlank()) {
                current.stage = Stage.Answered
                current.heard = elapsed()
                media.answer(packet.sdp)
            }
            Step.Ice -> if (selected && current.stage >= Stage.Negotiating && packet.candidate.isNotBlank()) {
                media.ice(Signal(current.id, "ice", candidate = packet.candidate, mid = packet.mid, index = packet.index))
            }
            Step.Pulse -> if (selected && current.stage >= Stage.Negotiating) current.heard = elapsed()
            Step.Leave -> if (selected || (!current.host && packet.receiver.isEmpty()) ||
                (current.host && current.stage == Stage.Waiting && packet.receiver.isEmpty())) {
                end(if (current.stage == Stage.Waiting) "对方已拒绝睡眠陪伴" else "", notify = current.host)
            }
        }
    }

    /** 原生协商结果仍然通过专用载荷传递，所有阶段都不生成普通 offer。 */
    internal fun signal(value: Signal): Unit {
        val current = round ?: return
        if (!authorized(value.callId)) return
        val step = when {
            value.kind == "ice" -> Step.Ice
            current.host -> Step.Offer
            else -> Step.Answer
        }
        if (step == Step.Answer) current.stage = Stage.Answered
        send(current, step, value)
    }

    private fun send(current: Round, step: Step, signal: Signal? = null): Unit {
        val packet = Packet(step, line.member.pair.id, current.invitation,
            if (step == Step.Leave && current.host) "" else current.receiver,
            signal?.sdp.orEmpty(), signal?.candidate.orEmpty(), signal?.mid.orEmpty(), signal?.index ?: 0)
        scope?.launch {
            if (step != Step.Leave && round !== current) return@launch
            try {
                if (!line.send(codec.encodeToJsonElement(packet)) && round === current) end(LOST, notify = false)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (round === current) end(LOST, notify = false)
            }
        }
    }

    /** 可在语音期间改期，0 分钟表示取消本机定时。 */
    fun timer(id: String, minutes: Int): Unit {
        val call = media.call
        if (round?.id == id && call.phase == Phase.Connected && minutes in 0..720) {
            media.call = call.copy(endAt = if (minutes == 0) 0 else elapsed() + minutes * 60000L)
        }
    }

    /** 先撤销本机授权，再尽力通知对端。重复挂断和迟到回调无效。 */
    internal fun end(error: String = "", notify: Boolean = true): Unit {
        val current = round ?: return
        round = null
        current.timer?.cancel()
        current.renewal?.cancel()
        try {
            media.release(error)
        } finally {
            if (current.stage >= Stage.Starting) service.stop(current.id)
            if (notify) send(current, Step.Leave)
        }
    }
}
