package com.xmu.assistant

import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 课程/课件模块的独立分块：状态 + 动作（从 XmuAssistantApp 拆分，不引入 ViewModel）。
 *
 * 设计约定（与拆分前行为逐字对齐）：
 * - 状态字段全部 Compose 可观察（mutableStateOf），仅 UI 线程写入；
 *   后台线程只读发起时的快照值（避免跨线程读写 MutableState）。
 * - 会话保护：网络回调先经 sessionEpoch.accepts(...) 校验世代再写状态；
 *   会话过期时经 setPendingSessionRetry 挂起一次性安全续登（recoverExpiredModule 处理）。
 * - 课程列表（courses/academicCache/selectedCourseId）留在组合侧（课程刷新 refreshCourses
 *   与 CoursewarePage 编排共用），本分块只承接课件部分的状态与动作，通过函数式注入读写。
 * - 下载写回 busy（组合侧全局忙碌指示）用读写器注入，与拆分前行为一致。
 * - 网络/IO 用注入的 scope（组合侧 rememberCoroutineScope，随 Activity 销毁取消），
 *   不再使用裸 thread{}（防"页面已关还弹 Toast / 写已销毁状态"）。
 */
internal class CoursewareSectionState(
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
    private val busy: () -> String,
    private val setBusy: (String) -> Unit,
    private val selectedCourseId: () -> String?,
    private val setSelectedCourseId: (String?) -> Unit,
    private val academicCache: () -> AcademicCacheSnapshot,
    private val setAcademicCache: (AcademicCacheSnapshot) -> Long,
    private val setAcademicCacheJson: (String) -> Unit,
    private val isSelectedCourse: (String) -> Boolean,
    private val setPendingSessionRetry: (ModuleReadRetry) -> Unit,
    /** 客户端工厂注入（E2 行为测试用 fake transport；默认与原内联构造逐字等价）。 */
    private val createCoursewareClient: (String) -> CoursewareClient = { cookie ->
        CoursewareClient(activity, cookie)
    },
    private val selectedCourseTitle: () -> String = { "" },
) {
    var coursewareItems by mutableStateOf(emptyList<CoursewareUiItem>())
        private set

    var selectedCoursewareIds by mutableStateOf(setOf<String>())
        private set

    var coursewareDownloadProgress by mutableStateOf("")
        private set

    var loadingIds by mutableStateOf(emptySet<String>())
        private set

    var refreshErrors by mutableStateOf(emptyMap<String, String>())
        private set

    var downloadLoading by mutableStateOf(false)
        private set

    private var downloadJob: Job? = null
    private var cancelDownloadFlag: AtomicBoolean? = null

    /** 加载某课程的课件列表。缓存优先：命中且未过期直接返回；强制刷新（forceRefresh）跳过缓存。 */
    fun load(
        course: CourseSummary,
        forceRefresh: Boolean = false,
        alreadyRetriedAfterRecovery: Boolean = false,
    ): Boolean {
        if (!requireLogin()) return false
        setSelectedCourseId(course.id)
        coursewareItems = academicCache().coursewareByCourse[course.id].orEmpty()
        selectedCoursewareIds = emptySet()
        coursewareDownloadProgress = ""
        if (!forceRefresh &&
            academicCache().coursewareByCourse.containsKey(course.id) &&
            isAcademicCacheFresh(academicCache().coursewareUpdatedAtMillis[course.id] ?: 0L)
        ) return false
        val gateKey = "courseware:${course.id}"
        if (!requestGate.tryStart(gateKey)) return false
        refreshErrors = refreshErrors - course.id
        loadingIds = loadingIds + course.id
        val session = sessionEpoch.snapshot(sessionOwner, cookieHeader())
        scope.runModuleRequest(
            requestGate = requestGate,
            gateKey = gateKey,
            acceptsResult = { sessionEpoch.accepts(session, cookieHeader(), loggedIn()) },
            ioWork = { createCoursewareClient(session.cookieHeader).fetchCourseware(course.id) },
            onResult = { result ->
                result.onSuccess { list ->
                    refreshErrors = refreshErrors - course.id
                    val updatedAt = System.currentTimeMillis()
                    val updatedCache = academicCache().withCourseware(course.id, list, updatedAt)
                    val cacheRevision = setAcademicCache(updatedCache)
                    // 大 JSON 序列化+加密 prefs 写入挪后台线程（镜像
                    // ScheduleSectionState.persistSnapshot 范式）；写前校验会话世代，
                    // 防陈旧请求把登出后已清空的缓存写回。
                    val persistCache = updatedCache
                    scope.launch(Dispatchers.IO) {
                        val persistJson = academicCacheToJson(persistCache)
                        if (sessionEpoch.isCurrent(session)) {
                            AcademicCacheSnapshot.persistIfLatest(cacheRevision) {
                                if (sessionEpoch.isCurrent(session)) {
                                    setAcademicCacheJson(persistJson)
                                }
                            }
                        }
                    }
                    if (isSelectedCourse(course.id)) {
                        selectedCoursewareIds = retainAvailableCoursewareSelection(selectedCoursewareIds, list)
                        coursewareItems = list
                    }
                    show("已读取 ${list.size} 条课件")
                }
                result.onFailure { error ->
                    if (sessionExpiryAction(error, alreadyRetriedAfterRecovery) == SessionExpiryAction.RECOVER_ONCE) {
                        refreshErrors = refreshErrors +
                            (course.id to "登录已过期，正在安全续登")
                        setPendingSessionRetry(ModuleReadRetry(ModuleReadRequest.COURSEWARE, course))
                    } else {
                        val errorMessage = refreshFailureMessage(error)
                        refreshErrors = refreshErrors + (course.id to errorMessage)
                        showError("课件读取失败：$errorMessage")
                    }
                }
            },
            releaseLoading = { loadingIds = loadingIds - course.id },
        )
        return true
    }

    /** 勾选状态切换（组合侧 CoursewarePage onToggle 委托）。 */
    fun toggleSelected(id: String) {
        selectedCoursewareIds = if (id in selectedCoursewareIds) {
            selectedCoursewareIds - id
        } else {
            selectedCoursewareIds + id
        }
    }

    /** 全选/取消全选（组合侧 CoursewarePage onSelectAll 委托）。 */
    fun toggleSelectAll() {
        val allIds = coursewareItems.map { it.id }.toSet()
        selectedCoursewareIds = if (allIds.isNotEmpty() && allIds.all { it in selectedCoursewareIds }) {
            emptySet()
        } else {
            allIds
        }
    }

    /** 下载勾选的课件：后台并行下载，进度/结果逐条写回 UI。 */
    fun downloadSelected() {
        if (!requireLogin()) return
        val targets = coursewareItems.filter { it.id in selectedCoursewareIds }
        if (targets.isEmpty()) {
            show("请先勾选课件")
            return
        }
        if (!requestGate.tryStart("downloads")) return
        downloadLoading = true
        val sessionCookie = cookieHeader()
        val courseTitle = selectedCourseTitle()
        val targetCourseId = targets.firstOrNull()?.courseId.orEmpty()
        // 快照发起时的会话纪元：下载是后台线程写回，登出/重登/切换账号必须
        // 让旧回调失效（裸 cookie 比较拦不住「登出后同账号重登」的陈旧写回）。
        val session = sessionEpoch.snapshot(sessionOwner, sessionCookie)
        val cancelFlag = AtomicBoolean(false)
        val abortBatch = AtomicBoolean(false)
        val sessionExpiredDetected = AtomicBoolean(false)
        cancelDownloadFlag = cancelFlag
        coursewareItems = coursewareItems.map { item ->
            if (item.id in selectedCoursewareIds) {
                item.copy(downloadStatus = COURSEWARE_STATUS_DOWNLOADING, failureReason = "")
            } else {
                item
            }
        }
        coursewareDownloadProgress = "下载进度：下载中 ${targets.size} / 成功 0 / 失败 0"
        setBusy(BusyStates.DOWNLOADING_COURSEWARE)
        var launchedJob: Job? = null
        launchedJob = scope.launchGatedRequest(requestGate, "downloads") {
            try {
                val files = AtomicInteger(0)
                val entries = AtomicInteger(0)
                val failed = AtomicInteger(0)
                val done = AtomicInteger(0)
                val outcomes = java.util.concurrent.ConcurrentHashMap<String, Triple<String, String, CoursewareDownloadOutcome?>>()
                val client = createCoursewareClient(sessionCookie)
                runCatching {
                    downloadCoursewareInParallel(targets) { item ->
                        if (abortBatch.get() || cancelFlag.get() || !sessionEpoch.isCurrent(session)) {
                            return@downloadCoursewareInParallel
                        }
                        val outcome = runCatching { client.downloadWithDetail(item, courseTitle) }
                        val err = outcome.exceptionOrNull()
                        if (err is CancellationException || err is InterruptedException) {
                            if (cancelFlag.get()) return@downloadCoursewareInParallel
                        }
                        val status: String
                        val reason: String
                        outcome.onSuccess { result ->
                            if (result.status == COURSEWARE_STATUS_ENTRY_SAVED) {
                                entries.incrementAndGet()
                            } else {
                                files.incrementAndGet()
                            }
                        }.onFailure { error ->
                            if (error is MainSessionExpiredException) {
                                sessionExpiredDetected.set(true)
                                abortBatch.set(true)
                            }
                            failed.incrementAndGet()
                        }
                        status = outcome.fold(
                            onSuccess = { it.status },
                            onFailure = { error -> coursewareFailureStatus(error.message.orEmpty()) },
                        )
                        reason = if (outcome.isSuccess) "" else err?.message.orEmpty().let(::shortCoursewareError)
                        outcomes[item.id] = Triple(status, reason, outcome.getOrNull())
                        val completed = done.incrementAndGet()
                        // boundedParallelMap 的 transform 是同步回调（非 suspend 上下文），
                        // 用 runOnUiThread 切主线程写 Compose 状态（与拆分前行为一致）。
                        activity.runOnUiThread {
                            if (sessionEpoch.accepts(session, cookieHeader(), loggedIn()) && isSelectedCourse(item.courseId)) {
                                coursewareItems = coursewareItems.map { current ->
                                    if (current.courseId == item.courseId && current.id == item.id) {
                                        val detail = outcome.getOrNull()
                                        current.copy(
                                            downloadStatus = status,
                                            failureReason = reason,
                                            savedPath = detail?.localPath?.takeIf { it.isNotBlank() } ?: current.savedPath,
                                            savedUri = detail?.publicUri?.takeIf { it.isNotBlank() } ?: current.savedUri,
                                        )
                                    } else {
                                        current
                                    }
                                }
                                // 已成功项自动取消勾选，保留失败项方便用户一键重试
                                if (outcome.isSuccess) {
                                    selectedCoursewareIds = selectedCoursewareIds - item.id
                                }
                                coursewareDownloadProgress =
                                    "下载进度：下载中 ${targets.size - completed} / 成功 ${files.get() + entries.get()} / 失败 ${failed.get()}"
                            }
                        }
                    }
                }.onFailure { error ->
                    // 协程取消不是「下载失败」：重抛，不弹失败 toast（转屏/离开页面属正常取消）
                    if (error is CancellationException) throw error
                    withContext(Dispatchers.Main) {
                        if (sessionEpoch.accepts(session, cookieHeader(), loggedIn())) {
                            showError("下载失败：${friendlyMessage(error)}")
                        }
                    }
                }
                val persistPayload: Pair<Long, AcademicCacheSnapshot>? = withContext(Dispatchers.Main) {
                    if (!sessionEpoch.accepts(session, cookieHeader(), loggedIn())) {
                        return@withContext null
                    }
                    if (isSelectedCourse(targetCourseId)) {
                        coursewareItems = coursewareItems.map { current ->
                            if (current.courseId == targetCourseId && current.downloadStatus == COURSEWARE_STATUS_DOWNLOADING) {
                                current.copy(downloadStatus = COURSEWARE_STATUS_AVAILABLE, failureReason = "")
                            } else {
                                current
                            }
                        }
                    }
                    if (sessionExpiredDetected.get()) {
                        showWarning("登录已过期，正在安全续登")
                        if (targetCourseId.isNotBlank()) {
                            setPendingSessionRetry(
                                ModuleReadRetry(
                                    ModuleReadRequest.COURSEWARE,
                                    CourseSummary(id = targetCourseId, title = courseTitle),
                                ),
                            )
                        }
                    } else if (!cancelFlag.get() && done.get() > 0) {
                        show("下载完成：文件 ${files.get()}，入口 ${entries.get()}，失败 ${failed.get()}")
                    }
                    val existingCached = academicCache().coursewareByCourse[targetCourseId]
                    if (existingCached != null && outcomes.isNotEmpty()) {
                        val merged = existingCached.map { cachedItem ->
                            val resultTriple = outcomes[cachedItem.id]
                            if (resultTriple == null) {
                                cachedItem
                            } else {
                                val (st, rsn, detail) = resultTriple
                                cachedItem.copy(
                                    downloadStatus = st,
                                    failureReason = rsn,
                                    savedPath = detail?.localPath?.takeIf { it.isNotBlank() } ?: cachedItem.savedPath,
                                    savedUri = detail?.publicUri?.takeIf { it.isNotBlank() } ?: cachedItem.savedUri,
                                )
                            }
                        }
                        val updatedAt = academicCache().coursewareUpdatedAtMillis[targetCourseId]
                            ?: System.currentTimeMillis()
                        val updatedCache = academicCache().withCourseware(targetCourseId, merged, updatedAt)
                        val revision = setAcademicCache(updatedCache)
                        revision to updatedCache
                    } else {
                        null
                    }
                }
                if (persistPayload != null) {
                    val (revision, updatedCache) = persistPayload
                    val persistJson = academicCacheToJson(updatedCache)
                    if (sessionEpoch.isCurrent(session)) {
                        AcademicCacheSnapshot.persistIfLatest(revision) {
                            if (sessionEpoch.isCurrent(session)) {
                                setAcademicCacheJson(persistJson)
                            }
                        }
                    }
                }
            } finally {
                // UI 收尾在 Main 完成；互斥门由任务完成回调释放，覆盖启动前取消。
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                    if (downloadJob === launchedJob) {
                        downloadJob = null
                        if (cancelDownloadFlag === cancelFlag) cancelDownloadFlag = null
                        if (busy() == BusyStates.DOWNLOADING_COURSEWARE) setBusy(BusyStates.IDLE)
                        downloadLoading = false
                    }
                }
            }
        }
        downloadJob = launchedJob
    }

    /** 取消当前下载批次；已写入的安全断点保留在 `.part` 中，下次可续传。 */
    fun cancelDownload() {
        cancelDownloadFlag?.set(true)
        downloadJob?.cancel()
        downloadJob = null
        cancelDownloadFlag = null
        coursewareItems = coursewareItems.map { item ->
            if (item.downloadStatus == COURSEWARE_STATUS_DOWNLOADING) {
                item.copy(downloadStatus = COURSEWARE_STATUS_AVAILABLE, failureReason = "")
            } else {
                item
            }
        }
        coursewareDownloadProgress = "已取消下载，已完成文件已保留"
        if (busy() == BusyStates.DOWNLOADING_COURSEWARE) setBusy(BusyStates.IDLE)
        downloadLoading = false
        show("已取消下载")
    }

    /** 打开已下载课件或入口链接。 */
    fun openItem(item: CoursewareUiItem) {
        openDownloadedCourseware(activity, item, showWarning)
    }

    /** 分享已下载课件文件。 */
    fun shareItem(item: CoursewareUiItem) {
        shareDownloadedCourseware(activity, item, showWarning)
    }

    /** 打开选中的课件（平台内链优先，缺省回退到课程学习页）。 */
    fun openSelected() {
        val item = coursewareItems.firstOrNull { it.id in selectedCoursewareIds } ?: coursewareItems.firstOrNull()
        if (item == null) {
            show("请先选择课件")
            return
        }
        val url = item.sourceUrl.ifBlank { "https://lnt.xmu.edu.cn/course/${item.courseId}/learning-activity#/${item.activityId}" }
        runCatching {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }.onFailure {
            show("无法打开平台页面")
        }
    }

    /** 会话失效时仅复位加载中标志（保留已展示数据，供 invalidateMainSessionUi 使用）。 */
    fun clearLoadingState() {
        loadingIds = emptySet()
        downloadLoading = false
    }

    /** 登出/换号清理：清课件内存状态（课程列表/缓存由组合侧一并清理，与拆分前一致）。 */
    fun clearAll() {
        cancelDownloadFlag?.set(true)
        downloadJob?.cancel()
        downloadJob = null
        cancelDownloadFlag = null
        coursewareItems = emptyList()
        loadingIds = emptySet()
        refreshErrors = emptyMap()
        selectedCoursewareIds = emptySet()
        coursewareDownloadProgress = ""
        downloadLoading = false
    }
}
