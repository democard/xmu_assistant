package com.xmu.assistant

import org.json.JSONObject

const val COURSEWARE_STATUS_AVAILABLE = "可下载"
const val COURSEWARE_STATUS_DOWNLOADING = "下载中"
const val COURSEWARE_STATUS_SUCCESS = "下载成功"
const val COURSEWARE_STATUS_FAILED = "下载失败"
const val COURSEWARE_STATUS_ENTRY_SAVED = "已保存入口"
const val COURSEWARE_STATUS_LIMITED = "平台限制"

data class LoginResult(
    val cookieHeader: String,
    val displayName: String = "",
    val ssoCookiesByOrigin: Map<String, List<String>> = emptyMap(),
)

data class RollcallEvent(
    val id: String,
    val courseTitle: String,
    val teacher: String,
    val type: String,
    val status: String,
    val numberCode: String = "",
    val deadline: String = "",
    val result: String = "待处理",
    /** 截止剩余秒数（≤0 已截止，null 未知）：驱动监控自适应密集轮询。 */
    val remainingSeconds: Long? = null,
    val progress: StudentRollcallProgress? = null,
    /** 来自同一次只读明细的本人状态；null 表示无法核实。 */
    val ownStatus: String? = null,
    /** 平台明确标记活动已结束；无截止时间时仍可阻止后台提交。 */
    val isExpired: Boolean = false,
    /** Context for UTC date-code fallback; old persisted events remain compatible. */
    val courseId: String = "",
    val rollcallTime: String = "",
)

data class NotificationSettings(
    val systemEnabled: Boolean = true,
    val pushPlusEnabled: Boolean = false,
    val pushPlusToken: String = "",
    val qqMailEnabled: Boolean = false,
    val qqMailSender: String = "",
    val qqMailPassword: String = "",
    val qqMailRecipient: String = "",
    val qqMailPorts: String = "465,587",
)

data class RollcallSettings(
    val pollIntervalSeconds: Int = 30,
    val autoAnswerNumber: Boolean = false,
    val autoAnswerRadar: Boolean = false,
    val waitBeforeAnswerMode: String = WAIT_BEFORE_ANSWER_NONE,
    val waitBeforeAnswerCount: Int = 5,
    val waitBeforeAnswerPercent: Int = 15,
    /** true 时监控阶段网络错误直接停止本轮 worker，不进行退避重试（对应 disable_monitor_retry）。 */
    val disableMonitorRetry: Boolean = false,
)

const val WAIT_BEFORE_ANSWER_NONE = "none"
const val WAIT_BEFORE_ANSWER_COUNT = "count"
const val WAIT_BEFORE_ANSWER_PERCENT = "percent"

internal fun RollcallSettings.thresholdReached(progress: StudentRollcallProgress?): Boolean {
    if (waitBeforeAnswerMode == WAIT_BEFORE_ANSWER_NONE) return true
    if (progress == null || !progress.reliablePercentage || progress.total <= 0) return false
    return when (waitBeforeAnswerMode) {
        WAIT_BEFORE_ANSWER_COUNT -> progress.present >= waitBeforeAnswerCount.coerceAtLeast(1)
        WAIT_BEFORE_ANSWER_PERCENT ->
            progress.present.toLong() * 100L >=
                progress.total.toLong() * waitBeforeAnswerPercent.coerceIn(1, 100).toLong()
        else -> false
    }
}

data class CourseSummary(
    val id: String,
    val title: String,
    val term: String = "",
    val semesterCode: String = "",
) {
    val displayName: String
        get() = if (term.isBlank()) title else "$title  [$term]"
}

data class CoursewareUiItem(
    val id: String,
    val courseId: String,
    val activityId: String,
    val title: String,
    val filename: String,
    val type: String,
    val moduleName: String = "",
    val referenceId: String = "",
    val sourceUrl: String = "",
    val downloadStatus: String = COURSEWARE_STATUS_AVAILABLE,
    val failureReason: String = "",
    /** Stable upload/reference ID used to bind resumable bytes to a resource. */
    val resourceId: String = "",
    val uploadId: String = "",
    val savedPath: String = "",
    val savedUri: String = "",
)

internal enum class KnownRollcallStatus {
    PRESENT,
    ABSENT,
    LEAVE,
    LATE,
    UNKNOWN,
}

/** 只收录已有接口或公开实现证据的精确枚举；未知值交给各调用方保守处理。 */
internal fun knownRollcallStatus(raw: String): KnownRollcallStatus = when (raw.trim().lowercase()) {
    "on_call", "on_call_fine" -> KnownRollcallStatus.PRESENT
    "absent" -> KnownRollcallStatus.ABSENT
    "on_leave", "on_personal_leave", "on_sick_leave", "on_public_leave" -> KnownRollcallStatus.LEAVE
    "late", "on_call_arrive_late" -> KnownRollcallStatus.LATE
    else -> KnownRollcallStatus.UNKNOWN
}

fun normalizedRollcallStatus(raw: String): String {
    val lowered = raw.lowercase()
    val known = knownRollcallStatus(raw)
    // 单词边界分词再精确比对：避免 "dismiss" 命中 "miss"、"define/refine" 命中 "fine" 等子串误判
    val tokens = lowered.split(Regex("[^a-z0-9]+")).filter { it.isNotBlank() }.toSet()
    return when {
        known == KnownRollcallStatus.LEAVE -> STATUS_LEAVE
        known == KnownRollcallStatus.LATE -> STATUS_LATE
        // 先判「未签」：unsigned 含 signed 子串，顺序颠倒会把 unsigned 误判为已签；
        // "not_signed" 分词成 [not, signed] 会命中下方 signed 分支误判已签，必须在此先行拦截；
        // missed/unanswered 与桌面端 infer_signed_status 词表对齐
        known == KnownRollcallStatus.ABSENT || raw.trim() in listOf("未签", "未签到", "缺勤", "未到") ||
            "unsigned" in tokens || "absent" in tokens || "miss" in tokens ||
            "missed" in tokens || "unanswered" in tokens ||
            ("not" in tokens && "signed" in tokens) -> "未签"
        known == KnownRollcallStatus.PRESENT || raw.trim() in listOf("已签", "已签到", "已到") ||
            "signed" in tokens || "fine" in tokens || "success" in tokens ||
            "present" in tokens || "attended" in tokens || "done" in tokens -> "已签"
        else -> "未知"
    }
}

/**
 * 解析签到截止时间为剩余秒数（与桌面端 rollcall_models.remaining_seconds_from_deadline 对齐）。
 * 支持 ISO-8601 变体：带 Z / 带偏移 / 无时区（按本地时区解释）；小数秒截断到秒。
 * 已过期的截止返回 0（非负钳位），无法解析返回 null。
 */
fun remainingSecondsFromDeadline(deadline: String): Long? {
    val text = deadline.trim()
    if (text.isBlank()) return null
    var normalized = if (text.length > 10 && text[10] == ' ') {
        text.replaceRange(10, 11, "T")
    } else {
        text
    }
    if (Regex("[+-]\\d{4}$").containsMatchIn(normalized)) {
        normalized = normalized.replace(Regex("([+-]\\d{2})(\\d{2})$"), "\$1:\$2")
    }
    val hasExplicitOffset = normalized.endsWith("Z", ignoreCase = true) ||
        Regex("[+-]\\d{2}:\\d{2}$").containsMatchIn(normalized)
    val instant = if (hasExplicitOffset) {
        runCatching { java.time.OffsetDateTime.parse(normalized).toInstant() }.getOrNull()
    } else {
        runCatching {
            java.time.LocalDateTime.parse(normalized).atZone(java.time.ZoneId.systemDefault()).toInstant()
        }.getOrNull()
    } ?: return null
    return maxOf(0L, java.time.Duration.between(java.time.Instant.now(), instant).seconds)
}

fun shortCoursewareError(error: String): String {
    val lowered = error.lowercase()
    return when {
        // 下载被平台拒绝（403 版权保护/防盗链）：不是登录过期，不应误导用户重新登录
        listOf("被平台拒绝", "无下载权限").any { it in error } -> COURSEWARE_STATUS_LIMITED
        listOf("网络失败", "timeout", "timed out", "connection", "network", "dns", "proxy").any { it in lowered } -> "网络失败"
        listOf("登录已过期", "登录过期", "401", "unauthorized").any { it in lowered } -> "登录过期"
        listOf("forbidden", "permission").any { it in lowered } -> "平台限制"
        listOf("登录态", "无权访问", "权限", "拒绝").any { it in error } -> "登录过期"
        "同名课件" in error -> "同名文件过多"
        listOf("目录不可写", "存储空间", "no space", "enospc").any { it in lowered } -> "存储空间不足"
        listOf("404", "not found").any { it in lowered } -> "平台未提供地址"
        listOf("资源", "地址", "reference_id", "签名", "未返回", "缺少", "失效").any { it in error } -> "平台未提供地址"
        else -> COURSEWARE_STATUS_FAILED
    }
}

fun coursewareFailureStatus(error: String): String = "$COURSEWARE_STATUS_FAILED（${shortCoursewareError(error)}）"

/**
 * org.json 的 optString 陷阱（体检报告 P1-5）：字段为显式 null 时返回字符串 "null"，
 * isBlank 守卫拦不住——同轮多场签到/考试会共享去重键 "null"，第二场起被当重复丢弃，
 * 提醒随之丢失。本扩展把 JSONObject.NULL、字面量 "null"、空白一律归为缺失并返回兜底值。
 * 只用于服务端 id/关键标识字段的读取；纯展示文案无需替换。
 */
internal fun JSONObject.optRealString(name: String, fallback: String = ""): String {
    if (isNull(name)) return fallback
    val value = optString(name)
    if (value.isBlank() || value == "null") return fallback
    return value
}
