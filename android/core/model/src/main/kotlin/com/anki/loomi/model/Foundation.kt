package com.anki.loomi.model

import android.util.Log
import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.koin.core.module.Module
import java.util.UUID
import java.time.Instant

/** 由应用壳统一加载，禁止在业务代码中访问全局容器。 */
interface KoinModuleProvider { val bindings: Module }

/** 仅记录异常类别。消息、地址和凭据一律丢弃。 */
object LoomiLogger {
    fun mask(error: Throwable): String = error.javaClass.simpleName + " [已脱敏]"
    fun warn(error: Throwable): Unit { Log.w("Loomi", mask(error)) }
    val handler: CoroutineExceptionHandler = CoroutineExceptionHandler { _, e -> warn(e) }
}

/** ViewModel 持有唯一写端，事件只投递给一个可见消费者。 */
abstract class BaseMviViewModel<S, I, E>(initial: S) : ViewModel() {
    private val data = MutableStateFlow(initial)
    private val channel = Channel<E>(Channel.BUFFERED)
    val state: StateFlow<S> = data.asStateFlow()
    val effects: Flow<E> = channel.receiveAsFlow()
    protected fun reduce(change: S.() -> S): Unit = data.update { it.change() }
    protected fun emit(event: E): Unit { channel.trySend(event) }
    protected fun launch(block: suspend CoroutineScope.() -> Unit): Job =
        viewModelScope.launch(LoomiLogger.handler, block = block)
    abstract fun accept(intent: I)
}

/** 统一错误转换，避免把网络响应、异常原文回显给用户。 */
abstract class ScreenModel<S, I>(initial: S) : BaseMviViewModel<S, I, String>(initial) {
    protected fun perform(block: suspend CoroutineScope.() -> Unit): Job = launch {
        try { block() }
        catch (e: CancellationException) { throw e }
        catch (e: RequestFailure) { emit(e.reason) }
        catch (_: IllegalArgumentException) { emit("请检查输入格式与范围") }
        catch (e: Exception) { LoomiLogger.warn(e); emit("暂时无法完成，请稍后重试") }
    }
}

class RequestFailure(val status: Int, val reason: String) : Exception(reason)
val codec: Json = Json { ignoreUnknownKeys = true }
fun now(): Long = Instant.now().epochSecond

/** 保留 RFC 9562 时间、版本及随机变体，重试沿用首次生成的 UUID。 */
fun messageKey(millis: Long = System.currentTimeMillis()): String {
    val random = UUID.randomUUID()
    return UUID((millis shl 16) or 0x7000L or (random.mostSignificantBits and 4095L),
        random.leastSignificantBits).toString()
}

@Serializable enum class Mode(val label: String) { Light("浅色"), Dark("深色"), System("跟随系统") }
@Serializable enum class Preset(val label: String) {
    Sakura("樱花柔雾粉"), Sky("微软晴空蓝"), Mint("极光薄荷青"), Amber("琥珀暖茶金")
}

/** 核准单主题毛玻璃配置（跟随系统浅/深色）。 */
@Serializable @Immutable
data class ThemeConfig(
    val preset: Preset = Preset.Sakura, val mode: Mode = Mode.System,
    val primary: Long? = null, val accent: Long? = null,
    val blur: Float = 26f, val tint: Float = .54f, val card: Float = 15f,
    val bubble: Float = 15f, val font: Float = 1f,
)

/** 默认为最小共享范围。围栏中心只保存在本机。 */
@Serializable @Immutable
data class Privacy(
    val weather: Boolean = false, val battery: Boolean = false,
    val dnd: Boolean = false, val fence: Boolean = false, val city: String = "",
    val latitude: Double? = null, val longitude: Double? = null, val radius: Int = 200,
    val night: Long = 0, val keepAlive: Boolean = false,
    val sharing: SharingMode = SharingMode.Off,
    val sharingKey: String = "",
    val sharingRevision: Long = 0,
    val pendingRevoke: Boolean = false,
) {
    /** 旧版本 location 布尔值不授予精确位置权限。 */
    val location: Boolean get() = sharing != SharingMode.Off
}

/** 老会话缺少性别，必须先完成在线补选才能进入业务。 */
val User.hasGender: Boolean get() = gender == "male" || gender == "female"

/** 当前手机的个人提醒选项。0 表示不提醒。 */
@Serializable
data class ReminderChoice(val owner: String = "", val days: Int = 0, val lastDay: Long? = null)

interface Vault {
    val session: Flow<Session?>
    suspend fun save(session: Session?)
    suspend fun deviceId(): String
    suspend fun passphrase(): ByteArray
}

interface PreferencesStore {
    val theme: Flow<ThemeConfig>
    val privacy: Flow<Privacy>
    suspend fun changeTheme(value: ThemeConfig)
    suspend fun changePrivacy(value: Privacy)
}

/** 限制写操作和发件箱的账号、配对范围。 */
@Immutable
data class Membership(val uid: String = "", val pair: Couple = Couple()) {
    val writable: Boolean get() = uid.isNotEmpty() && pair.status == "active"
    val key: String get() = uid + "/" + pair.id
    val paired: Boolean get() = writable || pair.status == "cooling_off"
    val partnerName: String get() = pair.partnerNickname.ifBlank { "伴侣" }
    val partnerAvatar: String get() = pair.partnerAvatarUrl
}

fun Account.editableBy(uid: String): Boolean = uid.isNotBlank() && when (poolType) {
    "personal" -> ownerUserId == uid
    "shared" -> ownerUserId == null
    else -> false
}

/** 服务器递归查询已按树的先序排列，无需在客户端递归消耗调用栈。 */
val Reaction.indent: Int get() = depth.coerceIn(0, 3)
val Reaction.showReplyBadge: Boolean get() = depth > 3
