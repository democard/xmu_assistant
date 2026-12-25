package com.xmu.assistant

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ExecutorService

/**
 * 最近十次签到（历史区块）的数据客户端。
 *
 * 链路拆瀑布：
 * 1. GET /api/profile 取平台内部 id，与课程列表并行准备——课程优先复用调用方
 *    已加载的 List<CourseSummary>（零重复请求），没有才经 CoursewareClient.fetchCourses 兜底；
 * 2. 课程按 semesterCode 降序分学期批，批内 boundedParallelMap(≤4) 拉两个候选端点
 *    的签到列表；每批结束若可排序记录 ≥10（后续学期必然更旧）→ 早停，
 *    典型一个学期 5~8 个请求封顶；
 * 3. 选出最近 10 条后并发(≤4)拉 /api/rollcall/{id}/student_rollcalls 明细，
 *    按本人记录判定准确状态——绝不先显示聚合状态（用户拍板：必须准确）。
 *
 * 会话语义照抄 CoursewareClient.getJson：401/身份域 302 → MainSessionExpiredException；
 * 账号级 profile 的 403 也表示会话失效，课程/明细的 403 则按资源级失败处理
 * （不触发续登，风控红线）。全部只读 GET。
 */
internal class RollcallHistoryClient internal constructor(
    private val cookieHeader: String,
    private val queryTransport: QueryHttpTransport,
    private val executorFactory: (Int) -> ExecutorService,
    private val numberCodeCache: RollcallNumberCodeLookup? = null,
) {
    private val baseUrl = "https://lnt.xmu.edu.cn"

    @Volatile
    var lastResolvedStudentId: String = ""
        private set

    /**
     * 一站式拉取（阶段一+阶段二）：等价于 [selectRecentRollcalls] 后接
     * [resolveOwnStatuses]。保留给不需要中间态的调用方与单测使用。
     */
    fun fetchRecentRollcalls(
        username: String,
        preloadedCourses: List<CourseSummary>?,
        historyLimit: Int = ROLLCALL_HISTORY_LIMIT,
    ): List<RollcallHistoryItem> {
        val selected = selectRecentRollcalls(username, preloadedCourses, historyLimit)
        if (selected.isEmpty()) return selected
        return resolveOwnStatuses(selected, username)
    }

    /**
     * 阶段一（选列表）：profile/课程/分批早停/截十，产出每条 ownStatus 为空串的
     * 预览列表——UI 应立即上屏并显示「核实中…」，绝不显示聚合状态。
     */
    fun selectRecentRollcalls(
        username: String,
        preloadedCourses: List<CourseSummary>?,
        historyLimit: Int = ROLLCALL_HISTORY_LIMIT,
        cachedStudentId: String? = null,
    ): List<RollcallHistoryItem> {
        val validCachedStudentId = cachedStudentId?.takeIf { it.isNotBlank() }
        val validPreloaded = preloadedCourses?.takeIf { it.isNotEmpty() }
        val studentId: String
        val courses: List<CourseSummary>
        if (validCachedStudentId != null && validPreloaded != null) {
            studentId = validCachedStudentId
            courses = validPreloaded
        } else if (validCachedStudentId != null) {
            studentId = validCachedStudentId
            courses = CoursewareClient(cookieHeader, queryTransport, executorFactory).fetchCourses()
        } else if (validPreloaded != null) {
            studentId = fetchStudentId()
            courses = validPreloaded
        } else {
            val pair = boundedParallelMap(
                items = listOf("profile", "courses"),
                maxParallel = 2,
                executorFactory = executorFactory,
            ) { kind ->
                when (kind) {
                    "profile" -> fetchStudentId()
                    else -> CoursewareClient(cookieHeader, queryTransport, executorFactory).fetchCourses()
                }
            }
            @Suppress("UNCHECKED_CAST")
            studentId = pair[0] as String
            @Suppress("UNCHECKED_CAST")
            courses = pair[1] as List<CourseSummary>
        }
        lastResolvedStudentId = studentId
        if (courses.isEmpty()) return emptyList()

        // 学期倒序分批：semesterCode 为空的排最后（视为最旧）
        val batches = courses.groupBy { course ->
            course.semesterCode.ifBlank { course.term }.ifBlank { "" }
        }.entries.sortedByDescending { it.key }

        val collected = mutableListOf<RollcallRecord>()
        for ((_, batch) in batches) {
            if (batch.isEmpty()) continue
            val records = boundedParallelMap(batch, MAX_PARALLEL_COURSES) { course ->
                fetchCourseRollcallRecords(course, studentId)
            }.flatten()
            collected += records
            // 批结束早停：后续学期更旧，凑够可排序的 historyLimit 条即可收手
            if (collected.count { it.sortKeyMillis != null } >= historyLimit) break
        }

        return collected
            .sortedWith(
                compareByDescending<RollcallRecord> { it.sortKeyMillis != null }
                    .thenByDescending { it.sortKeyMillis ?: Long.MIN_VALUE },
            )
            .take(historyLimit)
            .map { record ->
                RollcallHistoryItem(
                    rollcallId = record.rollcallId,
                    courseId = record.courseId,
                    courseTitle = record.courseTitle,
                    type = record.type,
                    timeDisplay = record.timeDisplay,
                    sortKeyMillis = record.sortKeyMillis,
                    ownStatus = "",
                    numberCode = if (record.type == "数字签到") {
                        numberCodeCache?.get(record.rollcallId, record.courseId).orEmpty()
                    } else {
                        ""
                    },
                )
            }
    }

    /** 阶段二（核实）：并发 ≤4 拉本人明细原位回填准确状态；会话过期整体上抛。 */
    fun resolveOwnStatuses(
        items: List<RollcallHistoryItem>,
        username: String,
        reusableCacheById: Map<String, RollcallHistoryItem> = emptyMap(),
        reusableOlderThanMillis: Long? = null,
    ): List<RollcallHistoryItem> {
        if (items.isEmpty()) return items
        val reused = mutableMapOf<Int, DetailVerdict>()
        val toVerify = mutableListOf<Pair<Int, RollcallHistoryItem>>()
        items.forEachIndexed { index, item ->
            val cached = reusableCacheById[item.rollcallId]
            val canReuse = reusableOlderThanMillis != null &&
                cached != null &&
                isTerminalRollcallStatus(cached.ownStatus) &&
                item.sortKeyMillis != null &&
                item.sortKeyMillis < reusableOlderThanMillis
            if (canReuse && cached != null) {
                reused[index] = DetailVerdict(
                    ownStatus = cached.ownStatus,
                    progress = cached.progress,
                    numberCode = cached.numberCode,
                )
            } else {
                toVerify += index to item
            }
        }
        val fetched = if (toVerify.isEmpty()) {
            emptyMap()
        } else {
            val verdicts = boundedParallelMap(toVerify, MAX_PARALLEL_DETAILS, executorFactory = executorFactory) { (_, item) ->
                resolveDetail(item, username)
            }
            toVerify.mapIndexed { i, (originalIndex, _) -> originalIndex to verdicts[i] }.toMap()
        }
        return items.mapIndexed { index, item ->
            val verdict = reused[index] ?: fetched[index]!!
            val resolvedCode = if (item.type == "数字签到") {
                verdict.numberCode
                    .ifBlank { numberCodeCache?.get(item.rollcallId, item.courseId).orEmpty() }
            } else {
                ""
            }
            item.copy(
                ownStatus = verdict.ownStatus,
                progress = verdict.progress,
                numberCode = resolvedCode,
            )
        }
    }

    private fun fetchStudentId(): String {
        val profile = getJson("$baseUrl/api/profile")
        val studentId = if (profile is JSONObject) {
            firstString(profile, "id", "user_id", "userId", "student_id", "studentId")
        } else ""
        if (studentId.isBlank()) error("平台未返回用户 ID，无法定位本人签到")
        return studentId
    }

    /** 单课程的签到记录（两个候选端点依次探测，接入 EndpointMemory 避免重复失败往返）。 */
    private fun fetchCourseRollcallRecords(course: CourseSummary, studentId: String): List<RollcallRecord> {
        val endpointsByKey = mapOf(
            "paged" to "$baseUrl/api/course/${course.id}/student/$studentId/rollcalls?page=1&page_size=100",
            "plain" to "$baseUrl/api/course/${course.id}/student/$studentId/rollcalls",
        )
        for (key in EndpointMemory.ordered(ENDPOINT_PURPOSE_COURSE_ROLLCALLS, listOf("paged", "plain"))) {
            val endpoint = endpointsByKey.getValue(key)
            try {
                val payload = getJson(endpoint, forbiddenMeansSessionExpired = false)
                EndpointMemory.remember(ENDPOINT_PURPOSE_COURSE_ROLLCALLS, key)
                return parseRollcallList(payload, course)
            } catch (error: MainSessionExpiredException) {
                throw error
            } catch (_: Throwable) {
                // 该端点失败换短版再试；两个都挂则该课程计 0 条（资源级失败语义）
            }
        }
        return emptyList()
    }

    private fun parseRollcallList(payload: Any, course: CourseSummary): List<RollcallRecord> {
        val rows = unwrapList(payload, "rollcalls", "activities", "data", "items", "list", "results")
        return rows.mapNotNull { raw ->
            val item = raw as? JSONObject ?: return@mapNotNull null
            // id 用 optRealString：显式 null/字面量 "null" 一律归缺失（体检 P1-5 词表）；
            // 无 id 无法查本人明细，整条跳过
            val id = item.optRealString("rollcall_id").ifBlank { item.optRealString("id") }
            if (id.isBlank()) return@mapNotNull null
            val timeRaw = firstString(item, "rollcall_time", "created_at", "start_time", "time")
            val millis = rollcallHistoryTimeMillis(timeRaw)
            RollcallRecord(
                rollcallId = id,
                courseId = course.id,
                courseTitle = course.title.ifBlank { "未知课程" },
                type = rollcallTypeLabel(item),
                timeDisplay = rollcallTimeDisplay(timeRaw, millis),
                sortKeyMillis = millis,
            )
        }
    }

    /** 本人明确状态才是签到结果；更新时间及提交时间均不能证明到勤。 */
    private fun resolveDetail(item: RollcallHistoryItem, username: String): DetailVerdict {
        val detail = try {
            getJson(
                "$baseUrl/api/rollcall/${item.rollcallId}/student_rollcalls",
                forbiddenMeansSessionExpired = false,
            )
        } catch (error: MainSessionExpiredException) {
            throw error
        } catch (_: Throwable) {
            null
        }
        val obj = detail as? JSONObject
        val parsed = obj?.let { parseStudentRollcallDetails(it, username) }
        val ownStatus = parsed?.ownStatus ?: run {
            val own = detail?.let { findOwnStudentRollcalls(it, username) }.orEmpty()
            parsedOwnRollcallStatus(own) ?: STATUS_UNKNOWN
        }
        val progress = when (detail) {
            is JSONObject -> parsed?.progress
            is JSONArray -> parseStudentRollcallProgress(detail).takeIf { it.observed > 0 }
            else -> null
        }
        val numberCode = if (item.type == "数字签到") {
            val detailCode = findNumberCode(detail).orEmpty()
            if (detailCode.isNotBlank()) {
                numberCodeCache?.remember(item.rollcallId, item.courseId, detailCode)
            }
            detailCode.ifBlank { numberCodeCache?.get(item.rollcallId, item.courseId).orEmpty() }
        } else {
            ""
        }
        return DetailVerdict(
            ownStatus = ownStatus,
            progress = progress,
            numberCode = numberCode,
        )
    }

    private fun findOwnStudentRollcalls(payload: Any, username: String): List<JSONObject> {
        val students = unwrapList(payload, "student_rollcalls", "students", "data", "items", "list")
        val matches = mutableListOf<JSONObject>()
        for (raw in students) {
            val student = raw as? JSONObject ?: continue
            val userNo = firstString(student, "user_no", "username", "student_no", "number", "account")
            if ((username.isNotBlank() && userNo == username) ||
                student.optBoolean("is_current_user") || student.optBoolean("is_self")
            ) {
                matches += student
            }
        }
        return matches
    }

    /**
     * 与 CoursewareClient.getJson 同语义的 GET：401/身份域 302 始终类型化；
     * 403 是否表示会话失效由端点调用方决定。
     */
    private fun getJson(
        url: String,
        forbiddenMeansSessionExpired: Boolean = true,
    ): Any {
        val headers = linkedMapOf(
            "User-Agent" to "Mozilla/5.0 (Linux; Android 13) Mobile Safari/537.36",
            "Accept-Language" to "zh-CN,zh;q=0.9",
            "Accept" to "application/json, text/plain, */*",
        )
        if (cookieHeader.isNotBlank()) headers["Cookie"] = cookieHeader
        val response = queryTransport.execute(
            QueryHttpRequest(url = url, method = "GET", headers = headers, operation = NetworkOperation.ROLLCALL_STATUS),
        )
        if (response.code == 401 || (response.code == 403 && forbiddenMeansSessionExpired)) {
            throw MainSessionExpiredException()
        }
        if (response.code in 300..399 && isIdentityRedirect(response.url, response.location)) {
            throw MainSessionExpiredException()
        }
        if (response.code !in 200..299) error("网络失败")
        if (isKnownLoginForm(response.body)) throw MainSessionExpiredException()
        return runCatching {
            if (response.body.trimStart().startsWith("[")) JSONArray(response.body) else JSONObject(response.body)
        }.getOrElse { error("网络失败") }
    }

    private fun unwrapList(value: Any, vararg keys: String): List<Any> {
        return when (value) {
            is JSONArray -> (0 until value.length()).mapNotNull { value.opt(it) }
            is JSONObject -> {
                for (key in keys) {
                    val nested = value.opt(key)
                    val list = if (nested != null) unwrapList(nested, *keys) else emptyList()
                    if (list.isNotEmpty()) return list
                }
                value.keys().asSequence()
                    .mapNotNull { key -> value.opt(key) }
                    .firstNotNullOfOrNull { nested -> unwrapList(nested, *keys).takeIf { it.isNotEmpty() } }
                    ?: emptyList()
            }
            else -> emptyList()
        }
    }

    /** 课程内待核对的原始记录。 */
    private data class RollcallRecord(
        val rollcallId: String,
        val courseId: String,
        val courseTitle: String,
        val type: String,
        val timeDisplay: String,
        val sortKeyMillis: Long?,
    )

    private data class DetailVerdict(
        val ownStatus: String,
        val progress: StudentRollcallProgress?,
        val numberCode: String,
    )

    private companion object {
        const val MAX_PARALLEL_COURSES = 4
        const val MAX_PARALLEL_DETAILS = 4
        const val ENDPOINT_PURPOSE_COURSE_ROLLCALLS = "course-rollcalls"

        /** 签到类型词表与桌面 normalize_rollcall_type 同源（flags 先行，type 字段兜底）。 */
        fun rollcallTypeLabel(item: JSONObject): String {
            if (item.optBoolean("is_radar")) return "雷达签到"
            if (item.optBoolean("is_number")) return "数字签到"
            if (item.optBoolean("is_qrcode") || item.optBoolean("is_qr")) return "二维码签到"
            val rawKeys = arrayOf("rollcall_type", "type", "kind")
            val raw = firstString(item, *rawKeys)
            val lowered = raw.lowercase()
            return when {
                "radar" in lowered -> "雷达签到"
                "number" in lowered -> "数字签到"
                "qr" in lowered -> "二维码签到"
                raw.isBlank() -> "签到"
                else -> raw
            }
        }

        /**
         * 时间解析为排序键（与 remainingSecondsFromDeadline 同约定）：
         * 带偏移按 ISO OffsetDateTime、无偏移按本地时区 LocalDateTime；失败返回 null 排最后。
         */
        fun rollcallHistoryTimeMillis(raw: String): Long? {
            val text = raw.trim()
            if (text.isBlank()) return null
            for (candidate in listOf(text, text.take(19))) {
                val instant = runCatching {
                    java.time.OffsetDateTime.parse(candidate.replace("Z", "+00:00")).toInstant()
                }.recoverCatching {
                    java.time.LocalDateTime.parse(candidate).atZone(java.time.ZoneId.systemDefault()).toInstant()
                }.getOrNull() ?: continue
                return instant.toEpochMilli()
            }
            return null
        }

        /** 展示文本 MM-dd HH:mm；解析失败退回原文（T 换空格、截前 19），再退 "-"。 */
        fun rollcallTimeDisplay(raw: String, millis: Long?): String {
            if (millis != null) {
                val formatter = java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm")
                    .withZone(java.time.ZoneId.systemDefault())
                return formatter.format(java.time.Instant.ofEpochMilli(millis))
            }
            return raw.trim().replace('T', ' ').take(19).ifBlank { "-" }
        }

        fun firstString(obj: JSONObject, vararg keys: String): String =
            keys.firstNotNullOfOrNull { key -> obj.optRealString(key).takeIf { it.isNotBlank() } } ?: ""
    }
}

/** 最近十次签到的一行展示数据。ownStatus 空串仅存在于刷新中间态（UI 显示「核实中…」）。 */
data class RollcallHistoryItem(
    val rollcallId: String,
    val courseId: String,
    val courseTitle: String,
    val type: String,
    val timeDisplay: String,
    val sortKeyMillis: Long?,
    val ownStatus: String,
    val progress: StudentRollcallProgress? = null,
    val numberCode: String = "",
)

internal const val STATUS_SIGNED = "已签"
internal const val STATUS_UNKNOWN = "未知"
internal const val STATUS_LEAVE = "请假"
internal const val STATUS_LATE = "迟到"

/** 已有明确终态的本人记录不得再次提交；展示兜底状态不参与此判断。 */
internal fun isTerminalRollcallStatus(status: String?): Boolean =
    status in setOf(STATUS_SIGNED, STATUS_LATE, STATUS_LEAVE)

/** User-selected presentation fallback only; never use this to confirm attendance or persist a verdict. */
internal fun historyRollcallDisplayStatus(status: String): String = when {
    status.isBlank() -> "核实中…"
    status == STATUS_UNKNOWN -> STATUS_SIGNED
    else -> status
}

/** Align with desktop classify_rollcall_status tokens, preserving explicit absence for display. */
internal fun historyRollcallStatus(raw: String): String {
    val text = raw.trim().lowercase()
    val known = knownRollcallStatus(raw)
    val tokens = text.split(Regex("[^a-z0-9]+")).filter { it.isNotBlank() }.toSet()
    return when {
        known == KnownRollcallStatus.LEAVE -> STATUS_LEAVE
        known == KnownRollcallStatus.LATE -> STATUS_LATE
        known == KnownRollcallStatus.ABSENT || text in setOf("缺勤", "缺席", "未到") ||
            tokens.any { it in setOf("absent", "missed", "miss") } -> "缺勤"
        "未签" in text || "unsigned" in tokens || "unanswered" in tokens ||
            ("not" in tokens && "signed" in tokens) -> "未签"
        known == KnownRollcallStatus.PRESENT || "已签" in text || text == "已到" ||
            tokens.any { it in setOf("signed", "present", "attended", "fine", "done") } -> STATUS_SIGNED
        else -> STATUS_UNKNOWN
    }
}
internal const val ROLLCALL_HISTORY_LIMIT = 10

/** 历史区块后台重校的新鲜窗口（用户拍板保持 5 分钟；成绩窗亦已放宽为 5 分钟）。 */
internal const val ROLLCALL_HISTORY_FRESHNESS_MILLIS = 300_000L

// ---------------------------------------------------------------------------
// SWR 缓存（课表范式）：files/rollcall_history_cache.json，版本号 + 账号绑定防串号，
// `.tmp`+rename 原子写；进页面先渲缓存再后台刷新原位更新，失败保留缓存只报错。
// ---------------------------------------------------------------------------

/** 版本 4 废弃曾把迟到计作已签且缺少 late 分项的旧进度缓存。 */
internal const val ROLLCALL_HISTORY_CACHE_VERSION = 4
private const val ROLLCALL_HISTORY_CACHE_FILE = "rollcall_history_cache.json"
private const val TAG = "RollcallHistoryClient"

data class RollcallHistorySnapshot(
    val accountId: String,
    val fetchedAtMillis: Long,
    val items: List<RollcallHistoryItem> = emptyList(),
)

fun rollcallHistoryCacheFile(context: Context): File =
    File(context.filesDir, ROLLCALL_HISTORY_CACHE_FILE)

/** 读缓存：版本不匹配或账号不匹配（防串号）一律返回 null，损坏静默兜底为 null。 */
fun loadRollcallHistoryCache(file: File, accountId: String): RollcallHistorySnapshot? = synchronized(rollcallHistoryCacheWriteLock) {
    runCatching {
        if (!file.exists() || file.length() == 0L) return@runCatching null
        val root = JSONObject(file.readText())
        if (root.optInt("version", 0) != ROLLCALL_HISTORY_CACHE_VERSION) return@runCatching null
        if (root.optString("account_id") != accountId) return@runCatching null
        val rows = root.optJSONArray("items") ?: JSONArray()
        val items = ArrayList<RollcallHistoryItem>(rows.length())
        for (index in 0 until rows.length()) {
            val obj = rows.optJSONObject(index) ?: continue
            items += RollcallHistoryItem(
                rollcallId = obj.optString("rollcallId"),
                courseId = obj.optString("courseId"),
                courseTitle = obj.optString("courseTitle"),
                type = obj.optString("type"),
                timeDisplay = obj.optString("timeDisplay"),
                sortKeyMillis = if (obj.isNull("sortKeyMillis") || !obj.has("sortKeyMillis")) {
                    null
                } else {
                    obj.optLong("sortKeyMillis")
                },
                ownStatus = obj.optString("ownStatus"),
                progress = obj.optJSONObject("progress")?.let(::progressFromCache),
                numberCode = obj.optRealString("numberCode"),
            )
        }
        RollcallHistorySnapshot(
            accountId = accountId,
            fetchedAtMillis = root.optLong("fetched_at", 0L),
            items = items,
        )
    }.getOrNull()
}

private val rollcallHistoryCacheWriteLock = Any()

/** 原子写入（`.tmp`+rename，rename 失败短暂重试，与 ScheduleCache 同姿势）。 */
fun saveRollcallHistoryCache(
    file: File,
    snapshot: RollcallHistorySnapshot,
    isSessionCurrent: () -> Boolean = { true },
) {
    runCatching {
        val root = JSONObject()
            .put("version", ROLLCALL_HISTORY_CACHE_VERSION)
            .put("account_id", snapshot.accountId)
            .put("fetched_at", snapshot.fetchedAtMillis)
            .put("items", JSONArray(snapshot.items.map { item ->
                val obj = JSONObject()
                    .put("rollcallId", item.rollcallId)
                    .put("courseId", item.courseId)
                    .put("courseTitle", item.courseTitle)
                    .put("type", item.type)
                    .put("timeDisplay", item.timeDisplay)
                    .put("ownStatus", item.ownStatus)
                if (item.sortKeyMillis != null) obj.put("sortKeyMillis", item.sortKeyMillis)
                item.progress?.let { progress ->
                    obj.put(
                        "progress",
                        JSONObject()
                            .put("observed", progress.observed)
                            .put("present", progress.present)
                            .put("absent", progress.absent)
                            .put("leave", progress.leave)
                            .put("late", progress.late)
                            .put("unknown", progress.unknown)
                            .put("reliablePercentage", progress.reliablePercentage),
                    )
                }
                if (item.type == "数字签到" && item.numberCode.isNotBlank()) {
                    obj.put("numberCode", item.numberCode)
                }
                obj
            }))
        writeRollcallHistoryCacheAtomically(file, root.toString(), isSessionCurrent = isSessionCurrent)
    }.onFailure {
        // 写失败原先全链路静默（与 ScheduleCache 同款欠账）：只补日志不改控制流。
        Log.w(TAG, "签到历史缓存写入失败：${it.message}", it)
    }
}

internal fun writeRollcallHistoryCacheAtomically(
    file: File,
    content: String,
    rename: (File, File) -> Boolean = { source, target ->
        try {
            java.nio.file.Files.move(source.toPath(), target.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            true
        } catch (_: java.io.IOException) { false }
    },
    isSessionCurrent: () -> Boolean = { true },
    beforeLock: () -> Unit = {},
): Boolean {
    beforeLock()
    return synchronized(rollcallHistoryCacheWriteLock) {
        val temp = File(file.parentFile, "${file.name}.tmp")
        try {
            temp.writeText(content)
            for (attempt in 0..3) {
                if (!isSessionCurrent()) return@synchronized false
                if (rename(temp, file)) return@synchronized true
                if (attempt < 3) Thread.sleep(20)
            }
            error("无法原子替换签到历史缓存，已保留旧缓存")
        } finally {
            temp.delete()
        }
    }
}

private fun progressFromCache(obj: JSONObject): StudentRollcallProgress? {
    val observed = obj.strictInt("observed") ?: return null
    val present = obj.strictInt("present") ?: return null
    val absent = obj.strictInt("absent") ?: return null
    val leave = obj.strictInt("leave") ?: return null
    val late = obj.strictInt("late") ?: return null
    val unknown = obj.strictInt("unknown") ?: return null
    if (minOf(observed, present, absent, leave, late, unknown) < 0) return null
    if (present.toLong() + absent.toLong() + leave.toLong() + late.toLong() + unknown.toLong() != observed.toLong() || observed == 0) return null
    val reliable = obj.opt("reliablePercentage") as? Boolean == true
    return StudentRollcallProgress(
        observed, present, absent, unknown,
        if (reliable) present * 100.0 / observed else null,
        reliable,
        leave,
        late,
    )
}

private fun JSONObject.strictInt(name: String): Int? = when (val value = opt(name)) {
    is Int -> value
    is Long -> value.takeIf { it >= Int.MIN_VALUE.toLong() && it <= Int.MAX_VALUE.toLong() }?.toInt()
    else -> null
}

/** 删除历史缓存（登出/换号清理调用，与课表缓存同姿势，共用同一把锁防 torn-write）。 */
fun deleteRollcallHistoryCacheFile(context: Context) {
    deleteRollcallHistoryCacheFile(rollcallHistoryCacheFile(context))
}

internal fun deleteRollcallHistoryCacheFile(file: File) {
    synchronized(rollcallHistoryCacheWriteLock) {
        runCatching {
            file.delete()
            File(file.parentFile, "${file.name}.tmp").delete()
        }
    }
}
