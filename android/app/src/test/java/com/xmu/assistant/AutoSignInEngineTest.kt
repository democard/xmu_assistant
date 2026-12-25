package com.xmu.assistant

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakePushGateway(
    var code: String? = "0042",
    var discarded: Boolean = false,
) : NumberPushGateway {
    val discardedIds = mutableListOf<String>()
    override fun start() = Unit
    override fun close() = Unit
    override fun refreshSession(expectedStudentId: String?) = Unit
    override fun getCode(rollcallId: Any?, courseId: Any?): String? = code
    override fun isDiscarded(rollcallId: Any?, courseId: Any?): Boolean = discarded
    override fun discard(rollcallId: Any?, courseId: Any?) {
        discarded = true
        discardedIds += rollcallId.toString()
    }
    override fun status() = NumberPushStatus()
}

class AutoSignInEngineTest {
    private fun numberEvent(id: String = "9001", courseId: String = "101") =
        RollcallEvent(id = id, courseTitle = "高等数学", teacher = "老师", type = "数字签到", status = "未签", courseId = courseId)

    private fun radarEvent(id: String = "r1", courseId: String = "101") =
        RollcallEvent(id = id, courseTitle = "线性代数", teacher = "老师", type = "雷达签到", status = "未签", courseId = courseId)

    private fun attendanceJson(rows: List<Pair<String?, String>>): JSONObject {
        val arr = org.json.JSONArray()
        rows.forEach { (rollcallStatus, topStatus) ->
            arr.put(JSONObject().put("rollcall_status", rollcallStatus).put("status", topStatus))
        }
        return JSONObject().put("student_rollcalls", arr)
    }

    @Test
    fun `attendance parser counts only rollcall_status on_call_fine and handles nested data`() {
        val payload = attendanceJson(
            listOf(
                "on_call_fine" to "on_call",
                "on_call_fine" to "absent",
                "on_call" to "on_call",
                "absent" to "on_call_fine",
            ),
        )
        // 顶层 status 不能误导计数：只有 2 条 rollcall_status 为 on_call_fine
        assertEquals(AttendanceCount(2, 4), parseSignedAttendance(payload))
        val nested = JSONObject().put("data", payload)
        assertEquals(AttendanceCount(2, 4), parseSignedAttendance(nested))
        assertNull(parseSignedAttendance(JSONObject().put("student_rollcalls", org.json.JSONArray())))
        assertNull(parseSignedAttendance(JSONObject()))
    }

    @Test
    fun `parse coordinates and radar lines validate ranges and keep remarks`() {
        assertEquals(24.1234 to 118.1234, parseCoordinates("24.1234 118.1234"))
        assertEquals(24.1234 to 118.1234, parseCoordinates("24.1234,118.1234"))
        assertThrows(IllegalArgumentException::class.java) { parseCoordinates("95,118") }
        assertThrows(IllegalArgumentException::class.java) { parseCoordinates("24,185") }
        assertThrows(IllegalArgumentException::class.java) { parseCoordinates("NaN,118") }
        assertThrows(IllegalArgumentException::class.java) { parseCoordinates("24,118,extra") }

        val parsed = parseRadarLocations(
            """
            # 主楼群
            24.4345,118.0982,文宣楼 B302

            24.51 118.11 翔安校区
            """.trimIndent(),
        )
        assertEquals(2, parsed.size)
        assertEquals("文宣楼 B302", parsed[0].remark)
        assertEquals("翔安校区", parsed[1].remark)
        assertEquals(parsed, formatRadarLocations(parsed).let(::parseRadarLocations))
        val error = assertThrows(IllegalArgumentException::class.java) {
            parseRadarLocations("24.4,118.1,ok\n91,118,bad")
        }
        assertTrue(error.message!!.contains("第 2 行"))
    }

    @Test
    fun `wait mode none returns immediately and polls every 5s until threshold`() {
        var fakeNow = 0L
        val sleeps = mutableListOf<Long>()
        val settings = RollcallSettings(
            waitBeforeAnswerMode = WAIT_BEFORE_ANSWER_COUNT,
            waitBeforeAnswerCount = 3,
        )
        val answers = listOf(AttendanceCount(1, 40), AttendanceCount(2, 40), AttendanceCount(3, 40), null)
        var fetchIndex = 0
        val result = waitForClassmates(
            attendanceFetcher = {
                if (fetchIndex < answers.size - 1) answers[fetchIndex].also { fetchIndex++ }
                else AttendanceCount(3, 40)
            },
            rollcallId = "9001",
            settings = settings,
            nowMillis = { fakeNow },
            sleepMillis = { ms -> sleeps += ms; fakeNow += ms },
        )
        assertEquals(WaitResult.PROCEED, result)
        assertEquals(listOf(5_000L, 5_000L), sleeps)

        val noWait = waitForClassmates({ error("should not fetch") }, "1", RollcallSettings(waitBeforeAnswerMode = WAIT_BEFORE_ANSWER_NONE))
        assertEquals(WaitResult.PROCEED, noWait)
    }

    @Test
    fun `percentage target uses exact ceiling arithmetic`() {
        val settings = RollcallSettings(waitBeforeAnswerMode = WAIT_BEFORE_ANSWER_PERCENT, waitBeforeAnswerPercent = 10)
        var fakeNow = 0L
        var calls = 0
        // 10% of 33 = ceil(3.3) = 4：signed=3 不够，signed=4 才通过
        val result = waitForClassmates(
            attendanceFetcher = {
                calls += 1
                if (calls == 1) AttendanceCount(3, 33) else AttendanceCount(4, 33)
            },
            rollcallId = "9001",
            settings = settings,
            nowMillis = { fakeNow },
            sleepMillis = { fakeNow += it },
        )
        assertEquals(WaitResult.PROCEED, result)
        assertEquals(2, calls)
    }

    @Test
    fun `five minute wait timeout and manual skip both behave like reference bot`() {
        var fakeNow = 0L
        val timeoutResult = waitForClassmates(
            attendanceFetcher = { AttendanceCount(0, 50) },
            rollcallId = "9001",
            settings = RollcallSettings(waitBeforeAnswerMode = WAIT_BEFORE_ANSWER_COUNT, waitBeforeAnswerCount = 20),
            nowMillis = { fakeNow },
            sleepMillis = { fakeNow += it },
        )
        assertEquals(WaitResult.TIMED_OUT, timeoutResult)
        assertTrue(fakeNow >= AUTO_SIGN_WAIT_TIMEOUT_MS)

        var skipSleeps = 0
        val skipResult = waitForClassmates(
            attendanceFetcher = { AttendanceCount(0, 50) },
            rollcallId = "9001",
            settings = RollcallSettings(waitBeforeAnswerMode = WAIT_BEFORE_ANSWER_COUNT, waitBeforeAnswerCount = 20),
            nowMillis = { 0L },
            sleepMillis = { skipSleeps += 1 },
            skipWait = { true },
        )
        assertEquals(WaitResult.PROCEED, skipResult)
        assertEquals(0, skipSleeps)
    }

    @Test
    fun `number flow uses push code runs wait refetches latest code and discards on success`() {
        val putBodies = mutableListOf<JSONObject>()
        val transport = QueryHttpTransport { request ->
            assertEquals("PUT", request.method)
            assertEquals("https://lnt.xmu.edu.cn/api/rollcall/9001/answer_number_rollcall", request.url)
            assertTrue(request.oneShot)
            putBodies += JSONObject(request.body)
            QueryHttpResponse(url = request.url, code = 200, location = null, body = "{}", headers = emptyMap())
        }
        val push = FakePushGateway(code = "0007")
        var codeReads = 0
        val countingPush = object : NumberPushGateway by push {
            override fun getCode(rollcallId: Any?, courseId: Any?): String? {
                codeReads += 1
                // 初始拿到 0007，等待后推送更新为 8888，必须使用最新码提交
                return if (codeReads == 1) "0007" else "8888"
            }
        }
        var fakeNow = 0L
        val attendanceCalls = mutableListOf<String>()
        val engine = AutoSignInEngine(
            cookieHeaderProvider = { "session=abc" },
            push = countingPush,
            answerTransport = transport,
            attendanceTransport = QueryHttpTransport { req ->
                attendanceCalls += req.url
                QueryHttpResponse(
                    url = req.url, code = 200, location = null,
                    body = JSONObject().put(
                        "student_rollcalls",
                        org.json.JSONArray().apply {
                            repeat(2) { put(JSONObject().put("rollcall_status", "on_call_fine")) }
                            repeat(2) { put(JSONObject().put("rollcall_status", "absent")) }
                        },
                    ).toString(),
                    headers = emptyMap(),
                )
            },
            deviceIdProvider = { "device-fixed-uuid" },
            nowMillis = { fakeNow },
            sleepMillis = { fakeNow += it },
        )
        val ok = engine.answerNumber(
            numberEvent(),
            RollcallSettings(autoAnswerNumber = true, waitBeforeAnswerMode = WAIT_BEFORE_ANSWER_COUNT, waitBeforeAnswerCount = 2),
        )
        assertTrue(ok)
        assertEquals(1, putBodies.size)
        assertEquals("8888", putBodies.single().getString("numberCode"))
        assertEquals("device-fixed-uuid", putBodies.single().getString("deviceId"))
        assertEquals(listOf("9001"), push.discardedIds)
        assertTrue(attendanceCalls.single().endsWith("/api/rollcall/9001/student_rollcalls"))
    }

    @Test
    fun `no push code or stop during wait sends zero writes and discards after stop`() {
        var writes = 0
        val transport = QueryHttpTransport { req ->
            writes += 1
            QueryHttpResponse(url = req.url, code = 200, location = null, body = "{}", headers = emptyMap())
        }
        val noCodePush = FakePushGateway(code = null)
        val engineNoCode = AutoSignInEngine(
            cookieHeaderProvider = { "c" }, push = noCodePush,
            answerTransport = transport, attendanceTransport = transport,
        )
        assertThrows(RollcallAnswerNotSubmittedException::class.java) {
            engineNoCode.answerNumber(numberEvent(), RollcallSettings(autoAnswerNumber = true))
        }
        assertEquals(0, writes)

        // 等待第一轮查询后老师停止点名：即使原本已有缓存码也不提交
        val push = FakePushGateway(code = "1234")
        var stopped = false
        var fakeNow = 0L
        val engineStopped = AutoSignInEngine(
            cookieHeaderProvider = { "c" }, push = push,
            answerTransport = transport,
            attendanceTransport = QueryHttpTransport { req ->
                if (req.url.contains("student_rollcalls")) stopped = true
                QueryHttpResponse(
                    url = req.url, code = 200, location = null,
                    body = """{"student_rollcalls":[{"rollcall_status":"absent"}]}""", headers = emptyMap(),
                )
            },
            nowMillis = { fakeNow },
            sleepMillis = { fakeNow += it; push.discarded = true },
        )
        assertThrows(RollcallAnswerNotSubmittedException::class.java) {
            engineStopped.answerNumber(
                numberEvent(),
                RollcallSettings(autoAnswerNumber = true, waitBeforeAnswerMode = WAIT_BEFORE_ANSWER_COUNT, waitBeforeAnswerCount = 99),
            )
        }
        assertTrue(stopped)
        assertEquals(0, writes)
    }

    @Test
    fun `number put classifies session expiry rejection and retryable server failure`() {
        fun engineFor(code: Int, body: String = "{}") = AutoSignInEngine(
            cookieHeaderProvider = { "c" },
            push = FakePushGateway(code = "4321"),
            answerTransport = QueryHttpTransport { req ->
                QueryHttpResponse(
                    url = req.url, code = code,
                    location = if (code == 302) "https://ids.xmu.edu.cn/authserver/login?service=x" else null,
                    body = body, headers = emptyMap(),
                )
            },
            attendanceTransport = QueryHttpTransport { req -> QueryHttpResponse(url = req.url, code = 200, body = "{}", location = null, headers = emptyMap()) },
        )
        assertThrows(MainSessionExpiredException::class.java) {
            engineFor(401).answerNumber(numberEvent(), RollcallSettings(autoAnswerNumber = true))
        }
        assertThrows(MainSessionExpiredException::class.java) {
            engineFor(302, "").answerNumber(numberEvent(), RollcallSettings(autoAnswerNumber = true))
        }
        assertThrows(RollcallAnswerRejectedException::class.java) {
            engineFor(403).answerNumber(numberEvent(), RollcallSettings(autoAnswerNumber = true))
        }
        val err503 = assertThrows(RollcallHttpException::class.java) {
            engineFor(503).answerNumber(numberEvent(), RollcallSettings(autoAnswerNumber = true))
        }
        assertTrue(AutoSignInRetryPolicy.isRetryable(err503))
    }

    @Test
    fun `radar tries saved locations in order until one succeeds`() {
        val tried = mutableListOf<Pair<Double, Double>>()
        val transport = QueryHttpTransport { req ->
            val body = JSONObject(req.body)
            assertEquals(35, body.getInt("accuracy"))
            assertEquals(0, body.getInt("altitude"))
            assertTrue(body.isNull("altitudeAccuracy"))
            val pair = body.getDouble("latitude") to body.getDouble("longitude")
            tried += pair
            val ok = pair.first == 24.2
            QueryHttpResponse(url = req.url, code = if (ok) 200 else 400, location = null, body = "{}", headers = emptyMap())
        }
        val engine = AutoSignInEngine(
            cookieHeaderProvider = { "c" },
            push = FakePushGateway(),
            answerTransport = transport,
            attendanceTransport = transport,
            locationsProvider = {
                listOf(
                    RadarLocation(24.1, 118.1, "地点1"),
                    RadarLocation(24.2, 118.2, "地点2"),
                    RadarLocation(24.3, 118.3, "地点3"),
                )
            },
        )
        assertTrue(engine.answerRadar(radarEvent(), RollcallSettings(autoAnswerRadar = true)))
        assertEquals(listOf(24.1 to 118.1, 24.2 to 118.2), tried)
    }

    @Test
    fun `radar without locations refuses blind probes and returns false when all rejected`() {
        var writes = 0
        val transport = QueryHttpTransport { req ->
            writes += 1
            QueryHttpResponse(url = req.url, code = 400, location = null, body = "{}", headers = emptyMap())
        }
        var missingCallback = 0
        val noLocations = AutoSignInEngine(
            cookieHeaderProvider = { "c" }, push = FakePushGateway(),
            answerTransport = transport, attendanceTransport = transport,
            locationsProvider = { emptyList() },
            onRadarLocationsMissing = { missingCallback += 1 },
        )
        assertThrows(RollcallAnswerNotSubmittedException::class.java) {
            noLocations.answerRadar(radarEvent(), RollcallSettings(autoAnswerRadar = true))
        }
        assertEquals(0, writes)
        assertEquals(1, missingCallback)

        val allRejected = AutoSignInEngine(
            cookieHeaderProvider = { "c" }, push = FakePushGateway(),
            answerTransport = transport, attendanceTransport = transport,
            locationsProvider = { listOf(RadarLocation(24.1, 118.1), RadarLocation(24.2, 118.2)) },
        )
        assertFalse(allRejected.answerRadar(radarEvent(), RollcallSettings(autoAnswerRadar = true)))
        assertEquals(2, writes)
    }

    @Test
    fun `number code validation helper enforces ascii four digits`() {
        assertTrue(isValidNumberCode("0000"))
        assertFalse(isValidNumberCode("000"))
        assertFalse(isValidNumberCode("12345"))
        assertFalse(isValidNumberCode(1234))
        assertFalse(isValidNumberCode("１２３４"))
        assertNotEquals(true, isValidNumberCode(null))
    }
}
