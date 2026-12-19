package com.anki.loomi.model

import androidx.compose.runtime.Immutable
import java.security.MessageDigest
import java.time.ZoneId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** 协议动作与聊天完全分离，只有想你沿用原聊天回执。 */
@Serializable
enum class DeskOp {
    @SerialName("send") Send,
    @SerialName("list") List,
    @SerialName("rotate") Rotate,
    @SerialName("remove") Remove,
    @SerialName("withdraw") Withdraw,
    @SerialName("nudge") Nudge,
}

/** 请求携带预期配对，发送重试沿用同一个 id。 */
@Serializable
data class DeskRequest(val couple: String, val action: DeskOp, val id: String = "", val before: Long = 0,
    val text: String = "", val ink: List<List<Int>> = emptyList()) {
    override fun toString(): String = "DeskRequest($action)"
}

/** 密文便签的授权投影只在内存使用。 */
@Immutable @Serializable
data class DeskNote(val id: String, val seq: Long, val sender: String, val active: Boolean, val created: Long,
    val text: String = "", val ink: List<List<Int>> = emptyList()) {
    override fun toString(): String = "DeskNote(***)"
}

/** 历史按序号倒序，桌面轮换最多返回一条。 */
@Serializable
data class DeskPage(val couple: String, val rows: List<DeskNote>, val more: Boolean)

/** 归一化为千分位整数，两端统一检查范围。 */
fun deskPoint(x: Float, y: Float): Int =
    (x.coerceIn(0f, 1f) * 1000).toInt() * 1001 + (y.coerceIn(0f, 1f) * 1000).toInt()

/** 手动保存时才进入加密分区；从不自动投递。 */
@Immutable @Serializable
data class DeskDraft(val id: String = "", val text: String = "", val ink: List<List<Int>> = emptyList()) {
    val valid: Boolean get() = if (ink.isEmpty()) text.isNotBlank() && text.codePointCount(0, text.length) <= 240
        else text.isEmpty() && ink.size <= 64 && ink.sumOf { it.size } <= 2048 &&
            ink.all { line -> line.isNotEmpty() && line.all { it in 0..1002000 } }
    override fun toString(): String = "DeskDraft(***)"
}

/** Android 启动参数只含当前会话与配对的不可逆标识，点击本身永不发送。 */
fun deskTarget(member: Membership, session: String): String {
    if (!member.writable || member.pair.id.isBlank() || session.isBlank()) return ""
    val bytes = MessageDigest.getInstance("SHA-256").digest((member.key + "/" + session).toByteArray())
    return bytes.joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
}

/** 安静时段按设备时区生效，与聊天通知设置互相独立。 */
@Immutable @Serializable
data class DeskSettings(val hours: MarkerSettings = MarkerSettings(), val reveal: Boolean = false,
    val example: Boolean = true) {
    /** 冷启动、换号、撤权、断线或无效数据均不展示正文。 */
    fun preview(target: String, member: Membership, session: String, online: Boolean, time: Long,
        zone: ZoneId, row: DeskNote?): DeskNote? = row?.takeIf {
        reveal && online && it.active && target.isNotEmpty() && target == deskTarget(member, session) &&
            hours.permits(time, time, zone)
    }
}

/** 每半小时换一张；同一时段的重新校验不会意外跳过一页。 */
@Serializable
data class DeskRotation(val slot: Long = -1, val before: Long = 0, val current: Long = 0) {
    fun cursor(next: Long): Long = if (slot == next) before else current
}

/** 不落盘远端便签。桌面刷新与手动草稿共用配对锁原子更新。 */
@Serializable
data class DeskLocal(val settings: DeskSettings = DeskSettings(), val draft: DeskDraft = DeskDraft(),
    val rotation: DeskRotation = DeskRotation(),
    /** 只有用户再次确认后才复用待确认的想你编号，不排入自动发送队列。 */
    val pendingNudge: String = "")
