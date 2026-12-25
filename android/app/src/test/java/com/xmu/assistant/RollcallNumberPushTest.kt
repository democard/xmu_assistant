package com.xmu.assistant

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Protocol-level tests for the OkHttp Engine.IO/Socket.IO number-code observer. */
class RollcallNumberPushTest {
    private val fixtures = CopyOnWriteArrayList<Fixture>()

    @Before
    fun setUp() = Unit

    @After
    fun tearDown() {
        fixtures.forEach { it.close() }
        fixtures.clear()
    }

    @Test
    fun `profile and websocket flow joins pongs preserves leading zero and stops by tombstone`() {
        val fixture = fixture()
        fixture.listener.onJoin = {
                fixture.listener.send(
                    event(
                        "number_rollcall_start",
                    "course_id" to "101", "rollcall_id" to "202", "number_code" to "0042",
                    ),
                )
        }
        val push = fixture.push

        await { push.getCode("202", "101") == "0042" }
        assertEquals(1, fixture.wakes.get())
        assertEquals("fixture=session=abc", fixture.profileRequest().getHeader("Cookie"))
        assertEquals("application/json", fixture.profileRequestAlreadyReadContentType)
        assertEquals("https://lnt.xmu.edu.cn", fixture.socketRequest().getHeader("Origin"))
        assertEquals("fixture=session=abc", fixture.lastSocketRequest.getHeader("Cookie"))

        fixture.listener.send(event("instructor_stop_rollcall", "course_id" to "101", "rollcall_id" to "202"))
        await { push.isDiscarded("202", "101") }
        assertNull(push.getCode("202", "101"))

        push.close()
        await { fixture.listener.frames.any { it == "41/schoolTimeTable," } }
        assertTrue(fixture.listener.frames.contains("40/schoolTimeTable,"))
        assertTrue(fixture.listener.frames.contains("3"))
        assertTrue(fixture.listener.frames.all { it in setOf("3", "40/schoolTimeTable,", "41/schoolTimeTable,") })
    }

    @Test
    fun `same rollcall id in two courses is fail closed without course and exact with course`() {
        val fixture = fixture()
        fixture.listener.onJoin = {
            fixture.listener.send(event("number_rollcall_start", "course_id" to "11", "rollcall_id" to "77", "number_code" to "0011"))
            fixture.listener.send(event("number_rollcall_start", "course_id" to "22", "rollcall_id" to "77", "number_code" to "0022"))
        }
        val push = fixture.push

        await { push.getCode("77", "11") == "0011" && push.getCode("77", "22") == "0022" }
        assertNull(push.getCode("77"))
        assertEquals(2, push.status().candidateCount)
    }

    @Test
    fun `strict parser rejects invalid ids codes duplicate keys and nonfinite values`() {
        val fixture = fixture()
        fixture.listener.onJoin = {
            val invalid = listOf(
                event("number_rollcall_start", "course_id" to "0", "rollcall_id" to "1", "number_code" to "1234"),
                event("number_rollcall_start", "course_id" to "1", "rollcall_id" to "-2", "number_code" to "1234"),
                event("number_rollcall_start", "course_id" to "1", "rollcall_id" to "2", "number_code" to 1234),
                event("number_rollcall_start", "course_id" to "1", "rollcall_id" to "3", "number_code" to "１２３４"),
                "42/schoolTimeTable,[\"number_rollcall_start\",{\"course_id\":1,\"course_id\":2,\"rollcall_id\":4,\"number_code\":\"4444\"}]",
                "42/schoolTimeTable,[\"number_rollcall_start\",{\"course_id\":1,\"rollcall_id\":5,\"number_code\":NaN}]",
            )
            invalid.forEach(fixture.listener::send)
            fixture.listener.send(event("number_rollcall_start", "course_id" to "1", "rollcall_id" to "6", "number_code" to "0006"))
        }
        val push = fixture.push

        await { push.getCode("6", "1") == "0006" }
        assertEquals(1, push.status().candidateCount)
        assertEquals(1L, push.status().candidatesReceived)
        assertEquals(1, fixture.wakes.get())
    }

    @Test
    fun `duplicate start updates code but monotonic ttl and wall clock rollback still expire`() {
        val wall = AtomicLong(1_000_000L)
        val mono = AtomicLong(5_000_000L)
        val fixture = fixture(wall, mono)
        fixture.listener.onJoin = {
            fixture.listener.send(event("number_rollcall_start", "course_id" to "1", "rollcall_id" to "2", "number_code" to "1111"))
        }
        val push = fixture.push
        await { push.getCode("2", "1") == "1111" }

        wall.set(999L)
        mono.set(6_799_000L)
        fixture.listener.send(event("number_rollcall_start", "course_id" to "1", "rollcall_id" to "2", "number_code" to "2222"))
        await { push.getCode("2", "1") == "2222" }
        mono.set(6_801_000L)
        assertNull(push.getCode("2", "1"))
    }

    @Test
    fun `candidate cap and discard tombstone prevent replay`() {
        val fixture = fixture()
        fixture.listener.onJoin = {
            (1..12).forEach { id ->
                fixture.listener.send(event("number_rollcall_start", "course_id" to "9", "rollcall_id" to "$id", "number_code" to id.toString().padStart(4, '0')))
            }
        }
        val push = fixture.push
        await { push.status().candidateCount == 10 }
        assertNull(push.getCode("1", "9"))
        assertEquals("0012", push.getCode("12", "9"))

        push.discard("12", "9")
        assertTrue(push.isDiscarded("12", "9"))
        fixture.listener.send(event("number_rollcall_start", "course_id" to "9", "rollcall_id" to "12", "number_code" to "9999"))
        fixture.listener.send(event("number_rollcall_start", "course_id" to "9", "rollcall_id" to "13", "number_code" to "0013"))
        await { push.status().candidatesReceived == 13L }
        assertNull(push.getCode("12", "9"))
    }

    @Test
    fun `auth failure is surfaced without exposing credentials or ids in status`() {
        val fixture = fixture(profileCode = 401)
        val push = fixture.push

        await { push.status().authRefreshRequired }
        val text = push.status().toString()
        assertTrue(push.status().authenticated.not())
        assertFalse(text.contains("session=abc"))
        assertFalse(text.contains("0042"))
        assertFalse(text.contains("rollcall"))
        assertFalse(text.contains("course"))
        assertFalse(text.contains("fixture failure"))
    }

    @Test
    fun `forbidden profile uses the fixed retry backoff`() {
        val fixture = fixture(profileCode = 403)
        await { fixture.push.status().profileHttpStatus == 403 }
        assertFalse(fixture.push.status().authenticated)
        assertEquals(300L, fixture.push.status().retrySeconds)
    }

    @Test
    fun `rate limited profile honors retry after seconds`() {
        val fixture = fixture(
            profileCode = 429,
            profileHeaders = mapOf("Retry-After" to "301"),
        )
        await { fixture.push.status().profileHttpStatus == 429 }
        assertEquals(301L, fixture.push.status().retrySeconds)
    }

    @Test
    fun `profile rejects non json content before websocket`() {
        val fixture = fixture(profileContentType = "text/html")
        await { fixture.push.status().lastErrorType == "profile_content_type" }
        assertFalse(fixture.push.status().authenticated)
        assertEquals(30L, fixture.push.status().retrySeconds)
    }

    @Test
    fun `profile identity mismatch requires refresh`() {
        val fixture = fixture(expectedStudentId = "99999")
        await { fixture.push.status().authRefreshRequired }
        assertEquals("profile_identity_mismatch", fixture.push.status().lastErrorType)
        assertFalse(fixture.push.status().authenticated)
    }

    @Test
    fun `oversized profile body backs off without opening websocket`() {
        val fixture = fixture(profileBody = "x".repeat(262_145))
        await { fixture.push.status().lastErrorType == "profile_body_size" }
        assertFalse(fixture.push.status().authenticated)
        assertEquals(1, fixture.server.requestCount)
        assertTrue(fixture.listener.frames.isEmpty())
    }

    @Test
    fun `event before namespace acknowledgement is ignored and does not wake`() {
        val fixture = fixture()
        fixture.listener.beforeNamespaceAck = {
            fixture.listener.send(event("number_rollcall_start", "course_id" to "1", "rollcall_id" to "9", "number_code" to "0009"))
        }
        fixture.listener.onJoin = {
            fixture.listener.send(event("number_rollcall_start", "course_id" to "1", "rollcall_id" to "10", "number_code" to "0010"))
        }
        val push = fixture.push

        await { push.getCode("10", "1") == "0010" }
        assertNull(push.getCode("9", "1"))
        assertEquals(1, fixture.wakes.get())
    }

    private fun fixture(
        wall: AtomicLong = AtomicLong(System.currentTimeMillis()),
        mono: AtomicLong = AtomicLong(System.nanoTime() / 1_000_000L),
        profileCode: Int = 200,
        profileContentType: String = "application/json",
        expectedStudentId: String? = null,
        profileHeaders: Map<String, String> = emptyMap(),
        profileBody: String? = null,
    ): Fixture {
        val value = Fixture(wall, mono, profileCode, profileContentType, expectedStudentId, profileHeaders, profileBody)
        fixtures += value
        return value
    }

    private fun await(timeoutMillis: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (System.nanoTime() < deadline) {
            if (condition()) return
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10))
        }
        assertTrue("condition timed out", condition())
    }

    private class Fixture(
        private val wall: AtomicLong,
        private val mono: AtomicLong,
        profileCode: Int,
        profileContentType: String,
        expectedStudentId: String?,
        profileHeaders: Map<String, String>,
        profileBody: String?,
    ) : AutoCloseable {
        val server = MockWebServer()
        val listener = RecordingWebSocketListener()
        val wakes = AtomicInteger()
        val push: RollcallNumberPush
        lateinit var lastSocketRequest: RecordedRequest
        var profileRequestAlreadyReadContentType: String? = null
            private set

        init {
            server.start()
            val profileResponse = MockResponse()
                .setResponseCode(profileCode)
                .addHeader("Content-Type", profileContentType)
                .setBody(profileBody ?: if (profileCode == 200) "{\"id\":\"12345\"}" else "{}")
            profileHeaders.forEach { (name, value) -> profileResponse.addHeader(name, value) }
            server.enqueue(profileResponse)
            server.enqueue(MockResponse().withWebSocketUpgrade(listener))
            val profileUrl = server.url("/api/profile").toString()
            val socketUrl = server.url("/socket.io/?EIO=4&transport=websocket").toString()
                .replaceFirst("http://", "ws://")
            push = RollcallNumberPush(
                cookieProvider = { "fixture=session=abc" },
                onWake = { wakes.incrementAndGet() },
                expectedStudentId = expectedStudentId,
                socketUrl = socketUrl,
                profileUrl = profileUrl,
                httpClient = OkHttpClient(),
                profileClient = OkHttpClient(),
                wallClock = wall::get,
                monoClock = mono::get,
            )
        }

        fun profileRequest(): RecordedRequest {
            val request = server.takeRequest(5, TimeUnit.SECONDS)!!
            profileRequestAlreadyReadContentType = request.getHeader("Accept")
            return request
        }

        fun socketRequest(): RecordedRequest {
            lastSocketRequest = server.takeRequest(5, TimeUnit.SECONDS)!!
            return lastSocketRequest
        }

        override fun close() {
            runCatching { push.close() }
            runCatching { server.shutdown() }
        }
    }

    private class RecordingWebSocketListener : WebSocketListener() {
        val frames = CopyOnWriteArrayList<String>()
        private val open = CountDownLatch(1)
        private val joinHandlerReady = CountDownLatch(1)
        @Volatile private var socket: WebSocket? = null
        @Volatile private var joined = false
        var beforeNamespaceAck: (() -> Unit)? = null
        var onJoin: (() -> Unit)? = null
            set(value) {
                field = value
                if (value != null) joinHandlerReady.countDown()
                if (joined) value?.invoke()
            }

        override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
            socket = webSocket
            open.countDown()
            webSocket.send("0{\"sid\":\"s\",\"pingInterval\":25000,\"pingTimeout\":20000}")
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            frames += text
            if (text == "40/schoolTimeTable,") {
                joinHandlerReady.await(2, TimeUnit.SECONDS)
                beforeNamespaceAck?.invoke()
                webSocket.send("40/schoolTimeTable,")
                webSocket.send("2")
                joined = true
                onJoin?.invoke()
            }
        }

        fun send(packet: String) {
            check(open.await(5, TimeUnit.SECONDS))
            check(socket?.send(packet) == true)
        }
    }

    private fun event(name: String, vararg fields: Pair<String, Any>): String {
        val body = fields.joinToString(",") { (key, value) ->
            val encoded = when (value) {
                is String -> "\"${value.replace("\\", "\\\\").replace("\"", "\\\"")}\""
                else -> value.toString()
            }
            "\"$key\":$encoded"
        }
        return "42/schoolTimeTable,[\"$name\",{$body}]"
    }
}
