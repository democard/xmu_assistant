package com.xmu.assistant

import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.Buffer

/** A deliberately narrow Engine.IO v4 / Socket.IO v4 observer for digital rollcall events. */
internal class RollcallNumberPush(
    private val cookieProvider: () -> String,
    private val onWake: () -> Unit = {},
    private val expectedStudentId: String? = null,
    private val socketUrl: String = DEFAULT_SOCKET_URL,
    private val profileUrl: String = DEFAULT_PROFILE_URL,
    private val httpClient: OkHttpClient = XmuHttpClients.webSocket,
    private val profileClient: OkHttpClient = XmuHttpClients.query,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val monoClock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val onCodeObserved: (courseId: String, rollcallId: String, numberCode: String) -> Unit = { _, _, _ -> },
) : Closeable {
    internal data class Status(
        val enabled: Boolean,
        val authenticated: Boolean,
        val connected: Boolean,
        val namespaceConnected: Boolean,
        val authRefreshRequired: Boolean,
        val stage: String,
        val attempts: Long,
        val connections: Long,
        val namespaceConnections: Long,
        val candidatesReceived: Long,
        val pongsSent: Long,
        val candidateCount: Int,
        val retrySeconds: Long,
        val lastErrorType: String,
        val profileHttpStatus: Int?,
    )

    private data class CandidateKey(val courseId: String, val rollcallId: String)
    private data class ObservedCode(val courseId: String, val rollcallId: String, val numberCode: String)
    private data class Candidate(
        var numberCode: String,
        val observedMonotonicMillis: Long,
        val expiresMillis: Long,
        val monotonicExpiryMillis: Long,
    )
    private data class Tombstone(
        val expiresMillis: Long,
        val monotonicExpiryMillis: Long,
    )
    private data class ProfileResult(val studentId: String)
    private sealed interface ProfileCheck {
        data class Valid(val result: ProfileResult) : ProfileCheck
        data class Retry(val seconds: Long, val errorType: String, val httpStatus: Int?) : ProfileCheck
        data class AuthRequired(val errorType: String, val httpStatus: Int?) : ProfileCheck
    }

    private val lock = Any()
    private val scheduler = ScheduledThreadPoolExecutor(1) { runnable ->
        Thread(runnable, "xmu-number-push").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    private val candidates = linkedMapOf<CandidateKey, Candidate>()
    private val tombstones = linkedMapOf<CandidateKey, Tombstone>()

    @Volatile private var enabled = true
    @Volatile private var authenticated = false
    @Volatile private var connected = false
    @Volatile private var namespaceConnected = false
    @Volatile private var authRefreshRequired = false
    @Volatile private var stage = "starting"
    @Volatile private var attempts = 0L
    @Volatile private var connections = 0L
    @Volatile private var namespaceConnections = 0L
    @Volatile private var candidatesReceived = 0L
    @Volatile private var pongsSent = 0L
    private var retryDeadlineMonoMillis = 0L
    @Volatile private var lastErrorType = ""
    @Volatile private var profileHttpStatus: Int? = null
    @Volatile private var lastInboundMonoMillis = 0L
    @Volatile private var idleSeconds = 60L

    private var retryIndex = 0
    private var scheduledConnect: ScheduledFuture<*>? = null
    private var watchdog: ScheduledFuture<*>? = null
    private var webSocket: WebSocket? = null
    private var socketEpoch = 0L
    private var sessionEpoch = 0L
    private var endedEpoch = -1L
    private var socketOpenedAtMillis = 0L
    private var socketHasOpened = false
    private var namespaceJoinSent = false
    private var resolvedStudentId = ""

    init {
        scheduleConnect(0L)
    }

    fun status(): Status = synchronized(lock) {
        cleanupExpiredLocked()
        Status(
            enabled = enabled,
            authenticated = authenticated,
            connected = connected,
            namespaceConnected = namespaceConnected,
            authRefreshRequired = authRefreshRequired,
            stage = stage,
            attempts = attempts,
            connections = connections,
            namespaceConnections = namespaceConnections,
            candidatesReceived = candidatesReceived,
            pongsSent = pongsSent,
            candidateCount = candidates.size,
            retrySeconds = remainingRetrySecondsLocked(),
            lastErrorType = lastErrorType,
            profileHttpStatus = profileHttpStatus,
        )
    }

    fun getCode(rollcallId: String, courseId: String? = null): String? = synchronized(lock) {
        cleanupExpiredLocked()
        if (!authenticated || !enabled || rollcallId.isBlank()) return@synchronized null
        if (hasTombstoneLocked(rollcallId, courseId)) return@synchronized null
        if (courseId != null) return@synchronized candidates[CandidateKey(courseId, rollcallId)]?.numberCode
        val matches = candidates.filterKeys { it.rollcallId == rollcallId }.values
        matches.singleOrNull()?.numberCode
    }

    fun isDiscarded(rollcallId: String, courseId: String? = null): Boolean = synchronized(lock) {
        cleanupExpiredLocked()
        hasTombstoneLocked(rollcallId, courseId)
    }

    fun discard(rollcallId: String, courseId: String? = null) {
        if (rollcallId.isBlank()) return
        synchronized(lock) {
            if (!enabled) return@synchronized
            cleanupExpiredLocked()
            val matching = candidates.keys.filter { key ->
                key.rollcallId == rollcallId && (courseId == null || key.courseId == courseId)
            }
            if (matching.isEmpty()) {
                addTombstoneLocked(CandidateKey(courseId.orEmpty(), rollcallId))
            } else {
                matching.forEach { key ->
                    candidates.remove(key)
                    addTombstoneLocked(key)
                }
            }
        }
    }

    /** Re-enable the observer after a login/session refresh without retaining old authentication. */
    fun refreshSession() {
        synchronized(lock) {
            if (!enabled) return
            sessionEpoch += 1L
            socketEpoch += 1L
            authRefreshRequired = false
            authenticated = false
            connected = false
            namespaceConnected = false
            lastErrorType = ""
            stage = "refreshing_session"
            retryIndex = 0
            scheduledConnect?.cancel(false)
            scheduledConnect = null
            webSocket?.cancel()
            webSocket = null
            scheduleConnectLocked(0L)
        }
    }

    override fun close() {
        val socket: WebSocket?
        val leaveNamespace: Boolean
        synchronized(lock) {
            if (!enabled) return
            sessionEpoch += 1L
            socketEpoch += 1L
            leaveNamespace = namespaceConnected
            socket = webSocket
            enabled = false
            authenticated = false
            connected = false
            namespaceConnected = false
            stage = "closed"
            retryDeadlineMonoMillis = 0L
            scheduledConnect?.cancel(false)
            watchdog?.cancel(false)
            scheduledConnect = null
            watchdog = null
            webSocket = null
            candidates.clear()
            tombstones.clear()
            resolvedStudentId = ""
        }
        if (leaveNamespace) sendAllowed(socket, NAMESPACE_LEAVE)
        runCatching { socket?.close(1000, null) }
        scheduler.shutdownNow()
    }

    private fun scheduleConnect(delaySeconds: Long) = synchronized(lock) {
        scheduleConnectLocked(delaySeconds)
    }

    private fun remainingRetrySecondsLocked(): Long {
        val deadline = retryDeadlineMonoMillis
        if (deadline == 0L) return 0L
        val now = monoClock()
        if (now >= deadline) return 0L
        if (deadline == Long.MAX_VALUE) return Long.MAX_VALUE
        val remaining = deadline - now
        return remaining / 1000L + if (remaining % 1000L == 0L) 0L else 1L
    }

    private fun scheduleConnectLocked(delaySeconds: Long) {
        if (!enabled || authRefreshRequired || scheduler.isShutdown) return
        scheduledConnect?.cancel(false)
        val delay = delaySeconds.coerceAtLeast(0L)
        retryDeadlineMonoMillis = try {
            Math.addExact(monoClock(), Math.multiplyExact(delay, 1000L))
        } catch (_: ArithmeticException) {
            Long.MAX_VALUE
        }
        stage = if (delay > 0L) "backoff" else "connecting"
        scheduledConnect = scheduler.schedule({ connectOnce() }, delay, TimeUnit.SECONDS)
    }

    private fun connectOnce() {
        val attemptSessionEpoch = synchronized(lock) {
            if (!enabled || authRefreshRequired) return
            attempts += 1L
            retryDeadlineMonoMillis = 0L
            stage = "profile_check"
            scheduledConnect = null
            sessionEpoch
        }
        val cookie = runCatching(cookieProvider).getOrElse {
            onProfileFailure(ProfileCheck.AuthRequired("cookie_provider", null), attemptSessionEpoch)
            return
        }
        if (cookie.isBlank() || cookie.contains('\r') || cookie.contains('\n')) {
            onProfileFailure(ProfileCheck.AuthRequired("invalid_cookie", null), attemptSessionEpoch)
            return
        }
        if (synchronized(lock) { !enabled || sessionEpoch != attemptSessionEpoch }) return
        when (val check = checkProfile(cookie, attemptSessionEpoch)) {
            is ProfileCheck.AuthRequired -> {
                onProfileFailure(check, attemptSessionEpoch)
                return
            }
            is ProfileCheck.Retry -> {
                onProfileFailure(check, attemptSessionEpoch)
                return
            }
            is ProfileCheck.Valid -> {
                synchronized(lock) {
                    if (!enabled || authRefreshRequired || sessionEpoch != attemptSessionEpoch) return
                    if (resolvedStudentId.isNotBlank() && resolvedStudentId != check.result.studentId) {
                        candidates.clear()
                        tombstones.clear()
                    }
                    resolvedStudentId = check.result.studentId
                    authenticated = true
                    profileHttpStatus = 200
                    lastErrorType = ""
                }
            }
        }

        val epoch = synchronized(lock) {
            if (!enabled || authRefreshRequired || sessionEpoch != attemptSessionEpoch) return
            socketEpoch += 1L
            endedEpoch = -1L
            namespaceJoinSent = false
            socketOpenedAtMillis = 0L
            socketHasOpened = false
            connected = false
            namespaceConnected = false
            stage = "websocket_connecting"
            socketEpoch
        }
        val request = try {
            Request.Builder()
                .url(socketUrl)
                .header("Origin", ORIGIN)
                .header("Cookie", cookie)
                .header("User-Agent", USER_AGENT)
                .build()
        } catch (_: Throwable) {
            finishConnection(epoch, "invalid_socket_request")
            return
        }
        try {
            val socket = httpClient.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .pingInterval(0, TimeUnit.MILLISECONDS)
                .build()
                .newWebSocket(request, socketListener(epoch))
            synchronized(lock) {
                if (enabled && sessionEpoch == attemptSessionEpoch && socketEpoch == epoch && endedEpoch != epoch) webSocket = socket
                else socket.cancel()
            }
        } catch (_: Throwable) {
            finishConnection(epoch, "websocket_create")
        }
    }

    private fun checkProfile(cookie: String, attemptSessionEpoch: Long): ProfileCheck {
        val request = try {
            Request.Builder()
                .url(profileUrl)
                .header("Cookie", cookie)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .get()
                .build()
        } catch (_: Throwable) {
            return ProfileCheck.Retry(nextBackoffSeconds(attemptSessionEpoch), "profile_request", null)
        }
        return try {
            val client = profileClient.newBuilder().followRedirects(false).followSslRedirects(false).build()
            client.newCall(request).execute().use { response ->
                val status = response.code
                synchronized(lock) {
                    if (enabled && sessionEpoch == attemptSessionEpoch) profileHttpStatus = status
                }
                when {
                    status == 401 || status in 300..399 -> ProfileCheck.AuthRequired("profile_auth", status)
                    status == 403 -> ProfileCheck.Retry(300L, "profile_forbidden", status)
                    status == 429 -> ProfileCheck.Retry(maxOf(300L, retryAfterSeconds(response)), "profile_rate_limited", status)
                    status != 200 -> ProfileCheck.Retry(nextBackoffSeconds(attemptSessionEpoch), "profile_http", status)
                    !isJsonContentType(response.header("Content-Type")) -> ProfileCheck.Retry(nextBackoffSeconds(attemptSessionEpoch), "profile_content_type", status)
                    else -> {
                        val bytes = readBoundedBody(response, MAX_PACKET_BYTES)
                            ?: return@use ProfileCheck.Retry(nextBackoffSeconds(attemptSessionEpoch), "profile_body_size", status)
                        val text = decodeUtf8(bytes)
                            ?: return@use ProfileCheck.Retry(nextBackoffSeconds(attemptSessionEpoch), "profile_json", status)
                        val parsed = runCatching { StrictJsonParser(text).parse() }.getOrNull()
                        val obj = parsed as? Map<*, *>
                            ?: return@use ProfileCheck.Retry(nextBackoffSeconds(attemptSessionEpoch), "profile_json", status)
                        val studentId = canonicalId(obj["id"])
                            ?: return@use ProfileCheck.AuthRequired("profile_identity", status)
                        if (expectedStudentId != null && studentId != expectedStudentId) {
                            ProfileCheck.AuthRequired("profile_identity_mismatch", status)
                        } else {
                            ProfileCheck.Valid(ProfileResult(studentId))
                        }
                    }
                }
            }
        } catch (_: IOException) {
            ProfileCheck.Retry(nextBackoffSeconds(attemptSessionEpoch), "profile_io", null)
        } catch (_: Throwable) {
            ProfileCheck.Retry(nextBackoffSeconds(attemptSessionEpoch), "profile_failure", null)
        }
    }

    private fun onProfileFailure(result: ProfileCheck, attemptSessionEpoch: Long) {
        when (result) {
            is ProfileCheck.AuthRequired -> synchronized(lock) {
                if (!enabled || sessionEpoch != attemptSessionEpoch) return@synchronized
                authenticated = false
                connected = false
                namespaceConnected = false
                authRefreshRequired = true
                if (result.errorType == "profile_identity_mismatch") {
                    candidates.clear()
                    tombstones.clear()
                    resolvedStudentId = ""
                }
                profileHttpStatus = result.httpStatus
                lastErrorType = result.errorType
                stage = "auth_refresh_required"
                scheduledConnect?.cancel(false)
                scheduledConnect = null
            }
            is ProfileCheck.Retry -> synchronized(lock) {
                if (!enabled || sessionEpoch != attemptSessionEpoch) return@synchronized
                authenticated = false
                connected = false
                namespaceConnected = false
                profileHttpStatus = result.httpStatus
                lastErrorType = result.errorType
                scheduleConnectLocked(result.seconds)
            }
            is ProfileCheck.Valid -> Unit
        }
    }

    private fun socketListener(epoch: Long): WebSocketListener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            synchronized(lock) {
                if (!enabled || socketEpoch != epoch || endedEpoch == epoch) {
                    webSocket.cancel()
                    return
                }
                this@RollcallNumberPush.webSocket = webSocket
                connected = true
                namespaceConnected = false
                connections += 1L
                socketOpenedAtMillis = monoClock()
                socketHasOpened = true
                lastInboundMonoMillis = socketOpenedAtMillis
                stage = "engine_connected"
                lastErrorType = ""
                startWatchdogLocked(epoch)
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (text.toByteArray(Charsets.UTF_8).size > MAX_PACKET_BYTES) {
                finishConnection(epoch, "packet_too_large")
                webSocket.cancel()
                return
            }
            synchronized(lock) {
                if (socketEpoch != epoch || endedEpoch == epoch || !enabled) return
                lastInboundMonoMillis = monoClock()
            }
            handlePacket(epoch, webSocket, text)
        }

        override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
            if (bytes.size > MAX_PACKET_BYTES) {
                finishConnection(epoch, "packet_too_large")
                webSocket.cancel()
                return
            }
            val text = decodeUtf8(bytes.toByteArray())
            if (text == null) {
                finishConnection(epoch, "packet_encoding")
                webSocket.cancel()
                return
            }
            onMessage(webSocket, text)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            finishConnection(epoch, "server_closing")
            runCatching { webSocket.close(1000, null) }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            finishConnection(epoch, "server_closed")
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val code = response?.code
            if (code == 401 || (code != null && code in 300..399)) {
                markAuthRequired(epoch, "websocket_auth", null, webSocket)
            } else if (code == 403) {
                finishConnection(epoch, "websocket_forbidden", fixedDelaySeconds = 300L, socket = webSocket)
            } else if (code == 429) {
                finishConnection(epoch, "websocket_rate_limited", fixedDelaySeconds = maxOf(300L, retryAfterSeconds(response)), socket = webSocket)
            } else {
                finishConnection(epoch, "websocket_failure", socket = webSocket)
            }
        }
    }

    private fun handlePacket(epoch: Long, socket: WebSocket, packet: String) {
        when {
            packet.startsWith("0") -> {
                val open = runCatching { StrictJsonParser(packet.substring(1)).parse() }.getOrNull() as? Map<*, *>
                val intervalValue = when {
                    open == null -> null
                    open.containsKey("pingInterval") -> open["pingInterval"]
                    else -> StrictJsonParser.JsonNumber("25000")
                }
                val timeoutValue = when {
                    open == null -> null
                    open.containsKey("pingTimeout") -> open["pingTimeout"]
                    else -> StrictJsonParser.JsonNumber("20000")
                }
                val pingInterval = finitePositiveNumber(intervalValue)
                val pingTimeout = finitePositiveNumber(timeoutValue)
                if (open == null || pingInterval == null || pingTimeout == null) {
                    finishConnection(epoch, "engine_open_invalid", socket = socket)
                    socket.cancel()
                    return
                }
                val computed = ((pingInterval.toDouble() + pingTimeout.toDouble()) / 1000.0 + 10.0)
                    .coerceIn(30.0, 120.0).toLong()
                val shouldJoin = synchronized(lock) {
                    if (socketEpoch != epoch || endedEpoch == epoch || !enabled) false
                    else {
                        idleSeconds = computed
                        if (namespaceJoinSent) false else {
                            namespaceJoinSent = true
                            true
                        }
                    }
                }
                if (shouldJoin && !sendAllowed(socket, NAMESPACE_JOIN)) {
                    finishConnection(epoch, "namespace_join_send", socket = socket)
                    socket.cancel()
                }
            }
            packet == "2" -> {
                if (sendAllowed(socket, ENGINE_PONG)) synchronized(lock) { pongsSent += 1L }
                else {
                    finishConnection(epoch, "pong_send", socket = socket)
                    socket.cancel()
                }
            }
            packet == "40$NAMESPACE" || packet.startsWith("40$NAMESPACE,") -> synchronized(lock) {
                if (socketEpoch == epoch && endedEpoch != epoch && enabled) {
                    if (!namespaceConnected) namespaceConnections += 1L
                    namespaceConnected = true
                    stage = "observing"
                    lastErrorType = ""
                }
            }
            packet == "44$NAMESPACE" || packet.startsWith("44$NAMESPACE,") -> {
                markAuthRequired(epoch, "namespace_auth", null, socket)
            }
            packet == "1" || packet == "41$NAMESPACE" || packet.startsWith("41$NAMESPACE,") -> {
                finishConnection(epoch, "server_disconnect", socket = socket)
                socket.cancel()
            }
            packet.startsWith("42$NAMESPACE,") -> {
                val payload = runCatching { StrictJsonParser(packet.substringAfter(',')).parse() }.getOrNull() as? List<*>
                    ?: return
                if (payload.size != 2) return
                val eventName = payload[0] as? String ?: return
                val body = payload[1] as? Map<*, *> ?: return
                val wake = when (eventName) {
                    "number_rollcall_start" -> {
                        val observed = acceptStart(body)
                        if (observed != null) {
                            runCatching { onCodeObserved(observed.courseId, observed.rollcallId, observed.numberCode) }
                            true
                        } else {
                            false
                        }
                    }
                    "instructor_stop_rollcall" -> acceptStop(body)
                    else -> false
                }
                if (wake) runCatching(onWake)
            }
        }
    }

    private fun acceptStart(body: Map<*, *>): ObservedCode? = synchronized(lock) {
        cleanupExpiredLocked()
        if (!enabled || !authenticated || !namespaceConnected) return@synchronized null
        val courseId = canonicalId(body["course_id"] ?: body["courseId"]) ?: return@synchronized null
        val rollcallId = canonicalId(body["rollcall_id"] ?: body["rollcallId"] ?: body["id"]) ?: return@synchronized null
        val numberCode = body["number_code"] as? String ?: return@synchronized null
        if (!NUMBER_CODE.matches(numberCode)) return@synchronized null
        val key = CandidateKey(courseId, rollcallId)
        if (hasTombstoneLocked(rollcallId, courseId)) return@synchronized null
        val existing = candidates[key]
        if (existing != null) {
            existing.numberCode = numberCode
        } else {
            val nowWall = wallClock()
            val nowMono = monoClock()
            candidates[key] = Candidate(numberCode, nowMono, nowWall + TTL_MILLIS, nowMono + TTL_MILLIS)
            while (candidates.size > MAX_CANDIDATES) {
                val oldest = candidates.minByOrNull { it.value.observedMonotonicMillis }?.key ?: break
                candidates.remove(oldest)
            }
        }
        candidatesReceived += 1L
        ObservedCode(courseId, rollcallId, numberCode)
    }

    private fun acceptStop(body: Map<*, *>): Boolean = synchronized(lock) {
        cleanupExpiredLocked()
        if (!enabled || !authenticated || !namespaceConnected) return@synchronized false
        val courseId = canonicalId(body["course_id"] ?: body["courseId"]) ?: return@synchronized false
        val rollcallId = canonicalId(body["rollcall_id"] ?: body["rollcallId"] ?: body["id"]) ?: return@synchronized false
        val key = CandidateKey(courseId, rollcallId)
        candidates.remove(key)
        addTombstoneLocked(key)
        true
    }

    private fun markAuthRequired(epoch: Long, type: String, status: Int?, socket: WebSocket?) {
        synchronized(lock) {
            if (!enabled || socketEpoch != epoch || endedEpoch == epoch) return
            endedEpoch = epoch
            connected = false
            namespaceConnected = false
            authenticated = false
            authRefreshRequired = true
            profileHttpStatus = status ?: profileHttpStatus
            lastErrorType = type
            stage = "auth_refresh_required"
            webSocket = null
            watchdog?.cancel(false)
            watchdog = null
            scheduledConnect?.cancel(false)
            scheduledConnect = null
        }
        socket?.cancel()
    }

    private fun finishConnection(
        epoch: Long,
        errorType: String,
        fixedDelaySeconds: Long? = null,
        socket: WebSocket? = null,
    ) {
        var delay: Long? = null
        synchronized(lock) {
            if (!enabled || socketEpoch != epoch || endedEpoch == epoch) return
            endedEpoch = epoch
            connected = false
            namespaceConnected = false
            if (webSocket === socket || socket == null) webSocket = null
            watchdog?.cancel(false)
            watchdog = null
            val stable = socketHasOpened && monoClock() - socketOpenedAtMillis >= STABLE_CONNECTION_MILLIS
            if (stable) retryIndex = 0
            if (errorType == "websocket_forbidden") authenticated = false
            lastErrorType = errorType
            stage = "disconnected"
            delay = fixedDelaySeconds ?: nextBackoffSecondsLocked()
            scheduleConnectLocked(delay!!)
        }
        if (socket != null) runCatching { socket.cancel() }
    }

    private fun nextBackoffSeconds(attemptSessionEpoch: Long): Long = synchronized(lock) {
        if (!enabled || sessionEpoch != attemptSessionEpoch) 0L else nextBackoffSecondsLocked()
    }

    private fun nextBackoffSecondsLocked(): Long {
        val delay = BACKOFF_SECONDS[retryIndex.coerceIn(0, BACKOFF_SECONDS.lastIndex)]
        retryIndex = (retryIndex + 1).coerceAtMost(BACKOFF_SECONDS.lastIndex)
        return delay
    }

    private fun startWatchdogLocked(epoch: Long) {
        watchdog?.cancel(false)
        watchdog = scheduler.scheduleAtFixedRate({
            val stale = synchronized(lock) {
                enabled && socketEpoch == epoch && endedEpoch != epoch && connected &&
                    monoClock() - lastInboundMonoMillis > idleSeconds * 1000L
            }
            if (stale) {
                val socket = synchronized(lock) { webSocket.takeIf { socketEpoch == epoch } }
                finishConnection(epoch, "idle_timeout", socket = socket)
            }
        }, WATCHDOG_INTERVAL_SECONDS, WATCHDOG_INTERVAL_SECONDS, TimeUnit.SECONDS)
    }

    private fun sendAllowed(socket: WebSocket?, packet: String): Boolean {
        if (packet !in ALLOWED_OUTBOUND || socket == null) return false
        return runCatching { socket.send(packet) }.getOrDefault(false)
    }

    private fun cleanupExpiredLocked() {
        val nowWall = wallClock()
        val nowMono = monoClock()
        candidates.entries.removeIf { (_, value) -> nowWall >= value.expiresMillis || nowMono >= value.monotonicExpiryMillis }
        tombstones.entries.removeIf { (_, value) -> nowWall >= value.expiresMillis || nowMono >= value.monotonicExpiryMillis }
    }

    private fun hasTombstoneLocked(rollcallId: String, courseId: String?): Boolean =
        tombstones.keys.any { key ->
            key.rollcallId == rollcallId && (key.courseId.isEmpty() || courseId == null || key.courseId == courseId)
        }

    private fun addTombstoneLocked(key: CandidateKey) {
        if (!tombstones.containsKey(key)) {
            val nowWall = wallClock()
            val nowMono = monoClock()
            tombstones[key] = Tombstone(nowWall + TTL_MILLIS, nowMono + TTL_MILLIS)
        }
        while (tombstones.size > MAX_TOMBSTONES) {
            val oldest = tombstones.entries.minByOrNull { it.value.monotonicExpiryMillis }?.key ?: break
            tombstones.remove(oldest)
        }
    }

    private fun decodeUtf8(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (_: Exception) {
        null
    }

    private fun readBoundedBody(response: Response, maxBytes: Int): ByteArray? {
        val body = response.body ?: return null
        if (body.contentLength() > maxBytes.toLong()) return null
        val buffer = Buffer()
        val source = body.source()
        while (true) {
            val remaining = maxBytes.toLong() + 1L - buffer.size
            if (remaining <= 0L) return null
            val read = source.read(buffer, remaining)
            if (read == -1L) break
            if (buffer.size > maxBytes.toLong()) return null
        }
        return buffer.readByteArray()
    }

    private fun retryAfterSeconds(response: Response): Long = retryAfterSeconds(response.header("Retry-After"))

    private fun retryAfterSeconds(value: String?): Long {
        if (value.isNullOrBlank()) return 300L
        val text = value.trim()
        if (text.matches(Regex("^[0-9]+$"))) {
            val normalized = text.trimStart('0')
            return (normalized.ifEmpty { "0" }.toLongOrNull() ?: Long.MAX_VALUE).coerceAtLeast(0L)
        }
        val target = runCatching { ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }.getOrNull()
            ?: return 300L
        val now = wallClock()
        if (target <= now) return 0L
        val remainingMillis = try {
            Math.subtractExact(target, now)
        } catch (_: ArithmeticException) {
            Long.MAX_VALUE
        }
        return remainingMillis / 1000L + if (remainingMillis % 1000L == 0L) 0L else 1L
    }

    private fun isJsonContentType(value: String?): Boolean =
        value?.substringBefore(';')?.trim()?.equals("application/json", ignoreCase = true) == true

    private fun finitePositiveNumber(value: Any?): Double? {
        val number = value as? StrictJsonParser.JsonNumber ?: return null
        val parsed = number.raw.toDoubleOrNull() ?: return null
        return parsed.takeIf { it.isFinite() && it > 0.0 }
    }

    private fun canonicalId(value: Any?): String? = when (value) {
        is String -> value.takeIf { CANONICAL_ID.matches(it) }
        is StrictJsonParser.JsonNumber -> value.raw.takeIf { CANONICAL_ID.matches(it) }
        else -> null
    }

    companion object {
        const val DEFAULT_SOCKET_URL = "wss://lnt.xmu.edu.cn/socket.io/?EIO=4&transport=websocket"
        const val DEFAULT_PROFILE_URL = "https://lnt.xmu.edu.cn/api/profile"
        private const val NAMESPACE = "/schoolTimeTable"
        private const val ORIGIN = "https://lnt.xmu.edu.cn"
        private const val USER_AGENT = "Mozilla/5.0 (Linux; Android 13) Mobile Safari/537.36"
        private const val MAX_PACKET_BYTES = 262144
        private const val TTL_MILLIS = 1_800_000L
        private const val MAX_CANDIDATES = 10
        private const val MAX_TOMBSTONES = 100
        private const val STABLE_CONNECTION_MILLIS = 300_000L
        private const val WATCHDOG_INTERVAL_SECONDS = 5L
        private val BACKOFF_SECONDS = longArrayOf(30L, 60L, 120L, 240L, 300L)
        private val CANONICAL_ID = Regex("^[1-9][0-9]{0,19}$")
        private val NUMBER_CODE = Regex("^[0-9]{4}$")
        private val ALLOWED_OUTBOUND = setOf("3", "40/schoolTimeTable,", "41/schoolTimeTable,")
        private const val ENGINE_PONG = "3"
        private const val NAMESPACE_JOIN = "40/schoolTimeTable,"
        private const val NAMESPACE_LEAVE = "41/schoolTimeTable,"
    }
}

/** One process-wide connection per authenticated cookie snapshot. */
internal object ProcessRollcallNumberPush {
    private data class Entry(
        val fingerprint: String,
        val push: RollcallNumberPush,
        val listeners: MutableSet<() -> Unit>,
        val codeListeners: MutableSet<(String, String, String) -> Unit>,
        var references: Int,
    )

    private val lock = Any()
    private var entry: Entry? = null

    class Handle internal constructor(
        val push: RollcallNumberPush,
        private val releaseAction: () -> Unit,
    ) : Closeable {
        private val closed = AtomicBoolean(false)
        override fun close() {
            if (closed.compareAndSet(false, true)) releaseAction()
        }
    }

    fun acquire(
        cookieHeader: String,
        onWake: () -> Unit,
        onCodeObserved: (courseId: String, rollcallId: String, numberCode: String) -> Unit = { _, _, _ -> },
    ): Handle = synchronized(lock) {
        val fingerprint = cookieFingerprint(cookieHeader)
        var current = entry
        if (current == null || current.fingerprint != fingerprint) {
            current?.push?.close()
            val listeners = CopyOnWriteArraySet<() -> Unit>()
            val codeListeners = CopyOnWriteArraySet<(String, String, String) -> Unit>()
            current = Entry(
                fingerprint = fingerprint,
                push = RollcallNumberPush(
                    cookieProvider = { cookieHeader },
                    onWake = { listeners.toList().forEach { callback -> runCatching(callback) } },
                    onCodeObserved = { courseId, rollcallId, numberCode ->
                        codeListeners.toList().forEach { callback ->
                            runCatching { callback(courseId, rollcallId, numberCode) }
                        }
                    },
                ),
                listeners = listeners,
                codeListeners = codeListeners,
                references = 0,
            )
            entry = current
        }
        current.listeners.add(onWake)
        current.codeListeners.add(onCodeObserved)
        current.references += 1
        val captured = current
        Handle(captured.push) {
            synchronized(lock) {
                val latest = entry
                if (latest === captured) {
                    latest.listeners.remove(onWake)
                    latest.codeListeners.remove(onCodeObserved)
                    latest.references = (latest.references - 1).coerceAtLeast(0)
                    if (latest.references == 0) {
                        entry = null
                        latest.push.close()
                    }
                }
            }
        }
    }

    fun currentFor(cookieHeader: String): RollcallNumberPush? = synchronized(lock) {
        entry?.takeIf { it.fingerprint == cookieFingerprint(cookieHeader) }?.push
    }

    fun clear() {
        val old = synchronized(lock) {
            entry.also { entry = null }
        }
        old?.push?.close()
    }
}

/** Strict JSON reader: rejects duplicate object keys, NaN/Infinity, malformed numbers and trailing data. */
private class StrictJsonParser(private val source: String) {
    data class JsonNumber(val raw: String)
    private var index = 0

    fun parse(): Any? {
        skipWhitespace()
        val value = readValue()
        skipWhitespace()
        require(index == source.length) { "trailing_json" }
        return value
    }

    private fun readValue(): Any? {
        skipWhitespace()
        require(index < source.length) { "unexpected_eof" }
        return when (source[index]) {
            '{' -> readObject()
            '[' -> readArray()
            '"' -> readString()
            't' -> { readLiteral("true"); true }
            'f' -> { readLiteral("false"); false }
            'n' -> { readLiteral("null"); null }
            '-', in '0'..'9' -> readNumber()
            else -> throw IllegalArgumentException("invalid_json")
        }
    }

    private fun readObject(): Map<String, Any?> {
        expect('{')
        skipWhitespace()
        val result = linkedMapOf<String, Any?>()
        if (consume('}')) return result
        while (true) {
            skipWhitespace()
            require(index < source.length && source[index] == '"') { "object_key_expected" }
            val key = readString()
            require(!result.containsKey(key)) { "duplicate_key" }
            skipWhitespace()
            expect(':')
            result[key] = readValue()
            skipWhitespace()
            if (consume('}')) return result
            expect(',')
        }
    }

    private fun readArray(): List<Any?> {
        expect('[')
        skipWhitespace()
        val result = mutableListOf<Any?>()
        if (consume(']')) return result
        while (true) {
            result += readValue()
            skipWhitespace()
            if (consume(']')) return result
            expect(',')
        }
    }

    private fun readString(): String {
        expect('"')
        val result = StringBuilder()
        while (index < source.length) {
            val ch = source[index++]
            when {
                ch == '"' -> return result.toString()
                ch == '\\' -> {
                    require(index < source.length) { "bad_escape" }
                    when (val escaped = source[index++]) {
                        '"', '\\', '/' -> result.append(escaped)
                        'b' -> result.append('\b')
                        'f' -> result.append('\u000c')
                        'n' -> result.append('\n')
                        'r' -> result.append('\r')
                        't' -> result.append('\t')
                        'u' -> {
                            require(index + 4 <= source.length) { "bad_unicode_escape" }
                            val hex = source.substring(index, index + 4)
                            val code = hex.toIntOrNull(16) ?: throw IllegalArgumentException("bad_unicode_escape")
                            result.append(code.toChar())
                            index += 4
                        }
                        else -> throw IllegalArgumentException("bad_escape")
                    }
                }
                ch.code < 0x20 -> throw IllegalArgumentException("control_in_string")
                else -> result.append(ch)
            }
        }
        throw IllegalArgumentException("unterminated_string")
    }

    private fun readNumber(): JsonNumber {
        val start = index
        if (consume('-')) require(index < source.length) { "bad_number" }
        if (consume('0')) {
            require(index >= source.length || source[index] !in '0'..'9') { "leading_zero" }
        } else {
            require(index < source.length && source[index] in '1'..'9') { "bad_number" }
            while (index < source.length && source[index] in '0'..'9') index += 1
        }
        if (consume('.')) {
            require(index < source.length && source[index] in '0'..'9') { "bad_number" }
            while (index < source.length && source[index] in '0'..'9') index += 1
        }
        if (index < source.length && source[index] in setOf('e', 'E')) {
            index += 1
            if (index < source.length && source[index] in setOf('+', '-')) index += 1
            require(index < source.length && source[index] in '0'..'9') { "bad_number" }
            while (index < source.length && source[index] in '0'..'9') index += 1
        }
        val raw = source.substring(start, index)
        val finite = raw.toDoubleOrNull()
        require(finite != null && finite.isFinite()) { "non_finite_number" }
        return JsonNumber(raw)
    }

    private fun readLiteral(text: String) {
        require(source.startsWith(text, index)) { "invalid_literal" }
        index += text.length
    }

    private fun skipWhitespace() {
        while (index < source.length && source[index] in setOf(' ', '\t', '\r', '\n')) index += 1
    }

    private fun expect(ch: Char) {
        require(index < source.length && source[index] == ch) { "expected_token" }
        index += 1
    }

    private fun consume(ch: Char): Boolean {
        if (index < source.length && source[index] == ch) {
            index += 1
            return true
        }
        return false
    }
}
