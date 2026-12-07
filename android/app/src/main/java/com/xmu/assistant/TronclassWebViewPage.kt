package com.xmu.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.DownloadManager
import android.content.ClipData
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.MimeTypeMap
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.io.File
import java.net.URL
import java.util.WeakHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal const val TRONCLASS_WEB_ORIGIN = "https://lnt.xmu.edu.cn"
/** 签到入口统一落在畅课首页：直达课程详情页反而要层层返回找课（v1.9.0 用户反馈）。 */
internal const val TRONCLASS_HOME_URL = "https://lnt.xmu.edu.cn/user/index#/"
/** 网页拍摄暂存目录（cacheDir 下），经 FileProvider 的 `<cache-path>` 暴露给相机。 */
internal const val TRONCLASS_UPLOAD_DIR = "tronclass_uploads"
/** 拍摄暂存文件保留时长：WebView 上传期间可能多次读取，不能立即删，过期清理。 */
internal const val TRONCLASS_CAPTURE_TTL_MILLIS = 24 * 60 * 60 * 1000L
internal val TRONCLASS_LOCATION_PERMISSIONS =
    arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
private const val TRONCLASS_CAMERA_ENHANCEMENT_ASSET = "tronclass_camera_enhancement.js"
private const val CAMERA_DIAGNOSTICS_TAG = "XmuCameraDiag"
private const val CAMERA_DIAGNOSTICS_CONSOLE_PREFIX = "[XMU_CAMERA_DIAG]"
private const val CAMERA_DIAGNOSTICS_FLAG = "window.__XMU_CAMERA_DIAGNOSTICS__"
private val cameraDocumentStartScriptByWebView = WeakHashMap<WebView, Boolean>()

private fun cameraOriginLabel(uri: Uri?): String {
    val scheme = uri?.scheme ?: return "unknown"
    val host = uri.host ?: return "unknown"
    return "$scheme://$host"
}

private fun loadCameraEnhancementScript(context: Context): String? {
    val source = runCatching {
        context.assets.open(TRONCLASS_CAMERA_ENHANCEMENT_ASSET).bufferedReader().use { it.readText() }
    }.getOrNull() ?: return null
    return if (BuildConfig.DEBUG) "$CAMERA_DIAGNOSTICS_FLAG = true;\n$source" else source
}

private fun registerTronclassCameraEnhancement(webView: WebView) {
    val script = loadCameraEnhancementScript(webView.context)
    val documentStartSupported = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
    val registered = script != null && documentStartSupported && runCatching {
        WebViewCompat.addDocumentStartJavaScript(webView, script, TRONCLASS_CAMERA_ORIGINS)
    }.isSuccess
    cameraDocumentStartScriptByWebView[webView] = registered
    if (BuildConfig.DEBUG) {
        val webViewPackage = WebView.getCurrentWebViewPackage()
        Log.i(CAMERA_DIAGNOSTICS_TAG, "camera_script asset=${script != null} document_start_supported=$documentStartSupported registered=$registered")
        Log.i(
            CAMERA_DIAGNOSTICS_TAG,
            "webview_package=${webViewPackage?.packageName ?: "unknown"} webview_version=${webViewPackage?.versionName ?: "unknown"}",
        )
    }
}

private fun requiresCameraEnhancementFallback(webView: WebView): Boolean =
    cameraDocumentStartScriptByWebView[webView] != true

private fun injectTronclassCameraEnhancement(webView: WebView) {
    val script = loadCameraEnhancementScript(webView.context) ?: return
    if (BuildConfig.DEBUG) Log.i(CAMERA_DIAGNOSTICS_TAG, "camera_script fallback_injection=on_page_finished")
    runCatching { webView.evaluateJavascript(script, null) }
}

private val tronclassWebProbeTransport by lazy {
    OkHttpQueryTransport(XmuHttpClients.query.newBuilder().callTimeout(4, TimeUnit.SECONDS).build())
}

/** SSO Cookie 的落盘通道：生产注入加密设置存储，测试用内存实现。 */
internal class TronclassWebSessionStore(
    val load: () -> Pair<String, Map<String, List<String>>>,
    val save: (owner: String, cookies: Map<String, List<String>>) -> Unit,
    val clear: () -> Unit,
)

/**
 * 畅课 WebView 的 SSO Cookie 缓存：进程内为主，绑定 [TronclassWebSessionStore] 后跨进程重启回填。
 * 没有落盘时，进程重启后缓存为空会让每次打开网页都重新走一遍 CAS 登录（慢且触发风控）。
 */
internal object TronclassWebSessionCache {
    private val lock = Any()
    private var owner: String = ""
    private var cookiesByOrigin: Map<String, List<String>> = emptyMap()
    private var store: TronclassWebSessionStore? = null

    fun attach(store: TronclassWebSessionStore?) = synchronized(lock) {
        this.store = store
    }

    fun update(username: String, cookies: Map<String, List<String>>) = synchronized(lock) {
        if (username.isBlank() || cookies.isEmpty()) return@synchronized
        owner = username
        cookiesByOrigin = cookies
        runCatching { store?.let { it.save(username, cookies) } }
    }

    fun get(username: String): Map<String, List<String>> = synchronized(lock) {
        if (username.isBlank()) return@synchronized emptyMap()
        if (owner == username && cookiesByOrigin.isNotEmpty()) return@synchronized cookiesByOrigin
        val (storedOwner, storedCookies) = runCatching { store?.let { it.load() } }.getOrNull()
            ?: ("" to emptyMap<String, List<String>>())
        if (storedOwner != username || storedCookies.isEmpty()) return@synchronized emptyMap()
        owner = storedOwner
        cookiesByOrigin = storedCookies
        storedCookies
    }

    fun clear() = synchronized(lock) {
        owner = ""
        cookiesByOrigin = emptyMap()
        runCatching { store?.let { it.clear() } }
    }

    /** 测试接缝：模拟进程重启（内存清空、落盘保留），验证磁盘回填路径。 */
    internal fun resetMemoryForTest() = synchronized(lock) {
        owner = ""
        cookiesByOrigin = emptyMap()
    }
}

/** Strip SPA `#...` fragment for non-redirecting HTTP session verification. */
internal fun tronclassHttpProbeUrl(targetUrl: String): String =
    targetUrl.substringBefore('#').ifBlank { "$TRONCLASS_WEB_ORIGIN/user/index" }

/** Parse serialized Cookie header into validated `name=value` pairs for CookieManager injection. */
internal fun extractTronclassCookiePairs(cookieHeader: String): List<String> =
    cookieHeader.split(";")
        .mapNotNull { part ->
            val trimmed = part.trim()
            val eqIndex = trimmed.indexOf('=')
            if (eqIndex <= 0) return@mapNotNull null
            val name = trimmed.substring(0, eqIndex).trim()
            if (name.isBlank()) null else trimmed
        }

/** Clean WebView user agent so campus portals treat it like standard mobile Chrome. */
internal fun sanitizeWebViewUserAgent(defaultUserAgent: String): String =
    defaultUserAgent
        .replace("; wv)", ")")
        .replace("; wv;", ";")

/** Allow only XMU TronClass and identity SSO origins inside the authenticated WebView. */
internal fun isAllowedTronclassHost(host: String?): Boolean {
    val clean = host?.trim()?.lowercase().orEmpty()
    if (clean.isBlank()) return false
    return clean == "lnt.xmu.edu.cn" ||
        clean == "c-mobile.xmu.edu.cn" ||
        clean == "c-identity.xmu.edu.cn" ||
        clean == "ids.xmu.edu.cn" ||
        clean.endsWith(".xmu.edu.cn")
}

private fun probeTronclassHtmlRequiresLogin(
    cookieHeader: String,
    transport: QueryHttpTransport,
): Boolean {
    if (cookieHeader.isBlank()) return true
    val probeUrl = tronclassHttpProbeUrl(TRONCLASS_HOME_URL)
    return runCatching {
        val response = transport.execute(
            QueryHttpRequest(
                url = probeUrl,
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
            response.code == 401 -> true
            response.code in 300..399 && (
                isIdentityRedirect(probeUrl, response.location) ||
                    response.location?.let { URL(URL(probeUrl), it).path }
                        ?.contains("/login", ignoreCase = true) == true
                ) -> true
            response.code in 200..299 && isKnownLoginForm(response.body) -> true
            else -> false
        }
    }.getOrDefault(false)
}

private suspend fun syncTronclassWebCookiesAsync(
    cookieHeader: String,
    ssoCookiesByOrigin: Map<String, List<String>>,
    webView: WebView,
) = suspendCancellableCoroutine<Unit> { continuation ->
    val result = runCatching {
        val manager = CookieManager.getInstance()
        manager.setAcceptCookie(true)
        manager.setAcceptThirdPartyCookies(webView, true)

        val tasks = mutableListOf<Pair<String, String>>()
        ssoCookiesByOrigin.forEach { (origin, cookieList) ->
            cookieList.forEach { cookieLine -> tasks += origin to cookieLine }
        }
        if (ssoCookiesByOrigin[TRONCLASS_WEB_ORIGIN].isNullOrEmpty()) {
            extractTronclassCookiePairs(cookieHeader).forEach { pair ->
                tasks += TRONCLASS_WEB_ORIGIN to "$pair; Path=/; Secure"
            }
        }

        if (tasks.isEmpty()) {
            continuation.resume(Unit)
            return@runCatching
        }

        val remaining = AtomicInteger(tasks.size)
        tasks.forEach { (origin, cookieValue) ->
            manager.setCookie(origin, cookieValue) {
                if (remaining.decrementAndGet() == 0 && continuation.isActive) {
                    continuation.resume(Unit)
                }
            }
        }
    }
    if (result.isFailure && continuation.isActive) {
        continuation.resume(Unit)
    }
}

/** 后台提前把 SSO Cookie 写入系统 CookieManager，打开畅课网页时可直接加载页面。 */
internal fun prewarmTronclassWebCookiesAsync(
    cookieHeader: String,
    ssoCookiesByOrigin: Map<String, List<String>>,
) {
    runCatching {
        val manager = CookieManager.getInstance()
        manager.setAcceptCookie(true)
        ssoCookiesByOrigin.forEach { (origin, cookieList) ->
            cookieList.forEach { cookieLine -> manager.setCookie(origin, cookieLine) }
        }
        if (ssoCookiesByOrigin[TRONCLASS_WEB_ORIGIN].isNullOrEmpty()) {
            extractTronclassCookiePairs(cookieHeader).forEach { pair ->
                manager.setCookie(TRONCLASS_WEB_ORIGIN, "$pair; Path=/; Secure")
            }
        }
    }
}

/**
 * 复用畅课 WebView 实例（同账号切页只暂停、不销毁），二次进入直接保留页面状态秒开；
 * 仅在登出、换号或宿主销毁时彻底 destroy。
 */
internal class TronclassWebViewHost {
    private var cachedWebView: WebView? = null
    private var ownerUsername: String = ""
    var loadedSessionCookie: String = ""
        private set
    var hasLoadedPage: Boolean = false
        private set

    fun acquireOrCreate(
        context: Context,
        username: String,
        factory: (Context) -> WebView,
    ): Pair<WebView, Boolean> {
        val existing = cachedWebView
        if (existing != null && ownerUsername == username) {
            (existing.parent as? ViewGroup)?.removeView(existing)
            runCatching { existing.onResume() }
            return existing to hasLoadedPage
        }
        destroy()
        val created = factory(context)
        cachedWebView = created
        ownerUsername = username
        hasLoadedPage = false
        loadedSessionCookie = ""
        return created to false
    }

    fun detach(webView: WebView) {
        runCatching { webView.onPause() }
        (webView.parent as? ViewGroup)?.removeView(webView)
    }

    fun markLoaded(cookieHeader: String) {
        hasLoadedPage = true
        loadedSessionCookie = cookieHeader
    }

    fun destroy() {
        val existing = cachedWebView ?: return
        cachedWebView = null
        ownerUsername = ""
        hasLoadedPage = false
        loadedSessionCookie = ""
        runCatching {
            existing.onPause()
            (existing.parent as? ViewGroup)?.removeView(existing)
            existing.destroy()
        }
    }
}

/** 登出时清掉 WebView 侧会话，清除完成后再同步到磁盘。 */
internal fun clearTronclassWebCookies() {
    runCatching {
        val manager = CookieManager.getInstance()
        manager.removeAllCookies { manager.flush() }
    }
}

internal data class TronclassWebSessionOutcome(
    val cookieHeader: String,
    val ssoCookies: Map<String, List<String>>,
    /** 续登成功拿到新会话 Cookie：调用方据此回写应用侧会话。 */
    val refreshed: Boolean = false,
    /** 续登失败且现有会话确实进不去时的提示；空串表示一切正常或失败可静默沿用。 */
    val error: String = "",
)

/**
 * 只检查畅课首页是否要求登录。签到接口的访问状态与网页会话无关，
 * 缺少 SSO 缓存或探测失败时也可先用现有会话打开网页。
 */
internal suspend fun prepareTronclassWebSession(
    username: String,
    password: String,
    cookieHeader: String,
    canRefresh: () -> Boolean = { true },
    transport: QueryHttpTransport = tronclassWebProbeTransport,
    login: (String, String) -> LoginResult = { user, secret -> TronclassLogin().login(user, secret) },
    skipProbeIfVerified: Boolean = false,
): TronclassWebSessionOutcome {
    val keepCurrent = withContext(Dispatchers.IO) {
        TronclassWebSessionOutcome(cookieHeader, TronclassWebSessionCache.get(username))
    }
    if (username.isBlank() || password.isBlank() || !canRefresh()) return keepCurrent
    if (skipProbeIfVerified && keepCurrent.cookieHeader.isNotBlank() && keepCurrent.ssoCookies.isNotEmpty()) {
        return keepCurrent
    }
    val requiresLogin = withContext(Dispatchers.IO) { probeTronclassHtmlRequiresLogin(cookieHeader, transport) }
    if (!requiresLogin) return keepCurrent

    val recovery = ProcessSessionRecovery.coordinator
    val token = recovery.tryStartAutoLogin() ?: return keepCurrent
    return try {
        if (!canRefresh()) return keepCurrent
        val fresh = withContext(Dispatchers.IO) { login(username, password) }
        if (!recovery.accepts(token)) return keepCurrent
        check(fresh.cookieHeader.isNotBlank()) { "畅课登录未返回有效会话" }
        TronclassWebSessionOutcome(fresh.cookieHeader, fresh.ssoCookiesByOrigin, refreshed = true)
    } catch (error: Exception) {
        if (error is CancellationException) throw error
        if (!recovery.accepts(token)) return keepCurrent
        keepCurrent.copy(error = "同步校园登录态失败：${friendlyMessage(error)}，可在下方页面手动登录")
    } finally {
        recovery.finishAutoLogin(token)
    }
}

/**
 * WebView 回调的挂起登记：系统授权弹窗 / 文件选择器返回后据此回应网页；页面销毁时整体作废。
 */
private class TronclassWebPendingRequests {
    enum class CameraReason { WEB_REQUEST, FILE_CHOOSER }

    var cameraReason: CameraReason? = null
    var cameraRequest: PermissionRequest? = null
    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null
    var fileChooserMultiple = false
    var fileChooserAfterCamera: TronclassFileChooserPlan? = null
    var captureFile: File? = null
    var captureUri: Uri? = null
    var geolocationOrigin: String? = null
    var geolocationCallback: GeolocationPermissions.Callback? = null

    /** 选择器的返回值属于发起它的网页请求，等待期间拒绝重复请求。 */
    fun holdFileChooser(callback: ValueCallback<Array<Uri>>): Boolean {
        if (fileChooserCallback != null) return false
        fileChooserCallback = callback
        return true
    }

    /** 取出文件选择回调；取出后不再持有，保证只回应一次。 */
    fun takeFileChooser(): ValueCallback<Array<Uri>>? = fileChooserCallback.also { fileChooserCallback = null }

    fun discardCapture() {
        captureFile = null
        captureUri = null
    }

    /** WebView 销毁：文件回调回传取消；摄像头/定位回调随页面作废，不再触碰已销毁的 WebView。 */
    fun discardAll() {
        cameraRequest = null
        cameraReason = null
        fileChooserAfterCamera = null
        captureFile?.delete()
        discardCapture()
        takeFileChooser()?.onReceiveValue(null)
        geolocationOrigin = null
        geolocationCallback = null
    }
}

private tailrec fun Context.hostActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.hostActivity()
    else -> null
}

/**
 * 内置畅课网页：先检查校园会话，再等待 Cookie 写入 WebView 后进入畅课首页。
 * 网页需要的能力按需授权：二维码签到调相机、位置签到取定位（网页请求时才弹系统授权），
 * 交作业等 `<input type=file>` 走系统文件选择器（可拍照），附件下载交给系统下载管理。
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun TronclassRollcallPage(
    loggedIn: Boolean,
    cookieHeader: String,
    username: String = "",
    password: String = "",
    targetEvent: RollcallEvent?,
    onBack: () -> Unit,
    onOpenStatus: () -> Unit,
    /** 返回 null 表示预检期间应用会话已切换。 */
    prepareSession: suspend (username: String, password: String, cookieHeader: String) -> TronclassWebSessionOutcome?,
    webViewHost: TronclassWebViewHost? = null,
) {
    if (!loggedIn || cookieHeader.isBlank()) {
        EmptyState("请先登录", "登录后即可直接打开畅课签到页面。")
        return
    }

    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    // 入口事件只用于标题提示：签到统一落在畅课首页，且不随后台签到列表刷新而变化。
    val headerEvent = remember { targetEvent }
    var preparing by remember { mutableStateOf(true) }
    var sessionPrepared by remember(username) { mutableStateOf(false) }
    var sessionNotice by remember { mutableStateOf("") }
    var pageError by remember { mutableStateOf("") }
    var loadingProgress by remember { mutableIntStateOf(0) }
    var canGoBack by remember { mutableStateOf(false) }
    var reloadNonce by remember { mutableIntStateOf(0) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var notice by remember { mutableStateOf("") }
    var cameraDenied by remember { mutableStateOf(false) }
    var consentHost by remember { mutableStateOf("") }
    var activeSessionCookie by remember { mutableStateOf(cookieHeader) }
    activeSessionCookie = cookieHeader
    val pending = remember { TronclassWebPendingRequests() }

    fun hasPermission(permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    fun openExternal(uri: Uri) {
        val launched = runCatching { context.startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW, uri), null)) }
        if (launched.isFailure) notice = "没有可打开该链接的应用"
    }

    fun openAppPermissionSettings() {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)),
            )
        }
    }

    /** 回应当前挂起的摄像头请求（只放行摄像头）；每次只回应一个。 */
    fun resolveWebCamera(granted: Boolean) {
        val request = pending.cameraRequest
        pending.cameraRequest = null
        pending.cameraReason = null
        if (request == null) return
        if (granted) {
            cameraDenied = false
            runCatching { request.grant(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE)) }
        } else {
            runCatching { request.deny() }
        }
    }

    /** 相机拍摄目标：cacheDir 下的暂存文件经 FileProvider 暴露；顺带清理过期暂存。 */
    fun createCaptureIntent(capture: TronclassCapture): Intent? = runCatching {
        val dir = File(context.cacheDir, TRONCLASS_UPLOAD_DIR).apply { mkdirs() }
        val now = System.currentTimeMillis()
        dir.listFiles()?.filter { now - it.lastModified() > TRONCLASS_CAPTURE_TTL_MILLIS }?.forEach { it.delete() }
        val image = capture == TronclassCapture.IMAGE
        val file = File.createTempFile("capture_", if (image) ".jpg" else ".mp4", dir)
        pending.captureFile = file
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        pending.captureUri = uri
        Intent(if (image) MediaStore.ACTION_IMAGE_CAPTURE else MediaStore.ACTION_VIDEO_CAPTURE).apply {
            putExtra(MediaStore.EXTRA_OUTPUT, uri)
            clipData = ClipData.newRawUri(null, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
    }.getOrNull()

    fun buildFileChooserIntent(plan: TronclassFileChooserPlan): Intent {
        val picker = Intent(Intent.ACTION_GET_CONTENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType(plan.pickerMimeType)
        if (plan.mimeTypes.size > 1) {
            // EXTRA_MIME_TYPES 的标准类型是 String[]（Intent 文档与系统文档选择器都按此读取）。
            // 实机验证：传 ArrayList 变体会让选择器内部类型转换失败并静默放弃过滤，PDF 框也能选回 XML。
            picker.putExtra(Intent.EXTRA_MIME_TYPES, plan.mimeTypes.toTypedArray())
        }
        if (plan.allowMultiple) picker.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        val capture = if (plan.capture == TronclassCapture.NONE) null else createCaptureIntent(plan.capture)
        val chooser = Intent.createChooser(picker, if (capture == null) "选择文件" else "选择文件或拍摄")
        if (capture != null) {
            // 相机由 chooser 代为启动，URI 授权必须挂在外层 chooser 上才能传过去
            chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf(capture))
            chooser.clipData = capture.clipData
            chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
        return chooser
    }

    fun finishFileChooser(result: ActivityResult) {
        val callback = pending.takeFileChooser() ?: return
        val captureFile = pending.captureFile
        val captureUri = pending.captureUri
        pending.discardCapture()
        val clip = result.data?.clipData
        val clipUris = if (clip == null) emptyList() else (0 until clip.itemCount).mapNotNull {
            clip.getItemAt(it).uri?.toString()
        }
        val uris = resolveTronclassChosenUris(
            ok = result.resultCode == Activity.RESULT_OK,
            dataUri = result.data?.dataString,
            clipUris = clipUris,
            captureUri = captureUri?.toString(),
            captureFileReady = captureFile != null && captureFile.isFile && captureFile.length() > 0L,
            allowMultiple = pending.fileChooserMultiple,
        )
        // 没用上拍摄（改选了文件或取消）就删掉暂存文件
        if (captureFile != null && captureUri?.toString() !in uris) captureFile.delete()
        callback.onReceiveValue(uris.takeIf { it.isNotEmpty() }?.map(Uri::parse)?.toTypedArray())
    }

    val fileChooserLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        finishFileChooser(result)
    }

    fun openFileChooser(plan: TronclassFileChooserPlan) {
        pending.fileChooserMultiple = plan.allowMultiple
        val launched = runCatching { fileChooserLauncher.launch(buildFileChooserIntent(plan)) }
        if (launched.isFailure) {
            pending.captureFile?.delete()
            pending.discardCapture()
            pending.takeFileChooser()?.onReceiveValue(null)
            notice = "无法打开系统文件选择器"
        }
    }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        // 任一原因被拒都提示（含「不再询问」时系统直接自动拒绝的情况）；提示条里点「去授权」再次申请时
        // 没有挂起的网页请求，只需更新提示
        if (pending.cameraReason != null) cameraDenied = !granted
        when (pending.cameraReason) {
            TronclassWebPendingRequests.CameraReason.FILE_CHOOSER -> {
                pending.cameraReason = null
                val plan = pending.fileChooserAfterCamera
                pending.fileChooserAfterCamera = null
                // 拒绝相机就退回纯文件选择器（仍可选相册里的照片）
                if (plan != null) openFileChooser(if (granted) plan else plan.copy(capture = TronclassCapture.NONE))
            }
            TronclassWebPendingRequests.CameraReason.WEB_REQUEST -> {
                resolveWebCamera(granted)
            }
            // 提示条上的「去授权」：没有挂起的网页请求，授权成功就收起提示
            null -> if (granted) cameraDenied = false
        }
    }

    val locationPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        val callback = pending.geolocationCallback
        val origin = pending.geolocationOrigin
        pending.geolocationOrigin = null
        pending.geolocationCallback = null
        if (callback == null) return@rememberLauncherForActivityResult
        val granted = result[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            result[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if (!granted) notice = "未授予定位权限，位置签到可能无法定位"
        callback.invoke(origin, granted, false)
    }

    fun requestWebCamera(webView: WebView, request: PermissionRequest) {
        if (BuildConfig.DEBUG) {
            val topLevelOrigin = webView.url?.let { cameraOriginLabel(Uri.parse(it)) } ?: "unknown"
            Log.i(
                CAMERA_DIAGNOSTICS_TAG,
                "camera_permission_request origin=${cameraOriginLabel(request.origin)} top_level=$topLevelOrigin resources=${request.resources.sorted().joinToString()}",
            )
        }
        if (pending.cameraRequest != null || pending.cameraReason != null) {
            if (pending.cameraRequest !== request) request.deny()
            return
        }
        val origin = request.origin
        val originHost = origin?.host
        val systemCameraGranted = hasPermission(Manifest.permission.CAMERA)
        val decision = decideTronclassCameraRequest(
            requestsVideo = PermissionRequest.RESOURCE_VIDEO_CAPTURE in request.resources,
            originScheme = origin?.scheme,
            originHost = originHost,
            topLevelHost = tronclassUrlHost(webView.url),
            systemPermissionGranted = systemCameraGranted,
        )
        if (BuildConfig.DEBUG) {
            Log.i(CAMERA_DIAGNOSTICS_TAG, "camera_permission_decision decision=$decision system_camera_granted=$systemCameraGranted")
        }
        pending.cameraRequest = request
        when (decision) {
            TronclassCameraDecision.GRANT -> resolveWebCamera(true)
            TronclassCameraDecision.DENY -> resolveWebCamera(false)
            TronclassCameraDecision.ASK_SYSTEM -> {
                pending.cameraReason = TronclassWebPendingRequests.CameraReason.WEB_REQUEST
                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            }
            TronclassCameraDecision.ASK_USER ->
                // 请求来源缺主机名时无从让用户确认，直接拒绝
                if (originHost.isNullOrBlank()) resolveWebCamera(false) else consentHost = originHost
        }
    }

    fun requestGeolocation(origin: String?, callback: GeolocationPermissions.Callback?) {
        if (callback == null) return
        val allowed = tronclassUrlScheme(origin) == "https" && isAllowedTronclassHost(tronclassUrlHost(origin))
        val ready = hasPermission(Manifest.permission.ACCESS_FINE_LOCATION) ||
            hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
        when {
            !allowed || pending.geolocationCallback != null -> callback.invoke(origin, false, false)
            ready -> callback.invoke(origin, true, false)
            else -> {
                pending.geolocationOrigin = origin
                pending.geolocationCallback = callback
                locationPermissionLauncher.launch(TRONCLASS_LOCATION_PERMISSIONS)
            }
        }
    }

    fun requestFileChooser(params: WebChromeClient.FileChooserParams, callback: ValueCallback<Array<Uri>>) {
        if (!pending.holdFileChooser(callback)) {
            callback.onReceiveValue(null)
            return
        }
        val plan = planTronclassFileChooser(
            acceptTypes = params.acceptTypes,
            allowMultiple = params.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE,
            captureEnabled = params.isCaptureEnabled,
        ) { extension ->
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
        }
        val cameraReady = hasPermission(Manifest.permission.CAMERA)
        when {
            // 只有页面明确要求拍摄（accept 仅图片/视频且带 capture）才申请相机；否则只选已有文件
            plan.capture == TronclassCapture.NONE || cameraReady -> openFileChooser(plan)
            pending.cameraRequest != null || pending.cameraReason != null ->
                openFileChooser(plan.copy(capture = TronclassCapture.NONE))
            else -> {
                pending.cameraReason = TronclassWebPendingRequests.CameraReason.FILE_CHOOSER
                pending.fileChooserAfterCamera = plan
                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            }
        }
    }

    /** 附件下载交给系统下载管理：带上 WebView 的会话 Cookie 与 UA，登录态附件也能下。 */
    fun downloadFile(url: String, userAgent: String?, contentDisposition: String?, mimeType: String?) {
        val scheme = tronclassUrlScheme(url)
        if (scheme != "https" || !isAllowedTronclassHost(tronclassUrlHost(url))) {
            notice = "该链接无法在应用内下载"
            return
        }
        val fileName = ensureDownloadFileExtension(tronclassDownloadFileName(url, contentDisposition), mimeType) {
            MimeTypeMap.getSingleton().getExtensionFromMimeType(it)
        }
        val started = runCatching {
            val request = DownloadManager.Request(Uri.parse(url))
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setAllowedOverMetered(true)
                .setAllowedOverRoaming(true)
            CookieManager.getInstance().getCookie(url)?.takeIf { it.isNotBlank() }?.let { request.addRequestHeader("Cookie", it) }
            request.addRequestHeader("User-Agent", userAgent ?: WebSettings.getDefaultUserAgent(context))
            webViewRef?.url?.takeIf { it.isNotBlank() }?.let { request.addRequestHeader("Referer", it) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                // Android 10 起「下载」目录由系统下载管理经 MediaStore 写入，无需存储权限；
                // 个别 ROM 公共目录不可用时退回应用专属目录，不让下载直接失败
                runCatching {
                    @Suppress("DEPRECATION")
                    request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
                }.onFailure {
                    request.setDestinationInExternalFilesDir(context, Environment.DIRECTORY_DOWNLOADS, fileName)
                }
            } else {
                // Android 8/9 写公共目录需要已废弃的存储权限，改放应用专属目录
                request.setDestinationInExternalFilesDir(context, Environment.DIRECTORY_DOWNLOADS, fileName)
            }
            context.getSystemService(DownloadManager::class.java)?.enqueue(request)
        }
        notice = if (started.getOrNull() == null) {
            "下载发起失败，请改用浏览器"
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            "已加入系统下载队列，可在通知栏查看进度"
        } else {
            "已开始下载，保存于本应用的 Download 目录"
        }
    }

    BackHandler {
        val currentWebView = webViewRef
        if (sessionPrepared && currentWebView?.canGoBack() == true) currentWebView.goBack() else onBack()
    }

    // 随宿主生命周期暂停/恢复网页（摄像头取流、定位、动画），退到后台后摄像头不被网页继续占用
    DisposableEffect(lifecycleOwner, webViewRef) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> webViewRef?.onResume()
                Lifecycle.Event.ON_STOP -> webViewRef?.onPause()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(notice) {
        if (notice.isNotBlank()) {
            delay(2500L)
            notice = ""
        }
    }

    LaunchedEffect(username, reloadNonce) {
        // WebView 在首帧布局时才创建。若把它当 key，首次启动时 key 仍是 null，下一帧它出现就会把本协程
        // 重启一次——会话预检/续登因此跑两遍，最坏情况背靠背两次 CAS 登录。这里改为等它就绪，只跑一遍。
        val wv = snapshotFlow { webViewRef }.filterNotNull().first()
        if (reloadNonce == 0 &&
            webViewHost != null &&
            webViewHost.hasLoadedPage &&
            webViewHost.loadedSessionCookie.isNotBlank() &&
            webViewHost.loadedSessionCookie == activeSessionCookie
        ) {
            sessionPrepared = true
            preparing = false
            canGoBack = wv.canGoBack()
            return@LaunchedEffect
        }
        preparing = true
        sessionPrepared = false
        sessionNotice = ""
        pageError = ""
        val outcome = prepareSession(username, password, cookieHeader)
        ensureActive()
        if (outcome == null) {
            preparing = false
            pageError = "登录状态已变化，请重新连接畅课"
            return@LaunchedEffect
        }
        activeSessionCookie = outcome.cookieHeader
        sessionNotice = outcome.error

        // 个别 ROM 上 Cookie 写入回调可能不返回：超时后照常加载，不让页面一直停在「同步会话」
        withTimeoutOrNull(3_000L) { syncTronclassWebCookiesAsync(outcome.cookieHeader, outcome.ssoCookies, wv) }
        sessionPrepared = true
        preparing = false
        // 首次进入落畅课首页；点「刷新」原样重载当前页，停在登录/认证页则重新落首页
        val current = if (reloadNonce > 0) tronclassRestorableUrl(wv.url) else null
        if (current != null) wv.reload() else wv.loadUrl(TRONCLASS_HOME_URL)
    }

    if (consentHost.isNotBlank()) {
        AlertDialog(
            onDismissRequest = {
                consentHost = ""
                resolveWebCamera(false)
            },
            title = { Text("允许使用相机？") },
            text = {
                Text("畅课内嵌的第三方页面（$consentHost）请求使用相机。只有在你刚点击了扫码或拍摄时才应允许。")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        consentHost = ""
                        if (hasPermission(Manifest.permission.CAMERA)) {
                            resolveWebCamera(true)
                        } else {
                            pending.cameraReason = TronclassWebPendingRequests.CameraReason.WEB_REQUEST
                            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                        }
                    },
                ) { Text("允许") }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        consentHost = ""
                        resolveWebCamera(false)
                    },
                ) { Text("拒绝") }
            },
        )
    }

    val headerTitle = headerEvent?.courseTitle?.takeIf { it.isNotBlank() } ?: "畅课网页"
    val headerSubtitle = when {
        headerEvent == null -> "在畅课首页打开课程即可签到"
        headerEvent.type.isNotBlank() && headerEvent.teacher.isNotBlank() ->
            "进行中：${headerEvent.type} · 发起人：${headerEvent.teacher} · 请在首页点进该课程签到"
        headerEvent.type.isNotBlank() -> "进行中：${headerEvent.type} · 请在首页点进该课程签到"
        else -> "请在畅课首页点进「${headerEvent.courseTitle}」完成签到"
    }
    val surfaceShape = RoundedCornerShape(14.dp)

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        // 顶部信息栏分两行：标题 + 网页内导航（上页 / 首页 / 刷新）一行，副文案 + 「详情」（去签到情况页）一行。
        // 四个按钮和副文案挤在同一行时，320dp 宽的屏幕会把标题压成「畅课…」并裁掉「详情」（实机验证）。
        Surface(
            color = MaterialTheme.colorScheme.surface,
            shape = surfaceShape,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Text(
                        headerTitle,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (canGoBack) {
                        TronclassHeaderAction("‹ 上页", enabled = sessionPrepared) { webViewRef?.goBack() }
                    }
                    TronclassHeaderAction("首页", enabled = sessionPrepared) { webViewRef?.loadUrl(TRONCLASS_HOME_URL) }
                    TronclassHeaderAction("刷新", enabled = !preparing) {
                        MainSessionFreshness.clear()
                        reloadNonce++
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    headerEvent?.type?.takeIf { it.isNotBlank() }?.let { type ->
                        PreviewBadge(type, PreviewBadgeTone.BLUE)
                    }
                    Text(
                        headerSubtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    TronclassHeaderAction("详情 ›", outlined = false) { onOpenStatus() }
                }
            }
        }

        // 相机被拒：二维码签到调不起摄像头，给出可操作的授权入口（用户点了「关闭」才隐藏）
        if (cameraDenied) {
            Surface(
                color = themeSoftAmber(),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(start = 12.dp, end = 2.dp, top = 2.dp, bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "未授予相机权限，无法扫码或拍照",
                        style = MaterialTheme.typography.bodySmall,
                        color = themeOnAmber(),
                        maxLines = 2,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = {
                            // 曾拒绝但未「永久拒绝」可再弹系统授权；否则只能去应用设置里手动开
                            val activity = context.hostActivity()
                            if (activity != null && activity.shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
                                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                            } else {
                                openAppPermissionSettings()
                            }
                        },
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        Text("去授权", style = MaterialTheme.typography.labelMedium)
                    }
                    TextButton(
                        onClick = { cameraDenied = false },
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        Text("关闭", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }

        // 畅课 WebView 主体容器：最大化展示面积，并对齐圆角裁切与加载/错误兜底
        Surface(
            color = MaterialTheme.colorScheme.surface,
            shape = surfaceShape,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .clip(surfaceShape),
        ) {
            Column(Modifier.fillMaxSize()) {
                if (preparing || loadingProgress in 1..99) {
                    LinearProgressIndicator(
                        progress = { if (preparing) 0.22f else loadingProgress / 100f },
                        modifier = Modifier.fillMaxWidth().height(2.dp),
                    )
                }
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { viewContext ->
                            val buildWebView: (Context) -> WebView = { ctx ->
                                WebView(ctx).also { created ->
                                    if (BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true)
                                    created.settings.javaScriptEnabled = true
                                    created.settings.domStorageEnabled = true
                                    created.settings.cacheMode = WebSettings.LOAD_DEFAULT
                                    created.settings.javaScriptCanOpenWindowsAutomatically = true
                                    created.settings.useWideViewPort = true
                                    created.settings.loadWithOverviewMode = true
                                    created.settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                    created.settings.userAgentString = sanitizeWebViewUserAgent(created.settings.userAgentString)
                                    registerTronclassCameraEnhancement(created)
                                }
                            }
                            val acquired = webViewHost?.acquireOrCreate(viewContext, username, buildWebView)?.first
                                ?: buildWebView(viewContext)
                            acquired.also { webView ->
                                webView.webViewClient = object : WebViewClient() {
                                    override fun shouldOverrideUrlLoading(
                                        view: WebView?,
                                        request: WebResourceRequest?,
                                    ): Boolean {
                                        val uri = request?.url ?: return true
                                        return when (decideTronclassNavigation(uri.toString(), request.isForMainFrame)) {
                                            TronclassNavigation.LOAD -> false
                                            TronclassNavigation.EXTERNAL -> {
                                                // 只响应点击及其后续跳转：脚本自发放出的外链不替用户拉起浏览器
                                                if (request.isForMainFrame && (request.hasGesture() || request.isRedirect)) {
                                                    openExternal(uri)
                                                }
                                                true
                                            }
                                            TronclassNavigation.BLOCK -> true
                                        }
                                    }

                                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                        pageError = ""
                                    }

                                    override fun onPageFinished(view: WebView?, url: String?) {
                                        canGoBack = view?.canGoBack() == true
                                        if (shouldEnhanceTronclassCamera(url)) {
                                            if (view?.let(::requiresCameraEnhancementFallback) == true) {
                                                injectTronclassCameraEnhancement(view)
                                            }
                                            // 主站会跳转到移动端；两处完成加载后都保留当前页，切页回来不重复预检。
                                            webViewHost?.markLoaded(activeSessionCookie)
                                        }
                                    }

                                    // 站内单页路由（pushState / hash）不触发 onPageFinished，返回键状态在这里同步
                                    override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                                        canGoBack = view?.canGoBack() == true
                                    }

                                    override fun onReceivedError(
                                        view: WebView?,
                                        request: WebResourceRequest?,
                                        error: WebResourceError?,
                                    ) {
                                        if (request?.isForMainFrame == true) {
                                            pageError = "页面加载失败（${error?.description ?: "请检查网络"}）"
                                        }
                                    }
                                }
                                webView.webChromeClient = object : WebChromeClient() {
                                    override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                        loadingProgress = newProgress
                                    }

                                    override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                                        val text = message.message()
                                        if (BuildConfig.DEBUG && text.startsWith(CAMERA_DIAGNOSTICS_CONSOLE_PREFIX)) {
                                            Log.i(CAMERA_DIAGNOSTICS_TAG, text.take(1200))
                                        }
                                        return super.onConsoleMessage(message)
                                    }

                                    override fun onPermissionRequest(request: PermissionRequest) {
                                        requestWebCamera(webView, request)
                                    }

                                    override fun onPermissionRequestCanceled(request: PermissionRequest) {
                                        if (pending.cameraRequest === request) {
                                            pending.cameraRequest = null
                                            consentHost = ""
                                            // 系统授权弹窗可能仍在等待结果；保留 cameraReason 占位，避免新请求接走旧结果。
                                        }
                                    }

                                    override fun onGeolocationPermissionsShowPrompt(
                                        origin: String?,
                                        callback: GeolocationPermissions.Callback?,
                                    ) {
                                        requestGeolocation(origin, callback)
                                    }

                                    override fun onGeolocationPermissionsHidePrompt() {
                                        pending.geolocationOrigin = null
                                        pending.geolocationCallback = null
                                    }

                                    override fun onShowFileChooser(
                                        view: WebView?,
                                        filePathCallback: ValueCallback<Array<Uri>>?,
                                        fileChooserParams: WebChromeClient.FileChooserParams?,
                                    ): Boolean {
                                        val callback = filePathCallback ?: return false
                                        if (fileChooserParams == null) {
                                            callback.onReceiveValue(null)
                                            return true
                                        }
                                        requestFileChooser(fileChooserParams, callback)
                                        return true
                                    }
                                }
                                webView.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
                                    downloadFile(url, userAgent, contentDisposition, mimeType)
                                }
                                webViewRef = webView
                            }
                        },
                        onRelease = { webView ->
                            pending.discardAll()
                            webViewRef = null
                            if (webViewHost != null) {
                                webViewHost.detach(webView)
                            } else {
                                webView.destroy()
                            }
                        },
                    )
                    if (preparing) {
                        Surface(
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            Column(
                                modifier = Modifier.fillMaxSize().padding(24.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(28.dp),
                                    strokeWidth = 2.5.dp,
                                    color = themePrimary(),
                                )
                                Text(
                                    "正在同步校园会话并加载畅课…",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    } else if (pageError.isNotBlank()) {
                        Surface(
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.98f),
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            Column(
                                modifier = Modifier.fillMaxSize().padding(24.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Text(
                                    pageError,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = themeWarning(),
                                    textAlign = TextAlign.Center,
                                )
                                Button(
                                    onClick = { reloadNonce++ },
                                    shape = RoundedCornerShape(999.dp),
                                ) {
                                    Text("重新连接畅课")
                                }
                            }
                        }
                    }
                    // 不遮挡网页的提示条：续登失败 / 下载状态 / 定位被拒
                    val banner = notice.ifBlank { sessionNotice }
                    if (!preparing && banner.isNotBlank()) {
                        Surface(
                            color = themeSoftAmber(),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(10.dp),
                        ) {
                            Text(
                                banner,
                                style = MaterialTheme.typography.bodySmall,
                                color = themeOnAmber(),
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 顶栏轻量操作按钮：比标准按钮更紧凑，四个并排时也能给标题留出位置。 */
@Composable
private fun TronclassHeaderAction(label: String, outlined: Boolean = true, enabled: Boolean = true, onClick: () -> Unit) {
    if (outlined) {
        OutlinedButton(
            onClick = onClick,
            enabled = enabled,
            shape = RoundedCornerShape(999.dp),
            modifier = Modifier.defaultMinSize(minWidth = 1.dp, minHeight = 32.dp),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
        ) {
            Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1)
        }
    } else {
        TextButton(
            onClick = onClick,
            enabled = enabled,
            modifier = Modifier.defaultMinSize(minWidth = 1.dp, minHeight = 32.dp),
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
        ) {
            Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1)
        }
    }
}
