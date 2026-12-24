package com.anki.loomi.network

import android.os.Build
import com.anki.loomi.model.*
import io.ktor.client.*
import io.ktor.client.engine.okhttp.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.websocket.*
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.utils.io.jvm.javaio.*
import io.ktor.utils.io.readAvailable
import kotlinx.io.asSource
import kotlinx.io.buffered
import io.ktor.websocket.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import kotlinx.serialization.json.*
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil
import kotlin.time.Duration.Companion.seconds

/** 仅核实会沿用草稿编号发布的四种记录。 */
@Serializable
enum class DraftKind {
    @SerialName("calendar") Calendar,
    @SerialName("todos") Todos,
    @SerialName("chores") Chores,
    @SerialName("desk") Desk,
}

@Serializable
private data class DraftQuery(val couple: String, val kind: DraftKind, val ids: List<String>)

@Serializable
private data class DraftProof(val couple: String, val viewer: String, val kind: DraftKind, val unused: List<String>)

/** 不接受动态主机名或第三方凭据。 */
enum class DriveService {
    Offline, Osrm;

    companion object {
        val configured: DriveService get() = if (BuildConfig.TRAVEL_OSRM) Osrm else Offline
    }
}
/** 409 还可能只是请求编号冲突，只有冷静期响应应立即撤销传情访问。 */
@Serializable private data class DeskError(val error: String = "")

@Serializable private data class DriveResponse(val code: String, val routes: List<DriveDuration> = emptyList())
@Serializable private data class DriveDuration(val duration: Double)

const val BASE: String = "https://n2nserver.liusui.xyz:10443"
const val SOCKET: String = "wss://n2nserver.liusui.xyz:10443/ws"

/** data 的结构由 type 决定，只允许在事件适配层解包。 */
@Serializable
data class Envelope(val type: String, val user_id: String = "", val couple_id: String = "",
    val data: JsonElement = JsonNull)

/** 服务端只发无内容的日历失效通知。绑定接收连接的配对，不能据此授予读取权限。 */
internal fun Envelope.forConnection(member: Membership): Envelope {
    if (type != "cycle.changed" || couple_id.isNotEmpty() || !member.writable) return this
    return Envelope(type, couple_id = member.pair.id)
}

internal fun engine(): HttpClient = HttpClient(OkHttp) {
    followRedirects = false
    engine { config { retryOnConnectionFailure(false); followRedirects(false); followSslRedirects(false) } }
    install(HttpTimeout) { connectTimeoutMillis = 15000; requestTimeoutMillis = 30000 }
    install(WebSockets) { pingInterval = 20.seconds }
}

/** 连接标识只交给有认证的 HTTP 续期接口，凭据不进入 WebSocket 事件。 */
@Serializable private class VoiceRequest(val couple: String, val connection: String)
@Serializable private class VoiceDeadline(val expires_at: Long)

/** 单独解码客户端底图凭据，避免数据类自动生成的字符串包含密钥。 */
@Serializable
private class BasemapCredential(val key: String)

/** 机器人只读列表兼容空库返回的 null。 */
@Serializable
private data class BotRows<T>(val rows: List<T>? = null)

/** 轻振许可绑定到收件连接。连接更换或断开立即失效，不交给通用聊天事件流。 */
class LivePat(
    val couple: String, val sender: String, val session: String, val ticket: String,
    val current: () -> Boolean,
)

/** 统一认证和错误处理，严格限制携带 Bearer 的目标地址。 */
class Api(private val vault: Vault, private val io: CoroutineDispatcher,
    private val client: HttpClient = engine(), private val base: String = BASE,
    phoneNetwork: Flow<Boolean> = flowOf(true)) {
    private val rotation = Rotation(vault) { rawAuth<Session>("refresh", it) }
    private val mutableEvents = MutableSharedFlow<Envelope>(extraBufferCapacity = 64)
    private val livePats = MutableSharedFlow<LivePat>(extraBufferCapacity = 1)
    /** 不重放，不阻塞聊天；短时积压直接丢弃。 */
    val pats: SharedFlow<LivePat> = livePats.asSharedFlow()
    val events: SharedFlow<Envelope> = mutableEvents.asSharedFlow()
    private val voice = MutableStateFlow<VoiceLine?>(null)
    /** 连接更换会显式撤销实时语音授权。 */
    val voiceLine: StateFlow<VoiceLine?> = voice.asStateFlow()
    private val connection = MutableStateFlow<DefaultClientWebSocketSession?>(null)
    val online: Flow<Boolean> = connection.map { it != null }.distinctUntilChanged()
    /** 卡片额外要求系统确认联网，保留其他业务的原有连接语义。 */
    val cardOnline: Flow<Boolean> = combine(online, phoneNetwork) { connected, network ->
        connected && network
    }.distinctUntilChanged()
    val sessions: Flow<Session?> = vault.session.flowOn(io)

    private suspend inline fun <reified T> decode(response: HttpResponse): T {
        if (!response.status.isSuccess()) {
            val reason = when (response.status.value) {
                400 -> "请检查输入内容"
                401 -> "账号、密码或会话无效"
                403 -> "当前没有访问权限"
                404 -> "暂时没有记录"
                409 -> "状态已变更，请刷新"
                429 -> "操作过快，请稍后再试"
                503 -> "服务暂未配置或不可用"
                else -> "请求失败（${response.status.value}）"
            }
            throw RequestFailure(response.status.value, reason)
        }
        return codec.decodeFromString(response.bodyAsText())
    }

    private suspend inline fun <reified T> rawAuth(action: String, value: Credentials): T =
        decode(client.post("$base/api/v1/auth/$action") {
            contentType(ContentType.Application.Json)
            setBody(codec.encodeToString(value))
        })

    suspend fun sendCode(email: String, purpose: String): Accepted =
        rawAuth("send-code", Credentials(email = email, purpose = purpose))
    suspend fun register(value: Credentials): Accepted = rawAuth("register", value)
    suspend fun reset(value: Credentials): Accepted = rawAuth("reset-password", value)

    /** 公开只读拉取节日主题窗口配置，供登录页及后台调度任务免登录调用。 */
    suspend fun festivalTheme(): FestivalConfig = withContext(io) {
        decode(client.get("$base/api/v1/theme/festival"))
    }

    suspend fun login(email: String, password: String) {
        val credentials = Credentials(email, password, deviceId = vault.deviceId(),
            deviceName = Build.MODEL, deviceOs = "Android " + Build.VERSION.RELEASE)
        rotation.install(rawAuth("login", credentials))
    }
    suspend fun logout() {
        val id = sessions.first()?.sessionId ?: return
        try { kick(id) } finally { withContext(NonCancellable) { rotation.kick(id) } }
    }

    /** 健康资料和不可逆的首次选择必须绑定发起操作的登录会话。 */
    private suspend fun authorized(expectedSessionId: String? = null, request: suspend (String) -> HttpResponse): HttpResponse {
        val session = rotation.token()
        if (expectedSessionId != null && session.sessionId != expectedSessionId)
            throw RequestFailure(401, "登录状态已变更，请重新进入")
        val response = request(session.accessToken)
        if (response.status.value != 401) return response
        val refreshed = rotation.token(session)
        if (refreshed.sessionId != session.sessionId) throw RequestFailure(401, "登录状态已变更")
        return request(refreshed.accessToken)
    }

    private suspend inline fun <reified T> call(path: String, body: String? = null,
        verb: HttpMethod = if (body == null) HttpMethod.Get else HttpMethod.Post,
        expectedSessionId: String? = null): T =
        withContext(io) {
            decode<T>(authorized(expectedSessionId) { token ->
                client.request("$base/api/v1/$path") {
                    method = verb
                    bearerAuth(token)
                    // 仅为可能等待模型生成的请求放宽超时。
                    val aiPath = path == "finance/analysis" || path == "life-ai" || path == "chat/bot" || path == "chat/bot/private"
                    if (aiPath && body != null) {
                        timeout { requestTimeoutMillis = 75_000; socketTimeoutMillis = 75_000 }
                    }
                    if (path == "presence" || path.startsWith("presence/")) header("X-Loomi-Location", "2")
                    if (aiPath) header("X-Loomi-AI", "2")
                    if (path == "cycle" || path.startsWith("cycle/")) header("X-Loomi-Cycle", "2")
                    if (body != null) {
                        contentType(ContentType.Application.Json)
                        setBody(body)
                    }
                }
            })
        }

    /** 指令独立于离线聊天队列，意外断线时使用原操作编号手动重试。 */
    suspend fun bot(session: String, couple: String, request: BotRequest? = null): BotResult = withContext(io) {
        if (request == null) call("chat/bot?couple=${couple.encodeURLParameter()}", expectedSessionId = session)
        else call("chat/bot", codec.encodeToString(request), expectedSessionId = session)
    }

    /** 新指令只发送到私有入口。绝不向旧版公开问答或聊天队列重试。 */
    suspend fun privateBot(session: String, request: BotRequest): BotResult = withContext(io) {
        require(request.action != BotAction.Ask && request.images.isEmpty())
        call("chat/bot/private", codec.encodeToString(request), expectedSessionId = session)
    }

    /** 读取或修改画像；修改时由服务端核对本人所有权。 */
    suspend fun botTraits(session: String, couple: String, edit: TraitEdit?): List<BotTrait> {
        val path = if (edit == null) "bots/profiles?couple=${couple.encodeURLParameter()}" else "bots/profiles"
        return call<BotRows<BotTrait>>(path, edit?.let { codec.encodeToString(it) }, expectedSessionId = session).rows.orEmpty()
    }

    /** 查看已生成的周报，无副作用。 */
    suspend fun botReports(session: String, couple: String): List<BotReport> =
        call<BotRows<BotReport>>("bots/weekly?couple=${couple.encodeURLParameter()}", expectedSessionId = session).rows.orEmpty()

    /** 读取可用来源或提交指定操作，登录切换后不再发送旧草稿。 */
    suspend fun lifeAI(session: String, request: LifeRequest? = null): LifeState = withContext(io) {
        // 最多四张图片的 Base64 编码和请求序列化均须避开主线程。
        call("life-ai", request?.let { codec.encodeToString(it) }, expectedSessionId = session)
    }

    /** 收据经用户核对后，按草稿唯一标识原子入账。 */
    suspend fun lifeEntries(session: String, id: String, entries: List<TransactionInput>): Accepted =
        call("life-ai/entries", codec.encodeToString(LifeEntries(id, entries)), expectedSessionId = session)

    /** 服务不支持或响应缺字段时保留上次快照，禁止假报同步成功。 */
    suspend fun chatMarkers(session: String, couple: String, change: MarkerChange? = null): MarkerBoard {
        require(change == null || change.couple == couple)
        val path = if (change == null) "chat/focus?couple=${couple.encodeURLParameter()}" else "chat/focus"
        return call(path, change?.let { codec.encodeToString(it) }, expectedSessionId = session)
    }

    /** 登录态与配对都绑定到本次操作，缺少列表不能当成清空。 */
    suspend fun chatStars(session: String, couple: String, change: StarChange? = null): List<ChatStar> {
        require(change == null || change.couple == couple)
        val path = if (change == null) "chat/stars?couple=${couple.encodeURLParameter()}" else "chat/stars"
        return requireNotNull(call<BotRows<ChatStar>>(path, change?.let { codec.encodeToString(it) },
            expectedSessionId = session).rows)
    }

    /** 按原序号分页，重连从零开始，涵盖已读的旧消息。 */
    suspend fun chatRecalls(session: String, couple: String, after: Long): List<ChatRecall> =
        requireNotNull(call<BotRows<ChatRecall>>("chat/recalls?couple=${couple.encodeURLParameter()}&after=$after",
            expectedSessionId = session).rows)

    /** 不在本机落盘实时来源的详情。 */
    suspend fun chatLinks(session: String, couple: String, source: String, id: String, offset: Int): List<ChatLink> =
        call<BotRows<ChatLink>>("chat/links?couple=${couple.encodeURLParameter()}&source=${source.encodeURLParameter()}" +
            "&id=${id.encodeURLParameter()}&offset=$offset", expectedSessionId = session).rows.orEmpty()

    /** 发送与预览的权限核验独立，重试沿用原请求标识。 */
    suspend fun sendLink(session: String, link: SendLink): Unit {
        call<BotRows<ChatLink>>("chat/links", codec.encodeToString(link), expectedSessionId = session)
    }

    suspend fun devices(admin: Boolean = false): List<Device> = call(if (admin) "admin/devices" else "devices")
    suspend fun kick(id: String, admin: Boolean = false): Accepted =
        call((if (admin) "admin/" else "") + "devices/$id", verb = HttpMethod.Delete)
    suspend fun adminHealth(): Health = call("admin/health")
    /** Always scopes decisions to the original login, including automatic token renewal. */
    suspend fun decisions(couple: String, session: String): DecisionSnapshot =
        call("decisions?couple=$couple", expectedSessionId = session)

    suspend fun decide(command: DecisionRequest, session: String): DecisionSnapshot =
        call("decisions", codec.encodeToString(command), expectedSessionId = session)

    suspend fun health(): Health = decode(client.get("$base/health"))
    suspend fun settings(): AdminSettings = call("admin/settings")
    suspend fun configure(value: AdminSettings): AdminSettings =
        call("admin/settings", codec.encodeToString(value), HttpMethod.Put)

    /** 旧接口的普通 404 只用于展示未配对。清档必须收到本次已认证查询的唯一响应。 */
    suspend fun confirmUnpaired(session: String): Boolean = withContext(io) {
        val challenge = messageKey()
        val response = authorized(session) { token ->
            client.get("$base/api/v1/couple") {
                bearerAuth(token)
                header("X-Loomi-Pair-Check", challenge)
                header(HttpHeaders.CacheControl, "no-cache")
            }
        }
        response.status == HttpStatusCode.NotFound && response.headers["X-Loomi-Unpaired"] == challenge
    }

    suspend fun couple(): Couple = try { call<Couple>("couple") }
        catch (e: RequestFailure) { if (e.status == 404) Couple() else throw e }
    suspend fun updateCoupleMeta(value: CoupleMetaInput): Couple = call("couple/meta", codec.encodeToString(value), HttpMethod.Put)
    suspend fun updateSpace(value: SpaceMetaInput): Couple = call("plaza/space", codec.encodeToString(value), HttpMethod.Put)
    suspend fun updateProfile(value: ProfileInput): User = call<User>("profile", codec.encodeToString(value), HttpMethod.Put).also {
        rotation.updateUser(it)
    }
    /** 已在其他设备补选的账号通过资料同步直接恢复。 */
    suspend fun refreshProfile(expectedSessionId: String): User =
        call<User>("profile", expectedSessionId = expectedSessionId).also { rotation.updateUser(it, expectedSessionId) }

    /** 只提交性别，不触碰可能为空的旧昵称和头像。 */
    suspend fun setGender(gender: String, expectedSessionId: String): User {
        require(gender == "female" || gender == "male")
        val body = buildJsonObject { put("gender", gender) }
        return call<User>("profile/gender", body.toString(), HttpMethod.Put, expectedSessionId).also {
            rotation.updateUser(it, expectedSessionId)
        }
    }

    /** 对局只走当前会话的独立接口，拒绝错误身份和非法棋谱。 */
    suspend fun lines(session: String, member: Membership, request: LineRequest): LineBook {
        require(member.writable && member.pair.id == request.couple && request.valid() && session.isNotBlank())
        require(sessions.first()?.user?.id == member.uid)
        val book = call<LineBook>("lines", codec.encodeToString(request), expectedSessionId = session)
        require(book.validFor(member) && sessions.first()?.sessionId == session)
        return book
    }

    /** 双人答题独立通道，不复用每日一问、聊天或助手素材。 */
    suspend fun quiz(session: String, member: Membership, request: QuizRequest): QuizBook {
        require(member.writable && member.pair.id == request.couple && request.valid() && session.isNotBlank())
        require(sessions.first()?.user?.id == member.uid)
        val book = call<QuizBook>("quiz", codec.encodeToString(request), expectedSessionId = session)
        require(book.validFor(member) && sessions.first()?.sessionId == session)
        return book
    }

    /** 只发候选编号。没有本次会话和原配对的明确未发布证明时，不可回写本机。 */
    suspend fun unusedDrafts(session: String, member: Membership, kind: DraftKind, ids: List<String>): Set<String> {
        require(member.writable && member.pair.id.isNotBlank() && session.isNotBlank() &&
            ids.size in 1..256 && ids.distinct().size == ids.size && sessions.first()?.user?.id == member.uid)
        val body = DraftQuery(member.pair.id, kind, ids)
        val proof = call<DraftProof>("backup/drafts", codec.encodeToString(body), expectedSessionId = session)
        require(proof.couple == member.pair.id && proof.viewer == member.uid && proof.kind == kind &&
            proof.unused.size <= ids.size && proof.unused.all { it in ids } &&
            proof.unused.distinct().size == proof.unused.size && sessions.first()?.sessionId == session)
        return proof.unused.toSet()
    }

    /** 共享打卡由当前会话联网读取，旧服务保留本机功能。 */
    suspend fun habits(sessionId: String): HabitBook = call("habits", expectedSessionId = sessionId)

    /** 带版本的打卡写入，禁止排队替用户接受邀请。 */
    suspend fun changeHabit(change: HabitChange, sessionId: String): HabitBook =
        call("habits", codec.encodeToString(change), expectedSessionId = sessionId)


    /** 共享家务由当前会话联网读取，旧服务保留本机功能。 */
    suspend fun chores(sessionId: String): ChoreBook = call("chores", expectedSessionId = sessionId)

    /** 带版本的家务写入，禁止排队替用户接受邀请。 */
    suspend fun changeChore(change: ChoreChange, sessionId: String): ChoreBook =
        call("chores", codec.encodeToString(change), expectedSessionId = sessionId)

    /** 待办协作只通过当前登录，不排队重试指派。 */
    suspend fun todos(sessionId: String): TodoBook = call("todos", expectedSessionId = sessionId)

    /** 共享购物在服务端校验认领与版本后一次性记账。 */
    suspend fun checkout(request: CheckoutRequest, sessionId: String): TodoBook =
        call("todos", codec.encodeToString(request), expectedSessionId = sessionId)

    /** 服务器决定认领和邀请对象。 */
    suspend fun changeTodo(change: TodoChange, sessionId: String): TodoBook =
        call("todos", codec.encodeToString(change), expectedSessionId = sessionId)

    /** 会话绑定读取，旧服务 404 由生活页降级为本机日程。 */
    suspend fun calendar(sessionId: String): CalendarBook = call("calendar", expectedSessionId = sessionId)

    /** 只有明确确认才发送预览的版本，个人提醒留在本机。 */
    suspend fun changeCalendar(change: CalendarChange, sessionId: String): CalendarBook =
        call("calendar", codec.encodeToString(change), expectedSessionId = sessionId)

    /** 本人记录与伴侣日期使用不同响应类型，避免将私密字段带入只读日历。 */
    suspend fun cycle(sessionId: String): CycleBook = call("cycle", expectedSessionId = sessionId)
    suspend fun saveCycle(value: CycleUpdate, sessionId: String): CycleBook =
        call("cycle", codec.encodeToString(value), HttpMethod.Put, sessionId)
    suspend fun shareCycle(value: ShareCycle, sessionId: String): CycleBook =
        call("cycle/share", codec.encodeToString(value), HttpMethod.Put, sessionId)
    /** 与伴侣读取走同一字段过滤逻辑，预览不写入授权。 */
    suspend fun previewCycle(value: ShareCycle, sessionId: String): PartnerCycle =
        call("cycle/share/preview", codec.encodeToString(value), HttpMethod.Put, sessionId)
    suspend fun partnerCycle(sessionId: String): PartnerCycle = call("cycle/partner", expectedSessionId = sessionId)

    /** 本次分享独立于日历授权。请求只带选项，不发本地记录原文。 */
    suspend fun previewCycleCard(selection: CycleCardSelection, sessionId: String): PendingCycleCard {
        require(selection.allowed())
        val preview = call<PendingCycleCard>("cycle/chat/preview", codec.encodeToString(selection),
            expectedSessionId = sessionId)
        if (!preview.matches(selection)) throw RequestFailure(409, "记录已更新，请重新选择")
        return preview
    }

    /** 在线发送，服务端再次比较内容与配对；不进入离线发件箱。 */
    suspend fun sendCycleCard(value: CycleCardSend, sessionId: String): Message {
        require(value.selection.allowed() && value.token.isNotBlank())
        return call("cycle/chat/send", codec.encodeToString(value), expectedSessionId = sessionId)
    }

    /** 只接收当前批次可见消息的已授权字段。 */
    suspend fun cycleCards(query: CycleCardQuery, sessionId: String): CycleCardBatch {
        require(query.ids.size in 1..50 && query.coupleId.isNotBlank())
        val result = call<CycleCardBatch>("cycle/chat/cards", codec.encodeToString(query),
            expectedSessionId = sessionId)
        return CycleCardBatch(result.cards.filter { (id, value) -> id in query.ids && value.allowed() })
    }
    suspend fun invite(date: String): Couple = call("couple/invite", codec.encodeToString(PairInput(loveStartDate = date)))
    suspend fun join(code: String): Couple = call("couple/join", codec.encodeToString(PairInput(inviteCode = code)))
    suspend fun unbind(cancel: Boolean): Couple = call(if (cancel) "couple/unbind/cancel" else "couple/unbind", "{}")
    suspend fun ice(): IceConfig = call("webrtc/ice-servers")
    suspend fun weather(lat: Double, lon: Double): Weather = call("weather?latitude=$lat&longitude=$lon")
    suspend fun sources(): Sources = call("meta/sources")
    /** 仅在地图打开时获取，不写入偏好、数据库或界面状态。 */
    suspend fun basemapKey(): String = call<BasemapCredential>("meta/basemap").key
    /** 只有配对和授权版本匹配时才允许发送位置。 */
    suspend fun sharing(): LocationShare = call("location/share")
    /** 读写绑定原会话，禁止交叉显示另一账号、另一配对或未获双方同意的历史。 */
    suspend fun meeting(session: String, member: Membership, command: MeetingRequest? = null): MeetingState {
        require(member.writable && session.isNotBlank())
        val result: MeetingState = if (command == null) {
            call("location/meeting", expectedSessionId = session)
        } else {
            require(command.userId == member.uid && command.coupleId == member.pair.id)
            call("location/meeting", codec.encodeToString(command), HttpMethod.Put, session)
        }
        require(result.userId == member.uid && result.coupleId == member.pair.id)
        require(result.trend == (result.trendMine && result.trendPeer))
        require(result.trend || result.samples.isEmpty())
        return result
    }
    suspend fun changeSharing(value: LocationShare): LocationShare =
        call("location/share", codec.encodeToString(value), HttpMethod.Put)
    suspend fun sendFix(value: LocationFix): Presence =
        call("location/fix", codec.encodeToString(value), HttpMethod.Put)
    suspend fun presence(value: PresenceInput): Presence = call("presence", codec.encodeToString(value), HttpMethod.Put)
    suspend fun myPresence(): Presence? = try { call<Presence>("presence/me") }
        catch (e: RequestFailure) { if (e.status == 404) null else throw e }
    suspend fun partner(): Presence? = try { call<Presence>("presence/partner") }
        catch (e: RequestFailure) { if (e.status == 404) null else throw e }

    /** Private recommendations and proposals never enter the life AI, profile or chat APIs. */
    suspend fun memories(session: String, member: Membership, q: MemoryRequest): MemoryPage = withContext(io) {
        require(session.isNotBlank() && member.writable && member.pair.id == q.couple && q.couple.isNotBlank())
        require(sessions.first()?.user?.id == member.uid)
        require((q.action == MemoryAction.Propose) == (q.value != null))
        val response = authorized(session) { token ->
            client.post("$base/api/v1/memories") {
                bearerAuth(token)
                contentType(ContentType.Application.Json)
                setBody(codec.encodeToString(q))
            }
        }
        if (response.status == HttpStatusCode.Conflict) {
            val reason = codec.decodeFromString<DeskError>(response.bodyAsText()).error
            if (reason == "cooling_off") throw RequestFailure(403, "配对已进入冷静期")
            // Only the explicit Verify conflict may invalidate a locally confirmed memory.
            require(reason == "conflict")
        }
        val page = decode<MemoryPage>(response)
        val login = sessions.first()
        require(login?.sessionId == session && login.user.id == member.uid)
        require(page.couple == q.couple && page.viewer == member.uid)
        require(page.suggestions.all { it.id.isNotBlank() && it.value.kind != MemoryKind.Health })
        val row = page.shared.singleOrNull { it.id == q.id }
        when (q.action) {
            MemoryAction.List -> Unit
            MemoryAction.Verify -> require(page.suggestions.singleOrNull()?.id == q.id)
            MemoryAction.Propose -> require(row != null && row.mine && row.value == q.value)
            MemoryAction.Accept -> require(row != null && !row.mine && row.accepted)
            MemoryAction.Revoke -> require(page.shared.none { it.id == q.id })
        }
        page
    }

    /** 每页都是配对内连续序号，缺页、错配、旧服及未知冲突不作成功确认。 */
    suspend fun board(session: String, q: BoardRequest): BoardPage = withContext(io) {
        require(session.isNotBlank() && q.couple.isNotBlank() && q.after >= 0)
        val response = authorized(session) { token ->
            client.post("$base/api/v1/ldr/board") {
                bearerAuth(token)
                contentType(ContentType.Application.Json)
                setBody(codec.encodeToString(q))
            }
        }
        if (response.status == HttpStatusCode.Conflict) {
            val reason = codec.decodeFromString<DeskError>(response.bodyAsText()).error
            if (reason == "cooling_off") throw RequestFailure(403, "配对已进入冷静期")
            require(reason == "conflict")
        }
        val page = decode<BoardPage>(response)
        require(page.couple == q.couple && page.rows.size <= 20 && (!page.more || page.rows.size == 20))
        page.rows.forEachIndexed { index, row -> require(row.seq == q.after + index + 1) }
        page
    }

    /** 独立端点防止旧服务静默忽略配对校验。只有明确回执才能清空编辑器。 */
    suspend fun desk(session: String, request: DeskRequest): DeskPage = withContext(io) {
        require(session.isNotEmpty() && request.couple.isNotEmpty())
        require(request.action != DeskOp.Nudge || request.id.isNotBlank())
        val response = authorized(session) { token ->
            client.post("$base/api/v1/ldr/notes") {
                bearerAuth(token)
                contentType(ContentType.Application.Json)
                setBody(codec.encodeToString(request))
            }
        }
        if (response.status == HttpStatusCode.Conflict) {
            val error = try { codec.decodeFromString<DeskError>(response.bodyAsText()).error }
            catch (_: IllegalArgumentException) { null }
            if (error == "cooling_off") throw RequestFailure(403, "配对已进入冷静期")
            // 只有服务端明确的 conflict 才能结束上次想你；代理或未知回执仍按结果未确认处理。
            require(request.action != DeskOp.Nudge || error == "conflict")
        }
        if (request.action == DeskOp.Nudge) {
            val receipt = decode<Accepted>(response)
            require(receipt.ok && receipt.id.isNotBlank() && receipt.seq > 0)
            DeskPage(request.couple, emptyList(), false)
        } else {
            val page = decode<DeskPage>(response)
            require(page.couple == request.couple && page.rows.size <= 20)
            require(page.rows.all { DeskDraft(text = it.text, ink = it.ink).valid && it.seq > 0 })
            page
        }
    }

    /** 明确验证会话、配对及每种回执，旧服、空响应和错配不能视为分享成功。 */
    suspend fun moment(session: String, q: MomentRequest): MomentReply {
        require(session.isNotBlank() && q.couple.isNotBlank())
        val r = call<MomentReply>("ldr/moment", codec.encodeToString(q), expectedSessionId = session)
        require(r.couple == q.couple)
        when (q.action) {
            MomentOp.Pat -> require(r.pat == PatResult.Submitted || r.pat == PatResult.Unavailable)
            MomentOp.Claim -> require(r.pat == PatResult.Accepted || r.pat == PatResult.Unavailable)
            MomentOp.Get, MomentOp.Receive, MomentOp.Share, MomentOp.Clear -> {
                require(r.now > 0 && r.receiving != null && r.pat == null)
                require(q.action != MomentOp.Receive || r.receiving == q.enabled)
                require(q.action != MomentOp.Clear || r.mine == null)
                if (q.action == MomentOp.Share) {
                    val mine = requireNotNull(r.mine)
                    require(mine.mood == q.mood.trim() && mine.company == q.company.trim() && mine.expires > r.now)
                }
            }
        }
        return r
    }

    suspend fun nudge(): Accepted = call("ldr/nudge", "{}")
    /** 实时操作只用当前登录，缺接口时不转发邀请。 */
    suspend fun duo(session: String, request: DuoRequest): DuoState {
        val result = call<DuoState>("focus/duo", codec.encodeToString(request), expectedSessionId = session)
        require(result.couple == request.couple && result.now > 0)
        return result
    }

    /** 老服仅保留个人开始和结束，操作仍绑定原登录。 */
    suspend fun personalFocus(session: String, value: EntryInput?): List<Entry> =
        if (value == null) call("focus/stop", "{}", expectedSessionId = session)
        else call("focus/start", codec.encodeToString(value), expectedSessionId = session)

    suspend fun focus(value: EntryInput?): List<Entry> =
        if (value == null) call("focus/stop", "{}") else call("focus/start", codec.encodeToString(value))
    suspend fun history(after: Long): List<Message> = call("chat/messages?after_seq=$after")
    /** 查询旧服务回执也必须验证登录，防止换号后把其他会话的空历史当成未送达。 */
    suspend fun scheduledHistory(session: String, after: Long): List<Message> =
        call("chat/messages?after_seq=$after", expectedSessionId = session)

    /** 探测新接口只读本人计划，旧服务 404 时可在设备上排队。 */
    suspend fun schedules(session: String, change: ScheduleChange? = null): ScheduledBook =
        call("chat/scheduled", change?.let { codec.encodeToString(it) }, expectedSessionId = session)

    /** 延时任务必须绑定创建本次请求的登录。新服务还会检查目标配对。 */
    suspend fun scheduledSend(session: String, couple: String, value: Outgoing): Message =
        call("chat/messages?couple_id=${couple.encodeURLParameter()}", codec.encodeToString(value), expectedSessionId = session)

    suspend fun send(value: Outgoing): Message = call("chat/messages", codec.encodeToString(value))
    suspend fun recall(id: String): Accepted = call("chat/messages/$id/recall", "{}")
    suspend fun read(seq: Long): ReadReceipt = call("chat/read", codec.encodeToString(ReadReceipt(seq)))

    /** 离线阅读进度仅能由对应登录会话提交。 */
    suspend fun readInSession(seq: Long, session: String): ReadReceipt =
        call("chat/read", codec.encodeToString(ReadReceipt(seq)), expectedSessionId = session)
    suspend fun messageReactions(): List<MessageReaction> = call("chat/reactions")
    suspend fun toggleMessageReaction(messageId: String, emoji: String): MessageReaction =
        call("chat/messages/$messageId/reactions", codec.encodeToString(MessageReactionInput(emoji)))
    suspend fun posts(): List<Post> = call("plaza/posts")
    suspend fun post(value: PostInput): Post = call("plaza/posts", codec.encodeToString(value))
    suspend fun updatePost(id: String, value: PostInput): Post = call("plaza/posts/$id", codec.encodeToString(value), HttpMethod.Put)
    suspend fun deletePost(id: String): Accepted = call("plaza/posts/$id", verb = HttpMethod.Delete)
    suspend fun reactions(id: String): List<Reaction> = call("plaza/posts/$id/reactions")
    suspend fun react(id: String, value: ReactionInput): Reaction =
        call("plaza/posts/$id/reactions", codec.encodeToString(value))
    // 应用共用同一 Api，在服务端限额内先拒绝连点，不延迟重放。
    private val lastRoute = AtomicLong(Long.MIN_VALUE)

    /** 一次明确授权仅访问固定服务。直接发无身份请求，失败不记录包含坐标的异常。 */
    suspend fun driveMinutes(from: TravelPoint, to: TravelPoint, service: DriveService): Int? {
        if (service == DriveService.Offline || service != DriveService.configured) return null
        val now = System.nanoTime()
        val last = lastRoute.get()
        if (last != Long.MIN_VALUE && now - last < 1_000_000_000L) return null
        if (!lastRoute.compareAndSet(last, now)) return null
        return anonymousRoute(from, to, service)
    }

    /** 仅复用底层引擎。独立客户端不继承本站身份、Cookie 或默认请求头，单次使用后释放。 */
    private suspend fun anonymousRoute(from: TravelPoint, to: TravelPoint, service: DriveService): Int? {
        val host = when (service) {
            DriveService.Offline -> return null
            DriveService.Osrm -> "router.project-osrm.org"
        }
        return try {
            val route = HttpClient(client.engine) {
                followRedirects = false
                install(HttpTimeout) { requestTimeoutMillis = 10_000 }
            }.use { anonymous ->
                val response = anonymous.get("https://$host/route/v1/driving/${from.coordinates};${to.coordinates}") {
                    parameter("overview", "false")
                    parameter("steps", "false")
                    userAgent("Loomi-Android/Travel")
                }
                if (!response.status.isSuccess()) return null
                codec.decodeFromString<DriveResponse>(response.bodyAsText())
            }
            if (route.code != "Ok") return null
            val seconds = route.routes.firstOrNull()?.duration ?: return null
            ceil(seconds / 60).toInt().takeIf { it in 1..10080 }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }
    }

    /** 来源预览锁定当前会话，令牌刷新不得切换到其他账号。 */
    suspend fun activeCouple(session: String): Couple = call("couple", expectedSessionId = session)
    /** 临时导出只查询发起登录下可读的原相册。 */
    suspend fun albumPhotos(albumId: String, session: String): List<PlazaAlbumPhoto> =
        call("plaza/albums/$albumId/photos", expectedSessionId = session)
    /** 临时导出和附件下载逐次校验签名请求的原始会话。 */
    suspend fun sign(id: String, session: String): Signed = call("media/sign/$id", expectedSessionId = session)

    /** 来源预览锁定当前会话，令牌刷新不得切换到其他账号。 */
    suspend fun travelAlbums(session: String): List<PlazaAlbum> = call("plaza/albums", expectedSessionId = session)
    suspend fun travelAccounts(session: String): List<Account> = call("finance/accounts", expectedSessionId = session)
    suspend fun travelBills(session: String): List<Transaction> = call("finance/transactions", expectedSessionId = session)

    suspend fun albums(): List<PlazaAlbum> = call("plaza/albums")
    suspend fun createAlbum(value: PlazaAlbumInput): PlazaAlbum = call("plaza/albums", codec.encodeToString(value))
    suspend fun deleteAlbum(id: String): Accepted = call("plaza/albums/$id", verb = HttpMethod.Delete)
    suspend fun albumPhotos(albumId: String): List<PlazaAlbumPhoto> = call("plaza/albums/$albumId/photos")
    suspend fun addAlbumPhoto(albumId: String, value: PlazaAlbumPhotoInput): PlazaAlbumPhoto =
        call("plaza/albums/$albumId/photos", codec.encodeToString(value))
    suspend fun deleteAlbumPhoto(albumId: String, photoId: String): Accepted =
        call("plaza/albums/$albumId/photos/$photoId", verb = HttpMethod.Delete)
    suspend fun guestbook(): List<GuestbookEntry> = call("plaza/guestbook")
    suspend fun postGuestbook(value: GuestbookInput): GuestbookEntry = call("plaza/guestbook", codec.encodeToString(value))
    suspend fun replyGuestbook(id: String, value: GuestbookReplyInput): List<GuestbookEntry> =
        call("plaza/guestbook/$id/reply", codec.encodeToString(value), HttpMethod.Put)
    suspend fun deleteGuestbook(id: String): Accepted = call("plaza/guestbook/$id", verb = HttpMethod.Delete)
    /** 绑定发起操作时的会话。空请求获取未读任务和可见历史。 */
    suspend fun billAnalysis(session: String, command: BillRequest? = null): BillSnapshot =
        call("finance/analysis", command?.let { codec.encodeToString(it) }, expectedSessionId = session)

    /** 请求固定到当前会话。升级探测只读，确认后才携带本机资产。 */
    suspend fun assets(session: String, change: AssetChange? = null): AssetBooks =
        call("finance/assets", change?.let { codec.encodeToString(it) }, expectedSessionId = session)

    /** 地点的读取与提交绑定面板打开时的登录。 */
    suspend fun places(session: String, change: PlaceChange? = null): PlaceBook =
        call("finance/places", change?.let { codec.encodeToString(it) }, expectedSessionId = session)

    /** 读取或确认本次存钱罐变更。 */
    suspend fun jars(session: String, patch: JarPatch? = null): JarBook =
        call("finance/jars", patch?.let { codec.encodeToString(it) }, expectedSessionId = session)

    /** 仅在选择来源时加载共同心愿。 */
    suspend fun jarWishes(session: String): List<Entry> = call("ldr/wishes", expectedSessionId = session)

    suspend fun accounts(): List<Account> = call("finance/accounts")
    suspend fun account(value: AccountInput): Account = call("finance/accounts", codec.encodeToString(value))
    suspend fun updateAccount(id: String, name: String): List<Account> =
        call("finance/accounts/$id", codec.encodeToString(AccountUpdate(name)), HttpMethod.Put)
    suspend fun deleteAccount(id: String): Accepted = call("finance/accounts/$id", verb = HttpMethod.Delete)
    /** 文件导入的写操作固定到打开时的会话，沿用已有服务器协议。 */
    suspend fun importTransaction(session: String, input: TransactionInput): Transaction =
        call("finance/transactions", codec.encodeToString(input), expectedSessionId = session)

    /** 撤销同样禁止刷新令牌后跨账号执行。 */
    suspend fun undoImport(session: String, id: String): Accepted =
        call("finance/transactions/$id", verb = HttpMethod.Delete, expectedSessionId = session)

    suspend fun transactions(): List<Transaction> = call("finance/transactions")
    suspend fun transact(value: TransactionInput): Transaction = call("finance/transactions", codec.encodeToString(value))
    suspend fun deleteTransaction(id: String): Accepted = call("finance/transactions/$id", verb = HttpMethod.Delete)
    suspend fun summary(): List<Account> = call("finance/summary")

    suspend fun anniversaries(value: EntryInput? = null): List<Entry> =
        call("anniversaries", value?.let { codec.encodeToString(it) })
    suspend fun updateAnniversary(id: String, value: EntryInput): List<Entry> =
        call("anniversaries/$id", codec.encodeToString(value), HttpMethod.Put)
    suspend fun deleteAnniversary(id: String): List<Entry> =
        call("anniversaries/$id", verb = HttpMethod.Delete)
    suspend fun daily(value: EntryInput? = null): List<Entry> =
        call("ldr/daily", value?.let { codec.encodeToString(it) })
    suspend fun capsules(value: EntryInput? = null): List<Entry> =
        call("ldr/capsules", value?.let { codec.encodeToString(it) })
    suspend fun footprints(value: EntryInput? = null): List<Entry> =
        call("ldr/footprints", value?.let { codec.encodeToString(it) })
    suspend fun deleteFootprint(id: String): List<Entry> =
        call("ldr/footprints/$id", verb = HttpMethod.Delete)
    suspend fun wishes(value: EntryInput? = null): List<Entry> =
        call("ldr/wishes", value?.let { codec.encodeToString(it) })
    suspend fun updateWish(id: String, done: Boolean): List<Entry> =
        call("ldr/wishes/$id", codec.encodeToString(WishUpdate(done)), HttpMethod.Put)
    suspend fun deleteWish(id: String): List<Entry> =
        call("ldr/wishes/$id", verb = HttpMethod.Delete)
    suspend fun cowatch(value: EntryInput? = null): List<Entry> =
        call("ldr/cowatch", value?.let { codec.encodeToString(it) })

    /** 按 mediaId 缓存到本地目录，避免重复下载，并供 Markdown 内嵌图片和气泡预览使用。 */
    suspend fun cachedMedia(id: String, dir: File): File {
        dir.mkdirs()
        val target = File(dir, "$id.bin")
        if (target.exists() && target.length() > 0L) return target
        val tmp = File(dir, "$id.tmp")
        download(id, tmp)
        if (!tmp.renameTo(target)) tmp.copyTo(target, overwrite = true).also { tmp.delete() }
        return target
    }

    /** 使用可重新打开的流，避免把 64 MiB 文件整块读入内存。 */
    suspend fun upload(file: File): Media = withContext(io) {
        require(file.length() in 1..67108864L)
        decode<Media>(authorized { token ->
            client.post("$base/api/v1/media/upload") {
                bearerAuth(token)
                timeout { requestTimeoutMillis = 180000 }
                setBody(MultiPartFormDataContent(formData {
                    append("file", InputProvider(file.length()) { file.inputStream().asSource().buffered() },
                        Headers.build { append(HttpHeaders.ContentDisposition, "filename=asset") })
                }))
            }
        })
    }

    suspend fun sign(id: String): Signed = call("media/sign/$id")

    /** 仅发送展示元数据、可选小图与原件。每次鉴权重试都重新打开流。 */
    suspend fun uploadAttachment(
        pick: PreparedMedia, coupleId: String, clientId: String, index: Int,
        sessionId: String, progress: (Int) -> Unit,
    ): ChatAttachment = withContext(io) {
        val file = File(pick.path)
        val thumb = pick.thumbPath.takeIf { it.isNotEmpty() }?.let(::File)
        require(index in 0..8 && file.isFile && file.length() == pick.sizeBytes && pick.sizeBytes in 1..67_108_864L)
        require(thumb == null || thumb.isFile && thumb.length() in 1..524_288L)
        val source = InputProvider(pick.sizeBytes) { file.inputStream().asSource().buffered() }
        val preview = thumb?.let { InputProvider(it.length()) { it.inputStream().asSource().buffered() } }
        uploadParts(pick, coupleId, clientId, index, sessionId, source, preview, progress)
    }

    /** 仅上传从本机加密队列恢复的 GIF。每轮鉴权独立建流，不创建解密临时文件。 */
    suspend fun uploadGif(
        pick: PreparedMedia, coupleId: String, clientId: String, sessionId: String,
        bytes: ByteArray, preview: ByteArray, progress: (Int) -> Unit,
    ): ChatAttachment = withContext(io) {
        require(pick.kind == "image" && pick.mime in setOf("image/gif", "image/png") && pick.path == "gif:$clientId")
        require(bytes.size in 14..5_000_000 && bytes.size.toLong() == pick.sizeBytes && preview.size in 1..524_288)
        val source = InputProvider(pick.sizeBytes) { bytes.inputStream().asSource().buffered() }
        val thumb = InputProvider(preview.size.toLong()) { preview.inputStream().asSource().buffered() }
        uploadParts(pick, coupleId, clientId, 0, sessionId, source, thumb, progress)
    }

    /** 两种来源走相同的元数据、进度和服务端响应校验。 */
    private suspend fun uploadParts(
        pick: PreparedMedia, coupleId: String, clientId: String, index: Int, sessionId: String,
        source: InputProvider, thumb: InputProvider?, progress: (Int) -> Unit,
    ): ChatAttachment {
        val meta = buildJsonObject {
            put("couple_id", coupleId)
            put("client_msg_id", clientId)
            put("part_index", index)
            put("kind", pick.kind)
            put("name", safeAttachmentName(pick.name))
            put("mime", pick.mime)
            put("duration_ms", pick.durationMs)
        }
        var last = -1
        val uploaded = decode<ChatAttachment>(authorized(sessionId) { token ->
            client.post("$base/api/v1/chat/media") {
                bearerAuth(token)
                timeout { requestTimeoutMillis = 195_000 }
                val multipart = MultiPartFormDataContent(formData {
                    append("meta", meta.toString())
                    if (thumb != null) append("thumb",
                        thumb,
                        Headers.build {
                            append(HttpHeaders.ContentDisposition, "filename=preview.jpg")
                            append(HttpHeaders.ContentType, "image/jpeg")
                        })
                    append("file", source,
                        Headers.build { append(HttpHeaders.ContentDisposition, "filename=asset") })
                })
                onUpload { sent, total ->
                    val percent = ((sent * 100) / (total ?: pick.sizeBytes).coerceAtLeast(1L)).coerceIn(0, 99).toInt()
                    if (percent > last) { last = percent; progress(percent) }
                }
                setBody(multipart)
            }
        })
        check(uploaded.mediaId.isNotBlank() && uploaded.sizeBytes == pick.sizeBytes && uploaded.kind == pick.kind)
        progress(100)
        return uploaded
    }

    /** 只有所有分片上传成功才提交一条聊天消息，保留原来的消息标识。 */
    suspend fun sendAttachments(
        coupleId: String, message: Outgoing, ids: List<String>, sessionId: String,
    ): Message {
        require(ids.size in 1..9 && ids.distinct().size == ids.size)
        val body = buildJsonObject {
            put("couple_id", coupleId)
            put("message", codec.encodeToJsonElement(message))
            put("media_ids", codec.encodeToJsonElement(ids))
        }
        return call("chat/media/send", body.toString(), expectedSessionId = sessionId)
    }

    /** 聊天图片只补充固定标签。独立请求不改变原有媒体上传协议。 */
    suspend fun chatImageTags(couple: String, clientId: String, tags: List<String>, session: String): Unit {
        val body = buildJsonObject {
            put("couple_id", couple)
            put("client_msg_id", clientId)
            put("tags", codec.encodeToJsonElement(tags))
        }
        call<Accepted>("chat/image-tags", body.toString(), expectedSessionId = session)
    }

    /** 仅取消同一会话的待发附件。已送达时由服务端明确返回冲突。 */
    suspend fun cancelAttachments(coupleId: String, clientId: String, sessionId: String): Unit {
        val body = buildJsonObject { put("couple_id", coupleId); put("client_msg_id", clientId) }
        call<Accepted>("chat/media/cancel", body.toString(), expectedSessionId = sessionId)
    }

    /** 选中后才获取签名和原件。调用者提供独占的临时路径，完整读完后才报告完成。 */
    suspend fun downloadAttachment(
        id: String, file: File, sessionId: String, progress: (Int) -> Unit,
    ): Unit = streamAttachment(id, sessionId, { MediaUse.openDownload(file) }, progress)

    /** 签名及会话校验通过后才打开独占的输出流。复用原件大小限制和取消检查，完成时关闭流。 */
    suspend fun streamAttachment(
        id: String, sessionId: String, open: () -> OutputStream, progress: (Int) -> Unit = {},
    ): Unit = withContext(io) {
        require(id.matches(Regex("[A-Za-z0-9_-]{1,128}")))
        val path = sign(id, sessionId).url
        require(path.startsWith("/api/v1/media/download/$id?"))
        val session = rotation.token()
        if (session.sessionId != sessionId) throw RequestFailure(401, "登录状态已变更")
        client.prepareGet(base + path) {
            bearerAuth(session.accessToken)
            timeout { requestTimeoutMillis = 180_000 }
        }.execute { response ->
            if (!response.status.isSuccess()) throw RequestFailure(response.status.value, "附件暂不可用或已撤回")
            val length = response.contentLength()
            val input = response.bodyAsChannel()
            val buffer = ByteArray(64 * 1024)
            var received = 0L
            var last = -1
            open().use { output ->
                while (true) {
                    ensureActive()
                    val n = input.readAvailable(buffer, 0, buffer.size)
                    if (n < 0) break
                    received += n
                    check(received <= 67_108_864L)
                    output.write(buffer, 0, n)
                    if (length != null && length > 0L) {
                        val percent = (received * 100 / length).coerceAtMost(99L).toInt()
                        if (percent > last) { last = percent; progress(percent) }
                    }
                }
            }
            check(received > 0 && (length == null || length == received))
            progress(100)
        }
    }
    suspend fun download(id: String, file: File): Unit = withContext(io) {
        val path = sign(id).url
        require(path.startsWith("/api/v1/media/download/$id?"))
        val session = rotation.token()
        client.prepareGet(base + path) {
            bearerAuth(session.accessToken)
            timeout { requestTimeoutMillis = 180000 }
        }.execute { response ->
            if (!response.status.isSuccess()) throw RequestFailure(response.status.value, "媒体暂不可用")
            file.outputStream().use { output -> response.bodyAsChannel().copyTo(output) }
        }
    }

    suspend inline fun <reified T> signal(kind: String, value: T): Unit =
        transmit(Envelope(kind, data = codec.encodeToJsonElement(value)))

    suspend fun transmit(value: Envelope) {
        val socket = connection.value ?: throw RequestFailure(503, "正在重新连接")
        socket.send(Frame.Text(codec.encodeToString(value)))
    }

    /** 只给已经协商的原连接续期。复用串行轮转器及并发请求已换发的令牌。 */
    internal suspend fun maintainVoice(connectionId: String, couple: String, initial: Session,
        clock: () -> Long = ::now): Unit = withContext(io) {
        var previous = initial
        val body = codec.encodeToString(VoiceRequest(couple, connectionId))
        while (isActive) {
            val left = previous.expiresAt - clock()
            if (left > 90) {
                delay((left - 90).coerceAtMost(30) * 1000)
                continue
            }
            try {
                val renewed = rotation.token(previous)
                ensureActive()
                val receipt = call<VoiceDeadline>("ws/voice", body, expectedSessionId = initial.sessionId)
                check(receipt.expires_at > previous.expiresAt && receipt.expires_at >= renewed.expiresAt)
                previous = renewed
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: IOException) {
                if (previous.expiresAt - clock() <= 10) throw failure
                delay(5000)
            }
        }
    }

    /** 一次连接由会话宿主管理。先处理强退，再转发同配对事件。 */
    suspend fun listen(member: Membership, last: Long) {
        val session = rotation.token()
        check(session.user.id == member.uid)
        client.webSocket(urlString = "$SOCKET?last_seq=$last", request = {
            bearerAuth(session.accessToken)
            header("X-Loomi-Location", "2")
            if (member.writable) {
                header("X-Loomi-Pat", "1")
                header("X-Loomi-Voice", "1")
            }
        }) {
            connection.value = this
            val incomingVoice = MutableSharedFlow<Envelope>(extraBufferCapacity = 64)
            // 旧服务端未协商续期时，普通聊天和旧通话照常连接，伴睡不假装可用。
            val grant = call.response.headers["X-Loomi-Voice"]?.takeIf { member.writable && it.length == 36 }
            val line = grant?.let { id ->
                VoiceLine(member, session.sessionId, incomingVoice, { connection.value === this && isActive },
                    { maintainVoice(id, member.pair.id, session) }) { event ->
                    send(Frame.Text(codec.encodeToString(event)))
                }
            }
            voice.value = line
            try {
                for (frame in incoming) {
                    if (frame !is Frame.Text) continue
                    val event = codec.decodeFromString<Envelope>(frame.readText()).forConnection(member)
                    if (event.type == "session.kick") {
                        // 正在换发令牌时撤销登录可能等待互斥锁，先立即停用这条语音连接。
                        voice.compareAndSet(line, null)
                        rotation.kick(session.sessionId)
                        break
                    }
                    // 使用独立载荷，绝不把伴睡邀请作为普通 offer 分发。
                    if (event.type == "webrtc.signal" && (event.data as? JsonObject)?.containsKey("sleep") == true) {
                        incomingVoice.tryEmit(event)
                        continue
                    }
                    if (event.couple_id == member.pair.id &&
                        (event.user_id != member.uid || event.type != "webrtc.signal")) {
                        if (event.type == "moment.pat") {
                            val ticket = (event.data as? JsonPrimitive)?.contentOrNull
                            if (member.writable && event.user_id == member.pair.partnerId && !ticket.isNullOrBlank()) {
                                livePats.tryEmit(LivePat(event.couple_id, event.user_id, session.sessionId, ticket) {
                                    connection.value === this && isActive
                                })
                            }
                        } else mutableEvents.emit(event)
                    }
                }
            } finally {
                connection.compareAndSet(this, null)
                voice.compareAndSet(line, null)
            }
        }
    }
}
