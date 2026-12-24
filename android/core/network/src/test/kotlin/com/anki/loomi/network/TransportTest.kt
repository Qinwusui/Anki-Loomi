package com.anki.loomi.network

import org.junit.Test
import org.junit.Assert.*
import com.anki.loomi.model.*
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import java.io.File
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*

class TransportTest {
    /** 节日主题接口无需鉴权即可拉取并解析多节日窗口。 */
    @Test fun festivalThemeIsPublicAndUnauthenticated(): Unit = runTest {
        val engine = MockEngine { request ->
            assertEquals("/api/v1/theme/festival", request.url.encodedPath)
            assertEquals(HttpMethod.Get, request.method)
            assertNull(request.headers[HttpHeaders.Authorization])
            respondOk("""{"version":1,"updated_at":1798080000,"festivals":[{"id":"christmas","name":"圣诞节","mode":"force_on","month":12,"day":25,"days_before":4,"days_after":3}]}""")
        }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            val cfg = api.festivalTheme()
            val rule = cfg.festivals.single()
            assertEquals("christmas", rule.id)
            assertEquals(FestivalMode.ForceOn, rule.mode)
            assertEquals(4, rule.daysBefore)
            assertEquals(3, rule.daysAfter)
        }
    }

    /** 草稿核验只能带模块和编号，不允许旧会话、错配响应或夹带其他编号。 */
    @Test fun draftHistoryOnlyEchoesUnpublishedCandidates(): Unit = runTest {
        val who = Membership("u", Couple("pair", status = "active"))
        val id = messageKey()
        var viewer = "u"
        var available = id
        val engine = MockEngine { request ->
            assertEquals("/api/v1/backup/drafts", request.url.encodedPath)
            val body = codec.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            assertEquals(setOf("couple", "kind", "ids"), body.keys)
            assertEquals(id, body.getValue("ids").jsonArray.single().jsonPrimitive.content)
            respondOk("""{"kind":"desk","couple":"pair","viewer":"$viewer","unused":["$available"]}""")
        }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            suspend fun check(session: String): Set<String> = api.unusedDrafts(session, who, DraftKind.Desk, listOf(id))
            assertEquals(setOf(id), check("s"))
            try { check("old"); fail() } catch (e: RequestFailure) { assertEquals(401, e.status) }
            viewer = "other"
            try { check("s"); fail() } catch (_: IllegalArgumentException) { }
            viewer = "u"
            available = messageKey()
            try { check("s"); fail() } catch (_: IllegalArgumentException) { }
        }
    }

    /** 坐标 0 必须发送，错误账号与无效棋局都不能进入页面。 */
    @Test fun linesSessionAndBody(): Unit = runTest {
        val member = Membership("u", Couple("pair", status = "active", partnerId = "v"))
        val q = LineRequest("pair", LineAction.Play, 2, "r", cell = 0)
        var cell = 0
        val engine = MockEngine { request ->
            assertEquals("/api/v1/lines", request.url.encodedPath)
            val body = codec.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            assertEquals(setOf("couple","action","revision","id","cell"), body.keys)
            assertEquals(0, body.getValue("cell").jsonPrimitive.int)
            respondOk("""{"couple":"pair","viewer":"u","revision":3,"round":{"id":"r","kind":"Three","mode":"Async","phase":"Playing","first":true,"moves":[$cell]}}""")
        }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            try { api.lines("s", member.copy(uid = "v"), q); fail() } catch (_: IllegalArgumentException) {}
            try { api.lines("old", member, q); fail() } catch (e: RequestFailure) { assertEquals(401, e.status) }
            assertEquals(listOf(0), api.lines("s", member, q).round?.moves)
            cell = 9
            try { api.lines("s", member, q); fail() } catch (_: IllegalArgumentException) {}
        }
    }

    /** 私密答题只发独立接口。换号、旧会话和服务端意外回传未揭晓答案均拒绝。 */
    @Test fun quizSessionAndProjection(): Unit = runTest {
        val member = Membership("u", Couple("pair", status = "active", partnerId = "v"))
        val q = QuizRequest("pair", QuizAction.Answer, id = "r", answer = "甲")
        var extra = ""
        var calls = 0
        val engine = MockEngine { request ->
            calls++
            assertEquals("/api/v1/quiz", request.url.encodedPath)
            val body = codec.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            assertEquals(setOf("couple", "action", "id", "answer"), body.keys)
            respondOk("""{"couple":"pair","viewer":"u","revision":2,"rounds":[{"id":"r","kind":"Truth","question":"问","submitted":true,"invited":true,"phase":"Open"$extra}]}""")
        }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            try { api.quiz("s", member.copy(uid = "other"), q); fail() } catch (_: IllegalArgumentException) { }
            try { api.quiz("old", member, q); fail() } catch (e: RequestFailure) { assertEquals(401, e.status) }
            assertTrue(api.quiz("s", member, q).rounds.single().submitted)
            extra = ""","answers":{"mine":"甲","partner":"乙"}"""
            try { api.quiz("s", member, q); fail() } catch (_: IllegalArgumentException) { }
            assertEquals(2, calls)
        }
    }

    /** A proposal contains only explicitly previewed fields and a fresh operation ID. */
    @Test fun memoriesRequireViewerPairAndReceipt(): Unit = runTest {
        val member = Membership("u", Couple("pair", status = "active"))
        val q = MemoryRequest("pair", MemoryAction.Propose, "op", MemoryValue(MemoryKind.Avoid, "香菜"))
        var uid = "u"
        var rows = "[]"
        val engine = MockEngine { request ->
            assertEquals("/api/v1/memories", request.url.encodedPath)
            val body = codec.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            assertEquals(setOf("couple", "action", "id", "value"), body.keys)
            assertEquals(setOf("kind", "text"), body.getValue("value").jsonObject.keys)
            respondOk("""{"couple":"pair","viewer":"$uid","suggestions":[],"shared":$rows}""")
        }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            try { api.memories("old", member, q); fail() } catch (e: RequestFailure) { assertEquals(401, e.status) }
            try { api.memories("s", member, q); fail() } catch (_: IllegalArgumentException) { }
            rows = """[{"id":"op","mine":true,"accepted":false,"value":{"kind":"Avoid","text":"香菜"}}]"""
            assertFalse(api.memories("s", member, q).shared.single().accepted)
            uid = "other"
            try { api.memories("s", member, q); fail() } catch (_: IllegalArgumentException) { }
        }
    }

    /** A proxy conflict is not evidence that a personal source was withdrawn. */
    @Test fun memoriesSourceRequiresExplicitConflict(): Unit = runTest {
        val member = Membership("u", Couple("pair", status = "active"))
        val q = MemoryRequest("pair", MemoryAction.Verify, "source")
        var reply = "{}"
        val engine = MockEngine { respond(reply, HttpStatusCode.Conflict) }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            try { api.memories("s", member, q); fail() } catch (_: IllegalArgumentException) { }
            reply = """{"error":"conflict"}"""
            try { api.memories("s", member, q); fail() } catch (e: RequestFailure) { assertEquals(409, e.status) }
            reply = """{"error":"cooling_off"}"""
            try { api.memories("s", member, q); fail() } catch (e: RequestFailure) { assertEquals(403, e.status) }
        }
    }

    /** 阻断换号、乱序缺页、旧服和冷静期的伪回执。 */
    @Test fun boardRejectsStaleLoginOrGap(): Unit = runTest {
        var response = """{"couple":"pair","rows":[],"more":false}"""
        var status = HttpStatusCode.OK
        val engine = MockEngine { request ->
            assertEquals("/api/v1/ldr/board", request.url.encodedPath)
            respond(response, status)
        }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            val q = BoardRequest("pair", 3)
            try { api.board("old", q); fail() } catch (e: RequestFailure) { assertEquals(401, e.status) }
            assertTrue(api.board("s", q).rows.isEmpty())
            response = """{"couple":"pair","rows":[{"seq":5,"actor":"me","op":{"kind":"create","id":"x","board":"x","name":"花"}}],"more":false}"""
            try { api.board("s", q); fail() } catch (_: IllegalArgumentException) { }
            response = """{"error":"cooling_off"}"""
            status = HttpStatusCode.Conflict
            try { api.board("s", q); fail() } catch (e: RequestFailure) { assertEquals(403, e.status) }
            status = HttpStatusCode.NotFound
            try { api.board("s", q); fail() } catch (e: RequestFailure) { assertEquals(404, e.status) }
        }
    }

    /** 会话、账号和配对任一不匹配，都不能显示同意成功或发出旧账号指令。 */
    @Test fun meetingConsentIsBoundToViewerAndVersion(): Unit = runTest {
        var user = "other"
        val engine = MockEngine { request ->
            assertEquals("/api/v1/location/meeting", request.url.encodedPath)
            if (request.method == HttpMethod.Put) {
                val body = codec.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                assertEquals("enable", body.getValue("action").jsonPrimitive.content)
                assertEquals("v", body.getValue("version").jsonPrimitive.content)
                assertEquals("u", body.getValue("user_id").jsonPrimitive.content)
                assertFalse(body.containsKey("place"))
            }
            if (user.isBlank()) respond("", HttpStatusCode.NotFound)
            else respondOk("""{"couple_id":"pair","user_id":"$user","version":"v","trend_mine":true}""")
        }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            val member = Membership("u", Couple("pair", status = "active"))
            try { api.meeting("s", member); fail() } catch (_: IllegalArgumentException) { }
            user = "u"
            val active = api.meeting("s", member)
            val command = active.command(MeetingAction.Enable)
            try { api.meeting("old", member, command); fail() } catch (e: RequestFailure) { assertEquals(401, e.status) }
            try { api.meeting("s", member.copy(uid = "other"), command); fail() } catch (_: IllegalArgumentException) { }
            assertTrue(api.meeting("s", member, command).trendMine)
            user = ""
            try { api.meeting("s", member); fail() } catch (e: RequestFailure) { assertEquals(404, e.status) }
        }
    }
    /** Pair/session and the server clock are mandatory even on reconnect. */
    @Test fun duoFocusReadRequiresCurrentPair(): Unit = runTest {
        var pair = "other"
        val engine = MockEngine { request ->
            assertEquals("/api/v1/focus/duo", request.url.encodedPath)
            assertEquals("""{"couple":"pair","action":"Read"}""", request.body.toByteArray().decodeToString())
            if (pair.isEmpty()) respond("", HttpStatusCode.NotFound)
            else respondOk("""{"couple":"$pair","key":"next","now":5000,"active":[],"mine":"","mode":""}""")
        }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            val command = DuoRequest("pair", DuoAction.Read)
            try { api.duo("old", command); fail() } catch (e: RequestFailure) { assertEquals(401, e.status) }
            try { api.duo("s", command); fail() } catch (_: IllegalArgumentException) { }
            pair = "pair"
            assertEquals(5000L, api.duo("s", command).now)
            pair = ""
            try { api.duo("s", command); fail() } catch (e: RequestFailure) { assertEquals(404, e.status) }
        }
    }
    /** The pat route must never fall back to chat or accept a stale pair's receipt. */
    @Test fun patRequiresExplicitPairReceipt(): Unit = runTest {
        var response = """{"couple":"other","pat":"submitted"}"""
        val engine = MockEngine { request ->
            assertEquals("/api/v1/ldr/moment", request.url.encodedPath)
            assertEquals("""{"couple":"pair","action":"pat"}""", request.body.toByteArray().decodeToString())
            if (response.isEmpty()) respond("", HttpStatusCode.NotFound) else respondOk(response)
        }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            val q = MomentRequest("pair", MomentOp.Pat)
            try { api.moment("old", q); fail() } catch (e: RequestFailure) { assertEquals(401, e.status) }
            try { api.moment("s", q); fail() } catch (_: IllegalArgumentException) { }
            response = """{"couple":"pair"}"""
            try { api.moment("s", q); fail() } catch (_: IllegalArgumentException) { }
            response = """{"couple":"pair","pat":"submitted"}"""
            assertEquals(PatResult.Submitted, api.moment("s", q).pat)
            response = ""
            try { api.moment("s", q); fail() } catch (e: RequestFailure) { assertEquals(404, e.status) }
        }
    }

    /** Only the authenticated cooling response invalidates a 409. */
    @Test fun deskCoolingIsNotAnOrdinaryConflict(): Unit = runTest {
        var cooling = true
        val engine = MockEngine {
            respond(if (cooling) """{"error":"cooling_off"}""" else """{"error":"conflict"}""", HttpStatusCode.Conflict)
        }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            val change = DeskRequest("pair", DeskOp.Remove, "id")
            try { api.desk("s", change); fail() } catch (e: RequestFailure) { assertEquals(403, e.status) }
            cooling = false
            try { api.desk("s", change); fail() } catch (e: RequestFailure) { assertEquals(409, e.status) }
        }
    }

    /** A bare proxy 409 must not be interpreted as a definitive rejection of an earlier nudge. */
    @Test fun onlyExplicitNudgeConflictIsTerminal(): Unit = runTest {
        var reply = "{}"
        val engine = MockEngine { respond(reply, HttpStatusCode.Conflict) }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            val q = DeskRequest("pair", DeskOp.Nudge, messageKey())
            for (body in listOf("<html>", "{}", """{"error":"unknown"}""")) {
                reply = body
                try { api.desk("s", q); fail() } catch (_: IllegalArgumentException) { }
            }
            reply = """{"error":"cooling_off"}"""
            try { api.desk("s", q); fail() } catch (e: RequestFailure) { assertEquals(403, e.status) }
            reply = """{"error":"conflict"}"""
            try { api.desk("s", q); fail() } catch (e: RequestFailure) { assertEquals(409, e.status) }
        }
    }

    /** Desk requests must never fall back to an unscoped nudge on a legacy server. */
    @Test fun deskSessionAndPair(): Unit = runTest {
        var count = 0
        val engine = MockEngine { request ->
            assertEquals("/api/v1/ldr/notes", request.url.encodedPath)
            val q = codec.decodeFromString<DeskRequest>(request.body.toByteArray().decodeToString())
            assertEquals("pair", q.couple)
            when (++count) {
                1 -> respond("", HttpStatusCode.NotFound)
                2 -> respondOk("""{"couple":"other","rows":[],"more":false}""")
                3 -> respondOk("""{"couple":"pair","rows":[{"id":"i","seq":5,"sender":"b","created":5,"active":true,"ink":[[123]]}],"more":false}""")
                else -> respondOk("""{"ok":true,"id":"m","seq":8}""")
            }
        }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            val q = DeskRequest("pair", DeskOp.List)
            try { api.desk("wrong", q); fail() } catch (e: RequestFailure) { assertEquals(401, e.status) }
            try { api.desk("s", q.copy(action = DeskOp.Nudge, id = "attempt")); fail() } catch (e: RequestFailure) { assertEquals(404, e.status) }
            try { api.desk("s", q); fail() } catch (_: IllegalArgumentException) { }
            assertEquals(listOf(listOf(123)), api.desk("s", q).rows.single().ink)
            api.desk("s", q.copy(action = DeskOp.Nudge, id = "attempt"))
            assertEquals(4, count)
        }
    }

    /** 代理错误、旧端通用 404、空响应和重复使用旧证明都不能销毁数据。 */
    @Test fun onlyFreshAuthenticatedAbsenceCanClear(): Unit = runTest {
        var count = 0
        var previous = ""
        val engine = MockEngine { request ->
            val nonce = requireNotNull(request.headers["X-Loomi-Pair-Check"])
            assertEquals("Bearer old-access", request.headers[HttpHeaders.Authorization])
            when (++count) {
                1 -> respond("<html>missing</html>", HttpStatusCode.NotFound)
                2 -> respond("""{"error":"not_found"}""", HttpStatusCode.NotFound)
                3 -> respondOk("{}")
                4 -> {
                    previous = nonce
                    respond("{}", HttpStatusCode.NotFound, headersOf("X-Loomi-Unpaired", nonce))
                }
                else -> respond("{}", HttpStatusCode.NotFound, headersOf("X-Loomi-Unpaired", previous))
            }
        }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            try { api.confirmUnpaired("other"); fail() } catch (e: RequestFailure) { assertEquals(401, e.status) }
            repeat(3) { assertFalse(api.confirmUnpaired("s")) }
            assertTrue(api.confirmUnpaired("s"))
            assertFalse(api.confirmUnpaired("s"))
        }
    }

    /** Invites bind to a specific session and never serialize previews or quiet settings. */
    @Test fun chatMarkerProtocol(): Unit = runTest {
        val patch = MarkerChange("pair", MarkerOp.Invite, "id", 99)
        val engine = MockEngine { request ->
            assertEquals("/api/v1/chat/focus", request.url.encodedPath)
            if (request.method == HttpMethod.Post) {
                val body = request.body.toByteArray().decodeToString()
                assertEquals(patch, codec.decodeFromString<MarkerChange>(body))
                assertTrue(body.contains("invite"))
            } else assertEquals("pair", request.url.parameters["couple"])
            respondOk("""{"pins":[],"invites":[{"message":"id","seq":7,"at":99,"sender":"me","state":"pending"}],"muted":false}""")
        }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            try { api.chatMarkers("other", "pair", patch); fail() }
            catch (e: RequestFailure) { assertEquals(401, e.status) }
            assertEquals(MarkerStatus.Pending, api.chatMarkers("s", "pair").invites.single().state)
            assertEquals("id", api.chatMarkers("s", "pair", patch).invites.single().message)
        }
    }

    /** 个人修改只带本人明确提交的标签，不携带原消息或本机路径。 */
    @Test fun chatStarProtocol(): Unit = runTest {
        val patch = StarChange("pair", "id", false, "标签")
        val engine = MockEngine { request ->
            assertEquals("/api/v1/chat/stars", request.url.encodedPath)
            if (request.method == HttpMethod.Post)
                assertEquals(patch, codec.decodeFromString<StarChange>(request.body.toByteArray().decodeToString()))
            else assertEquals("pair", request.url.parameters["couple"])
            respondOk("""{"rows":[{"message":"id","seq":7,"shared":false,"tags":"标签","revision":"r"}]}""")
        }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            try { api.chatStars("other", "pair", patch); fail() } catch (e: RequestFailure) { assertEquals(401, e.status) }
            assertEquals("r", api.chatStars("s", "pair").single().revision)
            assertEquals("标签", api.chatStars("s", "pair", patch).single().tags)
        }
    }

    /** 只读探测与任务修改绑定登录会话，不将设备路径发送至服务端。 */
    @Test fun scheduledProtocol(): Unit = runTest {
        val patch = ScheduleChange("pair", "id", "create", due = 3600, kind = "text", body = "hello")
        var calls = 0
        val engine = MockEngine { request ->
            calls++
            assertEquals("/api/v1/chat/scheduled", request.url.encodedPath)
            if (request.method == HttpMethod.Post)
                assertEquals(patch, codec.decodeFromString<ScheduleChange>(request.body.toByteArray().decodeToString()))
            else assertTrue(request.body.toByteArray().isEmpty())
            respondOk("""{"couple":"pair","items":[{"id":"id","due":3600,"kind":"text","body":"hello","revision":1}]}""")
        }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            try { api.schedules("other", patch); fail() } catch (e: RequestFailure) { assertEquals(401, e.status) }
            assertEquals(1L, api.schedules("s").items.single().revision)
            assertEquals("id", api.schedules("s", patch).items.single().id)
        }
        assertEquals(2, calls)
    }

    /** 仅一次请求携带两点，不附带本站身份。时间向上取整，服务失败不猜测。 */
    @Test fun routeIsAnonymousAndScoped(): Unit = runTest {
        var calls = 0
        val engine = MockEngine { req ->
            calls++
            assertEquals("router.project-osrm.org", req.url.host)
            assertEquals(URLProtocol.HTTPS, req.url.protocol)
            assertTrue(req.url.encodedPath.endsWith("/120.1,30.0;120.2,31.0"))
            assertNull(req.headers[HttpHeaders.Authorization])
            assertNull(req.headers[HttpHeaders.Cookie])
            when (calls) {
                1 -> respondOk("""{"code":"Ok","routes":[{"duration":60.1}]}""")
                2 -> respondOk("""{"code":"NoRoute","routes":[]}""")
                3 -> respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://other.invalid/"))
                else -> respond("", HttpStatusCode.ServiceUnavailable)
            }
        }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            val a = TravelPoint(120.1, 30.0)
            val b = TravelPoint(120.2, 31.0)
            assertNull(api.driveMinutes(a, b, DriveService.Offline))
            assertEquals(0, calls)
            if (DriveService.configured == DriveService.Offline) {
                // 关闭版本即使收到显式联网意图也不允许外发。
                assertNull(api.driveMinutes(a, b, DriveService.Osrm))
                assertEquals(0, calls)
                return@use
            }
            assertEquals(2, api.driveMinutes(a, b, DriveService.Osrm))
            assertNull(api.driveMinutes(a, b, DriveService.Osrm))
            assertEquals(1, calls)
            repeat(3) {
                val other = Api(storage, StandardTestDispatcher(testScheduler), client)
                assertNull(other.driveMinutes(a, b, DriveService.Osrm))
            }
            assertEquals(4, calls)
        }
    }

    /** 只发送预览过的报价，无操作者与已购记录。旧会话不得发出请求。 */
    @Test fun cottageOrderBindsQuoteAndSession(): Unit = runTest {
        val order = CottageOrder(CottageAction.Buy, item = "Lantern", price = 3, pool = 4)
        val cmd = HabitChange("pair", "op", 3, HabitAction.Cottage, cottage = order)
        val engine = MockEngine { request ->
            assertEquals("/api/v1/habits", request.url.encodedPath)
            val body = codec.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            assertEquals(setOf("couple", "id", "revision", "action", "cottage"), body.keys)
            assertEquals(setOf("kind", "item", "price", "pool"), body.getValue("cottage").jsonObject.keys)
            respondOk("""{"couple":"pair","revision":4,"items":[],"pool":1,"available":2,"habitPoints":7,"chorePoints":0,
                "coupons":{"viewer":"u"},"cottage":{"today":"2026-12-20","catalog":[{"item":"Lantern","price":3}],
                "purchases":[{"id":"op","actor":"u","item":"Lantern","price":3,"at":123}]}}""")
        }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            try { api.changeHabit(cmd, "old"); fail() } catch (e: RequestFailure) { assertEquals(401, e.status) }
            assertTrue(api.changeHabit(cmd, "s").confirmsCottage(cmd))
        }
    }

    /** 购买只上送规则引用，实际分值和持有人取服务端回执。 */
    @Test fun couponWireUsesServerAuthoredDebits(): Unit = runTest {
        val change = codec.decodeFromString<HabitChange>(
            """{"couple":"pair","id":"op","revision":4,"action":"Coupon","coupon":{"kind":"Buy","ruleId":"rule"}}""")
        val engine = MockEngine { request ->
            assertEquals("/api/v1/habits", request.url.encodedPath)
            val body = codec.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            assertEquals(setOf("couple", "id", "revision", "action", "coupon"), body.keys)
            assertEquals(setOf("kind", "ruleId"), body.getValue("coupon").jsonObject.keys)
            respondOk("""{"couple":"pair","revision":5,"items":[],"pool":0,"available":2,"habitPoints":7,"chorePoints":0,
                "coupons":{"viewer":"u","rules":[{"id":"rule","title":"电影","author":"u","cost":5,"approved":true,"closed":false}],
                "tickets":[{"id":"op","ruleId":"rule","buyer":"u","cost":5,"at":123,"gifted":false,
                "state":"Ready","requestedBy":"","endedAt":0}]}}""")
        }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            try { api.changeHabit(change, "old"); fail() } catch (e: RequestFailure) { assertEquals(401, e.status) }
            val book = api.changeHabit(change, "s")
            val wallet = codec.encodeToJsonElement(book).jsonObject.getValue("coupons").jsonObject
            assertEquals("u", wallet.getValue("tickets").jsonArray.single().jsonObject.getValue("buyer").jsonPrimitive.content)
            assertEquals(2L, book.available)
        }
    }

    /** 打卡写入不得上送完成者、分值快照或本机历史。 */
    @Test fun habitsAreBoundToSessionAndUnsupportedIsExplicit(): Unit = runTest {
        val change = HabitChange("pair", "id", 2, HabitAction.Mark, date = "2026-12-18")
        val engine = MockEngine { request ->
            assertEquals("/api/v1/habits", request.url.encodedPath)
            if (request.method == HttpMethod.Get) respondOk("""{"couple":"pair","items":[],"revision":0,"available":0,"pool":0,"chorePoints":0,"habitPoints":0}""")
            else {
                val body = request.body.toByteArray().decodeToString()
                assertEquals(setOf("couple", "id", "revision", "action", "date"), codec.parseToJsonElement(body).jsonObject.keys)
                respond("", HttpStatusCode.NotFound)
            }
        }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            try { api.changeHabit(change, "old"); fail() }
            catch (e: RequestFailure) { assertEquals(401, e.status) }
            assertEquals("pair", api.habits("s").couple)
            try { api.changeHabit(change, "s"); fail() }
            catch (e: RequestFailure) { assertEquals(404, e.status) }
        }
    }

    /** 家务写入不得上送完成者、分值快照或本机历史。 */
    @Test fun choresAreBoundToSessionAndUnsupportedIsExplicit(): Unit = runTest {
        val change = ChoreChange("pair", "id", 2, ChoreAction.Done, date = "2026-12-18")
        val engine = MockEngine { request ->
            assertEquals("/api/v1/chores", request.url.encodedPath)
            if (request.method == HttpMethod.Get) respondOk("""{"couple":"pair","items":[]}""")
            else {
                val body = request.body.toByteArray().decodeToString()
                assertEquals(setOf("couple", "id", "revision", "action", "date"), codec.parseToJsonElement(body).jsonObject.keys)
                respond("", HttpStatusCode.NotFound)
            }
        }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            try { api.changeChore(change, "old"); fail() }
            catch (e: RequestFailure) { assertEquals(401, e.status) }
            assertEquals("pair", api.chores("s").couple)
            try { api.changeChore(change, "s"); fail() }
            catch (e: RequestFailure) { assertEquals(404, e.status) }
        }
    }

    /** 待办只允许当前会话，旧服务不伪造邀请成功，接口不传本机提醒和经期。 */
    @Test fun todosScopeAndLegacyServer(): Unit = runTest {
        val plan = Todo("准备")
        val change = TodoChange("pair", "id", 0, TodoAction.Save, plan)
        var calls = 0
        val engine = MockEngine { request ->
            calls++
            assertEquals("/api/v1/todos", request.url.encodedPath)
            if (request.method == HttpMethod.Get) {
                assertTrue(request.body.toByteArray().isEmpty())
                respondOk("""{"couple":"pair","items":[]}""")
            } else {
                val body = request.body.toByteArray().decodeToString()
                assertEquals(change, codec.decodeFromString<TodoChange>(body))
                assertEquals(setOf("title"),
                    codec.parseToJsonElement(body).jsonObject.getValue("task").jsonObject.keys)
                respond("", HttpStatusCode.NotFound)
            }
        }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            try { api.changeTodo(change, "old"); fail() }
            catch (e: RequestFailure) { assertEquals(401, e.status) }
            assertEquals("pair", api.todos("s").couple)
            try { api.changeTodo(change, "s"); fail() }
            catch (e: RequestFailure) { assertEquals(404, e.status) }
        }
        assertEquals(2, calls)
    }


    /** 日历只允许当前会话，旧服务不伪造邀请成功，接口不传本机提醒和经期。 */
    @Test fun calendarScopeAndLegacyServer(): Unit = runTest {
        val plan = Plan("值班", "2026-12-18", "22:00", "07:00", "UTC")
        val change = CalendarChange("pair", "id", 0, PlanAction.Invite, plan)
        var calls = 0
        val engine = MockEngine { request ->
            calls++
            assertEquals("/api/v1/calendar", request.url.encodedPath)
            if (request.method == HttpMethod.Get) {
                assertTrue(request.body.toByteArray().isEmpty())
                respondOk("""{"couple":"pair","items":[]}""")
            } else {
                val body = request.body.toByteArray().decodeToString()
                assertEquals(change, codec.decodeFromString<CalendarChange>(body))
                assertEquals(setOf("title", "date", "start", "end", "zone"),
                    codec.parseToJsonElement(body).jsonObject.getValue("plan").jsonObject.keys)
                respond("", HttpStatusCode.NotFound)
            }
        }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            try { api.changeCalendar(change, "old"); fail() }
            catch (e: RequestFailure) { assertEquals(401, e.status) }
            assertEquals("pair", api.calendar("s").couple)
            try { api.changeCalendar(change, "s"); fail() }
            catch (e: RequestFailure) { assertEquals(404, e.status) }
        }
        assertEquals(2, calls)
    }

    /** 读取不带地点，禁止跨会话提交。 */
    @Test fun placeRequiresSameLogin(): Unit = runTest {
        val patch = PlaceChange("pair", "tx", 0, "家")
        val engine = MockEngine { request ->
            assertEquals("/api/v1/finance/places", request.url.encodedPath)
            if (request.method == HttpMethod.Post)
                assertEquals(patch, codec.decodeFromString<PlaceChange>(request.body.toByteArray().decodeToString()))
            else assertTrue(request.body.toByteArray().isEmpty())
            respondOk("""{"couple":"pair","items":[]}""")
        }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            try { api.places("old", patch); fail("跨会话提交") }
            catch (e: RequestFailure) { assertEquals(401, e.status) }
            assertTrue(api.places("s").items.isEmpty())
            assertEquals("pair", api.places("s", patch).couple)
        }
    }

    /** 读取不能携带本机内容，提交只使用打开时的登录会话。 */
    @Test fun jarRequestsRequireSameSession(): Unit = runTest {
        val patch = JarPatch("pair", 0, listOf(JarItem("id", "me", JarKind.Open, name = "计划", amount = 1, currency = "CNY")))
        var calls = 0
        val engine = MockEngine { request ->
            calls++
            assertEquals("/api/v1/finance/jars", request.url.encodedPath)
            if (request.method == HttpMethod.Post)
                assertEquals(patch, codec.decodeFromString<JarPatch>(request.body.toByteArray().decodeToString()))
            else assertTrue(request.body.toByteArray().isEmpty())
            respondOk("""{"couple":"pair","history":["id"],"items":[{"id":"id","user":"me","kind":"Open","name":"计划","amount":1,"currency":"CNY"}]}""")
        }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            try {
                api.jars("old", patch)
                fail("跨会话提交")
            } catch (e: RequestFailure) { assertEquals(401, e.status) }
            assertEquals(patch.items, api.jars("s").items)
            assertEquals(patch.items, api.jars("s", patch).items)
        }
        assertEquals(2, calls)
    }

    /** 读取不能携带本机内容，提交只使用打开时的登录会话。 */
    @Test fun assetRequestsRequireSameSession(): Unit = runTest {
        val patch = AssetChange("pair", "a", 0, listOf(AssetEntry("id", AssetAction.Classify, AccountKind.Bank)))
        var calls = 0
        val engine = MockEngine { request ->
            calls++
            assertEquals("/api/v1/finance/assets", request.url.encodedPath)
            if (request.method == HttpMethod.Post)
                assertEquals(patch, codec.decodeFromString<AssetChange>(request.body.toByteArray().decodeToString()))
            else assertTrue(request.body.toByteArray().isEmpty())
            respondOk("""{"couple":"pair","books":{"a":[{"id":"id","action":"Classify","kind":"Bank"}]}}""")
        }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            try {
                api.assets("old", patch)
                fail("跨会话提交")
            } catch (e: RequestFailure) { assertEquals(401, e.status) }
            assertEquals(patch.entries, api.assets("s").books["a"])
            assertEquals(patch.entries, api.assets("s", patch).books["a"])
        }
        assertEquals(2, calls)
    }

    /** 导入与撤销沿用旧路由，同账号其他会话也不能代为提交。 */
    @Test fun billImportAndUndoAreBoundToTheOpeningSession(): Unit = runTest {
        val input = TransactionInput(accountId = "own", txType = "expense", amountCents = 550,
            category = "餐饮", note = "合成商户", occurredAt = 1764588870)
        var calls = 0
        val engine = MockEngine { request ->
            calls++
            when (request.method) {
                HttpMethod.Post -> {
                    assertEquals("/api/v1/finance/transactions", request.url.encodedPath)
                    assertEquals(input, codec.decodeFromString<TransactionInput>(request.body.toByteArray().decodeToString()))
                    respondOk("""{"id":"tx","couple_id":"pair","account_id":"own","operator_id":"me"}""")
                }
                HttpMethod.Delete -> {
                    assertEquals("/api/v1/finance/transactions/tx", request.url.encodedPath)
                    respondOk("""{"deleted":true,"id":"tx"}""")
                }
                else -> error("不应发起其他请求")
            }
        }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            for (deleting in listOf(true, false)) {
                try {
                    if (deleting) api.undoImport("other", "tx") else api.importTransaction("other", input)
                    fail("切换会话后应停止")
                } catch (rejected: RequestFailure) {
                    assertEquals(401, rejected.status)
                }
            }
            assertEquals("tx", api.importTransaction("s", input).id)
            assertEquals("tx", api.undoImport("s", "tx").id)
            assertEquals(2, calls)
        }
    }

    /** 票据只经专用路由，查询与修改画像不能复用其他会话。 */
    @Test fun privateCommandsUseDedicatedVersionedRoutes(): Unit = runTest {
        val request = BotRequest("pair", messageKey(), BotAction.Ask, BotIdentity.Zhang,
            text = "/记账", images = listOf("filtered"))
        var calls = 0
        val engine = MockEngine { req ->
            calls++
            when (req.url.encodedPath) {
                "/api/v1/chat/bot" -> {
                    if (req.method == HttpMethod.Post) {
                        assertEquals("2", req.headers["X-Loomi-AI"])
                        assertEquals(request, codec.decodeFromString<BotRequest>(req.body.toByteArray().decodeToString()))
                        respondOk("""{"status":"draft","bot":"zhang","draft":{"id":"draft","kind":"ledger","version":1}}""")
                    } else {
                        assertEquals("pair", req.url.parameters["couple"])
                        respondOk("""{"status":"idle"}""")
                    }
                }
                "/api/v1/bots/profiles" -> {
                    assertEquals(HttpMethod.Post, req.method)
                    assertEquals(TraitEdit("pair", "mine", ""),
                        codec.decodeFromString<TraitEdit>(req.body.toByteArray().decodeToString()))
                    respondOk("""{"rows":null}""")
                }
                "/api/v1/bots/weekly" -> {
                    assertEquals(HttpMethod.Get, req.method)
                    assertEquals("pair", req.url.parameters["couple"])
                    respondOk("""{"rows":[{"id":"w","title":"周报","body":"最近七天","created_at":123}]}""")
                }
                else -> error("指令不允许进入普通消息队列")
            }
        }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            try {
                api.bot("other", "pair", request)
                fail("必须绑定本会话")
            } catch (error: RequestFailure) {
                assertEquals(401, error.status)
            }
            assertEquals(BotStatus.Idle, api.bot("s", "pair").status)
            assertEquals(BotKind.Ledger, api.bot("s", "pair", request).draft?.kind)
            assertTrue(api.botTraits("s", "pair", TraitEdit("pair", "mine", "")).isEmpty())
            assertEquals(123L, api.botReports("s", "pair").single().createdAt)
            assertEquals(4, calls)
        }
    }

    /** 旧服务不支持增强指令时，只允许单次请求独立路由。 */
    @Test fun privateBotNeverFallsBackAfter404(): Unit = runTest {
        var calls = 0
        val engine = MockEngine { request ->
            calls++
            assertEquals("/api/v1/chat/bot/private", request.url.encodedPath)
            respond("""{"error":"missing"}""", HttpStatusCode.NotFound)
        }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            try {
                api.privateBot("s", BotRequest("pair", messageKey(), BotAction.Read, BotIdentity.Ji, "/问 心愿"))
                fail("应提示旧服务")
            } catch (error: RequestFailure) { assertEquals(404, error.status) }
            assertEquals(1, calls)
        }
    }

    /** 点击引用才读取详情，提交不携带源记录、金额或媒体，换号后禁发。 */
    @Test fun liveReferenceSendsOnlyIdentifiersAndCaption(): Unit = runTest {
        var calls = 0
        val engine = MockEngine { request ->
            calls++
            assertEquals("/api/v1/chat/links", request.url.encodedPath)
            if (request.method == HttpMethod.Get) {
                assertEquals("pair", request.url.parameters["couple"])
                assertEquals("transaction", request.url.parameters["source"])
                assertEquals("tx", request.url.parameters["id"])
            } else {
                val data = codec.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                assertEquals(setOf("couple", "source", "id", "request", "caption"), data.keys)
                assertEquals("午饭", data.getValue("caption").jsonPrimitive.content)
            }
            respondOk("""{"rows":[{"id":"tx","label":"餐饮","detail":"账户","media":"","stamp":1}]}""")
        }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            val link = SendLink("pair", "transaction", "tx", "retry", "午饭")
            assertEquals("餐饮", api.chatLinks("s", "pair", "transaction", "tx", 0).single().label)
            api.sendLink("s", link)
            try {
                api.sendLink("other", link)
                fail("不应跨会话发送引用")
            } catch (error: RequestFailure) {
                assertEquals(401, error.status)
            }
            assertEquals(2, calls)
        }
    }

    @Test fun cumulativeReadingOnlySendsTheSequenceInTheExpectedSession(): Unit = runTest {
        var calls = 0
        val engine = MockEngine { request ->
            calls++
            assertEquals(HttpMethod.Post, request.method)
            assertEquals("/api/v1/chat/read", request.url.encodedPath)
            assertEquals("""{"seq":1000}""", request.body.toByteArray().decodeToString())
            respondOk("""{"seq":1000}""")
        }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            try {
                api.readInSession(1, "other-session")
                fail("不应跨会话提交进度")
            } catch (error: RequestFailure) {
                assertEquals(401, error.status)
            }
            assertEquals(1000L, api.readInSession(1000, "s").seq)
            assertEquals(1, calls)
        }
    }

    /** 两个接口的查询、取消、已读只发送操作和请求编号，不带原文或令牌。 */
    @Test fun taskOperationsContainOnlyRequestIdAndAction(): Unit = runTest {
        val actions = mutableListOf<String>()
        val engine = MockEngine { request ->
            val body = codec.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            assertEquals(setOf("action", "request_id"), body.keys)
            assertEquals("q", body.getValue("request_id").jsonPrimitive.content)
            actions.add(body.getValue("action").jsonPrimitive.content)
            respondOk("""{"tasks":[{"request_id":"q","feature":"ask","parts":[{"scope":"ask","status":"done","result_id":"r"}]}]}""")
        }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            for (action in listOf("status", "cancel", "ack")) {
                val data = api.lifeAI("s", LifeRequest(action, requestId = "q"))
                assertEquals("q", data.tasks.single().requestId)
            }
            for (action in listOf(BillAction.Status, BillAction.Cancel, BillAction.Ack)) {
                val data = api.billAnalysis("s", BillRequest(action, requestId = "q"))
                assertEquals("r", data.tasks.single().parts.single().resultId)
            }
        }
        assertEquals(listOf("status", "cancel", "ack", "status", "cancel", "ack"), actions)
    }

    /** 月存计划使用整数分，收藏状态在历史刷新时保留。 */
    @Test fun lifeMonthlyPlanAndFavorite(): Unit = runTest {
        val engine = MockEngine { request ->
            val body = codec.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            assertEquals(3800L, body.getValue("monthly_cents").jsonPrimitive.long)
            respondOk("""{"drafts":[{"id":"d","feature":"date","monthly_cents":3800,"favorite":true}]}""")
        }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            val draft = api.lifeAI("s", LifeRequest("save", id = "d", monthlyCents = 3800)).drafts.single()
            assertTrue(draft.favorite)
            assertEquals(3800L, draft.monthlyCents)
        }
    }

    /** 识别草稿与多笔记录须随会话原子提交，金额使用整数分。 */
    @Test fun lifeAIEntries(): Unit = runTest {
        val engine = MockEngine { request ->
            assertEquals("/api/v1/life-ai/entries", request.url.encodedPath)
            assertEquals(HttpMethod.Post, request.method)
            val body = codec.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            assertEquals("draft", body.getValue("id").jsonPrimitive.content)
            val first = body.getValue("entries").jsonArray.single().jsonObject
            assertEquals(128L, first.getValue("amount_cents").jsonPrimitive.long)
            respondOk("""{"ok":true}""")
        }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            assertTrue(api.lifeEntries("s", "draft", listOf(TransactionInput(amountCents = 128))).ok)
        }
    }

    /** 新会话不能复用上一位用户的预览，协议必须保留照片、来源和草稿归属。 */
    @Test fun lifeAIPreview(): Unit = runTest {
        val engine = MockEngine { request ->
            assertEquals("/api/v1/life-ai", request.url.encodedPath)
            assertEquals("2", request.headers["X-Loomi-AI"])
            assertEquals(HttpMethod.Post, request.method)
            val raw = codec.parseToJsonElement(request.body.toByteArray().decodeToString())
            assertEquals(codec.parseToJsonElement(
                """{"action":"preview","feature":"memoir","ids":["p"],"images":["test"]}"""), raw)
            respondOk("""{"enabled":true,"auto_chat":true,"preview":"摘要","token":"once",
                "sources":[{"id":"p","kind":"photo","label":"春游"}],
                "drafts":[{"id":"d","feature":"memoir","created_at":12,"owner":true,"photos":["p"]}]}""")
        }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            val request = LifeRequest("preview", "memoir", ids = listOf("p"), images = listOf("test"))
            val state = api.lifeAI("s", request)
            assertTrue(state.autoChat)
            assertTrue(state.drafts.single().owner)
            assertEquals(12L, state.drafts.single().createdAt)
            assertEquals("p", state.sources.single().id)
            assertEquals("once", state.token)
            try {
                api.lifeAI("other", request)
                fail("应拒绝跨会话请求")
            } catch (failure: RequestFailure) {
                assertEquals(401, failure.status)
            }
            assertEquals(1, engine.requestHistory.size)
        }
    }

    /** 敏感请求必须绑定最初会话，仅传确认过的参数，并兼容历史记录省略的字段。 */
    @Test fun billAnalysisBindsSessionAndSeparateConsent(): Unit = runTest {
        val engine = MockEngine { request ->
            assertEquals("/api/v1/finance/analysis", request.url.encodedPath)
            assertEquals("2", request.headers["X-Loomi-AI"])
            assertEquals(HttpMethod.Post, request.method)
            val raw = request.body.toByteArray().decodeToString()
            val json = codec.parseToJsonElement(raw).jsonObject
            assertEquals("confirm", json.getValue("action").jsonPrimitive.content)
            assertEquals("r", json.getValue("report_id").jsonPrimitive.content)
            assertEquals("once", json.getValue("token").jsonPrimitive.content)
            assertTrue(json.getValue("details").jsonPrimitive.boolean)
            respondOk("""{"enabled":true,"reports":[{"id":"r","group_id":"g","pending_delete":true}]}""")
        }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            val command = BillRequest(BillAction.Confirm, reportId = "r", details = true, token = "once")
            val result = api.billAnalysis("s", command)
            assertTrue(result.enabled)
            assertTrue(result.reports.single().pendingDelete)
            assertEquals("g", result.reports.single().groupId)
            assertTrue(result.reports.single().questions.isEmpty())
            try {
                api.billAnalysis("other", command)
                fail("跨会话请求必须在发送前拒绝")
            } catch (error: RequestFailure) {
                assertEquals(401, error.status)
            }
            assertEquals(1, engine.requestHistory.size)
        }
    }

    /** 保护存储解密后的原件和缩略图直接生成与文件上传一致的 multipart。 */
    @Test fun generatedGifMultipartNeverExposesStorageKey(): Unit = runTest {
        val id = messageKey()
        val bytes = "GIF89a-test-only;".encodeToByteArray()
        val thumb = "jpeg-memory".encodeToByteArray()
        val part = PreparedMedia("gif:$id", name = "photo.gif", mime = "image/gif", kind = "image",
            sizeBytes = bytes.size.toLong())
        val result = ChatAttachment("raw", "thumb", "image", part.name, part.mime, part.sizeBytes)
        val engine = MockEngine { request ->
            val raw = request.body.toByteArray().decodeToString()
            assertTrue(raw.indexOf("jpeg-memory") >= 0 && raw.indexOf("GIF89a-test-only;") > raw.indexOf("jpeg-memory"))
            assertTrue(raw.contains("image/gif") && raw.contains("image/jpeg"))
            assertFalse(raw.contains("gif:$id"))
            respondOk(codec.encodeToString(result))
        }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            val progress = mutableListOf<Int>()
            assertEquals(result, api.uploadGif(part, "pair", id, "s", bytes, thumb) { progress.add(it) })
            assertEquals(100, progress.last())
            try {
                api.uploadGif(part, "pair", id, "s", bytes, ByteArray(524289)) {}
                fail("oversize thumbnail")
            } catch (_: IllegalArgumentException) { }
        }
    }

    /** 签名已经完成，下载响应返回前撤回。不得重新创建已删除的暂存路径。 */
    @Test fun recalledStageCannotBeRecreatedByDelayedResponse(): Unit = runTest {
        val dir = File("../../../temp/s04-${messageKey()}").apply { mkdirs() }
        val target = File(dir, "photo.bin")
        var removed = false
        var wrote = false
        val engine = MockEngine { request ->
            when (request.url.encodedPath) {
                "/api/v1/media/sign/photo" -> respondOk("""{"url":"/api/v1/media/download/photo?signature=test","expires_at":1}""")
                "/api/v1/media/download/photo" -> {
                    assertTrue(MediaUse.revoke(target))
                    assertTrue(dir.list().orEmpty().isEmpty())
                    removed = true
                    respondOk("late")
                }
                else -> error("unexpected request")
            }
        }
        try {
            HttpClient(engine).use { client ->
                val api = Api(storage, StandardTestDispatcher(testScheduler), client)
                try {
                    MediaUse.cached(dir, "photo") { staging ->
                        api.downloadAttachment("photo", staging, "s") { if (staging.isFile) wrote = true }
                        wrote = staging.isFile
                    }
                    fail("撤回后不能发布")
                } catch (_: IOException) { /* 已被撤回的路径不存在。 */ }
                catch (_: IllegalStateException) { /* 已被撤销的借用。 */ }
            }
            assertTrue(removed)
            assertFalse(wrote)
            assertTrue(dir.list().orEmpty().isEmpty())
        } finally { dir.deleteRecursively() }
    }

    /** 按 Go 解析顺序核对真实 multipart 字节，验证进度、文件名和首次分片序号。 */
    @Test fun attachmentMultipartSendsMetaThumbnailThenOriginal() = runTest {
        val attachment = ChatAttachment("media", "thumb", "file", "文档.pdf", "application/pdf", 4096)
        val dir = kotlin.io.path.createTempDirectory().toFile()
        val key = messageKey()
        val source = File(dir, "local.bin").apply { writeBytes(ByteArray(4096) { 65 }) }
        val thumb = File(dir, "small.jpg").apply { writeText("sample-thumb") }
        val pick = PreparedMedia(source.path, thumb.path, attachment.name, attachment.mime, "file", source.length())
        val calls = mutableListOf<String>()
        val engine = MockEngine { request ->
            val path = request.url.encodedPath.removePrefix("/api/v1/")
            calls.add(path)
            assertEquals("Bearer old-access", request.headers[HttpHeaders.Authorization])
            val raw = request.body.toByteArray().decodeToString()
            when (path) {
                "chat/media" -> {
                    val tags = listOf("name=meta", "name=thumb", "name=file").map { raw.replace("\"", "").indexOf(it) }
                    assertTrue(tags.first() >= 0 && tags[0] < tags[1] && tags[1] < tags[2])
                    assertTrue(raw.contains("\"part_index\":0") && raw.contains("文档.pdf"))
                    assertTrue(raw.contains("sample-thumb") && raw.contains("A".repeat(4096)))
                    assertFalse(raw.contains(source.path))
                    respondOk(codec.encodeToString(attachment))
                }
                "chat/media/send" -> {
                    val json = codec.parseToJsonElement(raw).jsonObject
                    assertEquals("media", json.getValue("media_ids").jsonArray.single().jsonPrimitive.content)
                    assertEquals(key, json.getValue("message").jsonObject.getValue("client_msg_id").jsonPrimitive.content)
                    respondOk(codec.encodeToString(Message(id = "id", msgType = "markdown",
                        attachmentsJson = codec.encodeToString(listOf(attachment)))))
                }
                "chat/media/cancel" -> respondOk("""{"ok":true}""")
                "media/sign/media" -> respondOk("""{"url":"/api/v1/media/download/media?signature=test","expires_at":1}""")
                "media/download/media" -> respondOk("A".repeat(4096))
                else -> error("unexpected request")
            }
        }
        try {
            HttpClient(engine).use { client ->
                val api = Api(storage, StandardTestDispatcher(testScheduler), client)
                val progress = mutableListOf<Int>()
                val uploaded = api.uploadAttachment(pick, "pair", key, 0, "s") { progress.add(it) }
                assertEquals(100, progress.last())
                val msg = api.sendAttachments("pair", Outgoing(key, "file", mediaId = uploaded.mediaId),
                    listOf(uploaded.mediaId), "s")
                assertEquals(listOf(attachment), msg.chatAttachments())
                assertEquals(listOf("chat/media", "chat/media/send"), calls)
                val target = File(dir, "received.bin")
                api.downloadAttachment(uploaded.mediaId, target, "s") { progress.add(it) }
                assertArrayEquals(source.readBytes(), target.readBytes())
                assertEquals(100, progress.last())
                api.cancelAttachments("pair", messageKey(), "s")
                assertEquals("chat/media/cancel", calls.last())
            }
        } finally { dir.deleteRecursively() }
    }

    /** 续期前已切换登录，即使是同一用户也不能带新令牌给旧连接授权。 */
    @Test fun previousSocketCannotRenewAfterLoginChange(): Unit = runTest {
        val original = initial.copy(expiresAt = now() + 15)
        storage.save(original.copy(sessionId = "new"))
        HttpClient(MockEngine { error("must not send any HTTP request") }).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            try {
                api.maintainVoice("old", "pair", original)
                fail()
            } catch (failure: RequestFailure) {
                assertEquals(401, failure.status)
            }
            assertEquals("new", storage.session.value?.sessionId)
        }
    }

    /** 用虚拟时间跨两次原截止，令牌只走 HTTP 授权头，结束后不再续期。 */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun voiceLeaseUsesCurrentRotatedBearerAcrossDeadlines(): Unit = runTest {
        val start = now()
        val original = initial.copy(expiresAt = start + 900)
        storage.save(original)
        var renewals = 0
        var exchanges = 0
        val engine = MockEngine(MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(testScheduler)
            addHandler { request ->
                when (request.url.encodedPath) {
                    "/api/v1/auth/refresh" -> {
                        exchanges++
                        respondOk(codec.encodeToString(original.copy(accessToken = "updated$exchanges",
                            expiresAt = start + testScheduler.currentTime / 1000 + 900)))
                    }
                    "/api/v1/ws/voice" -> {
                        renewals++
                        assertEquals("Bearer updated$renewals", request.headers[HttpHeaders.Authorization])
                        assertEquals("""{"couple":"pair","connection":"socket"}""", request.body.toByteArray().decodeToString())
                        respondOk("""{"expires_at":${storage.session.value!!.expiresAt}}""")
                    }
                    else -> error("unexpected route")
                }
            }
        })
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            val job = backgroundScope.launch {
                api.maintainVoice("socket", "pair", original) { start + testScheduler.currentTime / 1000 }
            }
            advanceTimeBy(750000)
            assertEquals(0, renewals)
            advanceTimeBy(1050000)
            assertEquals(2, renewals)
            assertEquals(2, exchanges)
            assertTrue(job.isActive)
            job.cancel()
            advanceTimeBy(1000000)
            assertEquals(2, renewals)
        }
    }

    private val initial = Session(User("u"), "s", "old-access", "old-refresh", Long.MAX_VALUE)
    private val storage = object : Vault {
        override val session = MutableStateFlow<Session?>(initial)
        override suspend fun save(session: Session?) { this.session.value = session }
        override suspend fun passphrase(): ByteArray = error("unused")
        override suspend fun deviceId(): String = "device"
    }

    @Test fun healthInvalidationIsBoundToActiveConnectionAndCarriesNoPayload() {
        val member = Membership("me", Couple(id = "pair", status = "active"))
        val change = codec.decodeFromString<Envelope>("""{"type":"cycle.changed"}""")
        assertEquals(Envelope("cycle.changed", couple_id = "pair"), change.forConnection(member))
        assertEquals(change, change.forConnection(Membership()))
        val foreign = change.copy(couple_id = "another")
        assertEquals(foreign, foreign.forConnection(member))
        val chat = Envelope("chat.message")
        assertEquals(chat, chat.forConnection(member))
    }

    @Test fun profileAndHealthWritesAreBoundToTheCurrentSession() = runTest {
        val engine = MockEngine { request ->
            assertEquals("Bearer old-access", request.headers[HttpHeaders.Authorization])
            val body = request.body.toByteArray().decodeToString()
            when (request.url.encodedPath) {
                "/api/v1/profile/gender" -> {
                    assertEquals("""{"gender":"female"}""", body)
                    respondOk("""{"id":"u","gender":"female"}""")
                }
                "/api/v1/cycle" -> {
                    val data = codec.parseToJsonElement(body).jsonObject
                    assertEquals(setOf("owner_id","revision","periods","days","paused"), data.keys)
                    respondOk("""{"revision":1,"periods":[],"days":[],"paused":false,"sharing":false}""")
                }
                else -> error("Unexpected endpoint")
            }
        }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            try {
                api.setGender("male", "old-session")
                fail("must not send a stale confirmation")
            } catch (e: RequestFailure) { assertEquals(401, e.status) }
            assertTrue(engine.requestHistory.isEmpty())
            api.setGender("female", initial.sessionId)
            assertEquals("female", storage.session.value?.user?.gender)
            val result = api.saveCycle(CycleUpdate("u", 0, emptyList(), emptyList(), false), initial.sessionId)
            assertEquals(1L, result.revision)
        }
    }

    @Test fun cyclePreviewIsSeparateFromConsentAndUsesScopedContract() = runTest {
        val scope = CycleScope(listOf(CycleField.Note, CycleField.Pain), CycleHistory.Last3, "", 480)
        val signed = ShareCycle("u", "pair", 8, true, scope)
        val paths = mutableListOf<String>()
        val engine = MockEngine { request ->
            assertEquals("2", request.headers["X-Loomi-Cycle"])
            val path = request.url.encodedPath.removePrefix("/api/v1/")
            paths.add(path)
            val json = """{"authorized":true,"periods":[],"fields":["pain","note"],"days":[{"date":"2026-02-28","pain":0,"note":"示例"}],"visible_from":"2026-02-01","clipped_start":false}"""
            when (path) {
                "cycle/share/preview" -> {
                    assertEquals(HttpMethod.Put, request.method)
                    val data = codec.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                    assertFalse(data.containsKey("notes_confirmed"))
                    assertEquals("", data.getValue("scope").jsonObject.getValue("start").jsonPrimitive.content)
                    respondOk(json)
                }
                "cycle/share" -> {
                    assertTrue(codec.parseToJsonElement(request.body.toByteArray().decodeToString())
                        .jsonObject.getValue("notes_confirmed").jsonPrimitive.boolean)
                    respondOk(codec.encodeToString(CycleBook(revision = 9, sharing = true, scope = scope)))
                }
                "cycle/partner" -> respondOk(json)
                else -> error("unexpected endpoint")
            }
        }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            val preview = api.previewCycle(signed, "s")
            assertEquals(listOf("cycle/share/preview"), paths)
            assertEquals(0, preview.days.single().pain)
            assertEquals(scope, api.shareCycle(signed.copy(notesConfirmed = true), "s").scope)
            assertEquals(preview, api.partnerCycle("s"))
        }
    }

    @Test fun calendarPreviewSendsOnlySelectedKeysAndNeverQueuesDetails() = runTest {
        val input = CycleCardSelection("pair", "u", "2026-05-10", listOf("pain"), 480)
        val card = CycleCard("u", input.date, listOf(CycleCardItem("pain", "2 / 10")), true)
        val paths = mutableListOf<String>()
        val engine = MockEngine { req ->
            val path = req.url.encodedPath.substringAfter("/cycle/chat/")
            paths.add(path)
            assertEquals(HttpMethod.Post, req.method)
            assertEquals("Bearer old-access", req.headers[HttpHeaders.Authorization])
            assertEquals("2", req.headers["X-Loomi-Cycle"])
            val body = req.body.toByteArray().decodeToString()
            assertFalse(body.contains("2 / 10"))
            when (path) {
                "preview" -> {
                    assertEquals(input, codec.decodeFromString<CycleCardSelection>(body))
                    respondOk(codec.encodeToString(PendingCycleCard(input, card, "example")))
                }
                "send" -> {
                    assertEquals("", codec.decodeFromString<CycleCardSend>(body).contentMd)
                    respondOk("""{"cycle_card":1,"content_md":"[日历卡片]","id":"m"}""")
                }
                "cards" -> respondOk(codec.encodeToString(CycleCardBatch(mapOf("m" to card,
                    "discard" to card, "bad" to card.copy(items = listOf(CycleCardItem("note", "x")))))))
                else -> error("unexpected path")
            }
        }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            try {
                api.previewCycleCard(input.copy(fields = listOf("note")), "s")
                fail("notes cannot be sent")
            } catch (_: IllegalArgumentException) { assertTrue(paths.isEmpty()) }
            val pending = api.previewCycleCard(input, "s")
            assertEquals(listOf("preview"), paths)
            assertEquals(card, pending.card)
            val msg = api.sendCycleCard(CycleCardSend(input, pending.token, messageKey(), ""), "s")
            assertEquals(1, msg.cycleCard)
            assertFalse(codec.encodeToString(msg).contains("2 / 10"))
            val reply = api.cycleCards(CycleCardQuery("pair", listOf("m", "bad")), "s")
            assertEquals(mapOf("m" to card), reply.cards)
        }
    }

    @Test fun basemapRequiresAuthenticatedRequestToLoomi() = runTest {
        val engine = MockEngine { request ->
            assertEquals(HttpMethod.Get, request.method)
            assertEquals("$BASE/api/v1/meta/basemap", request.url.toString())
            assertEquals("Bearer old-access", request.headers[HttpHeaders.Authorization])
            respondOk("""{"key":"test-tile-value"}""")
        }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            assertEquals("test-tile-value", api.basemapKey())
        }
    }

    @Test fun bearer401RotatesOnceAndReplaysOnlyOriginalWrite() = runTest {
        val paths = mutableListOf<String>()
        val sent = Outgoing(messageKey(), "markdown", "你好")
        val engine = MockEngine { request ->
            val path = request.url.encodedPath
            paths.add(path)
            assertEquals(HttpMethod.Post, request.method)
            val raw = request.body.toByteArray().decodeToString()
            val auth = request.headers[HttpHeaders.Authorization]
            if (path == "/api/v1/auth/refresh") {
                assertNull(auth)
                assertEquals(setOf("device_id", "refresh_token"), codec.parseToJsonElement(raw).jsonObject.keys)
                assertEquals("old-refresh", codec.decodeFromString<Credentials>(raw).refreshToken)
                respondOk(codec.encodeToString(initial.copy(accessToken = "new-access", refreshToken = "new-refresh")))
            } else {
                assertEquals("/api/v1/chat/messages", path)
                assertEquals(sent, codec.decodeFromString<Outgoing>(raw))
                if (auth == "Bearer old-access") respond("{}", HttpStatusCode.Unauthorized)
                else {
                    assertEquals("Bearer new-access", auth)
                    respondOk(codec.encodeToString(Message("m", clientMsgId = sent.clientMsgId, seq = 2)))
                }
            }
        }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            assertEquals(2L, api.send(sent).seq)
            assertEquals(listOf("/api/v1/chat/messages", "/api/v1/auth/refresh", "/api/v1/chat/messages"), paths)
            assertEquals("new-refresh", storage.session.value?.refreshToken)
        }
    }

    @Test fun partnerIntegerFlagsAndMissingPairMatchServer() = runTest {
        val engine = MockEngine { request ->
            assertEquals("Bearer old-access", request.headers[HttpHeaders.Authorization])
            when (request.url.encodedPath) {
                "/api/v1/couple" -> respond("{}", HttpStatusCode.NotFound)
                "/api/v1/presence/partner" -> {
                    assertEquals("2", request.headers["X-Loomi-Location"])
                    respondOk("""{"user_id":"p","dnd_enabled":1,"is_charging":0,"latitude":null}""")
                }
                "/api/v1/chat/messages" -> {
                    assertEquals("94", request.url.parameters["after_seq"])
                    respondOk("[]")
                }
                else -> error("Unexpected path")
            }
        }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            assertEquals(Couple(), api.couple())
            assertEquals(1, api.partner()?.dndEnabled)
            assertTrue(api.history(94).isEmpty())
        }
    }

    /** 新动作不与旧版自动分享同名。旧服务未声明能力时解析为关闭。 */
    @Test fun privateReviewUsesDistinctWireActions(): Unit = runTest {
        val engine = MockEngine { request ->
            val json = codec.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            val action = json.getValue("action").jsonPrimitive.content
            assertTrue(action in listOf("private_preview", "private_confirm", "share"))
            assertEquals("2", request.headers["X-Loomi-AI"])
            assertFalse(json.containsKey("budget"))
            respondOk("""{"private_preview":true,"reports":[{"private":true,"published":true}]}""")
        }
        HttpClient(engine).use { client ->
            val api = Api(storage, StandardTestDispatcher(testScheduler), client)
            for (action in listOf(BillAction.PrivatePreview, BillAction.PrivateConfirm, BillAction.Share)) {
                val result = api.billAnalysis("s", BillRequest(action))
                assertTrue(result.privatePreview && result.reports.single().privateReview && result.reports.single().published)
            }
        }
        assertFalse(codec.decodeFromString<BillSnapshot>("""{"auto_chat":true}""").privatePreview)
    }
}
