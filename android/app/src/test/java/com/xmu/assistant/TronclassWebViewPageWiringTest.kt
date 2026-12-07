package com.xmu.assistant

import android.Manifest
import android.app.Activity
import android.app.DownloadManager
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import java.util.ArrayDeque
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * 把真实的畅课网页页渲染出来，再从 WebView 的 Shadow 里取出各回调「打进去」，在 JVM 上验证接线：
 * 落地地址、文件选择器的启动与回传、刷新/首页、附件下载、外链、定位授权。不访问网络。
 * 决策逻辑本身由 TronclassWebPolicyTest 覆盖；摄像头权限请求（PermissionRequest 无法在 JVM 构造）
 * 只覆盖到决策层。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TronclassWebViewPageWiringTest {
    // 需要拿到宿主 Activity：模拟系统授权弹窗 / 文件选择器的返回结果
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    private var prepareCalls = 0
    private val event = RollcallEvent("r1", "大学英语", "张老师", "二维码签到", "进行中", courseId = "12345")

    private fun showPage(
        outcome: TronclassWebSessionOutcome? = TronclassWebSessionOutcome("session=abc", emptyMap()),
        host: TronclassWebViewHost? = null,
        visible: () -> Boolean = { true },
    ): WebView {
        prepareCalls = 0
        composeRule.setContent {
            XmuMobileTheme {
                if (visible()) TronclassRollcallPage(
                    loggedIn = true,
                    cookieHeader = "session=abc",
                    username = "stu",
                    password = "pw",
                    targetEvent = event,
                    onBack = {},
                    onOpenStatus = {},
                    prepareSession = { _, _, _ ->
                        prepareCalls += 1
                        outcome
                    },
                    webViewHost = host,
                )
            }
        }
        composeRule.waitForIdle()
        return findWebView()
    }

    private fun findWebView(): WebView {
        val pending = ArrayDeque<View>()
        pending += composeRule.activity.window.decorView
        while (pending.isNotEmpty()) {
            val view = pending.removeFirst()
            if (view is WebView) return view
            if (view is ViewGroup) repeat(view.childCount) { pending += view.getChildAt(it) }
        }
        error("畅课 WebView 未挂载到视图树")
    }

    private fun chooserParams(accept: Array<String>, multiple: Boolean = false, capture: Boolean = false) =
        object : WebChromeClient.FileChooserParams() {
            override fun getAcceptTypes(): Array<String> = accept
            override fun getMode(): Int = if (multiple) MODE_OPEN_MULTIPLE else MODE_OPEN
            override fun isCaptureEnabled(): Boolean = capture
            override fun getTitle(): CharSequence? = null
            override fun getFilenameHint(): String? = null
            override fun createIntent(): Intent = Intent(Intent.ACTION_GET_CONTENT).setType("*/*")
        }

    @Suppress("DEPRECATION")
    private fun Intent.pickerIntent(): Intent? = getParcelableExtra(Intent.EXTRA_INTENT)

    /** 节点的布局尺寸与可见尺寸一致（没被父容器裁掉），且不出屏幕。 */
    private fun assertFullyVisible(label: String) {
        val node = composeRule.onNodeWithText(label).fetchSemanticsNode()
        val laidOut = node.boundsInRoot
        val visible = node.boundsInWindow
        val root = composeRule.onRoot().fetchSemanticsNode().boundsInRoot
        assertTrue(
            "「$label」被裁切或出屏：布局 $laidOut，可见 $visible，屏幕 $root",
            visible.width >= laidOut.width - 1f && visible.height >= laidOut.height - 1f &&
                laidOut.left >= root.left && laidOut.right <= root.right,
        )
    }

    private fun assertNotTruncated(label: String) {
        val layouts = mutableListOf<TextLayoutResult>()
        composeRule.onNodeWithText(label, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertTrue("「$label」被截断", layouts.isNotEmpty() && layouts.none { it.hasVisualOverflow })
    }

    private fun navigationRequest(url: String, mainFrame: Boolean, gesture: Boolean = false) =
        object : WebResourceRequest {
            override fun getUrl(): Uri = Uri.parse(url)
            override fun isForMainFrame(): Boolean = mainFrame
            override fun isRedirect(): Boolean = false
            override fun hasGesture(): Boolean = gesture
            override fun getMethod(): String = "GET"
            override fun getRequestHeaders(): Map<String, String> = emptyMap()
        }

    @Test
    fun `signed-in page lands on the tronclass home even when opened for a specific course`() {
        val webView = showPage()

        // 用户反馈：从「打开畅课签到」进来不应直达课程详情页
        assertEquals("https://lnt.xmu.edu.cn/user/index#/", shadowOf(webView).lastLoadedUrl)
        // WebView 在首帧布局后才创建：会话预检只能跑一遍（跑两遍最坏会背靠背两次 CAS 登录）
        assertEquals(1, prepareCalls)
        // 标题仍提示是哪门课在签到，方便在首页里找课
        composeRule.onNodeWithText("大学英语").assertExists()
        composeRule.onNodeWithText("二维码签到").assertExists()
    }

    @Test
    fun `a loaded mobile page survives leaving and returning without another preflight`() {
        val host = TronclassWebViewHost()
        val visible = mutableStateOf(true)
        val webView = showPage(host = host, visible = { visible.value })
        val mobilePage = "https://c-mobile.xmu.edu.cn/home"
        composeRule.runOnIdle {
            webView.loadUrl(mobilePage)
            shadowOf(webView).webViewClient.onPageFinished(webView, mobilePage)
        }
        assertTrue(host.hasLoadedPage)
        assertEquals("session=abc", host.loadedSessionCookie)
        composeRule.runOnIdle { visible.value = false }
        composeRule.waitForIdle()
        composeRule.runOnIdle { visible.value = true }
        composeRule.waitForIdle()
        assertSame(webView, findWebView())
        assertEquals(mobilePage, shadowOf(webView).lastLoadedUrl)
        assertEquals(1, prepareCalls)
    }

    @Test
    fun `only trusted completed content pages enable webview reuse`() {
        val host = TronclassWebViewHost()
        val webView = showPage(host = host)
        val client = shadowOf(webView).webViewClient
        composeRule.runOnIdle {
            listOf(
                "https://lnt.xmu.edu.cn/login",
                "https://c-mobile.xmu.edu.cn/login",
                "https://c-mobile.xmu.edu.cn/#/login",
                "http://c-mobile.xmu.edu.cn/home",
                "https://c-mobile.xmu.edu.cn:8443/home",
                "https://c-mobile.xmu.edu.cn.evil.example/home",
            ).forEach { url ->
                client.onPageFinished(webView, url)
                assertFalse("must not cache $url as a loaded campus page", host.hasLoadedPage)
            }
            client.onPageFinished(webView, "https://lnt.xmu.edu.cn/user/index#/")
            assertTrue(host.hasLoadedPage)
        }
    }

    @Test
    fun `re-login loads the page with the fresh session cookie`() {
        showPage(outcome = TronclassWebSessionOutcome("session=fresh", emptyMap(), refreshed = true))
        assertEquals("session=fresh", CookieManager.getInstance().getCookie(TRONCLASS_WEB_ORIGIN))
        assertEquals(1, prepareCalls)
    }

    @Test
    fun `a session change during preflight stops the webview from loading stale cookies`() {
        val webView = showPage(outcome = null)
        assertNull(shadowOf(webView).lastLoadedUrl)
        composeRule.onNodeWithText("登录状态已变化，请重新连接畅课").assertExists()
        composeRule.onNodeWithText("首页").assertIsNotEnabled()
    }

    @Test
    fun `failed re-login is explained on a banner while the page still loads`() {
        val webView = showPage(
            outcome = TronclassWebSessionOutcome("session=abc", emptyMap(), error = "同步校园登录态失败：密码可能不正确，可在下方页面手动登录"),
        )
        // 不再用遮罩挡住网页：用户仍可在网页里手动登录
        assertEquals("https://lnt.xmu.edu.cn/user/index#/", shadowOf(webView).lastLoadedUrl)
        composeRule.onNodeWithText("同步校园登录态失败：密码可能不正确，可在下方页面手动登录").assertExists()
    }

    @Test
    fun `file input opens the system picker and returns the chosen file to the page`() {
        val webView = showPage()
        val received = mutableListOf<Array<Uri>?>()
        val callback = ValueCallback<Array<Uri>> { received += it }

        val handled = shadowOf(webView).webChromeClient.onShowFileChooser(
            webView,
            callback,
            chooserParams(arrayOf("application/pdf", "image/png"), multiple = true),
        )
        assertTrue("未处理文件选择请求时 <input type=file> 点击无任何反应", handled)
        val chooser = shadowOf(composeRule.activity).nextStartedActivityForResult.intent
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val picker = requireNotNull(chooser.pickerIntent())
        assertEquals(Intent.ACTION_GET_CONTENT, picker.action)
        assertEquals("*/*", picker.type)
        // EXTRA_MIME_TYPES 必须是 String[]：系统文档选择器按此读取（实机验证，ArrayList 变体会让过滤静默失效）
        assertEquals(listOf("application/pdf", "image/png"), picker.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)?.toList())
        assertTrue(picker.getStringArrayListExtra(Intent.EXTRA_MIME_TYPES) == null)
        assertTrue(picker.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false))
        // 未要求拍摄且未授权相机：不附带相机选项
        assertNull(chooser.getParcelableArrayExtra(Intent.EXTRA_INITIAL_INTENTS))

        // 用户在系统选择器里选了文件
        val chosen = Intent().apply {
            clipData = ClipData.newPlainText("selection", "no URI").apply {
                addItem(ClipData.Item(Uri.parse("content://downloads/document/1")))
            }
        }
        shadowOf(composeRule.activity).receiveResult(chooser, Activity.RESULT_OK, chosen)
        composeRule.waitForIdle()
        assertEquals(listOf("content://downloads/document/1"), requireNotNull(received.single()).map { it.toString() })
    }

    @Test
    fun `a duplicate file chooser cannot take the pending result`() {
        val webView = showPage()
        val chrome = shadowOf(webView).webChromeClient
        val first = mutableListOf<Array<Uri>?>()
        val duplicate = mutableListOf<Array<Uri>?>()
        val params = chooserParams(arrayOf("image/*"))
        val activity = shadowOf(composeRule.activity)

        chrome.onShowFileChooser(webView, ValueCallback { first += it }, params)
        val chooser = activity.nextStartedActivityForResult.intent
        chrome.onShowFileChooser(webView, ValueCallback { duplicate += it }, params)
        assertTrue(first.isEmpty())
        assertNull(duplicate.single())
        assertNull(activity.peekNextStartedActivityForResult())

        val uri = Uri.parse("content://downloads/document/1")
        activity.receiveResult(chooser, Activity.RESULT_OK, Intent().setData(uri))
        composeRule.waitForIdle()
        assertEquals(listOf(uri), first.single()?.toList())
    }

    @Test
    fun `cancelled file picker answers null so the page can reopen it`() {
        val webView = showPage()
        val received = mutableListOf<Array<Uri>?>()
        shadowOf(webView).webChromeClient.onShowFileChooser(webView, ValueCallback { received += it }, chooserParams(arrayOf("image/*")))
        val chooser = shadowOf(composeRule.activity).nextStartedActivityForResult.intent
        assertEquals("image/*", chooser.pickerIntent()?.type)

        shadowOf(composeRule.activity).receiveResult(chooser, Activity.RESULT_CANCELED, null)
        composeRule.waitForIdle()
        // 必须回应一次（null），否则网页的 <input> 处于挂起状态，再次点击不会再弹选择器
        assertEquals(1, received.size)
        assertNull(received.single())
    }

    @Suppress("DEPRECATION")
    @Test
    fun `denied camera for a capture input falls back to the plain picker and explains why`() {
        val webView = showPage()
        val received = mutableListOf<Array<Uri>?>()

        shadowOf(webView).webChromeClient.onShowFileChooser(
            webView,
            ValueCallback { received += it },
            chooserParams(arrayOf("image/*"), capture = true),
        )
        // 相机未授权：先向系统申请（授权框本身也走 startActivityForResult），此时还没打开选择器
        val request = requireNotNull(shadowOf(composeRule.activity).lastRequestedPermission)
        assertEquals(listOf(Manifest.permission.CAMERA), request.requestedPermissions.toList())
        assertTrue(
            "授权结果出来前不应打开选择器",
            shadowOf(composeRule.activity).nextStartedActivityForResult.intent.action != Intent.ACTION_CHOOSER,
        )

        // 用户拒绝（含「不再询问」时系统的自动拒绝）
        composeRule.activity.onRequestPermissionsResult(
            request.requestCode,
            request.requestedPermissions,
            intArrayOf(android.content.pm.PackageManager.PERMISSION_DENIED),
        )
        composeRule.waitForIdle()
        // 退回普通选择器：仍可选相册照片，但不附带相机选项
        val chooser = shadowOf(composeRule.activity).nextStartedActivityForResult
        assertEquals(Intent.ACTION_CHOOSER, chooser.intent.action)
        assertEquals("image/*", chooser.intent.pickerIntent()?.type)
        assertNull(chooser.intent.getParcelableArrayExtra(Intent.EXTRA_INITIAL_INTENTS))
        // 并说明为什么没有拍照（实机：此前被拒后没有任何提示，像点不动）
        composeRule.onNodeWithText("未授予相机权限，无法扫码或拍照").assertExists()

        // 取消也要回应网页一次，否则这个 <input> 再次点击不会再弹
        shadowOf(composeRule.activity).receiveResult(chooser.intent, Activity.RESULT_CANCELED, null)
        composeRule.waitForIdle()
        assertEquals(1, received.size)
        assertNull(received.single())
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp-mdpi")
    fun `header stays readable on a 320dp screen with history and an in-progress event`() {
        val webView = showPage()
        // ShadowWebView 的 canGoBack 由测试单独设置；历史栈不会更新该返回值。
        val page = "https://lnt.xmu.edu.cn/course/12345/content"
        shadowOf(webView).setCanGoBack(true)
        shadowOf(webView).webViewClient.onPageFinished(webView, page)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("‹ 上页").assertExists()

        // 实机：四个按钮和副文案挤在一行时，标题被压成「畅课…」、「详情」被裁掉
        listOf("‹ 上页", "首页", "刷新", "详情 ›", "大学英语", "二维码签到").forEach(::assertFullyVisible)
        assertNotTruncated("大学英语")
    }

    @Test
    fun `refresh reloads the current in-site page and re-lands home from a login page`() {
        val webView = showPage()

        webView.loadUrl("https://lnt.xmu.edu.cn/course/12345/content")
        composeRule.onNodeWithText("刷新").performClick()
        composeRule.waitForIdle()
        // 点「刷新」不再被拽回首页
        assertEquals("https://lnt.xmu.edu.cn/course/12345/content", shadowOf(webView).lastLoadedUrl)
        assertEquals(1, shadowOf(webView).reloadInvocations)
        // 一次刷新 = 一次会话预检
        assertEquals(2, prepareCalls)

        // 会话过期后被重定向到统一认证页：刷新应重新落到畅课首页
        webView.loadUrl("https://c-identity.xmu.edu.cn/auth/realms/xmu/protocol/openid-connect/auth")
        composeRule.onNodeWithText("刷新").performClick()
        composeRule.waitForIdle()
        assertEquals("https://lnt.xmu.edu.cn/user/index#/", shadowOf(webView).lastLoadedUrl)
    }

    @Test
    fun `home button returns to the tronclass home from anywhere`() {
        val webView = showPage()
        webView.loadUrl("https://lnt.xmu.edu.cn/course/12345/content")

        composeRule.onNodeWithText("首页").performClick()
        composeRule.waitForIdle()
        assertEquals("https://lnt.xmu.edu.cn/user/index#/", shadowOf(webView).lastLoadedUrl)
    }

    @Test
    fun `attachment links go to the system download manager with the webview session cookie`() {
        val webView = showPage()
        assertEquals(WebSettings.MIXED_CONTENT_NEVER_ALLOW, webView.settings.mixedContentMode)
        val listener = requireNotNull(shadowOf(webView).downloadListener) { "未注册下载监听时附件链接点击无任何反应" }

        listener.onDownloadStart(
            "https://lnt.xmu.edu.cn/files/homework.pdf?token=1",
            "TronUA",
            "attachment; filename=\"作业.pdf\"",
            "application/pdf",
            1024L,
        )
        val manager = composeRule.activity.getSystemService(DownloadManager::class.java)
        val shadowManager = shadowOf(manager)
        assertEquals(1, shadowManager.requestCount)
        // ShadowDownloadManager 按请求 id 而非下标取回，id 起点不作假设
        val request = (0L..shadowManager.requestCount.toLong())
            .mapNotNull { shadowManager.getRequest(it) }
            .single()
            .let { shadowOf(it) }
        assertEquals(Uri.parse("https://lnt.xmu.edu.cn/files/homework.pdf?token=1"), request.uri)
        assertEquals("作业.pdf", request.destination?.lastPathSegment)
        // 登录态附件：带上 WebView 里的会话 Cookie 与网页 UA
        val headers = request.requestHeaders.map { it.first to it.second }
        assertTrue(headers.toString(), ("Cookie" to "session=abc") in headers)
        assertTrue(headers.toString(), ("User-Agent" to "TronUA") in headers)

        // 明文 HTTP 与校外链接都不得交给下载器，避免会话 Cookie 离开 HTTPS
        listener.onDownloadStart("http://lnt.xmu.edu.cn/files/homework.pdf", "TronUA", null, "application/pdf", 1L)
        listener.onDownloadStart("https://evil.example/a.pdf", "TronUA", null, "application/pdf", 1L)
        assertEquals(1, shadowManager.requestCount)
    }

    @Test
    fun `external links open the system browser only for user clicks`() {
        val webView = showPage()
        val client = shadowOf(webView).webViewClient

        // 校内 HTTPS 链接在 WebView 内加载，HTTPS 子框架保留给嵌入式播放器等内容
        assertFalse(client.shouldOverrideUrlLoading(webView, navigationRequest("https://lnt.xmu.edu.cn/course/1", mainFrame = true)))
        assertFalse(client.shouldOverrideUrlLoading(webView, navigationRequest("https://player.example.com/embed", mainFrame = false)))
        assertTrue(client.shouldOverrideUrlLoading(webView, navigationRequest("http://player.example.com/embed", mainFrame = false)))

        // 点击校外链接：交给系统，而不是静默吞掉
        assertTrue(client.shouldOverrideUrlLoading(webView, navigationRequest("https://example.com/x", mainFrame = true, gesture = true)))
        val external = shadowOf(composeRule.activity).nextStartedActivityForResult.intent
        assertEquals(Intent.ACTION_CHOOSER, external.action)
        assertEquals("https://example.com/x", external.pickerIntent()?.data?.toString())

        // 脚本自发弹出的外链 / 自定义 scheme：拦截且不拉起任何应用
        assertTrue(client.shouldOverrideUrlLoading(webView, navigationRequest("https://evil.example/popunder", mainFrame = true)))
        assertTrue(client.shouldOverrideUrlLoading(webView, navigationRequest("intent://scan/#Intent;end", mainFrame = false)))
        assertNull(shadowOf(composeRule.activity).peekNextStartedActivityForResult())
    }

    @Suppress("DEPRECATION")
    @Test
    fun `geolocation is granted on campus origin once the system permission is held`() {
        val webView = showPage()
        val chrome = shadowOf(webView).webChromeClient
        var decision: Boolean? = null
        val callback = GeolocationPermissions.Callback { _, allow, _ -> decision = allow }

        // 未授权：向系统申请定位（位置签到需要）
        chrome.onGeolocationPermissionsShowPrompt("https://lnt.xmu.edu.cn", callback)
        assertNull("授权结果出来前不应先放行", decision)
        val request = requireNotNull(shadowOf(composeRule.activity).lastRequestedPermission)
        assertTrue(request.requestedPermissions.toList().containsAll(TRONCLASS_LOCATION_PERMISSIONS.toList()))
        shadowOf(composeRule.activity.application).grantPermissions(Manifest.permission.ACCESS_COARSE_LOCATION)
        composeRule.activity.onRequestPermissionsResult(
            request.requestCode,
            request.requestedPermissions,
            request.requestedPermissions.map {
                if (it == Manifest.permission.ACCESS_COARSE_LOCATION) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
            }.toIntArray(),
        )
        composeRule.waitForIdle()
        assertEquals(true, decision)

        chrome.onGeolocationPermissionsShowPrompt("https://evil.example/", callback)
        assertEquals(false, decision)
        chrome.onGeolocationPermissionsShowPrompt("http://lnt.xmu.edu.cn", callback)
        assertEquals(false, decision)

        chrome.onGeolocationPermissionsShowPrompt("https://lnt.xmu.edu.cn", callback)
        assertEquals(true, decision)
    }
}
