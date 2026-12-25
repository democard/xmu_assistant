package com.xmu.assistant

import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject

/**
 * 被动 Socket.IO 数字签到推送（移植自 alkali210/XMU-Rollcall-Bot number_push.py）。
 *
 * 只连接 wss://lnt.xmu.edu.cn/socket.io/?EIO=4&transport=websocket 并加入 /schoolTimeTable 命名空间，
 * 出站仅允许 Engine.IO pong ("3") 与命名空间加入/离开控制帧；从不通过推送通道提交签到。
 * 日志与状态快照不包含原始签到码、Cookie 或会话 ID。
 */
internal const val PUSH_NAMESPACE = "/schoolTimeTable"
internal const val PUSH_TTL_MILLIS = 1_800_000L
internal const val PUSH_MAX_CANDIDATES = 10
internal const val PUSH_MAX_TOMBSTONES = 100
internal const val PUSH_MAX_PACKET_BYTES = 262_144
private const val PUSH_MAX_DEADLINE_MS = 253_402_214_400_000L

private val pushIdRegex = Regex("[1-9][0-9]{0,19}")
private val pushSocketUrl = "wss://lnt.xmu.edu.cn/socket.io/?EIO=4&transport=websocket"
private val pushHttpBase = "https://lnt.xmu.edu.cn"
private val pushUserAgent =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/142.0.0.0 Safari/537.36"

internal fun pushIdentifier(value: Any?): String? {
    if (value == null || value is Boolean) return null
    val text = when (value) {
        is String -> value
        is Int, is Long -> value.toString()
        else -> return null
    }
    return text.takeIf { pushIdRegex.matches(it) }
}

/** 严格 4 位 ASCII 数字字符串（保留前导 0，拒绝 Unicode 数字/整数类型/非 4 位）。 */
internal fun isValidNumberCode(value: Any?): Boolean =
    value is String && value.length == 4 && value.all { it in '0'..'9' }

/** 出站控制帧白名单：任何其它帧都拒绝发送。 */
internal fun sendPushProtocol(send: (String) -> Unit, packet: String) {
    val allowed = packet in setOf("3", "40$PUSH_NAMESPACE,", "41$PUSH_NAMESPACE,")
    if (!allowed) throw IllegalArgumentException("OutboundPacketNotAllowed")
    send(packet)
}

internal class NumberPushAuthRequiredException : IllegalStateException("Number push session expired")
internal class NumberPushClosedException : IllegalStateException("Number push connection closed")
internal class NumberPushResponseDeniedException(
    val statusCode: Int,
    val responseHeaders: Map<String, List<String>> = emptyMap(),
) : IllegalStateException("ResponseDenied")

internal data class NumberPushStatus(
    val enabled: Boolean = true,
    val authenticated: Boolean = false,
    val connected: Boolean = false,
    val namespaceConnected: Boolean = false,
    val authRefreshRequired: Boolean = false,
    val stage: String = "idle",
    val attempts: Int = 0,
    val connections: Int = 0,
    val candidatesReceived: Int = 0,
    val pongsSent: Int = 0,
    val candidateCount: Int = 0,
    val retrySeconds: Long = 0,
    val lastErrorType: String? = null,
    val profileHttpStatus: Int? = null,
)

/** 线程安全的推送数字码缓存与墓碑（TTL 30 分钟，防服务端重推已处理/已结束签到）。 */
internal class NumberPushCache(
    private val clockMillis: () -> Long = System::currentTimeMillis,
    private val elapsedMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private data class Candidate(
        val courseId: String,
        val rollcallId: String,
        val numberCode: String,
        val observedMillis: Long,
        val expiresMillis: Long,
        val monotonicExpiry: Long,
        val lastSeq: Long,
    )
    private data class Tombstone(val expiresMillis: Long, val monotonicExpiry: Long)

    private val lock = Any()
    private val candidates = linkedMapOf<Pair<String, String>, Candidate>()
    private val discarded = linkedMapOf<Pair<String, String>, Tombstone>()
    private val discardedRollcalls = linkedMapOf<String, Tombstone>()
    private var studentId: String? = null
    private var courses: Set<String>? = null
    private var writeSeq = 0L

    var candidatesReceived: Long = 0L
        private set

    fun setCourses(courseIds: Collection<String>?) = synchronized(lock) {
        courses = courseIds?.map { pushIdentifier(it) ?: throw IllegalArgumentException("InvalidCourseScope") }?.toSet()
        pruneLocked()
    }

    /** 绑定当前会话的学号 ID：一旦切换到不同学号立即清空缓存与墓碑，防跨账号误签。 */
    fun adoptStudent(sid: String?) = synchronized(lock) {
        val normalized = sid?.let { pushIdentifier(it) }
        if (studentId != null && studentId != normalized) {
            candidates.clear()
            discarded.clear()
            discardedRollcalls.clear()
        }
        studentId = normalized
    }

    private fun courseAllowedLocked(cid: String): Boolean = courses?.contains(cid) ?: true

    private fun pruneLocked() {
        val now = clockMillis()
        val mono = elapsedMillis()
        candidates.entries.removeAll { (_, row) ->
            !courseAllowedLocked(row.courseId) || now < row.observedMillis ||
                now >= row.expiresMillis || mono >= row.monotonicExpiry
        }
        discarded.entries.removeAll { (_, row) -> mono >= row.monotonicExpiry }
        discardedRollcalls.entries.removeAll { (_, row) -> mono >= row.monotonicExpiry }
    }

    fun candidateCount(): Int = synchronized(lock) {
        pruneLocked()
        candidates.size
    }

    /** courseId 非空时精确匹配 (courseId, rollcallId)；为空时仅当唯一匹配才返回，避免串课取码。 */
    fun getCode(rollcallId: Any?, courseId: Any? = null): String? = synchronized(lock) {
        val rid = pushIdentifier(rollcallId) ?: return@synchronized null
        val cid = if (courseId != null) pushIdentifier(courseId) ?: return@synchronized null else null
        pruneLocked()
        if (cid != null) {
            if (!courseAllowedLocked(cid)) return@synchronized null
            val key = cid to rid
            if (key in discarded || rid in discardedRollcalls) return@synchronized null
            return@synchronized candidates[key]?.numberCode
        }
        val matches = candidates.entries.filter { (key, _) -> key.second == rid }
            .map { (key, row) -> key to row.numberCode }
            .filter { (key, _) -> key !in discarded }
        return@synchronized if (matches.size == 1) matches.single().second else null
    }

    fun isDiscarded(rollcallId: Any?, courseId: Any? = null): Boolean = synchronized(lock) {
        val rid = pushIdentifier(rollcallId) ?: return@synchronized false
        val cid = if (courseId != null) pushIdentifier(courseId) ?: return@synchronized false else null
        pruneLocked()
        if (rid in discardedRollcalls) return@synchronized true
        if (cid != null) return@synchronized courseAllowedLocked(cid) && (cid to rid) in discarded
        return@synchronized discarded.keys.any { it.second == rid }
    }

    fun discard(rollcallId: Any?, courseId: Any? = null) = synchronized(lock) {
        val rid = pushIdentifier(rollcallId) ?: return@synchronized
        val cid = if (courseId != null) pushIdentifier(courseId) else null
        if (courseId != null && cid == null) return@synchronized
        val now = clockMillis()
        val mono = elapsedMillis()
        if (cid != null) {
            if (!courseAllowedLocked(cid)) return@synchronized
            val key = cid to rid
            candidates.remove(key)
            val existing = discarded[key]
            if (existing == null || existing.monotonicExpiry <= mono) {
                discarded[key] = Tombstone(now + PUSH_TTL_MILLIS, mono + PUSH_TTL_MILLIS)
            }
        } else {
            candidates.keys.filter { it.second == rid }.forEach { key ->
                candidates.remove(key)
                val existing = discarded[key]
                if (existing == null || existing.monotonicExpiry <= mono) {
                    discarded[key] = Tombstone(now + PUSH_TTL_MILLIS, mono + PUSH_TTL_MILLIS)
                }
            }
            val existing = discardedRollcalls[rid]
            if (existing == null || existing.monotonicExpiry <= mono) {
                discardedRollcalls[rid] = Tombstone(now + PUSH_TTL_MILLIS, mono + PUSH_TTL_MILLIS)
            }
            evictTombstonesLocked(discardedRollcalls)
        }
        evictCourseTombstonesLocked(discarded)
        pruneLocked()
    }

    private fun evictTombstonesLocked(map: MutableMap<String, Tombstone>) {
        if (map.size <= PUSH_MAX_TOMBSTONES) return
        val kept = map.entries.sortedByDescending { it.value.monotonicExpiry }.take(PUSH_MAX_TOMBSTONES)
        map.clear()
        kept.sortedBy { it.value.monotonicExpiry }.forEach { (k, v) -> map[k] = v }
    }

    private fun evictCourseTombstonesLocked(map: MutableMap<Pair<String, String>, Tombstone>) {
        if (map.size <= PUSH_MAX_TOMBSTONES) return
        val kept = map.entries.sortedByDescending { it.value.monotonicExpiry }.take(PUSH_MAX_TOMBSTONES)
        map.clear()
        kept.sortedBy { it.value.monotonicExpiry }.forEach { (k, v) -> map[k] = v }
    }

    /**
     * 处理 number_rollcall_start / instructor_stop_rollcall 事件。
     * 返回 true 表示应唤醒监控立即查询。调用方负责 epoch/已认证/未关闭检查。
     */
    fun applyEvent(name: String, body: JSONObject?): Boolean = synchronized(lock) {
        if (name != "number_rollcall_start" && name != "instructor_stop_rollcall") return@synchronized false
        if (body == null) return@synchronized false
        val cid = pushIdentifier(body.opt("course_id")) ?: return@synchronized false
        val rid = pushIdentifier(body.opt("rollcall_id")) ?: return@synchronized false
        if (!courseAllowedLocked(cid)) return@synchronized false
        val key = cid to rid
        pruneLocked()
        if (name == "instructor_stop_rollcall") {
            // 老师停止点名：立即丢弃缓存并写墓碑阻止迟到重放，同时唤醒监控确认列表状态
            candidates.remove(key)
            val now = clockMillis()
            val mono = elapsedMillis()
            val existing = discarded[key]
            if (existing == null || existing.monotonicExpiry <= mono) {
                discarded[key] = Tombstone(now + PUSH_TTL_MILLIS, mono + PUSH_TTL_MILLIS)
            }
            evictCourseTombstonesLocked(discarded)
            return@synchronized true
        }
        val code = body.opt("number_code")
        if (key in discarded || rid in discardedRollcalls || !isValidNumberCode(code)) {
            return@synchronized false
        }
        val numberCode = code as String
        val previous = candidates[key]
        val observed = previous?.observedMillis ?: clockMillis()
        candidates[key] = Candidate(
            courseId = cid,
            rollcallId = rid,
            numberCode = numberCode,
            observedMillis = observed,
            expiresMillis = previous?.expiresMillis ?: (observed + PUSH_TTL_MILLIS),
            monotonicExpiry = previous?.monotonicExpiry ?: (elapsedMillis() + PUSH_TTL_MILLIS),
            lastSeq = ++writeSeq,
        )
        // 同一毫秒内可能连续收到多条推送，按单调写入序号淘汰最旧项，避免误删刚到的最新码
        val trimmed = candidates.entries.sortedByDescending { it.value.lastSeq }
            .take(PUSH_MAX_CANDIDATES)
        candidates.clear()
        trimmed.asReversed().forEach { (k, v) -> candidates[k] = v }
        candidatesReceived += 1
        return@synchronized true
    }
}

/** Engine.IO v4 / Socket.IO v4 文本帧解析（纯逻辑，不接触 Android/网络类型）。 */
internal class NumberPushProtocol {
    var engineOpened: Boolean = false
        private set
    var namespaceConnected: Boolean = false
        private set
    var idleSeconds: Double = 70.0
        private set
    var pongsSent: Int = 0
        private set

    fun resetConnectionState() {
        engineOpened = false
        namespaceConnected = false
        idleSeconds = 70.0
    }

    /** onEvent(name, body) 在收到白名单内的事件时调用。 */
    fun handlePacket(packet: String, send: (String) -> Unit, onEvent: (String, JSONObject?) -> Unit) {
        require(packet.toByteArray(Charsets.UTF_8).size <= PUSH_MAX_PACKET_BYTES) { "InvalidPacket" }
        when {
            packet.startsWith("0") -> {
                val text = packet.substring(1)
                if (text.isBlank()) throw IllegalArgumentException("InvalidHandshake")
                val data = runCatching { JSONObject(text) }.getOrElse {
                    throw IllegalArgumentException("InvalidHandshake")
                }
                val rawInterval: Any? = if (data.has("pingInterval")) data.opt("pingInterval") else 25_000
                val rawTimeout: Any? = if (data.has("pingTimeout")) data.opt("pingTimeout") else 20_000
                val interval = finitePositiveOrNull(rawInterval)
                    ?: throw IllegalArgumentException("InvalidHeartbeat")
                val timeout = finitePositiveOrNull(rawTimeout)
                    ?: throw IllegalArgumentException("InvalidHeartbeat")
                if (!engineOpened) {
                    idleSeconds = ((interval + timeout) / 1000.0 + 10.0).coerceIn(30.0, 120.0)
                    sendPushProtocol(send, "40$PUSH_NAMESPACE,")
                    engineOpened = true
                }
            }
            packet == "2" -> {
                sendPushProtocol(send, "3")
                pongsSent += 1
            }
            packet == "40$PUSH_NAMESPACE" || packet.startsWith("40$PUSH_NAMESPACE,") -> {
                namespaceConnected = true
            }
            packet == "44$PUSH_NAMESPACE" || packet.startsWith("44$PUSH_NAMESPACE,") -> {
                throw NumberPushAuthRequiredException()
            }
            packet == "1" || packet == "41$PUSH_NAMESPACE" || packet.startsWith("41$PUSH_NAMESPACE,") -> {
                throw NumberPushClosedException()
            }
            packet.startsWith("42$PUSH_NAMESPACE,") -> {
                val event = runCatching {
                    JSONArray(packet.substring("42$PUSH_NAMESPACE,".length))
                }.getOrElse { throw IllegalArgumentException("InvalidEvent") }
                if (event.length() == 0 || event.isNull(0)) throw IllegalArgumentException("InvalidEvent")
                val nameObj = event.opt(0)
                if (nameObj !is String) throw IllegalArgumentException("InvalidEvent")
                if (nameObj !in setOf("number_rollcall_start", "instructor_stop_rollcall")) return
                if (event.length() != 2) throw IllegalArgumentException("InvalidEvent")
                val body = event.optJSONObject(1) ?: throw IllegalArgumentException("InvalidEvent")
                onEvent(nameObj, body)
            }
        }
    }

    private fun finitePositiveOrNull(value: Any?): Double? {
        if (value is Boolean || value !is Number) return null
        val number = value.toDouble()
        return if (number.isFinite() && number > 0.0) number else null
    }
}

internal fun computePushRetryAfterMillis(retryAfterHeader: String?, nowMillis: Long): Long {
    val minimum = nowMillis + 300_000L
    if (retryAfterHeader.isNullOrBlank()) return minimum
    val text = retryAfterHeader.trim()
    return runCatching {
        val parsed = if (text.all { it.isDigit() }) {
            val maxSeconds = PUSH_MAX_DEADLINE_MS / 1000L
            val seconds = if (text.length > 12) maxSeconds else text.toLong()
            (((nowMillis / 1000L) + seconds).coerceAtMost(maxSeconds)) * 1000L
        } else {
            ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
        }
        maxOf(minimum, parsed)
    }.getOrDefault(minimum)
}

internal interface NumberPushGateway {
    fun start()
    fun close()
    fun refreshSession(expectedStudentId: String? = null)
    fun getCode(rollcallId: Any?, courseId: Any? = null): String?
    fun isDiscarded(rollcallId: Any?, courseId: Any? = null): Boolean
    fun discard(rollcallId: Any?, courseId: Any? = null)
    fun status(): NumberPushStatus
}

/** OkHttp WebSocket 后台长连接实现。所有回调状态读写都收敛到 run 循环线程与 cache 锁。 */
internal class NumberPushListener(
    private val cookieProvider: () -> String,
    expectedStudentId: String? = null,
    private val onWake: () -> Unit = {},
    courses: Collection<String>? = null,
    private val profileTransport: QueryHttpTransport = OkHttpQueryTransport(),
    private val webSocketClient: OkHttpClient = defaultPushWebSocketClient(),
    private val clockMillis: () -> Long = System::currentTimeMillis,
    private val monotonicMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) : NumberPushGateway {
    private sealed interface WsEvent {
        data object Opened : WsEvent
        data class Text(val text: String) : WsEvent
        data object Closed : WsEvent
        data class Failed(
            val error: Throwable,
            val httpCode: Int?,
            val headers: Map<String, List<String>>,
        ) : WsEvent
    }

    private val cache = NumberPushCache(clockMillis, monotonicMillis)
    private val stateLock = Any()
    private val monitor = Object()
    private val closed = AtomicBoolean(false)
    private val closedFlag: Boolean get() = closed.get()

    @Volatile private var thread: Thread? = null
    @Volatile private var activeSocket: WebSocket? = null
    @Volatile private var epoch = 0
    @Volatile private var authenticated = false
    private var expectedStudentIdValue: String? = pushIdentifier(expectedStudentId)
    private var totalPongsSent = 0
    private var authRefreshRequired = false
    private var connected = false
    private var namespaceConnected = false
    private var stage = "idle"
    private var attempts = 0
    private var connections = 0
    private var lastErrorType: String? = null
    private var profileHttpStatus: Int? = null
    private var backoffSeconds = 30L
    private var retryUntilMillis = 0L
    private var retryMode: String? = null

    init {
        cache.setCourses(courses)
    }

    override fun start() {
        synchronized(stateLock) {
            val existing = thread
            if (existing != null && existing.isAlive) return
            check(!closedFlag) { "ListenerAlreadyClosed" }
            val t = Thread({ runLoop() }, "xmu-number-push").apply { isDaemon = true }
            thread = t
            t.start()
        }
    }

    override fun getCode(rollcallId: Any?, courseId: Any?): String? {
        if (!authenticated || closedFlag) return null
        return cache.getCode(rollcallId, courseId)
    }

    override fun isDiscarded(rollcallId: Any?, courseId: Any?): Boolean =
        cache.isDiscarded(rollcallId, courseId)

    override fun discard(rollcallId: Any?, courseId: Any?) = cache.discard(rollcallId, courseId)

    override fun status(): NumberPushStatus = synchronized(stateLock) {
        val t = thread
        val running = t != null && t.isAlive
        NumberPushStatus(
            authenticated = authenticated,
            connected = connected,
            namespaceConnected = namespaceConnected,
            authRefreshRequired = authRefreshRequired,
            stage = stage,
            attempts = attempts,
            connections = connections,
            candidatesReceived = cache.candidatesReceived.toInt(),
            pongsSent = totalPongsSent,
            candidateCount = cache.candidateCount(),
            retrySeconds = ((retryUntilMillis - clockMillis() + 999L) / 1000L).coerceAtLeast(0L),
            lastErrorType = lastErrorType,
            profileHttpStatus = profileHttpStatus,
        ).let { if (running || it.stage == "idle") it else it.copy(stage = "stopped") }
    }

    override fun refreshSession(expectedStudentId: String?) {
        val socketToClose: WebSocket?
        synchronized(stateLock) {
            if (closedFlag) return
            epoch += 1
            if (expectedStudentId != null) expectedStudentIdValue = pushIdentifier(expectedStudentId)
            authenticated = false
            authRefreshRequired = false
            namespaceConnected = false
            stage = "refreshing_session"
            if (retryMode !in setOf("rate_limited", "forbidden")) {
                retryUntilMillis = 0L
                backoffSeconds = 30L
            }
            socketToClose = activeSocket
            activeSocket = null
            synchronized(monitor) { monitor.notifyAll() }
        }
        runCatching { socketToClose?.cancel() }
    }

    override fun close() {
        val socketToClose: WebSocket?
        synchronized(stateLock) {
            if (closedFlag) {
                // 即使重复调用也确保连接与线程被唤醒清理
                synchronized(monitor) { monitor.notifyAll() }
                return
            }
            closed.set(true)
            epoch += 1
            authenticated = false
            stage = "stopping"
            socketToClose = activeSocket
            activeSocket = null
            synchronized(monitor) { monitor.notifyAll() }
        }
        runCatching { socketToClose?.cancel() }
        val t = thread
        if (t != null && t !== Thread.currentThread()) {
            runCatching { t.join(3_000L) }
        }
        synchronized(stateLock) {
            if (t == null || !t.isAlive) stage = "stopped"
        }
    }

    private fun isCancelled(epochSnapshot: Int): Boolean =
        closedFlag || epoch != epochSnapshot

    private fun runLoop() {
        try {
            while (true) {
                val readyEpoch: Int? = synchronized(stateLock) {
                    if (closedFlag) return
                    val ready = !authRefreshRequired && clockMillis() >= retryUntilMillis
                    if (ready) epoch else null
                }
                if (readyEpoch != null) {
                    attempt(readyEpoch)
                }
                synchronized(monitor) {
                    if (!closedFlag) monitor.wait(500L)
                }
            }
        } finally {
            synchronized(stateLock) {
                authenticated = false
                connected = false
                namespaceConnected = false
                stage = "stopped"
            }
        }
    }

    private fun profileRequest(cookies: String) = QueryHttpRequest(
        url = "$pushHttpBase/api/profile",
        method = "GET",
        headers = mapOf(
            "User-Agent" to pushUserAgent,
            "Accept" to "application/json",
            "Cookie" to cookies,
        ),
        oneShot = false,
        operation = NetworkOperation.ROLLCALL_STATUS,
    )

    private fun attempt(attemptEpoch: Int) {
        var socket: WebSocket? = null
        val protocol = NumberPushProtocol()
        var connectedAtMono: Long? = null
        var lastPacketMono = monotonicMillis()
        try {
            synchronized(stateLock) {
                if (isCancelled(attemptEpoch)) return
                attempts += 1
                stage = "validating_profile"
                profileHttpStatus = null
            }
            val cookies = cookieProvider()
            if (cookies.isBlank() || "\r" in cookies || "\n" in cookies) throw NumberPushAuthRequiredException()

            val profileResponse = profileTransport.execute(profileRequest(cookies))
            synchronized(stateLock) { profileHttpStatus = profileResponse.code }
            if (profileResponse.code != 200) {
                throw pushDenyException(profileResponse.code, profileResponse.headers)
            }
            val profile = runCatching { JSONObject(profileResponse.body) }.getOrElse {
                throw NumberPushAuthRequiredException()
            }
            val sid = pushIdentifier(profile.opt("id")) ?: throw NumberPushAuthRequiredException()
            synchronized(stateLock) {
                if (isCancelled(attemptEpoch)) return
                val expected = expectedStudentIdValue
                if (expected != null && sid != expected) throw NumberPushAuthRequiredException()
                cache.adoptStudent(sid)
                authenticated = true
                authRefreshRequired = false
                lastErrorType = null
                stage = "connecting_socket"
            }

            val request = Request.Builder()
                .url(pushSocketUrl)
                .header("User-Agent", pushUserAgent)
                .header("Origin", pushHttpBase)
                .header("Cookie", cookies)
                .build()

            val queue = LinkedBlockingQueue<WsEvent>()
            val ws = webSocketClient.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    queue.offer(WsEvent.Opened)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    queue.offer(WsEvent.Text(text))
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                    queue.offer(WsEvent.Closed)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    queue.offer(WsEvent.Closed)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    queue.offer(WsEvent.Failed(t, response?.code, response?.headers?.toMultimap().orEmpty()))
                }
            })
            socket = ws
            synchronized(stateLock) {
                if (isCancelled(attemptEpoch)) {
                    runCatching { ws.cancel() }
                    return
                }
                activeSocket = ws
            }

            while (true) {
                if (synchronized(stateLock) { isCancelled(attemptEpoch) }) return
                val timeoutMs = ((protocol.idleSeconds * 1000.0) -
                    (monotonicMillis() - lastPacketMono)).toLong().coerceAtLeast(200L)
                val event = queue.poll(timeoutMs, TimeUnit.MILLISECONDS)
                if (event == null) {
                    if (monotonicMillis() - lastPacketMono > protocol.idleSeconds * 1000L) {
                        throw java.net.SocketTimeoutException("HeartbeatTimeout")
                    }
                    continue
                }
                when (event) {
                    is WsEvent.Opened -> {
                        lastPacketMono = monotonicMillis()
                        connectedAtMono = lastPacketMono
                        protocol.resetConnectionState()
                        synchronized(stateLock) {
                            connected = true
                            connections += 1
                            stage = "joining_namespace"
                        }
                    }
                    is WsEvent.Text -> {
                        if (event.text.isEmpty()) throw NumberPushClosedException()
                        lastPacketMono = monotonicMillis()
                        val pongsBefore = protocol.pongsSent
                        protocol.handlePacket(
                            packet = event.text,
                            send = { outbound ->
                                // 网络/协议发送异常直接中止本次连接进入退避
                                if (!ws.send(outbound)) throw NumberPushClosedException()
                            },
                        ) { name, body ->
                            val wake = synchronized(stateLock) {
                                if (!isCancelled(attemptEpoch) && authenticated) {
                                    cache.applyEvent(name, body)
                                } else false
                            }
                            if (wake) runCatching { onWake() }
                        }
                        val deltaPongs = protocol.pongsSent - pongsBefore
                        synchronized(stateLock) {
                            totalPongsSent += deltaPongs
                            if (protocol.namespaceConnected) {
                                namespaceConnected = true
                                stage = "observing"
                                lastErrorType = null
                            }
                        }
                    }
                    WsEvent.Closed -> throw NumberPushClosedException()
                    is WsEvent.Failed -> {
                        if (event.httpCode != null) throw pushDenyException(event.httpCode, event.headers)
                        throw event.error
                    }
                }
            }
        } catch (error: Exception) {
            handleFailure(error, attemptEpoch, connectedAtMono)
        } finally {
            val leave = protocol.namespaceConnected
            if (leave) {
                runCatching { sendPushProtocol({ outbound -> socket?.send(outbound) }, "41$PUSH_NAMESPACE,") }
            }
            runCatching { socket?.cancel() }
            synchronized(stateLock) {
                activeSocket = null
                connected = false
                namespaceConnected = false
            }
        }
    }

    private fun handleFailure(
        error: Throwable,
        attemptEpoch: Int,
        connectedAtMono: Long?,
    ) {
        synchronized(stateLock) {
            if (isCancelled(attemptEpoch)) return
            val stable = connectedAtMono != null &&
                monotonicMillis() - connectedAtMono >= 300_000L
            if (stable) backoffSeconds = 30L
            lastErrorType = error.javaClass.simpleName
            val denied = error as? NumberPushResponseDeniedException
            val statusCode = denied?.statusCode
            when {
                error is NumberPushAuthRequiredException || statusCode == 401 ||
                    (statusCode != null && statusCode in 300..399) -> {
                    authenticated = false
                    authRefreshRequired = true
                    stage = "waiting_session_refresh"
                }
                statusCode == 403 -> {
                    authenticated = false
                    retryUntilMillis = maxOf(retryUntilMillis, clockMillis() + 300_000L)
                    retryMode = "forbidden"
                    stage = "forbidden"
                }
                statusCode == 429 -> {
                    val headers = denied.responseHeaders
                    val retryAfter = headers.entries.firstOrNull { it.key.equals("Retry-After", ignoreCase = true) }
                        ?.value?.firstOrNull()
                    retryUntilMillis = maxOf(
                        retryUntilMillis,
                        computePushRetryAfterMillis(retryAfter, clockMillis()),
                    )
                    retryMode = "rate_limited"
                    stage = "rate_limited"
                }
                else -> {
                    val delay = backoffSeconds
                    retryUntilMillis = maxOf(retryUntilMillis, clockMillis() + delay * 1000L)
                    backoffSeconds = (backoffSeconds * 2).coerceAtMost(300L)
                    retryMode = "network_backoff"
                    stage = "network_backoff"
                }
            }
            namespaceConnected = false
            connected = false
        }
    }

    private fun pushDenyException(code: Int, headers: Map<String, List<String>>): Throwable =
        if (code == 401 || code in 300..399) NumberPushAuthRequiredException()
        else NumberPushResponseDeniedException(code, headers)

    companion object {
        fun defaultPushWebSocketClient(): OkHttpClient = XmuHttpClients.query.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }
}
