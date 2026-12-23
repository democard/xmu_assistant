package com.xmu.assistant

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SchedulePlannerTest {
    @Test
    fun `week parser supports ranges and odd even expressions`() {
        // 畸形超大范围端点按教学周上界钳制：全量展开会在调用线程 OOM/卡死
        org.junit.Assert.assertEquals(
            (1..25).toSet(),
            parseXmuWeekExpression("1-2147483647周").weeks,
        )
        org.junit.Assert.assertEquals(
            setOf(20, 22, 24),
            parseXmuWeekExpression("20-999999999周，双周").weeks,
        )
        assertEquals((1..16).toSet(), parseXmuWeekExpression("1-16周").weeks)
        assertEquals(setOf(1, 3, 5, 7, 9, 11, 13, 15), parseXmuWeekExpression("1-15周，单周").weeks)
        assertEquals(setOf(2, 4, 6, 8, 10, 12, 14, 16), parseXmuWeekExpression("2-16周，双周").weeks)
        assertEquals(setOf(1, 2, 7, 9, 10, 11, 12), parseXmuWeekExpression("1-2,7,9-12周").weeks)
        assertEquals(
            setOf(1, 2, 4, 6, 8, 9, 11, 13),
            parseXmuWeekExpression("1-2,4-6双周,8-9,11-13单周").weeks,
        )
    }

    @Test
    fun `week parser accepts chinese dashes parentheses and a standalone parity suffix`() {
        assertEquals(
            setOf(1, 3, 5, 7, 9, 11, 13, 15),
            parseXmuWeekExpression("第1—16周（单周）").weeks,
        )
        assertEquals(
            setOf(1, 3, 5, 7, 9, 11, 13, 15),
            parseXmuWeekExpression("1-16周,单周").weeks,
        )
        assertEquals(
            setOf(2, 4, 6, 8, 10, 12, 14, 16),
            parseXmuWeekExpression("1～16周/双").weeks,
        )
    }

    @Test
    fun `huge ranges are clamped before the range is materialised`() {
        // 钳制必须作用在端点上：若先构造 (start..end) 再过滤，"1-2147483647周"
        // 要遍历 20 亿项（JVM 上约 1 秒，ART/主线程上就是卡死/ANR）。
        // 用相对耗时判定，避免依赖机器绝对速度。
        repeat(3) {
            parseXmuWeekExpression("1-25周")
            parseXmuWeekExpression("1-2147483647周")
        }
        val smallMs = measureMillis { repeat(20) { parseXmuWeekExpression("1-25周") } }
        val hugeMs = measureMillis { parseXmuWeekExpression("1-2147483647周") }

        assertEquals((1..25).toSet(), parseXmuWeekExpression("1-2147483647周").weeks)
        assertTrue(
            "huge range must be clamped before materialising (huge=${hugeMs}ms small=${smallMs}ms)",
            hugeMs < smallMs * 100 + 100,
        )
    }

    @Test
    fun `single week forms are bounded by the teaching week cap`() {
        assertEquals(setOf(3), parseXmuWeekExpression("第3周").weeks)
        assertEquals(setOf(1, 24), parseXmuWeekExpression("第1周,第24周").weeks)
        // 语法有效但越界的周次保持可解析空集，不能被下游误扩为全学期。
        assertEquals(emptySet<Int>(), parseXmuWeekExpression("第2147483647周").weeks)
        assertTrue(parseXmuWeekExpression("第2147483647周").parseable)
        assertEquals(emptySet<Int>(), parseXmuWeekExpression("100-200周").weeks)
    }

    @Test
    fun `attached parity does not filter unrelated week tokens`() {
        val expected = (1..8).toSet() + setOf(11, 13, 15)
        assertEquals(expected, parseXmuWeekExpression("1-8周,10-16周(单周)").weeks)
        assertEquals(expected, parseXmuWeekExpression("10-16周(单周),1-8周").weeks)
        assertEquals(setOf(1, 2, 4, 6), parseXmuWeekExpression("1-2周,4-6双周").weeks)
        assertEquals(setOf(1, 3, 5, 7, 11, 13, 15), parseXmuWeekExpression("1-8周,10-16周,单周").weeks)
    }

    @Test
    fun `parenthesized abbreviated parity is recognized in attached and standalone forms`() {
        listOf("1-6周(单)", "1-6周（单）", "1-6周,(单)", "1-6周,（单）").forEach { expression ->
            assertEquals(expression, setOf(1, 3, 5), parseXmuWeekExpression(expression).weeks)
        }
        listOf("1-6周(双)", "1-6周（双）", "1-6周,(双)", "1-6周,（双）").forEach { expression ->
            assertEquals(expression, setOf(2, 4, 6), parseXmuWeekExpression(expression).weeks)
        }
        assertEquals((1..6).toSet(), parseXmuWeekExpression("1-6周（单双）").weeks)
    }

    @Test
    fun `valid empty week selection stays empty in filters and week index`() {
        listOf("2-2单周", "1-1双周", "26-30周", "第2147483647周").forEach { expression ->
            val parsed = parseXmuWeekExpression(expression)
            assertTrue(expression, parsed.parseable)
            assertTrue(expression, parsed.weeks.isEmpty())
            val entry = fixtureEntry(weeks = expression)
            assertTrue(expression, (1..25).all { listOf(entry).forWeek(it).isEmpty() })
            assertTrue(expression, indexXmuScheduleByWeek(listOf(entry)).values.all { it.isEmpty() })
        }
    }

    @Test
    fun `mixed parity remains consistent across direct filtering and week index`() {
        val entry = fixtureEntry(weeks = "1-8周,10-16周(单周)")
        val expected = (1..8).toSet() + setOf(11, 13, 15)
        val index = indexXmuScheduleByWeek(listOf(entry))
        for (week in 1..25) {
            assertEquals(week in expected, listOf(entry).forWeek(week).isNotEmpty())
            assertEquals(week in expected, index[week].orEmpty().isNotEmpty())
        }
    }

    private fun measureMillis(block: () -> Unit): Long {
        val started = System.nanoTime()
        block()
        return (System.nanoTime() - started) / 1_000_000
    }

    @Test
    fun `week parser treats a combined parity token as no parity constraint`() {
        // 「单双」是"单双周都上"的合并写法，不带奇偶约束：不能因为
        // "1-16周单双" 以「双」结尾（或含「双周」）就被判成只上双周。
        assertEquals((1..16).toSet(), parseXmuWeekExpression("1-16周单双").weeks)
        assertEquals((1..16).toSet(), parseXmuWeekExpression("1-16单双周").weeks)
        assertEquals((1..16).toSet(), parseXmuWeekExpression("第1-16周（单双）").weeks)
        // 混排：带「单双」的 token 保持全周，另一个 token 仍按自身「单周」约束
        assertEquals(
            setOf(1, 2, 3, 5, 7, 9, 11, 13, 15),
            parseXmuWeekExpression("1-2单双,3-15单周").weeks,
        )
    }

    @Test
    fun `malformed or blank week metadata remains visible`() {
        assertFalse(parseXmuWeekExpression("").parseable)
        assertFalse(parseXmuWeekExpression("待定").parseable)
        val entry = fixtureEntry(weeks = "待定")
        assertTrue(isXmuScheduleEntryActiveInWeek(entry, 8))
    }

    @Test
    fun `schedule filtering keeps only selected week`() {
        val entries = listOf(
            fixtureEntry(courseName = "全周", weeks = "1-16周"),
            fixtureEntry(courseName = "单周", weeks = "1-15周，单周"),
            fixtureEntry(courseName = "双周", weeks = "2-16周，双周"),
        )

        assertEquals(listOf("全周", "单周"), entries.forWeek(3).map { it.courseName })
        assertEquals(listOf("全周", "双周"), entries.forWeek(4).map { it.courseName })
    }

    @Test
    fun `official fallback calendar calculates before and teaching weeks`() {
        val calendar = xmuAcademicCalendarForTerm("20261")
        assertEquals(LocalDate.of(2026, 9, 7), calendar?.startDate)
        assertEquals(
            XmuTermPhase.BEFORE,
            xmuAcademicWeekFor(calendar, LocalDate.of(2026, 8, 14)).phase,
        )
        assertEquals(
            1,
            xmuAcademicWeekFor(calendar, LocalDate.of(2026, 9, 7)).week,
        )
        assertEquals(
            2,
            xmuAcademicWeekFor(calendar, LocalDate.of(2026, 9, 14)).week,
        )
        assertEquals(
            XmuTermPhase.AFTER,
            xmuAcademicWeekFor(calendar, LocalDate.of(2027, 1, 10)).phase,
        )
    }

    @Test
    fun `unknown term does not invent a week`() {
        assertNull(xmuAcademicCalendarForTerm("unknown"))
        assertEquals(
            XmuTermPhase.UNKNOWN,
            xmuAcademicWeekFor(null, LocalDate.of(2026, 8, 14)).phase,
        )
    }

    @Test
    fun `official calendar covers recent fall and spring terms`() {
        // 覆盖 2023-2026 学年，任何在校生都能得到正确日期
        assertEquals(LocalDate.of(2023, 9, 11), xmuAcademicCalendarForTerm("20231")?.startDate)
        assertEquals(LocalDate.of(2024, 2, 26), xmuAcademicCalendarForTerm("20232")?.startDate)
        assertEquals(LocalDate.of(2024, 9, 2), xmuAcademicCalendarForTerm("20241")?.startDate)
        assertEquals(LocalDate.of(2025, 2, 17), xmuAcademicCalendarForTerm("20242")?.startDate)
        assertEquals(LocalDate.of(2025, 9, 1), xmuAcademicCalendarForTerm("20251")?.startDate)
        assertEquals(LocalDate.of(2026, 3, 2), xmuAcademicCalendarForTerm("20252")?.startDate)
        assertEquals(LocalDate.of(2026, 9, 7), xmuAcademicCalendarForTerm("20261")?.startDate)
        assertEquals(LocalDate.of(2027, 2, 15), xmuAcademicCalendarForTerm("20262")?.startDate)
    }

    @Test
    fun `inferred calendar recovers term start from current week`() {
        // 模拟开学第 3 周（2026-09-21 周一），系统返回 currentZc=3
        val inferred = xmuCalendarInferredFromCurrentWeek(
            termCode = "20261",
            currentWeek = 3,
            today = LocalDate.of(2026, 9, 21),
        )
        assertEquals(LocalDate.of(2026, 9, 7), inferred.startDate)
        assertEquals("2026—2027学年", inferred.academicYearLabel)
        assertEquals("第一学期", inferred.semesterLabel)
        // 第 3 周应该是教学周
        assertEquals(
            XmuTermPhase.DURING,
            xmuAcademicWeekFor(inferred, LocalDate.of(2026, 9, 21)).phase,
        )
        assertEquals(3, xmuAcademicWeekFor(inferred, LocalDate.of(2026, 9, 21)).week)
    }

    @Test
    fun `inferred calendar handles spring and summer terms`() {
        val spring = xmuCalendarInferredFromCurrentWeek(
            termCode = "20272",
            currentWeek = 5,
            today = LocalDate.of(2027, 3, 15),
        )
        assertEquals("第二学期", spring.semesterLabel)
        assertEquals(LocalDate.of(2027, 2, 15), spring.startDate)

        val summer = xmuCalendarInferredFromCurrentWeek(
            termCode = "20273",
            currentWeek = 2,
            today = LocalDate.of(2027, 6, 21),
        )
        assertEquals("夏季学期", summer.semesterLabel)
    }

    @Test
    fun `inference rejects summer holiday false values`() {
        // 暑假（8 月）手动设第 3 周：反推开学日 7/27 落在暑假，应拒绝
        val rejected = xmuTryInferCalendar(
            termCode = "20261",
            currentWeek = 3,
            today = LocalDate.of(2026, 8, 14),
        )
        assertNull(rejected)
    }

    @Test
    fun `inference accepts real term start after term begins`() {
        // 开学第 3 周（9/21 周一），反推开学日 9/7，落在合理窗口，应接受
        val accepted = xmuTryInferCalendar(
            termCode = "20261",
            currentWeek = 3,
            today = LocalDate.of(2026, 9, 21),
        )
        assertEquals(LocalDate.of(2026, 9, 7), accepted?.startDate)
    }

    @Test
    fun `inference still works late in term beyond the fixed sixty day cap`() {
        // 开学第 12 周（11/27 周五），开学日距今约 81 天，超过固定 60 天上限；
        // 窗口随周次自适应（12*7+7=91 天）后应仍能反推成功。
        val accepted = xmuTryInferCalendar(
            termCode = "20261",
            currentWeek = 12,
            today = LocalDate.of(2026, 11, 27),
        )
        assertEquals(LocalDate.of(2026, 9, 7), accepted?.startDate)

        // 第 18 周（学期末）反推也应成功，覆盖整学期。
        val last = xmuTryInferCalendar(
            termCode = "20261",
            currentWeek = 18,
            today = LocalDate.of(2027, 1, 8),
        )
        assertEquals(LocalDate.of(2026, 9, 7), last?.startDate)
    }

    @Test
    fun `adaptive window still rejects a nonsense week during summer`() {
        // 暑假（8/14）系统返回 currentZc=1（暑假不可靠值），即便窗口自适应，
        // 反推开学日 8/10 落在暑假窗口外（秋季应 9 月开学），应拒绝。
        val rejected = xmuTryInferCalendar(
            termCode = "20261",
            currentWeek = 1,
            today = LocalDate.of(2026, 8, 14),
        )
        assertNull(rejected)
    }

    @Test
    fun `summer short term accepts a real june start and rejects august holiday`() {
        // 20273 夏季短学期：6/14（周一）开学，6/22（周二）是第 2 周，反推开学日应回到 6/14
        val accepted = xmuTryInferCalendar(
            termCode = "20273",
            currentWeek = 2,
            today = LocalDate.of(2027, 6, 22),
        )
        assertEquals(LocalDate.of(2027, 6, 14), accepted?.startDate)

        // 暑假 8 月 currentZc=1 反推 8/9（8/14 周六所在周周一）：夏季窗口 6/1-7/31 之外，应拒绝
        val rejected = xmuTryInferCalendar(
            termCode = "20273",
            currentWeek = 1,
            today = LocalDate.of(2027, 8, 14),
        )
        assertNull(rejected)
    }

    @Test
    fun `manual calibration becomes an automatic baseline that advances with dates`() {
        // 手动校准语义：用户指定「今天是第 5 周」（2026-10-05 周一）→ 反推开学日 9/7。
        val calibration = xmuTryInferCalendar(
            termCode = "20261",
            currentWeek = 5,
            today = LocalDate.of(2026, 10, 5),
        )
        assertEquals(LocalDate.of(2026, 9, 7), calibration?.startDate)

        // 校准当天：应显示第 5 周（手动基准生效）
        assertEquals(
            5,
            xmuAcademicWeekFor(calibration, LocalDate.of(2026, 10, 5)).week,
        )
        // 校准后同周内任意一天：仍是第 5 周
        assertEquals(
            5,
            xmuAcademicWeekFor(calibration, LocalDate.of(2026, 10, 9)).week,
        )
        // 跨过周一：自动推进到第 6 周（以手动基准为锚点的自动判断）
        assertEquals(
            6,
            xmuAcademicWeekFor(calibration, LocalDate.of(2026, 10, 12)).week,
        )
        // 学期末仍在自动推进
        assertEquals(
            18,
            xmuAcademicWeekFor(calibration, LocalDate.of(2027, 1, 8)).week,
        )
    }

    @Test
    fun `inferred calendar defaults to nineteen weeks so week nineteen courses survive`() {
        // 表外学期（官方表没有）反推时默认 19 周：第 19 周课程不能被钳制丢失。
        val inferred = xmuCalendarInferredFromCurrentWeek(
            termCode = "20271",
            currentWeek = 3,
            today = LocalDate.of(2027, 9, 20),
        )
        assertEquals(19, inferred.totalWeeks)
        // 第 19 周在学期内，week 计算不被 coerce 到 18
        val week19 = xmuAcademicWeekFor(
            inferred,
            inferred.startDate.plusDays(18L * 7L),
        )
        assertEquals(XmuTermPhase.DURING, week19.phase)
        assertEquals(19, week19.week)

        // xmuTryInferCalendar 默认也是 19 周
        val accepted = xmuTryInferCalendar(
            termCode = "20271",
            currentWeek = 3,
            today = LocalDate.of(2027, 9, 20),
        )
        assertEquals(19, accepted?.totalWeeks)
    }

    private fun fixtureEntry(
        courseName: String = "fixture",
        weeks: String = "1-16周",
    ) = XmuScheduleEntry(
        weekday = 1,
        startSection = 1,
        endSection = 2,
        startTime = 800,
        endTime = 940,
        courseName = courseName,
        room = "C204",
        teacher = "老师",
        weeks = weeks,
        termCode = "20261",
    )

    // ===== 2026-08-30 补测债：周历索引与日历函数 =====

    @Test
    fun `index by week buckets parseable entries and keeps unparseable everywhere`() {
        val parseable = fixtureEntry(courseName = "A", weeks = "1-2周")
        val unparseable = fixtureEntry(courseName = "B", weeks = "待定")
        val index = indexXmuScheduleByWeek(listOf(parseable, unparseable))
        assertEquals(listOf(parseable, unparseable), index[1])
        assertEquals(listOf(parseable, unparseable), index[2])
        assertEquals(listOf(unparseable), index[3])
        // 周次不可解析的条目按设计全周保留显示（与 forWeek 语义一致）
        assertEquals(listOf(unparseable), index[16])
        // 上限 25 周覆盖：索引键全集 0..25
        assertEquals((0..25).toSet(), index.keys)
    }

    @Test
    fun `index by week clamps entries beyond week 25 cap`() {
        val long = fixtureEntry(courseName = "C", weeks = "1-30周")
        val index = indexXmuScheduleByWeek(listOf(long))
        assertEquals(listOf(long), index[25])
        val week26: List<XmuScheduleEntry> = index[26] ?: emptyList()
        assertEquals(emptyList<XmuScheduleEntry>(), week26)
    }

    @Test
    fun `index by week on empty entries yields empty map`() {
        assertTrue(indexXmuScheduleByWeek(emptyList()).isEmpty())
    }

    @Test
    fun `week start offsets from calendar start by seven day weeks`() {
        val calendar = XmuAcademicCalendar(
            termCode = "20261", academicYearLabel = "2025-2026", semesterLabel = "2",
            startDate = LocalDate.of(2026, 2, 23), endDate = LocalDate.of(2026, 6, 28),
        )
        assertEquals(LocalDate.of(2026, 2, 23), xmuWeekStart(calendar, 1))
        assertEquals(LocalDate.of(2026, 3, 2), xmuWeekStart(calendar, 2))
        assertEquals(LocalDate.of(2026, 6, 29), xmuWeekStart(calendar, 19))
        assertEquals(null, xmuWeekStart(null, 1))
    }

    @Test
    fun `week date range renders monday to sunday with fallback label`() {
        val calendar = XmuAcademicCalendar(
            termCode = "20261", academicYearLabel = "y", semesterLabel = "s",
            startDate = LocalDate.of(2026, 2, 23), endDate = LocalDate.of(2026, 6, 28),
        )
        assertEquals("2月23日—3月1日", xmuWeekDateRange(calendar, 1))
        assertEquals("3月2日—3月8日", xmuWeekDateRange(calendar, 2))
        assertEquals("日期待设置", xmuWeekDateRange(null, 1))
    }

    @Test
    fun `weekday mapping collapses sunday to seven`() {
        assertEquals(1, xmuWeekdayFrom(LocalDate.of(2026, 2, 23)))  // 周一
        assertEquals(6, xmuWeekdayFrom(LocalDate.of(2026, 2, 28)))  // 周六
        assertEquals(7, xmuWeekdayFrom(LocalDate.of(2026, 3, 1)))   // 周日
        assertEquals(listOf("一", "二", "三", "四", "五", "六", "日"), (1..7).map { xmuWeekdayShort(it) })
    }

    @Test
    fun `term date windows use official calendars and non-overlapping fallback estimates`() {
        // 官方校历直接复用精确起止日
        val official = xmuTermDateWindow("20261")
        assertEquals(LocalDate.of(2026, 9, 7), official?.start)
        assertEquals(LocalDate.of(2027, 1, 9), official?.endInclusive)

        // 夏季短学期紧接同学年春季结课日，不与春季或下一学年秋季重叠
        val spring2025 = xmuTermDateWindow("20252")!!
        val summer2025 = xmuTermDateWindow("20253")!!
        val fall2026 = xmuTermDateWindow("20261")!!
        assertTrue(summer2025.start.isAfter(spring2025.endInclusive))
        assertTrue(summer2025.endInclusive.isBefore(fall2026.start))

        // 表外未来学年相邻学期严格不重叠
        val orderedTerms = listOf("20271", "20272", "20273", "20281")
        orderedTerms.zipWithNext().forEach { (prev, next) ->
            val prevWindow = xmuTermDateWindow(prev)!!
            val nextWindow = xmuTermDateWindow(next)!!
            assertTrue("$prev should end before $next starts", prevWindow.endInclusive.isBefore(nextWindow.start))
        }
        assertNull(xmuTermDateWindow("invalid"))

        // 展示标签：已知学期与表外学期均可格式化
        assertEquals("2026—2027学年 第一学期", xmuTermDisplayLabel("20261"))
        assertEquals("2025—2026学年 夏季学期", xmuTermDisplayLabel("20253"))
        assertEquals("2028—2029学年 第二学期", xmuTermDisplayLabel("20282"))
        assertNull(xmuTermDisplayLabel("bad"))
    }
}
