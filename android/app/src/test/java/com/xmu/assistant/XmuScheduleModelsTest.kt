package com.xmu.assistant

import java.io.IOException
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class XmuScheduleModelsTest {
    @Test
    fun `client requests current term then schedule with academic cookie`() {
        val requests = mutableListOf<QueryHttpRequest>()
        val transport = QueryHttpTransport { request ->
            requests += request
            val body = when {
                request.url.endsWith("kfdxnxqcx.do") ->
                    """{"datas":{"kfdxnxqcx":{"rows":[{"XNXQDM":"20261"}]}}}"""
                else ->
                    """{"success":true,"pkjgList":[]}"""
            }
            QueryHttpResponse(request.url, 200, null, body, emptyMap())
        }

        val result = XmuScheduleClient("JSESSIONID=fixture", transport)
            .fetchCurrentSchedule("123456")

        assertEquals("20261", result.termCode)
        // 20261 是已知学期（官方校历表内），不应额外请求 getZcxx（刷新更快）
        assertEquals(2, requests.size)
        assertEquals(null, result.currentWeek)
        assertTrue(requests.all { it.headers["Cookie"] == "JSESSIONID=fixture" })
        assertTrue(requests.all { it.headers["User-Agent"] == JwSessionMarkers.USER_AGENT })
        assertEquals(NetworkOperation.SCHEDULE, requests.first().operation)
        assertTrue(requests.none { it.url.endsWith("getZcxx.do") })
        assertTrue(requests.any { it.body.contains("XNXQDM=20261") && it.body.contains("XH=123456") })
    }

    @Test
    fun `unknown term requests current week for inference`() {
        val requests = java.util.Collections.synchronizedList(mutableListOf<QueryHttpRequest>())
        val transport = QueryHttpTransport { request ->
            requests += request
            val body = when {
                request.url.endsWith("kfdxnxqcx.do") ->
                    """{"datas":{"kfdxnxqcx":{"rows":[{"XNXQDM":"99991"}]}}}"""
                request.url.endsWith("getZcxx.do") ->
                    """{"currentZc":"3","zcList":[{"ZC":1},{"ZC":2},{"ZC":3}],"success":true}"""
                else ->
                    """{"success":true,"pkjgList":[]}"""
            }
            QueryHttpResponse(request.url, 200, null, body, emptyMap())
        }

        val result = XmuScheduleClient("JSESSIONID=fixture", transport)
            .fetchCurrentSchedule("123456")

        // 未知学期（99991 不在官方表内）会额外请求 getZcxx
        assertEquals(3, requests.size)
        assertEquals(3, result.currentWeek)
        assertTrue(requests.any { it.url.endsWith("getZcxx.do") })
    }

    @Test
    fun `bom prefixed schedule bodies parse through shared root helper`() {
        // 教务源真实出现过带 BOM 响应（score 侧先例）：xmuJsonRoot 统一剥离
        val bom = "﻿"
        val terms = parseXmuTermCodes(bom + """{"datas":{"kfdxnxqcx":{"rows":[{"XNXQDM":"20261"}]}}}""")
        org.junit.Assert.assertEquals(listOf("20261"), terms)
        org.junit.Assert.assertEquals("08:30", formatXmuTime(830))
    }

    @Test
    fun `current week parser reads bom prefixed payloads`() {
        // getZcxx.do 与课表同族响应：带 BOM 时必须仍能解析出周次，
        // 否则 runCatching 把 JSONException 吞成 null，学期外周的周次推断静默失效。
        assertEquals(3, parseXmuCurrentWeek("""{"currentZc":"3"}"""))
        assertEquals(3, parseXmuCurrentWeek("\uFEFF" + """{"currentZc":"3"}"""))
        // 越界与非法响应仍返回 null（调用方决定是否采信）
        org.junit.Assert.assertNull(parseXmuCurrentWeek("""{"currentZc":"0"}"""))
        org.junit.Assert.assertNull(parseXmuCurrentWeek("\uFEFF" + "<html>app</html>"))
    }

    @Test
    fun `malformed time values render empty instead of impossible clock`() {
        org.junit.Assert.assertEquals("", formatXmuTime(870)) // 8:70 不存在
        org.junit.Assert.assertEquals("", formatXmuTime(-5))
        org.junit.Assert.assertEquals("00:00", formatXmuTime(0))
    }

    @Test
    fun `parses numeric and string fields and preserves all source rows`() {
        val body = """
            {
              "success": true,
              "pkjgList": [
                {
                  "XQ": "4",
                  "KSJCDM": 1,
                  "JSJCDM": "2",
                  "KSSJ": "08:00",
                  "JSSJ": "09:40",
                  "KCMC": "课程G",
                  "JASMC": "教学楼B-205",
                  "JSXM": "老师S",
                  "ZCMC": "1-15周，单周"
                },
                {
                  "XQ": 4,
                  "KSJCDM": 1,
                  "JSJCDM": 2,
                  "KSSJ": 800,
                  "JSSJ": 940,
                  "KCMC": "课程G",
                  "JASMC": "教学楼B-205",
                  "JSXM": "老师S",
                  "ZCMC": "1-15周，单周"
                }
              ]
            }
        """.trimIndent()

        val entries = parseXmuScheduleEntries(body, "20261")

        assertEquals(2, entries.size)
        assertEquals(4, entries.first().weekday)
        assertEquals(1, entries.first().startSection)
        assertEquals(800, entries.first().startTime)
        assertEquals(940, entries.first().endTime)
        assertEquals("20261", entries.first().termCode)
        assertEquals("老师S", entries.first().teacher)
    }

    @Test
    fun `selects the active academic term for the current date regardless of server row order`() {
        assertEquals(
            "20261",
            selectXmuCurrentTermCode(
                listOf("20252", "20261", "20251"),
                today = LocalDate.of(2026, 10, 15),
            ),
        )
        // 秋季学期末（12 月）教务提前开放春季 20262 时，仍识别当前进行中的 20261，不抢切到下学期
        assertEquals(
            "20261",
            selectXmuCurrentTermCode(
                listOf("20262", "20261", "20252"),
                today = LocalDate.of(2026, 12, 23),
            ),
        )
        // 春季学期末（6 月中）提前开放夏季短学期 20253 与秋季 20261 时，仍识别 20252
        assertEquals(
            "20252",
            selectXmuCurrentTermCode(
                listOf("20261", "20253", "20252", "20251"),
                today = LocalDate.of(2026, 6, 15),
            ),
        )
    }

    @Test
    fun `selects the summer short term during summer window and nearest upcoming term in vacation`() {
        // 2027 年 7 月夏季短学期窗口内：20263 正在进行，应优先于已结束的 20262 与未开始的 20271
        assertEquals(
            "20263",
            selectXmuCurrentTermCode(
                listOf("20261", "20262", "20263", "20271"),
                today = LocalDate.of(2027, 7, 5),
            ),
        )
        assertEquals(
            "20263",
            selectXmuCurrentTermCode(
                listOf("20271", "20263", "20262", "20261"),
                today = LocalDate.of(2027, 7, 5),
            ),
        )
        // 暑假（8 月中，短学期已结束、秋季即将开学）：选择距离今天最近的 20261，而非预置的 20262
        assertEquals(
            "20261",
            selectXmuCurrentTermCode(
                listOf("20262", "20261", "20253", "20252"),
                today = LocalDate.of(2026, 8, 15),
            ),
        )
        // 寒假（1 月中，秋季已结束、春季即将开学）：选择即将开学的 20262
        assertEquals(
            "20262",
            selectXmuCurrentTermCode(
                listOf("20263", "20262", "20261"),
                today = LocalDate.of(2027, 1, 20),
            ),
        )
    }

    @Test
    fun `recognizes active term for future years beyond official calendar table`() {
        // 2028 年 12 月：20281 未录入官方校历表，仍按估算窗口识别为当前进行中学期，不切到提前出现的 20282
        assertEquals(
            "20281",
            selectXmuCurrentTermCode(
                listOf("20282", "20281", "20272"),
                today = LocalDate.of(2028, 12, 10),
            ),
        )
    }

    @Test
    fun `ignores malformed term codes when choosing`() {
        // 非 4 位学年+1 位学期格式的代码不参与选择，也不会炸
        assertEquals("20261", selectXmuCurrentTermCode(listOf("garbage", "20261", ""), today = LocalDate.of(2026, 10, 1)))
        assertEquals(null, selectXmuCurrentTermCode(emptyList(), today = LocalDate.of(2026, 10, 1)))
    }

    @Test
    fun `fetchCurrentSchedule stays on active old term when new term appears empty`() {
        val requests = mutableListOf<QueryHttpRequest>()
        val transport = QueryHttpTransport { request ->
            requests += request
            val body = when {
                request.url.endsWith("kfdxnxqcx.do") ->
                    """{"datas":{"kfdxnxqcx":{"rows":[{"XNXQDM":"20262"},{"XNXQDM":"20261"},{"XNXQDM":"20252"}]}}}"""
                request.body.contains("XNXQDM=20261") ->
                    """{"success":true,"pkjgList":[{"XQ":1,"KSJCDM":1,"JSJCDM":2,"KSSJ":"08:00","JSSJ":"09:40","KCMC":"高等数学","JASMC":"海韵101","JSXM":"老师甲","ZCMC":"1-16周"}]}"""
                else ->
                    """{"success":true,"pkjgList":[]}"""
            }
            QueryHttpResponse(request.url, 200, null, body, emptyMap())
        }

        val result = XmuScheduleClient("JSESSIONID=fixture", transport)
            .fetchCurrentSchedule("123456", today = LocalDate.of(2026, 12, 23))

        assertEquals("20261", result.termCode)
        assertEquals(1, result.entries.size)
        assertEquals("高等数学", result.entries.single().courseName)
        // 直接命中当前学期，仅发 kfdxnxqcx + queryXspkjg(20261) 两次请求，不浪费请求拉空的新学期
        assertEquals(2, requests.size)
        assertTrue(requests.none { it.body.contains("XNXQDM=20262") })
    }

    @Test
    fun `fetchCurrentSchedule falls back from empty upcoming term to previous term with courses`() {
        val requests = mutableListOf<QueryHttpRequest>()
        val transport = QueryHttpTransport { request ->
            requests += request
            val body = when {
                request.url.endsWith("kfdxnxqcx.do") ->
                    """{"datas":{"kfdxnxqcx":{"rows":[{"XNXQDM":"20262"},{"XNXQDM":"20261"}]}}}"""
                request.body.contains("XNXQDM=20262") ->
                    """{"success":true,"pkjgList":[]}"""
                request.body.contains("XNXQDM=20261") ->
                    """{"success":true,"pkjgList":[{"XQ":2,"KSJCDM":3,"JSJCDM":4,"KSSJ":"10:10","JSSJ":"11:50","KCMC":"数据结构","JASMC":"海韵202","JSXM":"老师乙","ZCMC":"1-16周"}]}"""
                else ->
                    """{"success":true,"pkjgList":[]}"""
            }
            QueryHttpResponse(request.url, 200, null, body, emptyMap())
        }

        // 寒假 2027-01-20：先尝试即将开学的 20262，发现为空后自动回退到仍有课表的 20261
        val result = XmuScheduleClient("JSESSIONID=fixture", transport)
            .fetchCurrentSchedule("123456", today = LocalDate.of(2027, 1, 20))

        assertEquals("20261", result.termCode)
        assertEquals("数据结构", result.entries.single().courseName)
        assertEquals(3, requests.size)
    }

    @Test
    fun `fetchCurrentSchedule previews upcoming term in vacation once its schedule is populated`() {
        val requests = mutableListOf<QueryHttpRequest>()
        val transport = QueryHttpTransport { request ->
            requests += request
            val body = when {
                request.url.endsWith("kfdxnxqcx.do") ->
                    """{"datas":{"kfdxnxqcx":{"rows":[{"XNXQDM":"20262"},{"XNXQDM":"20261"}]}}}"""
                request.body.contains("XNXQDM=20262") ->
                    """{"success":true,"pkjgList":[{"XQ":3,"KSJCDM":1,"JSJCDM":2,"KSSJ":"08:00","JSSJ":"09:40","KCMC":"操作系统","JASMC":"海韵301","JSXM":"老师丙","ZCMC":"1-16周"}]}"""
                else ->
                    """{"success":true,"pkjgList":[]}"""
            }
            QueryHttpResponse(request.url, 200, null, body, emptyMap())
        }

        val result = XmuScheduleClient("JSESSIONID=fixture", transport)
            .fetchCurrentSchedule("123456", today = LocalDate.of(2027, 1, 20))

        assertEquals("20262", result.termCode)
        assertEquals("操作系统", result.entries.single().courseName)
        assertEquals(2, requests.size)
    }

    @Test
    fun `fetchCurrentSchedule crosses empty summer short term and empty upcoming term to last populated term`() {
        val requestedTerms = mutableListOf<String>()
        val transport = QueryHttpTransport { request ->
            val body = when {
                request.url.endsWith("kfdxnxqcx.do") ->
                    """{"datas":{"kfdxnxqcx":{"rows":[{"XNXQDM":"20261"},{"XNXQDM":"20253"},{"XNXQDM":"20252"},{"XNXQDM":"20251"}]}}}"""
                request.url.endsWith("getZcxx.do") ->
                    """{"currentZc":"2","success":true}"""
                request.url.endsWith("queryXspkjg.do") -> {
                    val term = Regex("""XNXQDM=(\d+)""").find(request.body)?.groupValues?.get(1).orEmpty()
                    requestedTerms += term
                    if (term == "20252") {
                        """{"success":true,"pkjgList":[{"XQ":4,"KSJCDM":1,"JSJCDM":2,"KSSJ":"08:00","JSSJ":"09:40","KCMC":"计算机网络","JASMC":"海韵401","JSXM":"老师丁","ZCMC":"1-16周"}]}"""
                    } else {
                        """{"success":true,"pkjgList":[]}"""
                    }
                }
                else -> """{"success":true,"pkjgList":[]}"""
            }
            QueryHttpResponse(request.url, 200, null, body, emptyMap())
        }

        // 7 月初夏季短学期窗口：20253 无课 -> 20261 尚未出课 -> 回退到 20252
        val result = XmuScheduleClient("JSESSIONID=fixture", transport)
            .fetchCurrentSchedule("123456", today = LocalDate.of(2026, 7, 5))

        assertEquals("20252", result.termCode)
        assertEquals(listOf("20253", "20261", "20252"), requestedTerms)
        assertEquals(null, result.currentWeek)
    }

    @Test
    fun `fetchCurrentSchedule caps empty fallback probes and preserves session errors`() {
        val requestedTerms = mutableListOf<String>()
        val allEmptyTransport = QueryHttpTransport { request ->
            val body = when {
                request.url.endsWith("kfdxnxqcx.do") ->
                    """{"datas":{"kfdxnxqcx":{"rows":[{"XNXQDM":"20262"},{"XNXQDM":"20261"},{"XNXQDM":"20252"},{"XNXQDM":"20251"},{"XNXQDM":"20242"}]}}}"""
                request.url.endsWith("queryXspkjg.do") -> {
                    Regex("""XNXQDM=(\d+)""").find(request.body)?.groupValues?.get(1)?.let { requestedTerms += it }
                    """{"success":true,"pkjgList":[]}"""
                }
                else -> """{"success":true,"pkjgList":[]}"""
            }
            QueryHttpResponse(request.url, 200, null, body, emptyMap())
        }

        val emptyResult = XmuScheduleClient("JSESSIONID=fixture", allEmptyTransport)
            .fetchCurrentSchedule("123456", today = LocalDate.of(2026, 12, 23))

        // 全部为空时保留主候选学期 20261，且最多探测 1 主 + 2 回退 = 3 个学期
        assertEquals("20261", emptyResult.termCode)
        assertTrue(emptyResult.entries.isEmpty())
        assertEquals(listOf("20261", "20262", "20252"), requestedTerms)

        // 回退期间遇到会话过期必须上抛（不能静默吞掉）
        val expiredOnFallback = QueryHttpTransport { request ->
            when {
                request.url.endsWith("kfdxnxqcx.do") ->
                    QueryHttpResponse(request.url, 200, null, """{"datas":{"kfdxnxqcx":{"rows":[{"XNXQDM":"20262"},{"XNXQDM":"20261"}]}}}""", emptyMap())
                request.body.contains("XNXQDM=20262") ->
                    QueryHttpResponse(request.url, 200, null, """{"success":true,"pkjgList":[]}""", emptyMap())
                else ->
                    QueryHttpResponse(request.url, 401, null, "unauthorized", emptyMap())
            }
        }
        assertThrows(ScheduleSessionExpiredException::class.java) {
            XmuScheduleClient("JSESSIONID=fixture", expiredOnFallback)
                .fetchCurrentSchedule("123456", today = LocalDate.of(2027, 1, 20))
        }
    }

    @Test
    fun `week three keeps data structures on Monday and Tuesday`() {
        val body = """
            {
              "success": true,
              "pkjgList": [
                {
                  "XQ": 1,
                  "KSJCDM": 1,
                  "JSJCDM": 2,
                  "KSSJ": "08:00",
                  "JSSJ": "09:40",
                  "KCMC": "课程C",
                  "JASMC": "教学楼101",
                  "JSXM": "教师甲",
                  "ZCMC": "1-16周"
                },
                {
                  "XQ": 2,
                  "KSJCDM": 1,
                  "JSJCDM": 2,
                  "KSSJ": "08:00",
                  "JSSJ": "09:40",
                  "KCMC": "课程C",
                  "JASMC": "教学楼102",
                  "JSXM": "教师乙",
                  "ZCMC": "1-16周"
                }
              ]
            }
        """.trimIndent()

        val entries = parseXmuScheduleEntries(body, "20261").forWeek(3)

        assertEquals(setOf(1, 2), entries.map { it.weekday }.toSet())
        assertEquals(2, entries.count { it.courseName == "课程C" })
    }

    @Test
    fun `groups parallel teacher or room records into one display course`() {
        val entries = listOf(
            XmuScheduleEntry(2, 3, 4, 1000, 1140, "课程C", "嘉庚二号楼101", "教师甲", "1-16周", "20261"),
            XmuScheduleEntry(2, 3, 4, 1000, 1140, "课程C", "嘉庚二号楼102", "教师乙", "1-16周", "20261"),
        )

        val groups = entries.groupForDisplay()

        assertEquals(1, groups.size)
        assertEquals(listOf("嘉庚二号楼101", "嘉庚二号楼102"), groups.single().rooms)
        assertEquals(listOf("教师甲", "教师乙"), groups.single().teachers)
        assertEquals(
            listOf(
                XmuScheduleVariant("嘉庚二号楼101", "教师甲", "1-16周"),
                XmuScheduleVariant("嘉庚二号楼102", "教师乙", "1-16周"),
            ),
            groups.single().variants,
        )
        assertTrue(groups.single().courseName.contains("课程C"))
    }

    @Test
    fun `complementary weeks keep the week to room mapping per variant`() {
        // 同一课程同一时间，周次互补但教室不同（1-8 周在 A 教室、9-16 周在 B 教室）：
        // 合并为一个显示组，但每个 variant 必须保留自己的周次，避免"哪段周次在哪教室"丢失。
        val entries = listOf(
            XmuScheduleEntry(1, 1, 2, 800, 940, "大学英语", "嘉庚一号楼201", "教师甲", "1-8周", "20261"),
            XmuScheduleEntry(1, 1, 2, 800, 940, "大学英语", "嘉庚一号楼301", "教师乙", "9-16周", "20261"),
        )

        val groups = entries.groupForDisplay()

        assertEquals(1, groups.size)
        val group = groups.single()
        assertEquals("1-8周；9-16周", group.weeks)
        assertEquals(
            setOf(
                XmuScheduleVariant("嘉庚一号楼201", "教师甲", "1-8周"),
                XmuScheduleVariant("嘉庚一号楼301", "教师乙", "9-16周"),
            ),
            group.variants.toSet(),
        )
        // 周次与教室必须一一对应，而不是各自去重后无法对齐
        assertEquals(
            mapOf("1-8周" to "嘉庚一号楼201", "9-16周" to "嘉庚一号楼301"),
            group.variants.associate { it.weeks to it.room },
        )
    }

    @Test
    fun `parses current term code list from academic response`() {
        val body = """
            {
              "datas": {
                "kfdxnxqcx": {
                  "rows": [
                    {"XNXQDM": "20261"},
                    {"XNXQDM": "20252"}
                  ]
                }
              }
            }
        """.trimIndent()

        assertEquals(listOf("20261", "20252"), parseXmuTermCodes(body))
    }

    @Test
    fun `schedule parser and term parser ignore explicit json null fields`() {
        val termBody = """{"datas":{"kfdxnxqcx":{"rows":[{"XNXQDM":null},{"XNXQDM":"20261"}]}}}"""
        assertEquals(listOf("20261"), parseXmuTermCodes(termBody))

        val scheduleBody = """{"success":true,"pkjgList":[{"XQ":1,"KSJCDM":1,"JSJCDM":2,"KSSJ":800,"JSSJ":940,"KCMC":null,"KCM":"线上通识课","JASMC":null,"JSXM":null,"ZCMC":"1-16周"}]}"""
        val entry = parseXmuScheduleEntries(scheduleBody, "20261").single()
        assertEquals("线上通识课", entry.courseName)
        assertEquals("", entry.room)
        assertEquals("", entry.teacher)
    }

    @Test
    fun `formats hhmm values`() {
        assertEquals("08:00", formatXmuTime(800))
        assertEquals("09:40", formatXmuTime(940))
    }

    @Test
    fun `client classifies login html and network failures without exposing response content`() {
        val loginTransport = QueryHttpTransport { request ->
            QueryHttpResponse(
                request.url,
                200,
                null,
                """<html><form action="/authserver/login"><input id="pwdEncryptSalt"></form></html>""",
                emptyMap(),
            )
        }
        assertThrows(ScheduleSessionExpiredException::class.java) {
            XmuScheduleClient("expired", loginTransport).fetchTermCodes()
        }

        val networkTransport = QueryHttpTransport { throw IOException("private network detail") }
        assertThrows(ScheduleNetworkException::class.java) {
            XmuScheduleClient("cookie", networkTransport).fetchTermCodes()
        }
    }

    @Test
    fun `client never classifies server errors as session expired`() {
        // 风控红线：5xx 与无登录特征的服务端 HTML 页绝不能判会话过期（避免误触发 CAS 续登）
        val serverErrorTransport = QueryHttpTransport { request ->
            QueryHttpResponse(request.url, 500, null, "<html><body>数据库繁忙，请稍后再试</body></html>", emptyMap())
        }
        assertThrows(ScheduleResponseException::class.java) {
            XmuScheduleClient("cookie", serverErrorTransport).fetchTermCodes()
        }

        val genericHtmlTransport = QueryHttpTransport { request ->
            QueryHttpResponse(request.url, 200, null, "<html><body>教务系统维护中</body></html>", emptyMap())
        }
        assertThrows(ScheduleResponseException::class.java) {
            XmuScheduleClient("cookie", genericHtmlTransport).fetchTermCodes()
        }
    }
}
