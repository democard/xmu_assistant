package com.xmu.assistant

import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** End-to-end digital-sign pipeline: authenticated Socket.IO push, gate, then one-shot PUT. */
class DigitalSignInPipelineTest {
    @Test
    fun `pushed leading-zero code waits for threshold then submits once`() {
        val scenario = Scenario(initialPresent = 2)
        try {
            await { scenario.push.getCode(ROLLCALL_ID, COURSE_ID) == "0042" }
            assertAuthenticatedSocketHandshake(scenario)

            val settings = RollcallSettings(
                autoAnswerNumber = true,
                waitBeforeAnswerMode = WAIT_BEFORE_ANSWER_COUNT,
                waitBeforeAnswerCount = 3,
            )
            val state = PipelineState()
            scenario.poll(state, settings)
            assertTrue(scenario.transport.writes.isEmpty())
            assertFalse(ROLLCALL_ID in state.completed)
            assertEquals("0042", scenario.push.getCode(ROLLCALL_ID, COURSE_ID))

            scenario.transport.presentCount = 3
            scenario.poll(state, settings)
            assertEquals(1, scenario.transport.writes.size)
            val write = scenario.transport.writes.single()
            assertEquals("PUT", write.method)
            assertTrue(write.url.endsWith("/api/rollcall/$ROLLCALL_ID/answer_number_rollcall"))
            assertEquals("application/json; charset=utf-8", write.contentType)
            assertTrue(write.oneShot)
            val body = JSONObject(write.body)
            assertEquals(setOf("deviceId", "numberCode"), body.keys().asSequence().toSet())
            assertEquals("0042", body.getString("numberCode"))
            UUID.fromString(body.getString("deviceId"))
            assertTrue(ROLLCALL_ID in state.completed)
            assertTrue(scenario.push.isDiscarded(ROLLCALL_ID, COURSE_ID))

            // Repeated discovery after acceptance is ignored by the monitor's completed set.
            scenario.poll(state, settings)
            assertEquals(1, scenario.transport.writes.size)
            assertFalse(scenario.transport.requests.any { "/api/timetable_rollcalls" in it.url })

            scenario.push.close()
            await { "41/schoolTimeTable," in scenario.socketListener.frames }
            assertTrue(scenario.socketListener.frames.contains("40/schoolTimeTable,"))
            assertTrue(scenario.socketListener.frames.contains("3"))
            assertTrue(scenario.socketListener.frames.all {
                it in setOf("3", "40/schoolTimeTable,", "41/schoolTimeTable,")
            })
        } finally {
            scenario.close()
        }
    }

    @Test
    fun `explicit rejection is not retried in the same poll`() {
        val scenario = Scenario(initialPresent = 3)
        try {
            await { scenario.push.getCode(ROLLCALL_ID, COURSE_ID) == "0042" }
            val state = PipelineState()
            val settings = RollcallSettings(autoAnswerNumber = true)
            scenario.transport.answerCode = 400

            org.junit.Assert.assertThrows(RollcallAnswerRejectedException::class.java) {
                scenario.poll(state, settings)
            }
            assertEquals(1, scenario.transport.writes.size)
            assertFalse(ROLLCALL_ID in state.completed)
            assertEquals(-1, state.attempts[ROLLCALL_ID])

            scenario.transport.answerCode = 200
            scenario.poll(state, settings)
            assertEquals(2, scenario.transport.writes.size)
            assertTrue(ROLLCALL_ID in state.completed)
        } finally {
            scenario.close()
        }
    }

    @Test
    fun `already signed status tombstones pushed code without a write`() {
        val scenario = Scenario(initialPresent = 3, ownStatus = "on_call")
        try {
            await { scenario.push.getCode(ROLLCALL_ID, COURSE_ID) == "0042" }
            val state = PipelineState()
            scenario.poll(state, RollcallSettings(autoAnswerNumber = true))

            assertTrue(scenario.transport.writes.isEmpty())
            assertTrue(ROLLCALL_ID in state.completed)
            assertTrue(scenario.push.isDiscarded(ROLLCALL_ID, COURSE_ID))
        } finally {
            scenario.close()
        }
    }

    private fun assertAuthenticatedSocketHandshake(scenario: Scenario) {
        val profile = scenario.server.takeRequest(5, TimeUnit.SECONDS) ?: error("profile request missing")
        assertEquals("GET", profile.method)
        assertEquals("/api/profile", profile.path)
        assertEquals("application/json", profile.getHeader("Accept"))
        assertEquals(COOKIE, profile.getHeader("Cookie"))

        val socket = scenario.server.takeRequest(5, TimeUnit.SECONDS) ?: error("websocket request missing")
        assertEquals("/socket.io/?EIO=4&transport=websocket", socket.path)
        assertEquals("https://lnt.xmu.edu.cn", socket.getHeader("Origin"))
        assertEquals(COOKIE, socket.getHeader("Cookie"))
        assertEquals("websocket", socket.getHeader("Upgrade")?.lowercase())
    }

    private fun await(timeoutMillis: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(10)
        }
        assertTrue("condition timed out", condition())
    }

    private class Scenario(
        initialPresent: Int,
        ownStatus: String = "absent",
    ) : AutoCloseable {
        val server = MockWebServer()
        val socketListener = PipelineSocketListener()
        val transport = PipelineTransport(initialPresent, ownStatus)
        val push: RollcallNumberPush

        init {
            server.start()
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", "application/json")
                    .setBody("{\"id\":\"12345\"}"),
            )
            server.enqueue(MockResponse().withWebSocketUpgrade(socketListener))
            push = RollcallNumberPush(
                cookieProvider = { COOKIE },
                socketUrl = server.url("/socket.io/?EIO=4&transport=websocket")
                    .toString().replaceFirst("http://", "ws://"),
                profileUrl = server.url("/api/profile").toString(),
                httpClient = OkHttpClient(),
                profileClient = OkHttpClient(),
            )
        }

        fun poll(state: PipelineState, settings: RollcallSettings) {
            val engine = RollcallEngine(
                cookieHeader = COOKIE,
                statusTransport = transport,
                answerTransport = transport,
                numberPush = push,
            )
            val events = engine.pollWithDetails("fixture-user")
            processRollcallMonitorPoll(
                events = events,
                settings = settings,
                notifiedIds = state.notified,
                completedIds = state.completed,
                answerAttempts = state.attempts,
                runIfActive = { action -> action(); true },
                onNotify = { true },
                onAnswer = engine::answer,
                onSuccess = {},
            )
        }

        override fun close() {
            runCatching { push.close() }
            runCatching { server.shutdown() }
        }
    }

    private class PipelineState {
        val notified = mutableSetOf<String>()
        val completed = mutableSetOf<String>()
        val attempts = mutableMapOf<String, Int>()
    }

    private class PipelineTransport(
        @Volatile var presentCount: Int,
        private val ownStatus: String,
    ) : QueryHttpTransport {
        val requests = CopyOnWriteArrayList<QueryHttpRequest>()
        val writes = CopyOnWriteArrayList<QueryHttpRequest>()
        @Volatile var answerCode: Int = 200

        override fun execute(request: QueryHttpRequest): QueryHttpResponse {
            requests += request
            val responseCode = if (request.method == "PUT") answerCode else 200
            val body = when {
                request.method == "PUT" -> {
                    writes += request
                    "{}"
                }
                request.method == "GET" && request.url.endsWith("/api/radar/rollcalls") ->
                    JSONObject().put("rollcalls", JSONArray().put(activity())).toString()
                request.method == "GET" && request.url.endsWith("/api/rollcall/$ROLLCALL_ID/student_rollcalls") ->
                    detail().toString()
                else -> error("Unexpected pipeline request")
            }
            return QueryHttpResponse(request.url, responseCode, null, body, emptyMap())
        }

        private fun activity() = JSONObject()
            .put("rollcall_id", ROLLCALL_ID)
            .put("course_id", COURSE_ID)
            .put("course_title", "Fixture course")
            .put("is_number", true)
            .put("status", "in_progress")
            .put("is_expired", false)
            .put("rollcall_time", "2026-06-04T07:48:00+08:00")

        private fun detail(): JSONObject {
            val students = JSONArray()
            repeat(4) { index ->
                val status = when {
                    index == 0 -> ownStatus
                    index <= presentCount -> "on_call"
                    else -> "absent"
                }
                students.put(
                    JSONObject()
                        .put("user_no", if (index == 0) "fixture-user" else "fixture-student-$index")
                        .put("status", status)
                        .put("rollcall_status", status),
                )
            }
            return JSONObject().put("is_number", true).put("student_rollcalls", students)
        }
    }

    private class PipelineSocketListener : WebSocketListener() {
        val frames = CopyOnWriteArrayList<String>()

        override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
            webSocket.send("0{\"sid\":\"fixture\",\"pingInterval\":25000,\"pingTimeout\":20000}")
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            frames += text
            if (text == "40/schoolTimeTable,") {
                webSocket.send("40/schoolTimeTable,")
                webSocket.send("2")
                webSocket.send(
                    "42/schoolTimeTable,[\"number_rollcall_start\",{" +
                        "\"course_id\":\"$COURSE_ID\",\"rollcall_id\":\"$ROLLCALL_ID\",\"number_code\":\"0042\"}]",
                )
            }
        }
    }

    private companion object {
        const val COOKIE = "fixture=session=abc"
        const val COURSE_ID = "101"
        const val ROLLCALL_ID = "202"
    }
}
