package com.xmu.assistant

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class NumberPushProtocolTest {
    private fun connectSession(protocol: NumberPushProtocol, out: MutableList<String>) {
        protocol.handlePacket("""0{"pingInterval":25000,"pingTimeout":20000}""", { out += it }) { _, _ -> }
        protocol.handlePacket("40/schoolTimeTable,", { out += it }) { _, _ -> }
    }

    @Test
    fun `handshake joins namespace and engine ping replies pong via allowlist`() {
        val protocol = NumberPushProtocol()
        val out = mutableListOf<String>()
        protocol.handlePacket("""0{"pingInterval":25000,"pingTimeout":20000}""", { out += it }) { _, _ -> }
        assertEquals(listOf("40/schoolTimeTable,"), out)
        assertEquals(55.0, protocol.idleSeconds, 0.001)
        protocol.handlePacket("2", { out += it }) { _, _ -> }
        assertEquals(listOf("40/schoolTimeTable,", "3"), out)
        assertEquals(1, protocol.pongsSent)
        protocol.handlePacket("40/schoolTimeTable,{\"sid\":\"abc\"}", { out += it }) { _, _ -> }
        assertTrue(protocol.namespaceConnected)
    }

    @Test
    fun `sendPushProtocol blocks non control packets`() {
        val sent = mutableListOf<String>()
        sendPushProtocol({ sent += it }, "3")
        assertEquals(listOf("3"), sent)
        assertThrows(IllegalArgumentException::class.java) {
            sendPushProtocol({ sent += it }, "42/schoolTimeTable,[\"answer\"]")
        }
    }

    @Test
    fun `invalid heartbeat values and oversized packets are rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            NumberPushProtocol().handlePacket("""0{"pingInterval":0,"pingTimeout":20000}""", {}, { _, _ -> })
        }
        assertThrows(IllegalArgumentException::class.java) {
            NumberPushProtocol().handlePacket("""0{"pingInterval":null,"pingTimeout":20000}""", {}, { _, _ -> })
        }
        assertThrows(IllegalArgumentException::class.java) {
            NumberPushProtocol().handlePacket("a".repeat(262_145), {}, { _, _ -> })
        }
    }

    @Test
    fun `namespace error and close packets raise typed exceptions`() {
        assertThrows(NumberPushAuthRequiredException::class.java) {
            NumberPushProtocol().handlePacket("44/schoolTimeTable,{\"message\":\"Invalid namespace\"}", {}, { _, _ -> })
        }
        assertThrows(NumberPushClosedException::class.java) {
            NumberPushProtocol().handlePacket("1", {}, { _, _ -> })
        }
        assertThrows(NumberPushClosedException::class.java) {
            NumberPushProtocol().handlePacket("41/schoolTimeTable,", {}, { _, _ -> })
        }
    }

    @Test
    fun `start event caches strict four digit code preserving leading zero and wakes monitor`() {
        val cache = NumberPushCache()
        val frame = """42/schoolTimeTable,["number_rollcall_start",{"course_id":101,"rollcall_id":9001,"number_code":"0042"}]"""
        val protocol = NumberPushProtocol()
        val events = mutableListOf<String>()
        var wakes = 0
        protocol.handlePacket(frame, {}, { name, body ->
            events += name
            if (cache.applyEvent(name, body)) wakes += 1
        })
        assertEquals(listOf("number_rollcall_start"), events)
        assertEquals(1, wakes)
        assertEquals("0042", cache.getCode("9001", "101"))
        assertEquals("0042", cache.getCode(9001L, 101L))
        assertNull(cache.getCode("9001", "102"))
        assertFalse(cache.isDiscarded("9001", "101"))
    }

    @Test
    fun `non string non ascii or wrong length codes are never cached`() {
        val cache = NumberPushCache()
        val badCodes = listOf("123", "12345", 1234, "１２３４", JSONObject.NULL, null)
        badCodes.forEach { bad ->
            val body = JSONObject().put("course_id", 1).put("rollcall_id", 10).put("number_code", bad)
            assertFalse(cache.applyEvent("number_rollcall_start", body))
        }
        assertNull(cache.getCode(10, 1))
    }

    @Test
    fun `teacher stop discards code writes tombstone and blocks replay until ttl expiry`() {
        var now = 10_000L
        val cache = NumberPushCache(clockMillis = { now }, elapsedMillis = { now })
        cache.applyEvent(
            "number_rollcall_start",
            JSONObject().put("course_id", "1").put("rollcall_id", "2").put("number_code", "1234"),
        )
        assertEquals("1234", cache.getCode("2", "1"))
        assertTrue(cache.applyEvent("instructor_stop_rollcall", JSONObject().put("course_id", 1).put("rollcall_id", 2)))
        assertNull(cache.getCode("2", "1"))
        assertTrue(cache.isDiscarded("2", "1"))
        // 墓碑存在期间重推同一点名也不会再入缓存
        assertFalse(
            cache.applyEvent(
                "number_rollcall_start",
                JSONObject().put("course_id", 1).put("rollcall_id", 2).put("number_code", "5678"),
            ),
        )
        assertNull(cache.getCode("2", "1"))
        // TTL（30 分钟）过期后墓碑失效，但已结束点名语义下重新发起会有新 rollcall_id
        now += PUSH_TTL_MILLIS + 1
        assertFalse(cache.isDiscarded("2", "1"))
    }

    @Test
    fun `explicit discard with course scopes tombstone and null course discards across courses`() {
        val cache = NumberPushCache()
        cache.discard("7", "10")
        assertTrue(cache.isDiscarded("7", "10"))
        assertFalse(cache.isDiscarded("7", "11"))

        val global = NumberPushCache()
        global.discard("7", null)
        assertTrue(global.isDiscarded("7", "11"))
        assertTrue(global.isDiscarded("7", null))
    }

    @Test
    fun `ambiguous course-less lookup returns null and student switch clears cache`() {
        val cache = NumberPushCache()
        cache.adoptStudent("2024001")
        cache.applyEvent("number_rollcall_start", JSONObject().put("course_id", 1).put("rollcall_id", 50).put("number_code", "1111"))
        cache.applyEvent("number_rollcall_start", JSONObject().put("course_id", 2).put("rollcall_id", 50).put("number_code", "2222"))
        assertNull("same rollcall id under two courses must not guess", cache.getCode(50, null))
        assertEquals("1111", cache.getCode(50, 1))
        // 换号清空所有缓存
        cache.adoptStudent("2024002")
        assertNull(cache.getCode(50, 1))
        assertEquals(0, cache.candidateCount())
    }

    @Test
    fun `candidate map keeps at most 10 newest items and course scope filters events`() {
        val cache = NumberPushCache()
        cache.setCourses(listOf("100", "200"))
        assertFalse(
            cache.applyEvent("number_rollcall_start", JSONObject().put("course_id", 999).put("rollcall_id", 1).put("number_code", "1111")),
        )
        (1..12).forEach { i ->
            cache.applyEvent(
                "number_rollcall_start",
                JSONObject().put("course_id", 100).put("rollcall_id", i).put("number_code", "%04d".format(i)),
            )
        }
        assertEquals(10, cache.candidateCount())
        assertNull(cache.getCode("1", 100))
        assertEquals("0012", cache.getCode("12", 100))
    }

    @Test
    fun `retry after header honors seconds and rfc1123 dates with five minute floor`() {
        val now = 1_700_000_000_000L
        assertEquals(now + 300_000L, computePushRetryAfterMillis(null, now))
        assertEquals(now + 300_000L, computePushRetryAfterMillis("10", now))
        assertEquals(now + 900_000L, computePushRetryAfterMillis("900", now))
        // 超大秒数不会溢出
        assertTrue(computePushRetryAfterMillis("9".repeat(30), now) >= now + 300_000L)
    }

    @Test
    fun `number push listener without start reports sanitized idle status`() {
        val listener = NumberPushListener(cookieProvider = { "sid=secret-cookie" })
        val status = listener.status()
        assertFalse(status.authenticated)
        assertFalse(status.namespaceConnected)
        assertEquals(0, status.candidateCount)
        listener.close()
        assertFalse(listener.getCode("1", "1") != null)
    }
}
