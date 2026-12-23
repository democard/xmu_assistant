package com.xmu.assistant

import java.io.IOException
import java.time.LocalDate
import java.time.temporal.ChronoUnit

internal class ScheduleSessionExpiredException : IllegalStateException("教务登录已过期")

internal class ScheduleNetworkException(cause: Throwable) :
    IllegalStateException("课表网络连接失败", cause)

internal class ScheduleResponseException(message: String = "课表接口返回格式异常", cause: Throwable? = null) :
    IllegalStateException(message, cause)

internal class ScheduleTermUnavailableException : IllegalStateException("没有找到可用学年学期")

internal fun normalizeScheduleFailure(error: Throwable): Throwable = when {
    error is ScheduleSessionExpiredException ||
        error is ScheduleNetworkException ||
        error is ScheduleResponseException ||
        error is ScheduleTermUnavailableException -> error
    // 跨模块「真会话失效」类型化异常（成绩/会话恢复模块抛出）：统一归一化，
    // 触发上层续登。不再按错误消息关键词猜测（消息扫描会把非会话的解析/URL 异常
    // 误判为会话过期 → 误触发 CAS 续登，风控红线）。
    error is MainSessionExpiredException ||
        error is ScoreSessionExpiredException -> ScheduleSessionExpiredException()
    error is IOException -> ScheduleNetworkException(error)
    else -> error
}

internal class XmuScheduleClient(
    private val cookieHeader: String,
    private val transport: QueryHttpTransport = OkHttpQueryTransport(),
) {
    /** form 编码与会话页判定收编于共享实现；请求头/发送路径保持原状（单 POST，无 follow）。 */
    private val base = JwHttpBase(transport)
    /** 课表拉取结果：学期代码、课表条目、系统当前周次（1..19，教学周内有效）。 */
    data class ScheduleFetchResult(
        val termCode: String,
        val entries: List<XmuScheduleEntry>,
        val currentWeek: Int?,
    )

    fun fetchCurrentSchedule(
        studentNumber: String,
        today: LocalDate = LocalDate.now(),
    ): ScheduleFetchResult {
        val candidates = rankXmuScheduleTermCandidates(fetchTermCodes(), today)
        if (candidates.isEmpty()) throw ScheduleTermUnavailableException()

        val primary = fetchTermSchedule(candidates.first(), studentNumber)
        if (primary.entries.isNotEmpty() || candidates.size == 1) {
            return primary
        }

        // 主候选学期返回空课表（常见于教务提前开放下学期但尚未排课，或学生未选夏季短学期）：
        // 按优先级回退探测有限个后备学期（上限控请求数，防风控），命中非空课表即采信；
        // 全部为空时保留主候选学期。
        for (fallbackTermCode in candidates.drop(1).take(MAX_EMPTY_TERM_FALLBACKS)) {
            val fallback = try {
                fetchTermSchedule(fallbackTermCode, studentNumber)
            } catch (error: ScheduleSessionExpiredException) {
                throw error
            } catch (error: AcademicLoginBlockedException) {
                throw error
            } catch (error: ScheduleNetworkException) {
                throw error
            } catch (_: Throwable) {
                // 单个备选学期的非会话/非网络格式异常不阻断继续回退
                continue
            }
            if (fallback.entries.isNotEmpty()) {
                return fallback
            }
        }
        return primary
    }

    private fun fetchTermSchedule(termCode: String, studentNumber: String): ScheduleFetchResult {
        // 已知学期（官方校历表内）不需要当前周次反推，省掉一次网络请求（刷新更快）；
        // 只有未知学期才需要 getZcxx 作为反推锚点，且课表与周次互不依赖，可并行拉取。
        val needCurrentWeek = xmuAcademicCalendarForTerm(termCode) == null
        val entries: List<XmuScheduleEntry>
        val currentWeek: Int?
        if (needCurrentWeek) {
            // 并行：课表 + 系统当前周次（两个独立请求，省一个 RTT）。
            // 用线程各自保存结果与原始异常，避免 Future 把异常包成 ExecutionException
            // 而破坏上层按异常类型判断续登（ScheduleSessionExpiredException）的逻辑。
            // 两个线程都必须捕获异常：会话过期异常绝不逃逸子线程（Android 默认
            // uncaught handler 会终止进程），统一收集后由调用方上抛触发续登。
            val scheduleEntries = java.util.concurrent.atomic.AtomicReference<List<XmuScheduleEntry>>()
            val scheduleFailure = java.util.concurrent.atomic.AtomicReference<Throwable>()
            val week = java.util.concurrent.atomic.AtomicReference<Int>()
            val scheduleThread = kotlin.concurrent.thread(name = "xmu-schedule-fetch", isDaemon = true) {
                try {
                    scheduleEntries.set(fetchSchedule(termCode, studentNumber))
                } catch (error: Throwable) {
                    scheduleFailure.set(error)
                }
            }
            val weekThread = kotlin.concurrent.thread(name = "xmu-schedule-week", isDaemon = true) {
                try {
                    week.set(fetchCurrentWeek(termCode))
                } catch (error: Throwable) {
                    // 降级处理（currentWeek=null）：会话过期异常在此吞掉——
                    // 单端点误判（WAF/代理偶发）不应带动整模块 CAS 续登；
                    // 课表线程结果优先，其失败才按异常类型上抛。异常绝不逃逸子线程。
                }
            }
            scheduleThread.join()
            weekThread.join()
            // 课表线程结果优先：失败则按其异常类型上抛（会话过期 → 上层续登；
            // 网络/格式 → 不触发续登，风控红线）。
            scheduleFailure.get()?.let { throw it }
            entries = scheduleEntries.get() ?: emptyList()
            currentWeek = week.get()
        } else {
            entries = fetchSchedule(termCode, studentNumber)
            currentWeek = null
        }
        return ScheduleFetchResult(termCode, entries, currentWeek)
    }

    /**
     * 获取系统认定的当前教学周。教学周内可靠；寒暑假可能返回 1 或异常值，
     * 由调用方结合官方校历判断是否采信。
     */
    fun fetchCurrentWeek(termCode: String): Int? =
        try {
            parseXmuCurrentWeek(
                post(
                    "/gsapp/sys/wdkbapp/wdkcb/getZcxx.do",
                    mapOf("XNXQDM" to termCode),
                ),
            )
        } catch (error: ScheduleSessionExpiredException) {
            // 注意：fetchCurrentSchedule 的并行 week 线程会降级吞掉本异常（单端点误判
            // 不带动整模块续登，见交接文档坑 22）；此 rethrow 仅对直接调用方有意义。
            throw error
        } catch (error: Throwable) {
            null // 纯网络/解析错误不影响课表展示，静默忽略
        }

    fun fetchTermCodes(): List<String> =
        try {
            parseXmuTermCodes(
                post(
                    "/gsapp/sys/wdkbapp/modules/xskcb/kfdxnxqcx.do",
                    emptyMap(),
                ),
            )
        } catch (error: Throwable) {
            throw rethrowScheduleError(error)
        }

    fun fetchSchedule(termCode: String, studentNumber: String): List<XmuScheduleEntry> =
        try {
            parseXmuScheduleEntries(
                post(
                    "/gsapp/sys/wdkbapp/wdkcb/queryXspkjg.do",
                    mapOf(
                        "XNXQDM" to termCode,
                        "XH" to studentNumber,
                        // 实测（2026-08-14）：服务端会把 ZC 当作周次过滤条件，ZC=1 时
                        // 只返回第 1 周命中的记录，导致 3-6,8,13-14周 这类互补周次段
                        // 的课程（如数据结构周一/周二）在本地按周过滤后丢失。
                        // 网页端不传 ZC，返回全学期 32 条，由客户端 forWeek() 过滤，
                        // 因此这里与网页保持一致：不传 ZC。
                    ),
                ),
                termCode,
            )
        } catch (error: Throwable) {
            throw rethrowScheduleError(error)
        }

    private fun rethrowScheduleError(error: Throwable): Throwable =
        when (val normalized = normalizeScheduleFailure(error)) {
            is ScheduleSessionExpiredException,
            is ScheduleNetworkException,
            is ScheduleResponseException,
            is ScheduleTermUnavailableException,
            // 登录被服务端拒绝/限流：原样传递（防御性——当前课表内部不直接触发登录，
            // 但若未来链路变化，绝不能被包装成"课表接口返回异常"误导）
            is AcademicLoginBlockedException -> normalized
            else -> ScheduleResponseException(cause = error)
        }

    private fun post(path: String, form: Map<String, String>): String {
        val body = base.formEncode(form)
        val response = try {
            transport.execute(
                QueryHttpRequest(
                    url = "https://jw.xmu.edu.cn$path",
                    method = "POST",
                    headers = buildMap {
                        put("Accept", "application/json, text/plain, */*")
                        put("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                        put("Referer", "https://jw.xmu.edu.cn/new/index.html")
                        put("User-Agent", JwSessionMarkers.USER_AGENT)
                        if (cookieHeader.isNotBlank()) put("Cookie", cookieHeader)
                    },
                    contentType = "application/x-www-form-urlencoded; charset=UTF-8",
                    body = body,
                    operation = NetworkOperation.SCHEDULE,
                ),
            )
        } catch (error: IOException) {
            throw ScheduleNetworkException(error)
        }
        if (JwSessionMarkers.isAuthFailure(response.code, response)) {
            throw ScheduleSessionExpiredException()
        }
        if (response.code !in 200..299) {
            throw ScheduleResponseException("课表接口暂时不可用")
        }
        return response.body
    }
}

/** 主候选学期为空时最多继续回退探测的备选学期数（覆盖「短学期空 → 下学期空 → 上学期」三跳，同时控请求数）。 */
private const val MAX_EMPTY_TERM_FALLBACKS = 2

/** 假期预览下一学期的最大提前天数：覆盖寒暑假（最长约 85 天），把跨两学期及以上的远期预置学期挡在后面。 */
private const val NEAR_UPCOMING_TERM_MAX_DAYS = 90L

/**
 * 按当前日期自动为教务返回的学期列表排出候选优先级（高→低）：
 * 1. **当前进行中（DURING）**：今天落在学期起止范围内（优先最新），避免新学期提前开放时抢走仍在进行的旧学期；
 * 2. **即将开学（NEAR_UPCOMING，90 天内）**：寒暑假期间优先预览距离今天最近的下一学期（按时间升序，防跳到更远学期）；
 * 3. **最近已结束（RECENT_PAST）**：按时间降序（最近刚结束的学期在前），供新学期空课表时自动回退；
 * 4. **远期预置（FAR_FUTURE，90 天外）**：按时间升序兜底。
 *
 * 非法学期代码直接过滤；重复代码按首次出现去重。
 */
internal fun rankXmuScheduleTermCandidates(
    termCodes: List<String>,
    today: LocalDate = LocalDate.now(),
): List<String> {
    data class RankedTerm(
        val code: String,
        val tier: Int,
        val sortKey: Int,
        val index: Int,
    )

    val seen = HashSet<String>()
    return termCodes
        .mapIndexedNotNull { index, raw ->
            val match = XMU_TERM_CODE_PATTERN.matchEntire(raw) ?: return@mapIndexedNotNull null
            if (!seen.add(raw)) return@mapIndexedNotNull null
            val window = xmuTermDateWindow(raw) ?: return@mapIndexedNotNull null
            val numeric = match.groupValues[1].toInt() * 10 + match.groupValues[2].toInt()
            val (tier, sortKey) = when {
                !today.isBefore(window.start) && !today.isAfter(window.endInclusive) ->
                    0 to -numeric // 进行中：最新优先
                today.isBefore(window.start) &&
                    ChronoUnit.DAYS.between(today, window.start) <= NEAR_UPCOMING_TERM_MAX_DAYS ->
                    1 to numeric // 即将开学（90 天内）：距离今天最近的优先
                today.isAfter(window.endInclusive) ->
                    2 to -numeric // 已结束：最近结束的优先
                else ->
                    3 to numeric // 远期未来学期：最近的优先
            }
            RankedTerm(code = raw, tier = tier, sortKey = sortKey, index = index)
        }
        .sortedWith(
            compareBy<RankedTerm> { it.tier }
                .thenBy { it.sortKey }
                .thenBy { it.index },
        )
        .map { it.code }
}

/**
 * 自动识别当前学期：优先返回今天正在进行的学期；假期中优先返回即将开学的最近学期；
 * 仅有历史学期时返回最近结束的学期。非法条目直接过滤。
 */
internal fun selectXmuCurrentTermCode(
    termCodes: List<String>,
    today: LocalDate = LocalDate.now(),
): String? = rankXmuScheduleTermCandidates(termCodes, today).firstOrNull()

/**
 * 解析 getZcxx.do 响应的当前周次。教学周内返回 1..25（覆盖 19 周长学期）；
 * 寒暑假等异常情况返回 null（调用方决定是否采信）。
 */
internal fun parseXmuCurrentWeek(body: String): Int? = runCatching {
    // 教务同族响应出现过 BOM 前缀：走共享的 xmuJsonRoot（与课表/考试/排名解析一致），
    // 否则 JSONException 被 runCatching 吞成 null，学期外周的周次推断静默失效。
    val root = xmuJsonRoot(body)
    val raw = root.optString("currentZc").toIntOrNull()
    if (raw != null && raw in 1..25) raw else null
}.getOrNull()
