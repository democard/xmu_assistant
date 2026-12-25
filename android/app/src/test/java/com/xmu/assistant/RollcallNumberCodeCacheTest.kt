package com.xmu.assistant

import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class RollcallNumberCodeCacheTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `cache persists leading-zero codes across fresh instances and isolates accounts`() {
        val file = File(tempFolder.root, "rollcall_number_code_cache.json")
        val now = AtomicLong(10_000L)
        val writer = RollcallNumberCodeCache(file, clock = now::get)
        writer.remember("20260001", "r-1", "c-10", "0042", observedAtMillis = 1_000L)
        writer.remember("20260002", "r-1", "c-10", "9876", observedAtMillis = 1_100L)

        // Fresh instance simulates process restart or re-login with a new cookie.
        val reader = RollcallNumberCodeCache(file, clock = now::get)
        assertEquals("0042", reader.get("20260001", "r-1", "c-10"))
        assertEquals("9876", reader.get("20260002", "r-1", "c-10"))
        assertNull(reader.get("20260003", "r-1", "c-10"))
        assertFalse(file.readText().contains("20260001"))
    }

    @Test
    fun `codes survive restart within 30 minutes and expire after 30 minutes without polling extension`() {
        val file = File(tempFolder.root, "rollcall_number_code_cache.json")
        val now = AtomicLong(100_000L)
        val writer = RollcallNumberCodeCache(file, clock = now::get)
        writer.remember("u1", "r-ttl", "c1", "0042")

        now.set(100_000L + 1_799_000L) // 29m 59s later
        // Repeated observation of the same code must not extend the 30-minute TTL.
        writer.remember("u1", "r-ttl", "c1", "0042")

        val restarted = RollcallNumberCodeCache(file, clock = now::get)
        assertEquals("0042", restarted.get("u1", "r-ttl", "c1"))

        now.set(100_000L + RollcallNumberCodeCache.TTL_MILLIS) // exactly 30m 00s
        assertNull(restarted.get("u1", "r-ttl", "c1"))
        assertFalse(file.readText().contains("0042"))
    }

    @Test
    fun `cache enforces exact course lookup fallback conflict protection validation and cap`() {
        val file = File(tempFolder.root, "rollcall_number_code_cache.json")
        val now = AtomicLong(10_000L)
        val cache = RollcallNumberCodeCache(file, clock = now::get)

        // Invalid codes are ignored.
        cache.remember("u1", "bad1", "c1", "42")
        cache.remember("u1", "bad2", "c1", "abcd")
        assertNull(cache.get("u1", "bad1", "c1"))
        assertNull(cache.get("u1", "bad2", "c1"))

        // Blank course fallback.
        cache.remember("u1", "r-fallback", "", "0101", observedAtMillis = 10L)
        assertEquals("0101", cache.get("u1", "r-fallback", "c-any"))

        // Replacing blank-course entry with concrete course removes legacy entry.
        cache.remember("u1", "r-fallback", "c-real", "0202", observedAtMillis = 20L)
        assertEquals("0202", cache.get("u1", "r-fallback", "c-real"))
        assertEquals("0202", cache.get("u1", "r-fallback"))
        assertNull(cache.get("u1", "r-fallback", "c-other"))

        // Conflicting codes under the same rollcallId fail closed without courseId.
        cache.remember("u1", "r-dup", "c-a", "1111", observedAtMillis = 30L)
        cache.remember("u1", "r-dup", "c-b", "2222", observedAtMillis = 40L)
        assertEquals("1111", cache.get("u1", "r-dup", "c-a"))
        assertEquals("2222", cache.get("u1", "r-dup", "c-b"))
        assertNull(cache.get("u1", "r-dup"))

        // Bounded eviction drops oldest entries beyond 200.
        val clock = AtomicLong(1_000L)
        repeat(205) { idx ->
            cache.remember("u1", "evict-$idx", "c-evict", idx.toString().padStart(4, '0'), observedAtMillis = clock.incrementAndGet())
        }
        val reloaded = RollcallNumberCodeCache(file, clock = now::get)
        assertNull(reloaded.get("u1", "r-fallback", "c-real"))
        assertNull(reloaded.get("u1", "r-dup", "c-a"))
        assertEquals("0204", reloaded.get("u1", "evict-204", "c-evict"))
    }

    @Test
    fun `socket receipt persists code keeps display after discard and blocks replay`() {
        val cacheFile = File(tempFolder.root, "rollcall_number_code_cache.json")
        val accountCache = RollcallNumberCodeCache(cacheFile).forAccount("fixture-user")
        val server = MockWebServer()
        server.start()
        val socketListener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                webSocket.send("0{\"sid\":\"fixture\",\"pingInterval\":25000,\"pingTimeout\":20000}")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text == "40/schoolTimeTable,") {
                    webSocket.send("40/schoolTimeTable,")
                    webSocket.send(
                        "42/schoolTimeTable,[\"number_rollcall_start\",{" +
                            "\"course_id\":\"101\",\"rollcall_id\":\"202\",\"number_code\":\"0042\"}]",
                    )
                }
            }
        }
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("{\"id\":\"12345\"}"),
        )
        server.enqueue(MockResponse().withWebSocketUpgrade(socketListener))

        val push = RollcallNumberPush(
            cookieProvider = { "fixture=session" },
            socketUrl = server.url("/socket.io/?EIO=4&transport=websocket").toString().replaceFirst("http://", "ws://"),
            profileUrl = server.url("/api/profile").toString(),
            httpClient = OkHttpClient(),
            profileClient = OkHttpClient(),
            onCodeObserved = { courseId, rollcallId, code ->
                accountCache.remember(rollcallId, courseId, code)
            },
        )
        try {
            await { accountCache.get("202", "101") == "0042" }
            val writes = mutableListOf<QueryHttpRequest>()
            val signedTransport = QueryHttpTransport { request ->
                if (request.method == "PUT") {
                    writes += request
                    QueryHttpResponse(request.url, 200, null, "{}", emptyMap())
                } else if (request.url.endsWith("/api/radar/rollcalls")) {
                    QueryHttpResponse(
                        request.url,
                        200,
                        null,
                        """{"rollcalls":[{"rollcall_id":"202","course_id":"101","course_title":"高数","is_number":true,"status":"in_progress","is_expired":false}]}""",
                        emptyMap(),
                    )
                } else {
                    QueryHttpResponse(
                        request.url,
                        200,
                        null,
                        """{"student_rollcalls":[{"user_no":"fixture-user","status":"on_call"}]}""",
                        emptyMap(),
                    )
                }
            }
            val engine = RollcallEngine(
                cookieHeader = "fixture=session",
                statusTransport = signedTransport,
                answerTransport = signedTransport,
                numberPush = push,
                numberCodeCache = accountCache,
            )
            val signedEvent = engine.pollWithDetails("fixture-user").single()
            assertEquals("0042", signedEvent.numberCode)
            assertTrue(push.isDiscarded("202", "101"))

            // Subsequent hydrate after discard still displays cached code, while answer() refuses replay.
            val again = engine.pollWithDetails("fixture-user").single()
            assertEquals("0042", again.numberCode)
            assertFalse(engine.answer(again))
            assertTrue(writes.isEmpty())

            // Simulate app restart with fresh cache instance & no live push code.
            val restartedCache = RollcallNumberCodeCache(cacheFile).forAccount("fixture-user")
            val activeNoCodeTransport = QueryHttpTransport { request ->
                if (request.url.endsWith("/api/radar/rollcalls")) {
                    QueryHttpResponse(
                        request.url,
                        200,
                        null,
                        """{"rollcalls":[{"rollcall_id":"202","course_id":"101","course_title":"高数","is_number":true,"status":"unsigned","is_expired":false}]}""",
                        emptyMap(),
                    )
                } else {
                    QueryHttpResponse(
                        request.url,
                        200,
                        null,
                        """{"student_rollcalls":[{"user_no":"fixture-user","status":"absent"}]}""",
                        emptyMap(),
                    )
                }
            }
            val restartedEngine = RollcallEngine(
                cookieHeader = "fixture=session",
                statusTransport = activeNoCodeTransport,
                answerTransport = activeNoCodeTransport,
                numberPush = null,
                numberCodeCache = restartedCache,
            )
            val restored = restartedEngine.pollWithDetails("fixture-user").single()
            assertEquals("0042", restored.numberCode)
        } finally {
            runCatching { push.close() }
            runCatching { server.shutdown() }
        }
    }

    @Test
    fun `history client preserves cached number code when detail omits code`() {
        val file = File(tempFolder.root, "rollcall_number_code_cache.json")
        val cache = RollcallNumberCodeCache(file).forAccount("u1")
        cache.remember("r1", "c1", "0079")

        val transport = QueryHttpTransport { request ->
            val body = when {
                "/api/profile" in request.url -> """{"id":"student-1"}"""
                "/rollcalls" in request.url -> """{"rollcalls":[{"id":"r1","rollcall_time":"2026-12-25T08:00:00","is_number":true}]}"""
                "/student_rollcalls" in request.url -> """{"student_rollcalls":[{"user_no":"u1","status":"on_call"}]}"""
                else -> error("unexpected ${request.url}")
            }
            QueryHttpResponse(request.url, 200, null, body, emptyMap())
        }
        val client = RollcallHistoryClient(
            cookieHeader = "s=1",
            queryTransport = transport,
            executorFactory = { size -> Executors.newFixedThreadPool(size) },
            numberCodeCache = cache,
        )
        val courses = listOf(CourseSummary("c1", "线性代数", "2026-1", "20261"))
        val preview = client.selectRecentRollcalls("u1", courses)
        assertEquals("0079", preview.single().numberCode)

        val resolved = client.resolveOwnStatuses(preview, "u1")
        assertEquals("0079", resolved.single().numberCode)
        assertEquals(STATUS_SIGNED, resolved.single().ownStatus)
    }

    @Test
    fun `notification body includes digital code only when present`() {
        val digital = RollcallEvent(
            id = "1",
            courseTitle = "数据结构",
            teacher = "张三",
            type = "数字签到",
            status = "进行中",
            numberCode = "0042",
            deadline = "2026-12-25 08:00",
            result = "待处理",
        )
        val withCode = rollcallNotificationBody(digital, "xmurollcall://rollcall/1")
        assertTrue(withCode.contains("签到码：0042"))

        val withoutCode = rollcallNotificationBody(digital.copy(numberCode = ""), "xmurollcall://rollcall/1")
        assertFalse(withoutCode.contains("签到码："))
    }

    private fun await(timeoutMillis: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(10)
        }
        assertTrue("condition timed out", condition())
    }
}
