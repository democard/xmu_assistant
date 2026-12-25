package com.xmu.assistant

import java.io.EOFException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Collections
import java.util.IdentityHashMap
import javax.net.ssl.SSLException

/** 非 2xx 签到接口响应：保留 HTTP 状态码供重试分类使用，同时兼容原有 IllegalStateException 断言。 */
internal class RollcallHttpException(
    val statusCode: Int,
    message: String = "网络失败：$statusCode",
) : IllegalStateException(message)

/**
 * 监控与推送的网络重试策略，与 alkali210/XMU-Rollcall-Bot 的 network.py / monitor.py 对齐：
 * 初始 5 秒、每次翻倍、封顶 60 秒、最多重试 10 次；
 * 可重试条件为连接/超时/分块传输中断、SSL EOF，以及 HTTP 408/429/500/502/503/504。
 */
internal object AutoSignInRetryPolicy {
    const val RETRY_INITIAL_DELAY_SECONDS = 5L
    const val RETRY_MAX_DELAY_SECONDS = 60L
    const val RETRY_MAX_ATTEMPTS = 10
    const val PUSH_AUTH_REFRESH_COOLDOWN_SECONDS = 300L
    const val PUSH_AUTH_REFRESH_COOLDOWN_MS = PUSH_AUTH_REFRESH_COOLDOWN_SECONDS * 1000L

    private val RETRYABLE_HTTP_CODES = setOf(408, 429, 500, 502, 503, 504)

    /** attempt 从 1 开始：1→5, 2→10, 3→20, 4→40, 5 及以后→60。 */
    fun delaySecondsForAttempt(attempt: Int): Long {
        if (attempt <= 1) return RETRY_INITIAL_DELAY_SECONDS
        var delay = RETRY_INITIAL_DELAY_SECONDS
        repeat((attempt - 1).coerceAtMost(16)) {
            delay = (delay * 2).coerceAtMost(RETRY_MAX_DELAY_SECONDS)
        }
        return delay
    }

    fun isRetryableHttpCode(code: Int): Boolean = code in RETRYABLE_HTTP_CODES

    fun isRetryable(error: Throwable): Boolean {
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        var current: Throwable? = error
        while (current != null && seen.add(current)) {
            when {
                current is RollcallHttpException -> {
                    if (isRetryableHttpCode(current.statusCode)) return true
                    return false
                }
                isSslCertificateOrConfigError(current) -> return false
                current is SSLException -> {
                    if (isSslEof(current)) return true
                    return false
                }
                current is SocketTimeoutException ||
                    current is UnknownHostException ||
                    current is ConnectException ||
                    current is SocketException ||
                    current is EOFException -> return true
                current is java.io.IOException -> {
                    val text = current.message.orEmpty()
                    val name = current.javaClass.simpleName
                    if ("chunk" in text.lowercase() || "chunk" in name.lowercase() ||
                        "unexpected end" in text.lowercase() || "UNEXPECTED_EOF_WHILE_READING" in text
                    ) return true
                }
            }
            current = current.cause
        }
        return false
    }

    private fun isSslEof(error: SSLException): Boolean {
        val text = error.message.orEmpty().uppercase()
        return "UNEXPECTED_EOF_WHILE_READING" in text || "EOF" in text
    }

    private fun isSslCertificateOrConfigError(error: Throwable): Boolean {
        // SSLHandshakeException / SSLPeerUnverifiedException 属于证书或域名配置问题，
        // 不应像 EOF 那样当作瞬时网络抖动自动重试。
        val name = error.javaClass.simpleName
        return error is SSLException && name != "SSLException" && "EOF" !in error.message.orEmpty().uppercase()
    }
}
