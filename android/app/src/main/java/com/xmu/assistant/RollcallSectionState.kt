package com.xmu.assistant

import android.app.Activity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors

/**
 * 签到情况模块的独立分块：状态 + 动作（从 XmuAssistantApp 拆分，不引入 ViewModel）。
 *
 * 设计约定（与拆分前行为逐字对齐）：
 * - 状态字段全部 Compose 可观察（mutableStateOf），仅 UI 线程写入；
 *   后台线程只读发起时的快照值（避免跨线程读写 MutableState）。
 * - 会话保护：网络回调先经 sessionEpoch.accepts(...) 校验世代再写状态；
 *   会话过期时经 setPendingSessionRetry 挂起一次性安全续登（recoverExpiredModule 处理）。
 * - 请求统一走互斥门（RequestGate）：进行中签到 "rollcall"、最近十次 "rollcall_history"。
 * - 网络/IO 用注入的 scope（组合侧 rememberCoroutineScope，随 Activity 销毁取消），
 *   不再使用裸 thread{}（防"页面已关还弹 Toast / 写已销毁状态"）。
 */
internal class RollcallSectionState(
    private val activity: Activity,
    private val requestGate: RequestGate,
    private val sessionEpoch: SessionEpoch,
    private val sessionOwner: SessionOwner,
    private val scope: CoroutineScope,
    private val show: (String) -> Unit,
    private val showWarning: (String) -> Unit = show,
    private val showError: (String) -> Unit = show,
    private val requireLogin: () -> Boolean,
    private val loggedIn: () -> Boolean,
    private val cookieHeader: () -> String,
    /** 当前登录用户名：本人明细匹配（user_no==username 或 is_current_user）用。 */
    private val username: () -> String,
    /** 调用方已加载的课程列表（复用免重复拉取；空则客户端自行兜底探测）。 */
    private val coursesProvider: () -> List<CourseSummary>,
    private val setPendingSessionRetry: (ModuleReadRetry) -> Unit,
    eventsInitial: List<RollcallEvent> = emptyList(),
    updatedAtMillisInitial: Long = 0L,
    /** 历史客户端工厂（测试注入假传输；生产默认 OkHttp 传输，签名与 CoursewareClient 同风格）。 */
    private val createHistoryClient: (String) -> RollcallHistoryClient = { cookie ->
        RollcallHistoryClient(
            cookie,
            OkHttpQueryTransport(),
            { size ->
                Executors.newFixedThreadPool(size) { runnable ->
                    Thread(runnable, "xmu-history").apply { isDaemon = true }
                }
            },
            numberCodeCache = RollcallNumberCodeCache.forContext(activity, username()),
        )
    },
    private val numberPushProvider: (String) -> RollcallNumberPush? = ProcessRollcallNumberPush::currentFor,
    private val createEngine: (String) -> RollcallEngine = { cookie ->
        val coordinates = RadarCoordinateStore(activity)
        RollcallEngine(
            cookie,
            numberPush = numberPushProvider(cookie),
            radarCoordinateProvider = { event ->
                coordinates.preferredFor(event.courseId, event.courseTitle)
            },
            numberCodeCache = RollcallNumberCodeCache.forContext(activity, username()),
        )
    },
) {
    /** 最近一次拉到的签到事件列表。 */
    var events by mutableStateOf(eventsInitial)
        private set

    /** 最近一次签到刷新成功的时间戳（毫秒）。 */
    var updatedAtMillis by mutableStateOf(updatedAtMillisInitial)
        private set

    var loading by mutableStateOf(false)
        private set

    var refreshError by mutableStateOf("")
        private set

    /** 首页「一键签到」是否正在执行。 */
    var oneTapBusy by mutableStateOf(false)
        private set

    // ---- 最近十次签到（历史区块，独立门 "rollcall_history"）----

    var historyItems by mutableStateOf<List<RollcallHistoryItem>>(emptyList())
        private set

    var historyLoading by mutableStateOf(false)
        private set

    var historyError by mutableStateOf("")
        private set

    var historyUpdatedAtMillis by mutableStateOf(0L)
        private set

    /** 是否已成功加载过一次（首次进入自动拉取的判定依据）。 */
    var historyLoaded by mutableStateOf(false)
        private set

    private var cachedProfileCookie: String = ""
    private var cachedStudentId: String = ""

    /**
     * 复用启动探活已经取回的 `/api/radar/rollcalls` 结果，避免紧接着再打一次重复 GET。
     * 空列表直接刷新时间戳；非空列表立即上屏并仅按需补拉本人明细。
     */
    fun applyStartupProbeEvents(
        probedEvents: List<RollcallEvent>,
        nowMillis: Long = System.currentTimeMillis(),
    ) {
        val codeCache = RollcallNumberCodeCache.forContext(activity, username())
        val enrichedEvents = probedEvents.map { event ->
            if (event.type == "数字签到" && event.numberCode.isBlank()) {
                val cachedCode = codeCache.get(event.id, event.courseId.takeIf { it.isNotBlank() }).orEmpty()
                if (cachedCode.isNotBlank()) event.copy(numberCode = cachedCode) else event
            } else {
                event
            }
        }
        refreshError = ""
        events = enrichedEvents
        updatedAtMillis = nowMillis
        if (probedEvents.isEmpty() || !loggedIn() || cookieHeader().isBlank()) return
        if (!requestGate.tryStart("rollcall")) return
        loading = true
        val session = sessionEpoch.snapshot(sessionOwner, cookieHeader())
        val accountId = username()
        scope.runModuleRequest(
            requestGate = requestGate,
            gateKey = "rollcall",
            acceptsResult = { sessionEpoch.accepts(session, cookieHeader(), loggedIn()) },
            ioWork = { createEngine(session.cookieHeader).hydrateDetails(probedEvents, accountId) },
            onResult = { result ->
                result.onSuccess { list ->
                    refreshError = ""
                    events = list
                    updatedAtMillis = System.currentTimeMillis()
                }
                result.onFailure { error ->
                    if (sessionExpiryAction(error, alreadyRetried = false) == SessionExpiryAction.RECOVER_ONCE) {
                        refreshError = "登录已过期，正在安全续登"
                        setPendingSessionRetry(ModuleReadRetry(ModuleReadRequest.ROLLCALL))
                    } else {
                        refreshError = refreshFailureMessage(error)
                    }
                }
            },
            releaseLoading = { loading = false },
        )
    }

    /** 强制刷新签到列表。 */
    fun refresh(alreadyRetriedAfterRecovery: Boolean = false, showFeedback: Boolean = true): Boolean {
        if (!requireLogin()) return false
        if (!requestGate.tryStart("rollcall")) return false
        refreshError = ""
        loading = true
        val session = sessionEpoch.snapshot(sessionOwner, cookieHeader())
        val accountId = username()
        scope.runModuleRequest(
            requestGate = requestGate,
            gateKey = "rollcall",
            acceptsResult = { sessionEpoch.accepts(session, cookieHeader(), loggedIn()) },
            ioWork = { createEngine(session.cookieHeader).pollWithDetails(accountId) },
            onResult = { result ->
                result.onSuccess { list ->
                    refreshError = ""
                    events = list
                    updatedAtMillis = System.currentTimeMillis()
                    if (showFeedback) show(if (list.isEmpty()) "暂未检测到签到" else "已读取 ${list.size} 条签到")
                }
                result.onFailure { error ->
                    if (sessionExpiryAction(error, alreadyRetriedAfterRecovery) == SessionExpiryAction.RECOVER_ONCE) {
                        refreshError = "登录已过期，正在安全续登"
                        setPendingSessionRetry(ModuleReadRetry(ModuleReadRequest.ROLLCALL))
                    } else {
                        refreshError = refreshFailureMessage(error)
                        if (showFeedback) showError("签到读取失败：$refreshError")
                    }
                }
            },
            releaseLoading = { loading = false },
        )
        return true
    }

    /** 首页「一键签到」：拉取最新进行中签到明细，直接提交待处理的数字/雷达签到，跳过已签与二维码签到。 */
    fun oneTapSignIn(): Boolean {
        if (!requireLogin()) return false
        if (!requestGate.tryStart("rollcall_one_tap")) return false
        refreshError = ""
        oneTapBusy = true
        val session = sessionEpoch.snapshot(sessionOwner, cookieHeader())
        val accountId = username()
        scope.runModuleRequest(
            requestGate = requestGate,
            gateKey = "rollcall_one_tap",
            acceptsResult = { sessionEpoch.accepts(session, cookieHeader(), loggedIn()) },
            ioWork = {
                val workContext = currentCoroutineContext()
                workContext.ensureActive()
                if (!sessionEpoch.isCurrent(session)) {
                    return@runModuleRequest OneTapSignInOutcome(events = emptyList())
                }
                val engine = createEngine(session.cookieHeader)
                val polled = engine.pollWithDetails(accountId).distinctBy { it.id }
                currentCoroutineContext().ensureActive()
                if (!sessionEpoch.isCurrent(session)) {
                    return@runModuleRequest OneTapSignInOutcome(events = emptyList())
                }
                if (polled.isEmpty()) {
                    return@runModuleRequest OneTapSignInOutcome(events = emptyList())
                }
                var submitted = 0
                var alreadySigned = 0
                var skippedQr = 0
                var missingCoordinate = 0
                var missingCode = 0
                var failed = 0
                var firstError = ""
                for (event in polled) {
                    currentCoroutineContext().ensureActive()
                    if (!sessionEpoch.isCurrent(session)) {
                        return@runModuleRequest OneTapSignInOutcome(events = emptyList())
                    }
                    val resolvedStatus = event.ownStatus ?: event.status
                    if (isTerminalRollcallStatus(resolvedStatus)) {
                        alreadySigned += 1
                        continue
                    }
                    when (event.type) {
                        "二维码签到" -> skippedQr += 1
                        "数字签到" -> {
                            if (event.numberCode.isBlank()) {
                                missingCode += 1
                            } else {
                                try {
                                    val accepted = RollcallAnswerGate.answerOnce(
                                        accountId = accountId,
                                        cookieHeader = session.cookieHeader,
                                        rollcallId = event.id,
                                        canAnswer = { workContext.ensureActive(); sessionEpoch.isCurrent(session) },
                                        answer = { engine.answer(event) },
                                    )
                                    currentCoroutineContext().ensureActive()
                                    if (!sessionEpoch.isCurrent(session)) {
                                        return@runModuleRequest OneTapSignInOutcome(events = emptyList())
                                    }
                                    if (accepted) submitted += 1 else failed += 1
                                } catch (expired: MainSessionExpiredException) {
                                    throw expired
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (error: Throwable) {
                                    failed += 1
                                    if (firstError.isBlank()) firstError = refreshFailureMessage(error)
                                }
                            }
                        }
                        "雷达签到" -> {
                            try {
                                val accepted = RollcallAnswerGate.answerOnce(
                                    accountId = accountId,
                                    cookieHeader = session.cookieHeader,
                                    rollcallId = event.id,
                                    canAnswer = { workContext.ensureActive(); sessionEpoch.isCurrent(session) },
                                    answer = { engine.answer(event) },
                                )
                                currentCoroutineContext().ensureActive()
                                if (!sessionEpoch.isCurrent(session)) {
                                    return@runModuleRequest OneTapSignInOutcome(events = emptyList())
                                }
                                if (accepted) submitted += 1 else failed += 1
                            } catch (expired: MainSessionExpiredException) {
                                throw expired
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (notSubmitted: RollcallAnswerNotSubmittedException) {
                                missingCoordinate += 1
                                if (firstError.isBlank()) firstError = notSubmitted.message.orEmpty()
                            } catch (error: Throwable) {
                                failed += 1
                                if (firstError.isBlank()) firstError = refreshFailureMessage(error)
                            }
                        }
                        else -> skippedQr += 1
                    }
                }
                currentCoroutineContext().ensureActive()
                if (!sessionEpoch.isCurrent(session)) {
                    return@runModuleRequest OneTapSignInOutcome(events = emptyList())
                }
                val refreshed = if (submitted > 0) {
                    runCatching { engine.pollWithDetails(accountId) }.getOrElse { polled }
                } else {
                    polled
                }
                OneTapSignInOutcome(
                    events = refreshed,
                    submitted = submitted,
                    alreadySigned = alreadySigned,
                    skippedQr = skippedQr,
                    missingCoordinate = missingCoordinate,
                    missingCode = missingCode,
                    failed = failed,
                    firstError = firstError,
                )
            },
            onResult = { result ->
                result.onSuccess { outcome ->
                    refreshError = ""
                    events = outcome.events
                    updatedAtMillis = System.currentTimeMillis()
                    when {
                        outcome.submitted == 0 && outcome.events.isEmpty() -> show("当前暂无进行中的签到")
                        outcome.submitted > 0 && outcome.failed == 0 && outcome.missingCoordinate == 0 && outcome.missingCode == 0 -> {
                            val suffix = if (outcome.skippedQr > 0) "（跳过 ${outcome.skippedQr} 项二维码签到）" else ""
                            show("一键签到已提交 ${outcome.submitted} 项$suffix")
                        }
                        outcome.submitted == 0 && outcome.alreadySigned > 0 && outcome.failed == 0 &&
                            outcome.missingCoordinate == 0 && outcome.missingCode == 0 && outcome.skippedQr == 0 -> {
                            show("进行中的 ${outcome.alreadySigned} 项签到均已签到")
                        }
                        outcome.submitted == 0 && outcome.skippedQr > 0 && outcome.failed == 0 &&
                            outcome.missingCoordinate == 0 && outcome.missingCode == 0 -> {
                            show("当前仅有二维码签到，请在畅课内扫码")
                        }
                        outcome.missingCoordinate > 0 && outcome.submitted == 0 && outcome.failed == 0 -> {
                            showWarning("有 ${outcome.missingCoordinate} 项雷达签到未配置课程坐标，请先配置")
                        }
                        outcome.missingCode > 0 && outcome.submitted == 0 && outcome.failed == 0 -> {
                            showWarning("数字签到码暂未获取到，请稍后重试")
                        }
                        else -> {
                            val parts = buildList {
                                if (outcome.submitted > 0) add("已提交 ${outcome.submitted} 项")
                                if (outcome.alreadySigned > 0) add("已签 ${outcome.alreadySigned} 项")
                                if (outcome.missingCoordinate > 0) add("缺坐标 ${outcome.missingCoordinate} 项")
                                if (outcome.missingCode > 0) add("缺签到码 ${outcome.missingCode} 项")
                                if (outcome.skippedQr > 0) add("跳过二维码 ${outcome.skippedQr} 项")
                                if (outcome.failed > 0) add("失败 ${outcome.failed} 项")
                            }
                            val detail = outcome.firstError.takeIf { it.isNotBlank() && outcome.failed > 0 }
                                ?.let { "：$it" }.orEmpty()
                            val msg = "一键签到完成（${parts.joinToString("，")}）$detail"
                            if (outcome.submitted > 0) showWarning(msg) else showError(msg)
                        }
                    }
                }
                result.onFailure { error ->
                    val message = if (error is MainSessionExpiredException) {
                        "登录已过期，请重新登录"
                    } else {
                        "一键签到失败：${refreshFailureMessage(error)}"
                    }
                    refreshError = refreshFailureMessage(error)
                    showError(message)
                }
            },
            releaseLoading = { oneTapBusy = false },
        )
        return true
    }

    /** 会话失效时仅复位加载中标志（保留已展示数据，供 invalidateMainSessionUi 使用）。 */
    fun clearLoadingState() {
        loading = false
        oneTapBusy = false
        historyLoading = false
    }

    /**
     * 刷新最近十次签到（SWR：先渲缓存再后台刷新原位更新，失败保留缓存只报错）。
     * 独立互斥门 "rollcall_history"，与进行中签到的 "rollcall" 互不阻塞，
     * 顶部「刷新」按钮可让两块并行。
     */
    fun refreshHistory(
        alreadyRetriedAfterRecovery: Boolean = false,
        forceVerifyAll: Boolean = false,
    ): Boolean {
        if (!requireLogin()) return false
        if (!requestGate.tryStart("rollcall_history")) return false
        historyError = ""
        historyLoading = true
        val session = sessionEpoch.snapshot(sessionOwner, cookieHeader())
        val accountId = username()
        val sessionStudentId = if (cachedProfileCookie == session.cookieHeader) cachedStudentId else ""
        scope.launchGatedRequest(requestGate, "rollcall_history") {
            try {
                // SWR 缓存先行：IO 线程读盘 → 有缓存先上屏（含上次更新），
                // 网络回包后原位覆盖；不学 ExamSectionState 构造期同步 IO（体检 P2）
                val codeCache = RollcallNumberCodeCache.forContext(activity, accountId)
                val cached = runCatching {
                    loadRollcallHistoryCache(rollcallHistoryCacheFile(activity), accountId)
                }.getOrNull()?.let { snapshot ->
                    snapshot.copy(
                        items = snapshot.items.map { item ->
                            if (item.type == "数字签到" && item.numberCode.isBlank()) {
                                val cachedCode = codeCache.get(item.rollcallId, item.courseId.takeIf { it.isNotBlank() }).orEmpty()
                                if (cachedCode.isNotBlank()) item.copy(numberCode = cachedCode) else item
                            } else {
                                item
                            }
                        },
                    )
                }
                if (cached != null && cached.items.isNotEmpty()) {
                    withContext(Dispatchers.Main) {
                        if (sessionEpoch.accepts(session, cookieHeader(), loggedIn()) && historyItems.isEmpty()) {
                            historyItems = cached.items
                            historyUpdatedAtMillis = cached.fetchedAtMillis
                        }
                    }
                }
                val result = runCatching {
                    val client = createHistoryClient(session.cookieHeader)
                    // 阶段二策略前置：非手动全量刷新时，24h 前已达终态的旧记录直接复用缓存，
                    // 避免 preview 先被清成空白（「核实中…」）随后又立刻填回同一终态导致界面闪烁。
                    val reusableById = if (!forceVerifyAll && cached != null) {
                        cached.items.associateBy { it.rollcallId }
                    } else {
                        emptyMap()
                    }
                    val reusableOlderThan = if (!forceVerifyAll && reusableById.isNotEmpty()) {
                        System.currentTimeMillis() - 24 * 60 * 60 * 1000L
                    } else {
                        null
                    }
                    // 阶段一：最近十条选中即上屏，未复用项状态位「核实中…」——绝不显示聚合值
                    val preview = client.selectRecentRollcalls(
                        accountId,
                        coursesProvider(),
                        cachedStudentId = sessionStudentId,
                    ).map { item ->
                        val cachedItem = reusableById[item.rollcallId]
                        val canReuse = reusableOlderThan != null &&
                            cachedItem != null &&
                            isTerminalRollcallStatus(cachedItem.ownStatus) &&
                            item.sortKeyMillis != null &&
                            item.sortKeyMillis < reusableOlderThan
                        if (canReuse && cachedItem != null) {
                            item.copy(ownStatus = cachedItem.ownStatus, progress = cachedItem.progress)
                        } else {
                            item
                        }
                    }
                    val resolvedStudentId = client.lastResolvedStudentId
                    if (preview.isNotEmpty()) {
                        withContext(Dispatchers.Main) {
                            if (sessionEpoch.accepts(session, cookieHeader(), loggedIn())) {
                                historyItems = preview
                            }
                        }
                    }
                    // 阶段二：并发核实本人状态
                    val resolved = client.resolveOwnStatuses(
                        preview,
                        accountId,
                        reusableCacheById = reusableById,
                        reusableOlderThanMillis = reusableOlderThan,
                    )
                    // 落盘放 IO 线程；失败静默（缓存只是加速路径，不阻塞展示）
                    runCatching {
                        // 写前校验会话世代：登出已删缓存文件，晚到的在途写不得复活
                        // （与同函数 UI 写的 accepts 守卫对齐）
                        if (sessionEpoch.isCurrent(session)) {
                            saveRollcallHistoryCache(
                                rollcallHistoryCacheFile(activity),
                                RollcallHistorySnapshot(accountId, System.currentTimeMillis(), resolved),
                                isSessionCurrent = { sessionEpoch.isCurrent(session) },
                            )
                        }
                    }
                    resolved to resolvedStudentId
                }
                withContext(Dispatchers.Main) {
                    try {
                        if (sessionEpoch.accepts(session, cookieHeader(), loggedIn())) {
                            val pair = result.getOrNull()
                            if (pair != null) {
                                val (items, resolvedStudentId) = pair
                                if (resolvedStudentId.isNotBlank()) {
                                    cachedProfileCookie = session.cookieHeader
                                    cachedStudentId = resolvedStudentId
                                }
                                historyError = ""
                                historyItems = items
                                historyUpdatedAtMillis = System.currentTimeMillis()
                                historyLoaded = true
                            } else {
                                // 失败时屏上若停着未核完的预览（状态位空白），如实落为「未知」，
                                // 不让「核实中…」永久悬挂；此前渲染的旧数据/缓存语义不变
                                if (historyItems.any { it.ownStatus.isBlank() }) {
                                    historyItems = historyItems.map { item ->
                                        if (item.ownStatus.isBlank()) item.copy(ownStatus = STATUS_UNKNOWN) else item
                                    }
                                }
                                val error = result.exceptionOrNull()
                                    ?: IllegalStateException("读取失败且未携带原因")
                                if (sessionExpiryAction(error, alreadyRetriedAfterRecovery) == SessionExpiryAction.RECOVER_ONCE) {
                                    cachedProfileCookie = ""
                                    cachedStudentId = ""
                                    historyError = "登录已过期，正在安全续登"
                                    setPendingSessionRetry(ModuleReadRetry(ModuleReadRequest.ROLLCALL_HISTORY))
                                } else {
                                    // 失败保留已展示数据只报错（SWR 语义）
                                    historyError = refreshFailureMessage(error)
                                }
                            }
                        }
                    } finally {
                        if (sessionEpoch.accepts(session, cookieHeader(), loggedIn())) {
                            historyLoading = false
                        }
                    }
                }
            } finally {
                // 取消后的 UI 收尾仍受会话守卫约束；门由任务完成回调统一释放。
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                    if (sessionEpoch.accepts(session, cookieHeader(), loggedIn())) historyLoading = false
                }
            }
        }
        return true
    }

    /** 登出/换号清理：清内存状态（持久化由调用方一并清理，与拆分前一致）。 */
    fun clearAll() {
        cachedProfileCookie = ""
        cachedStudentId = ""
        events = emptyList()
        loading = false
        oneTapBusy = false
        refreshError = ""
        updatedAtMillis = 0L
        // 历史区块与进行中两块同清（磁盘缓存由调用方 deleteRollcallHistoryCacheFile 一并删）
        historyItems = emptyList()
        historyLoading = false
        historyError = ""
        historyUpdatedAtMillis = 0L
        historyLoaded = false
    }
}

private data class OneTapSignInOutcome(
    val events: List<RollcallEvent>,
    val submitted: Int = 0,
    val alreadySigned: Int = 0,
    val skippedQr: Int = 0,
    val missingCoordinate: Int = 0,
    val missingCode: Int = 0,
    val failed: Int = 0,
    val firstError: String = "",
)
