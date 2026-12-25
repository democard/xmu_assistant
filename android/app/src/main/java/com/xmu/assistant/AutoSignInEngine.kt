package com.xmu.assistant

import android.content.Context
import java.io.IOException
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

private const val AUTO_SIGN_BASE_URL = "https://lnt.xmu.edu.cn"
internal const val AUTO_SIGN_WAIT_POLL_INTERVAL_MS = 5_000L
internal const val AUTO_SIGN_WAIT_TIMEOUT_MS = 300_000L

/** 雷达位置：与 alkali210 radar_locations.jsonl 的 (latitude, longitude, remark) 对应。 */
internal data class RadarLocation(
    val latitude: Double,
    val longitude: Double,
    val remark: String = "",
) {
    fun isValid(): Boolean = latitude.isFinite() && latitude in -90.0..90.0 &&
        longitude.isFinite() && longitude in -180.0..180.0
}

/** 解析单个坐标（移植 parse_coordinates）：支持逗号或空白分隔的 lat/lon。 */
internal fun parseCoordinates(text: String): Pair<Double, Double> {
    val trimmed = text.trim()
    val parts = if ("," in trimmed) trimmed.split(",") else trimmed.split(Regex("\\s+")).filter { it.isNotBlank() }
    require(parts.size == 2) { "请输入经纬度，用空格或逗号分隔" }
    val lat = parts[0].trim().toDoubleOrNull() ?: throw IllegalArgumentException("经纬度必须是数字")
    val lon = parts[1].trim().toDoubleOrNull() ?: throw IllegalArgumentException("经纬度必须是数字")
    require(lat.isFinite() && lat in -90.0..90.0) { "纬度必须在 -90 到 90 之间" }
    require(lon.isFinite() && lon in -180.0..180.0) { "经度必须在 -180 到 180 之间" }
    return lat to lon
}

/**
 * 解析多行雷达位置列表：每行 `纬度,经度,备注`（备注可省略），无逗号时兼容 `纬度 经度 备注`。
 * 非法行直接抛 IllegalArgumentException（附带行号），绝不静默丢弃或钳位坐标。
 */
internal fun parseRadarLocations(text: String): List<RadarLocation> {
    val result = mutableListOf<RadarLocation>()
    text.lines().forEachIndexed { index, rawLine ->
        val line = rawLine.trim()
        if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed
        try {
            val location = if ("," in line) {
                val parts = line.split(",", limit = 3)
                require(parts.size >= 2) { "格式应为 纬度,经度,备注" }
                val lat = parts[0].trim().toDoubleOrNull() ?: throw IllegalArgumentException("纬度无效")
                val lon = parts[1].trim().toDoubleOrNull() ?: throw IllegalArgumentException("经度无效")
                RadarLocation(lat, lon, parts.getOrElse(2) { "" }.trim())
            } else {
                val tokens = line.split(Regex("\\s+"))
                require(tokens.size >= 2) { "至少需要纬度和经度" }
                val lat = tokens[0].toDoubleOrNull() ?: throw IllegalArgumentException("纬度无效")
                val lon = tokens[1].toDoubleOrNull() ?: throw IllegalArgumentException("经度无效")
                RadarLocation(lat, lon, tokens.drop(2).joinToString(" "))
            }
            require(location.isValid()) { "纬度需在 [-90,90]、经度需在 [-180,180] 内" }
            result += location
        } catch (error: IllegalArgumentException) {
            throw IllegalArgumentException("第 ${index + 1} 行：${error.message}", error)
        }
    }
    return result
}

internal fun formatRadarLocations(locations: List<RadarLocation>): String = locations.joinToString("\n") { loc ->
    val remark = if (loc.remark.isBlank()) "" else ",${loc.remark}"
    "${loc.latitude},${loc.longitude}$remark"
}

internal class RadarLocationStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): List<RadarLocation> {
        val raw = prefs.getString(KEY_ITEMS, "") ?: ""
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                val lat = item.optDouble("latitude", Double.NaN)
                val lon = item.optDouble("longitude", Double.NaN)
                val remark = item.optString("remark", "")
                val loc = RadarLocation(lat, lon, if (remark == "null") "" else remark)
                loc.takeIf { it.isValid() }
            }
        }.getOrDefault(emptyList())
    }

    fun save(locations: List<RadarLocation>) {
        require(locations.all { it.isValid() }) { "雷达坐标无效" }
        val array = JSONArray()
        locations.forEach { loc ->
            array.put(
                JSONObject()
                    .put("latitude", loc.latitude)
                    .put("longitude", loc.longitude)
                    .put("remark", loc.remark),
            )
        }
        prefs.edit().putString(KEY_ITEMS, array.toString()).apply()
    }

    companion object {
        const val PREFS_NAME = "radar_locations"
        private const val KEY_ITEMS = "items_json"
    }
}

internal data class AttendanceCount(val signed: Int, val total: Int)

private fun extractStudentRollcallArray(payload: JSONObject): JSONArray? {
    val direct = payload.opt("student_rollcalls")
    if (direct is JSONArray) return direct
    val nested = payload.opt("data") as? JSONObject ?: return null
    return extractStudentRollcallArray(nested)
}

/**
 * 统计已签人数（移植 alkali210 rollcall_handler.py）：
 * 只认 rollcall_status == "on_call_fine"（不读顶层 status、不用 updated_at 推测），
 * 空名单或非对象行视为不可用返回 null（由调用方继续等待/重试）。
 */
internal fun parseSignedAttendance(payload: JSONObject): AttendanceCount? {
    val students = extractStudentRollcallArray(payload) ?: return null
    if (students.length() == 0) return null
    var signed = 0
    for (i in 0 until students.length()) {
        val student = students.optJSONObject(i) ?: return null
        val status = student.opt("rollcall_status")
        if (status is String && status.lowercase() == "on_call_fine") signed += 1
    }
    return AttendanceCount(signed, students.length())
}

internal enum class WaitResult { PROCEED, TIMED_OUT, INTERRUPTED }

/**
 * 等待同学签到（移植 alkali210 wait_for_classmates）：
 * 不等待模式立即放行；否则每 5 秒查询一次已签人数，最多等待 5 分钟；
 * 支持手动跳过（对应 Ctrl+P）；5 分钟超时返回 TIMED_OUT 本轮不提交。
 * 百分比目标人数 = ceil(percent * total / 100)，用整数运算精确向上取整。
 */
internal fun waitForClassmates(
    attendanceFetcher: (String) -> AttendanceCount?,
    rollcallId: String,
    settings: RollcallSettings,
    nowMillis: () -> Long = System::currentTimeMillis,
    sleepMillis: (Long) -> Unit = { Thread.sleep(it) },
    isActive: () -> Boolean = { true },
    skipWait: () -> Boolean = { false },
    onWaitUpdate: (AttendanceCount?, Int?) -> Unit = { _, _ -> },
): WaitResult {
    val mode = settings.waitBeforeAnswerMode
    if (mode !in setOf(WAIT_BEFORE_ANSWER_COUNT, WAIT_BEFORE_ANSWER_PERCENT)) return WaitResult.PROCEED

    val countTarget = settings.waitBeforeAnswerCount.coerceAtLeast(1)
    val percentTarget = settings.waitBeforeAnswerPercent.coerceIn(1, 100)
    val deadline = nowMillis() + AUTO_SIGN_WAIT_TIMEOUT_MS

    fun isTimedOut(): Boolean = nowMillis() >= deadline

    while (true) {
        if (!isActive()) return WaitResult.INTERRUPTED
        if (isTimedOut()) return WaitResult.TIMED_OUT

        val attendance = try {
            attendanceFetcher(rollcallId)
        } catch (error: MainSessionExpiredException) {
            throw error
        } catch (error: Exception) {
            if (error is InterruptedException || error is java.util.concurrent.CancellationException) throw error
            if (AutoSignInRetryPolicy.isRetryable(error)) throw error
            null
        }

        if (!isActive()) return WaitResult.INTERRUPTED
        // 对应 alkali210 的 Ctrl+P 跳过：每轮查询后以及等待睡眠中均可跳过
        if (skipWait()) {
            onWaitUpdate(attendance, null)
            return WaitResult.PROCEED
        }
        if (isTimedOut()) return WaitResult.TIMED_OUT

        if (attendance != null) {
            val target = when (mode) {
                WAIT_BEFORE_ANSWER_COUNT -> countTarget
                WAIT_BEFORE_ANSWER_PERCENT -> {
                    val ceiling = (percentTarget.toLong() * attendance.total.toLong() + 99L) / 100L
                    ceiling.coerceAtMost(Int.MAX_VALUE.toLong()).toInt().coerceAtLeast(1)
                }
                else -> 0
            }
            onWaitUpdate(attendance, target)
            if (attendance.signed >= target) return WaitResult.PROCEED
        } else {
            onWaitUpdate(null, null)
        }

        val remaining = deadline - nowMillis()
        if (remaining <= 0L) return WaitResult.TIMED_OUT
        sleepMillis(minOf(AUTO_SIGN_WAIT_POLL_INTERVAL_MS, remaining))
    }
}

internal fun autoSignRadarPayload(latitude: Double, longitude: Double, deviceId: String): JSONObject = JSONObject()
    .put("accuracy", 35)
    .put("altitude", 0)
    .put("altitudeAccuracy", JSONObject.NULL)
    .put("deviceId", deviceId)
    .put("heading", JSONObject.NULL)
    .put("latitude", latitude)
    .put("longitude", longitude)
    .put("speed", JSONObject.NULL)

/**
 * alkali210 自动签到核心流程（verify.py + rollcall_handler.py + radar.py）。
 *
 * 数字签到只使用 Socket.IO 推送得到的 4 位码（不从详情/课表接口抓码，规避旧实现被平台限制的链路）；
 * 等待结束后重新校验点名未停止并读取最新推送码再 PUT；提交成功或原本已签写墓碑防重放。
 * 所有 PUT 均为 oneShot 且关闭 OkHttp 自动重放：网络回执丢失时不盲目重发写请求。
 */
internal class AutoSignInEngine(
    private val cookieHeaderProvider: () -> String,
    private val push: NumberPushGateway,
    private val answerTransport: QueryHttpTransport = defaultAnswerTransport(),
    private val attendanceTransport: QueryHttpTransport = OkHttpQueryTransport(),
    private val locationsProvider: () -> List<RadarLocation> = { emptyList() },
    private val deviceIdProvider: () -> String = { UUID.randomUUID().toString() },
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val sleepMillis: (Long) -> Unit = { Thread.sleep(it) },
    private val isActive: () -> Boolean = { true },
    private val skipWait: () -> Boolean = { false },
    private val onWaitUpdate: (AttendanceCount?, Int?) -> Unit = { _, _ -> },
    private val onRadarLocationsMissing: () -> Unit = {},
) {
    private fun apiHeaders(acceptJson: Boolean = true): Map<String, String> = linkedMapOf<String, String>(
        "User-Agent" to "Mozilla/5.0 (Linux; Android 13) Mobile Safari/537.36",
        "Accept-Language" to "zh-CN,zh;q=0.9",
        "Accept" to (if (acceptJson) "application/json, text/plain, */*" else "*/*"),
        "Referer" to "$AUTO_SIGN_BASE_URL/",
    ).apply {
        val cookie = cookieHeaderProvider()
        if (cookie.isNotBlank()) put("Cookie", cookie)
    }

    fun answer(event: RollcallEvent, settings: RollcallSettings): Boolean = when (event.type) {
        "数字签到" -> answerNumber(event, settings)
        "雷达签到" -> answerRadar(event, settings)
        else -> false
    }

    fun answerNumber(event: RollcallEvent, settings: RollcallSettings): Boolean {
        val courseId = event.courseId.takeIf { it.isNotBlank() }
        if (push.isDiscarded(event.id, courseId)) {
            throw RollcallAnswerNotSubmittedException("数字签到已结束或已处理，跳过提交")
        }
        val initialCode = push.getCode(event.id, courseId)
        if (!isValidNumberCode(initialCode)) {
            // 尚未收到实时推送码：不发写请求、不消耗提交预算，下一轮轮询继续尝试
            throw RollcallAnswerNotSubmittedException("尚未从实时推送获取到有效 4 位签到码")
        }

        return when (waitForClassmatesInternal(event.id, settings)) {
            WaitResult.PROCEED -> {
                // 等待期间老师可能停止点名，或推送码更新/过期：提交前必须重新检查
                if (push.isDiscarded(event.id, courseId)) {
                    throw RollcallAnswerNotSubmittedException("等待期间数字签到已停止，放弃提交")
                }
                val latestCode = push.getCode(event.id, courseId)
                if (!isValidNumberCode(latestCode)) {
                    throw RollcallAnswerNotSubmittedException("等待后推送签到码已失效，放弃提交")
                }
                val submitted = putNumberAnswer(event.id, latestCode as String)
                if (submitted) push.discard(event.id, courseId)
                submitted
            }
            WaitResult.TIMED_OUT -> throw RollcallAnswerNotSubmittedException("等待同学签到已满 5 分钟，本轮不提交")
            WaitResult.INTERRUPTED -> throw RollcallAnswerNotSubmittedException("监控已停止，本次签到未提交")
        }
    }

    fun answerRadar(event: RollcallEvent, settings: RollcallSettings): Boolean {
        val waitResult = waitForClassmatesInternal(event.id, settings)
        if (waitResult != WaitResult.PROCEED) {
            throw RollcallAnswerNotSubmittedException("雷达等待超时或监控已停止，本轮不提交")
        }
        val locations = locationsProvider()
        if (locations.isEmpty()) {
            onRadarLocationsMissing()
            throw RollcallAnswerNotSubmittedException("未配置雷达位置，请先在策略页添加经纬度后再开启自动雷达签到")
        }
        for (location in locations) {
            if (!isActive()) throw RollcallAnswerNotSubmittedException("监控已停止，雷达提交中止")
            if (!location.isValid()) continue
            if (putRadarAnswer(event.id, location)) return true
        }
        return false
    }

    private fun waitForClassmatesInternal(rollcallId: String, settings: RollcallSettings): WaitResult =
        waitForClassmates(
            attendanceFetcher = { id -> fetchAttendance(id) },
            rollcallId = rollcallId,
            settings = settings,
            nowMillis = nowMillis,
            sleepMillis = sleepMillis,
            isActive = isActive,
            skipWait = skipWait,
            onWaitUpdate = onWaitUpdate,
        )

    private fun fetchAttendance(rollcallId: String): AttendanceCount? {
        val response = attendanceTransport.execute(
            QueryHttpRequest(
                url = "$AUTO_SIGN_BASE_URL/api/rollcall/$rollcallId/student_rollcalls",
                method = "GET",
                headers = apiHeaders(),
                operation = NetworkOperation.ROLLCALL_STATUS,
            ),
        )
        if (response.code == 401 ||
            (response.code in 300..399 && isIdentityRedirect(response.url, response.location))
        ) throw MainSessionExpiredException()
        if (response.code != 200) {
            if (AutoSignInRetryPolicy.isRetryableHttpCode(response.code)) throw RollcallHttpException(response.code)
            return null
        }
        val json = runCatching { JSONObject(response.body) }.getOrNull() ?: return null
        return parseSignedAttendance(json)
    }

    private fun putNumberAnswer(rollcallId: String, numberCode: String): Boolean {
        if (!isValidNumberCode(numberCode)) throw RollcallAnswerNotSubmittedException("签到码格式无效，未提交")
        val body = JSONObject()
            .put("deviceId", deviceIdProvider())
            .put("numberCode", numberCode)
            .toString()
        val response = try {
            executePut("$AUTO_SIGN_BASE_URL/api/rollcall/$rollcallId/answer_number_rollcall", body)
        } catch (error: MainSessionExpiredException) {
            throw error
        } catch (error: Exception) {
            if (error is InterruptedException || error is java.util.concurrent.CancellationException) throw error
            if (AutoSignInRetryPolicy.isRetryable(error)) throw error
            return false
        }
        checkNotExpired(response)
        return when {
            response.code == 200 -> true
            AutoSignInRetryPolicy.isRetryableHttpCode(response.code) -> throw RollcallHttpException(response.code)
            else -> throw RollcallAnswerRejectedException(response.code)
        }
    }

    /** 非可重试 HTTP 拒绝返回 false 以便继续尝试下一个坐标；网络/5xx 可重试错误抛出交给监控退避。 */
    private fun putRadarAnswer(rollcallId: String, location: RadarLocation): Boolean {
        val body = autoSignRadarPayload(location.latitude, location.longitude, deviceIdProvider()).toString()
        val response = try {
            executePut("$AUTO_SIGN_BASE_URL/api/rollcall/$rollcallId/answer", body)
        } catch (error: MainSessionExpiredException) {
            throw error
        } catch (error: Exception) {
            if (error is InterruptedException || error is java.util.concurrent.CancellationException) throw error
            if (AutoSignInRetryPolicy.isRetryable(error)) throw error
            return false
        }
        checkNotExpired(response)
        if (response.code == 200) return true
        if (AutoSignInRetryPolicy.isRetryableHttpCode(response.code)) throw RollcallHttpException(response.code)
        return false
    }

    private fun checkNotExpired(response: QueryHttpResponse) {
        if (response.code == 401 ||
            (response.code in 300..399 && isIdentityRedirect(response.url, response.location)) ||
            (response.code in 200..299 && isKnownLoginForm(response.body))
        ) throw MainSessionExpiredException()
    }

    private fun executePut(url: String, body: String): QueryHttpResponse = answerTransport.execute(
        QueryHttpRequest(
            url = url,
            method = "PUT",
            headers = apiHeaders(),
            contentType = "application/json; charset=utf-8",
            body = body,
            oneShot = true,
            operation = NetworkOperation.ROLLCALL_STATUS,
        ),
    )

    companion object {
        private val sharedAnswerTransport: QueryHttpTransport by lazy {
            OkHttpQueryTransport(XmuHttpClients.query.newBuilder().retryOnConnectionFailure(false).build())
        }
        fun defaultAnswerTransport(): QueryHttpTransport = sharedAnswerTransport
    }
}
