package com.xmu.assistant

import java.io.IOException
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

enum class SessionHealth { VALID, EXPIRED, UNKNOWN }

internal data class SessionHealthProbeResult(
    val health: SessionHealth,
    val rollcallEvents: List<RollcallEvent>? = null,
)

internal object MainSessionFreshness {
    private val lock = Any()
    private var cookieFingerprint: String = ""
    private var verifiedAtNanos: Long = 0L

    fun markVerified(cookieHeader: String, nowNanos: Long = System.nanoTime()) {
        if (cookieHeader.isBlank()) return
        val digest = fingerprint(cookieHeader)
        synchronized(lock) {
            cookieFingerprint = digest
            verifiedAtNanos = nowNanos
        }
    }

    fun isRecentlyVerified(
        cookieHeader: String,
        windowMillis: Long = 60_000L,
        nowNanos: Long = System.nanoTime(),
    ): Boolean {
        if (cookieHeader.isBlank()) return false
        val digest = fingerprint(cookieHeader)
        synchronized(lock) {
            if (cookieFingerprint != digest || verifiedAtNanos == 0L) return false
            val elapsed = nowNanos - verifiedAtNanos
            return elapsed in 0 until windowMillis * 1_000_000L
        }
    }

    fun clear() = synchronized(lock) {
        cookieFingerprint = ""
        verifiedAtNanos = 0L
    }

    private fun fingerprint(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}

class MainSessionExpiredException : IllegalStateException("登录已过期")

internal val KNOWN_IDENTITY_HOSTS = setOf("c-identity.xmu.edu.cn", "ids.xmu.edu.cn")

/**
 * 判定 3xx 重定向是否指向统一身份域（= 会话已过期）。
 * 会话过期时平台返回 302 跳身份域而非 401，各业务客户端必须与探活共用同一判定，
 * 否则 302 会被误分类为「网络失败」，自动续登永不触发。
 */
internal fun isIdentityRedirect(requestUrl: String, location: String?): Boolean {
    if (location.isNullOrBlank()) return false
    val host = runCatching {
        URL(URL(requestUrl), location).host.lowercase(Locale.US).trimEnd('.')
    }.getOrNull() ?: return false
    return host in KNOWN_IDENTITY_HOSTS
}

/** Only the login form already recognized by the health probe proves an expired session. */
internal fun isKnownLoginForm(body: String): Boolean {
    val page = body.lowercase(Locale.US)
    val hasIdentityMarker = listOf(
        "c-identity.xmu.edu.cn", "ids.xmu.edu.cn", "/auth/realms/xmu/", "pwdencryptsalt",
    ).any(page::contains)
    val hasLoginFormAction = "<form" in page && "action=" in page &&
        listOf("login", "authenticate").any(page::contains)
    return hasIdentityMarker && hasLoginFormAction
}

internal class SessionHealthProbe(
    private val transport: QueryHttpTransport = OkHttpQueryTransport(),
    private val url: String = "https://lnt.xmu.edu.cn/api/radar/rollcalls",
) {
    fun check(cookieHeader: String): SessionHealth = checkWithRollcalls(cookieHeader).health

    fun checkWithRollcalls(cookieHeader: String): SessionHealthProbeResult {
        if (cookieHeader.isBlank()) return SessionHealthProbeResult(SessionHealth.UNKNOWN)
        return try {
            val response = transport.execute(
                QueryHttpRequest(
                    url = url,
                    method = "GET",
                    headers = linkedMapOf(
                        "User-Agent" to "Mozilla/5.0 (Linux; Android 13) Mobile Safari/537.36",
                        "Accept-Language" to "zh-CN,zh;q=0.9",
                        "Cookie" to cookieHeader,
                    ),
                    operation = NetworkOperation.ROLLCALL_STATUS,
                ),
            )
            when {
                response.code == 401 || response.code == 403 -> {
                    MainSessionFreshness.clear()
                    SessionHealthProbeResult(SessionHealth.EXPIRED)
                }
                response.code in 300..399 && isKnownIdentityRedirect(response) -> {
                    MainSessionFreshness.clear()
                    SessionHealthProbeResult(SessionHealth.EXPIRED)
                }
                response.code !in 200..299 -> SessionHealthProbeResult(SessionHealth.UNKNOWN)
                isKnownLoginForm(response.body) -> {
                    MainSessionFreshness.clear()
                    SessionHealthProbeResult(SessionHealth.EXPIRED)
                }
                else -> {
                    val events = parseRollcallEventsFromBody(response.body)
                    if (events != null) {
                        MainSessionFreshness.markVerified(cookieHeader)
                        SessionHealthProbeResult(SessionHealth.VALID, events)
                    } else {
                        SessionHealthProbeResult(SessionHealth.UNKNOWN)
                    }
                }
            }
        } catch (_: IOException) {
            SessionHealthProbeResult(SessionHealth.UNKNOWN)
        } catch (_: Throwable) {
            // 防御：非 IO 运行时异常（如解析/JSON 错误）也归为 UNKNOWN，
            // 避免冒泡到 probe 线程直接崩溃（启动探测应永不 crash）。
            SessionHealthProbeResult(SessionHealth.UNKNOWN)
        }
    }

    private fun isKnownIdentityRedirect(response: QueryHttpResponse): Boolean =
        isIdentityRedirect(response.url.ifBlank { url }, response.location)
}
