package com.xmu.assistant

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 畅课内嵌网页能力的接线契约。纯决策逻辑由 TronclassWebPolicyTest 覆盖；权限声明、
 * 系统回调与存储通道这类 Android 接线无法在 JVM 上执行，这里以源码锚定防回退——
 * 任何一环缺失，对应能力都会静默失效（扫不了码 / 传不了文件 / 反复 CAS 登录）。
 */
class TronclassWebWiringSourceContractTest {
    private fun source(relativePath: String): String {
        val file = sequenceOf(File(relativePath), File("app", relativePath), File("android/app", relativePath))
            .firstOrNull(File::isFile)
        return checkNotNull(file) { "source file not found: $relativePath" }.readText()
    }

    private val page by lazy { source("src/main/java/com/xmu/assistant/TronclassWebViewPage.kt") }

    private fun count(text: String, needle: String): Int = Regex(Regex.escape(needle)).findAll(text).count()

    @Test
    fun `manifest declares camera and location so webview can request them on demand`() {
        val manifest = source("src/main/AndroidManifest.xml")
        // 不声明 CAMERA，WebView 对 getUserMedia 一律失败 → 二维码签到无法扫码
        assertTrue("android.permission.CAMERA" in manifest)
        assertTrue("无摄像头设备仍须可安装", "android.hardware.camera" in manifest && "android:required=\"false\"" in manifest)
        assertTrue("android.permission.ACCESS_COARSE_LOCATION" in manifest)
        assertTrue("android.permission.ACCESS_FINE_LOCATION" in manifest)
    }

    @Test
    fun `file provider exposes the web upload capture directory`() {
        assertTrue(source("src/main/res/xml/file_paths.xml").contains("tronclass_uploads"))
        assertTrue(page.contains("FileProvider.getUriForFile"))
    }

    @Test
    fun `webview wires camera consent file chooser geolocation and downloads`() {
        // 默认 WebChromeClient 会拒绝网页的权限请求
        assertTrue(page.contains("override fun onPermissionRequest("))
        assertTrue(page.contains("PermissionRequest.RESOURCE_VIDEO_CAPTURE"))
        assertTrue(page.contains("ActivityResultContracts.RequestPermission"))
        // 默认不实现 onShowFileChooser 时 <input type=file> 点击无任何反应
        assertTrue(page.contains("override fun onShowFileChooser("))
        assertTrue(page.contains("ActivityResultContracts.StartActivityForResult"))
        assertTrue(page.contains("MediaStore.ACTION_IMAGE_CAPTURE"))
        // 实机（API 35）验证：EXTRA_MIME_TYPES 放 ArrayList 时系统选择器按 String[] 读取会类型转换失败，
        // 静默放弃过滤 → 只收 PDF 的作业框能选回 XML；必须用 putExtra(String[])
        assertTrue(page.contains("putExtra(Intent.EXTRA_MIME_TYPES, plan.mimeTypes.toTypedArray())"))
        assertFalse("EXTRA_MIME_TYPES must be a String[]", page.contains("putStringArrayListExtra(Intent.EXTRA_MIME_TYPES"))
        assertTrue(page.contains("override fun onGeolocationPermissionsShowPrompt("))
        assertTrue(page.contains("TRONCLASS_LOCATION_PERMISSIONS"))
        assertTrue(page.contains("webView.setDownloadListener"))
        assertTrue(page.contains("DownloadManager.Request"))
        // 续登探测全部在 IO 线程；WebView 销毁交给 onRelease
        assertTrue(page.contains("suspend fun prepareTronclassWebSession("))
        assertTrue(page.contains("withContext(Dispatchers.IO)"))
        assertTrue(page.contains("onRelease = {"))
        // WebView 在首帧布局后才创建：会话预检必须等它就绪，而不是以它作 key（会重启并跑两遍）
        assertFalse("LaunchedEffect must not key on webViewRef", Regex("""LaunchedEffect\([^)]*webViewRef""").containsMatchIn(page))
        assertTrue(page.contains("snapshotFlow { webViewRef }.filterNotNull().first()"))
    }

    @Test
    fun `camera enhancement asset is registered before site scripts with a trusted origin and fallback`() {
        val script = source("src/main/assets/tronclass_camera_enhancement.js")
        assertTrue(page.contains("shouldEnhanceTronclassCamera(url)"))
        assertTrue(page.contains("assets.open(TRONCLASS_CAMERA_ENHANCEMENT_ASSET)"))
        val webViewBuild = page.substringAfter("val buildWebView").substringBefore("val acquired")
        assertTrue(webViewBuild.contains("registerTronclassCameraEnhancement(created)"))
        assertTrue(page.contains("WebViewCompat.addDocumentStartJavaScript"))
        assertTrue(page.contains("WebViewFeature.DOCUMENT_START_SCRIPT"))
        assertTrue(page.contains("WebViewCompat.addDocumentStartJavaScript(webView, script, TRONCLASS_CAMERA_ORIGINS)"))
        assertTrue(page.contains("view?.let(::requiresCameraEnhancementFallback) == true"))
        assertTrue(script.contains("!TRUSTED_ORIGINS.has(location.origin)"))
        assertTrue(script.contains("new Set([\"https://lnt.xmu.edu.cn\", \"https://c-mobile.xmu.edu.cn\"])"))
        // JS 的入口、画质降级、缩放读回及生命周期由真实执行资产的 Node 测试覆盖。
    }

    @Test
    fun `camera diagnostics are debug-only and capture sanitized runtime facts`() {
        val script = source("src/main/assets/tronclass_camera_enhancement.js")
        assertTrue(page.contains("if (BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true)"))
        assertTrue(page.contains("private const val CAMERA_DIAGNOSTICS_FLAG"))
        assertTrue(page.contains("text.startsWith(CAMERA_DIAGNOSTICS_CONSOLE_PREFIX)"))
        assertTrue(page.contains("request.origin"))
        assertTrue(page.contains("cameraOriginLabel(request.origin)"))
        assertTrue(script.contains("window.__XMU_CAMERA_DIAGNOSTICS__ === true"))
        assertTrue(script.contains("\"get_user_media\""))
        assertTrue(script.contains("zoom_control_ready"))
        assertTrue(script.contains("track.getSettings()"))
        assertTrue(script.contains("track.getCapabilities()"))
        // 镜头选择需要读取设备标识；实际日志不泄漏标识由 Node 诊断回归验证。
        val snapshot = script.substringAfter("function trackSnapshot(track)").substringBefore("function summarizeCameraError")
        assertFalse("camera snapshots must not log device identifiers", snapshot.contains("deviceId"))
    }

    @Test
    fun `sign-in page no longer deep links into a course`() {
        val policy = source("src/main/java/com/xmu/assistant/TronclassWebPolicy.kt")
        assertFalse("/course/" in page)
        assertFalse("/course/" in policy)
        assertTrue(page.contains("wv.loadUrl(TRONCLASS_HOME_URL)"))
    }

    @Test
    fun `every login path feeds the web session cache and logout clears webview cookies`() {
        val main = source("src/main/java/com/xmu/assistant/MainActivity.kt")
        val homeActions = source("src/main/java/com/xmu/assistant/HomeActions.kt")
        // 自动恢复登录成功后不回填缓存，用户接着打开畅课网页会再登录一次（背靠背 CAS）
        val manualLogin = homeActions.substringBefore("fun onLogout(")
        listOf("MainActivity" to main, "HomeActions" to manualLogin).forEach { (name, text) ->
            val logins = count(text, "TronclassLogin().login(")
            assertTrue("$name must call TronclassLogin", logins > 0)
            assertEquals("$name: each TronclassLogin().login success must update TronclassWebSessionCache", logins, count(text, "TronclassWebSessionCache.update("))
        }
        assertTrue(main.contains("TronclassWebSessionCache.attach("))
        val logout = homeActions.substringAfter("fun onLogout(").substringBefore("suspend fun prepareWebSession(")
        val clearSession = main.substringAfter("fun clearLoggedOutUi(").substringBefore("fun invalidateMainSessionUi(")
        assertTrue("clearLoggedOutUi()" in logout)
        assertTrue("clearTronclassWebCookies()" in clearSession)
        val refresh = homeActions.substringAfter("suspend fun prepareWebSession(").substringBefore("fun onStopMonitor(")
        assertTrue("TronclassWebSessionCache.update(" in refresh && "sessionEpoch.isCurrent(session)" in refresh)
        // 畅课网页页必须读响应式 Cookie，而不是 settings 里不触发重组的快照
        assertFalse("cookieHeader = settings.cookieHeader" in source("src/main/java/com/xmu/assistant/MainScreen.kt"))
    }
}
