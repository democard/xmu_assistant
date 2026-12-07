package com.xmu.assistant

import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 畅课内嵌网页的决策逻辑与离线会话预检。 */
class TronclassWebPolicyTest {
    private val mimeOf: (String) -> String? = { extension ->
        when (extension) {
            "pdf" -> "application/pdf"
            "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            "png" -> "image/png"
            else -> null
        }
    }

    private fun camera(
        requestsVideo: Boolean = true,
        originScheme: String? = "https",
        originHost: String? = "lnt.xmu.edu.cn",
        topLevelHost: String? = "lnt.xmu.edu.cn",
        systemPermissionGranted: Boolean = true,
    ) = decideTronclassCameraRequest(requestsVideo, originScheme, originHost, topLevelHost, systemPermissionGranted)

    @Test
    fun `url helpers are case-insensitive and strip port and user info`() {
        assertEquals("https", tronclassUrlScheme("HTTPS://LNT.xmu.edu.cn:443/a"))
        assertEquals("lnt.xmu.edu.cn", tronclassUrlHost("https://user:pw@LNT.xmu.edu.cn:8443/path?x=1#frag"))
        assertEquals("about", tronclassUrlScheme("about:blank"))
        assertEquals("", tronclassUrlHost("about:blank"))
        assertEquals("", tronclassUrlScheme("lnt.xmu.edu.cn/course/1"))
        assertEquals("", tronclassUrlHost(null))
    }

    @Test
    fun `top level navigation stays on campus only over https and blocks http subframes`() {
        assertEquals(TronclassNavigation.LOAD, decideTronclassNavigation("https://lnt.xmu.edu.cn/course/1", true))
        assertEquals(TronclassNavigation.EXTERNAL, decideTronclassNavigation("http://lnt.xmu.edu.cn/x", true))
        // 校外顶层链接交给系统打开，而不是静默吞掉点击
        assertEquals(TronclassNavigation.EXTERNAL, decideTronclassNavigation("https://example.com/x", true))
        assertEquals(TronclassNavigation.EXTERNAL, decideTronclassNavigation("mailto:a@b.c", true))
        assertEquals(TronclassNavigation.EXTERNAL, decideTronclassNavigation("tel:10086", true))
        // 仅允许 HTTPS 子框架；HTTP 子框架会使认证页面出现降级内容
        assertEquals(TronclassNavigation.LOAD, decideTronclassNavigation("https://player.example.com/embed?x=1", false))
        assertEquals(TronclassNavigation.BLOCK, decideTronclassNavigation("http://player.example.com/embed", false))
        assertEquals(TronclassNavigation.BLOCK, decideTronclassNavigation("http://lnt.xmu.edu.cn/frame", false))
        assertEquals(TronclassNavigation.LOAD, decideTronclassNavigation("about:blank", false))
        assertEquals(TronclassNavigation.LOAD, decideTronclassNavigation("data:text/html,hi", false))
        assertEquals(TronclassNavigation.LOAD, decideTronclassNavigation("blob:https://lnt.xmu.edu.cn/uuid", true))
        // 自定义 scheme 可携带任意 Intent，任何框架都不放行
        assertEquals(TronclassNavigation.BLOCK, decideTronclassNavigation("intent://scan/#Intent;package=x;end", true))
        assertEquals(TronclassNavigation.BLOCK, decideTronclassNavigation("intent://scan/#Intent;end", false))
        assertEquals(TronclassNavigation.BLOCK, decideTronclassNavigation("weixin://dl/chat", true))
        assertEquals(TronclassNavigation.BLOCK, decideTronclassNavigation(null, true))
    }

    @Test
    fun `refresh reloads in-site pages but re-lands home from login pages`() {
        assertEquals(
            "https://lnt.xmu.edu.cn/course/1/content",
            tronclassRestorableUrl("https://lnt.xmu.edu.cn/course/1/content"),
        )
        assertNull(tronclassRestorableUrl(null))
        assertNull(tronclassRestorableUrl(""))
        // 统一认证页 / 登录页：会话曾过期，刷新应重新落首页
        assertNull(tronclassRestorableUrl("https://c-identity.xmu.edu.cn/auth/realms/xmu/protocol/openid-connect/auth"))
        assertNull(tronclassRestorableUrl("https://lnt.xmu.edu.cn/login"))
        assertNull(tronclassRestorableUrl("https://example.com/"))
        assertNull(tronclassRestorableUrl("http://lnt.xmu.edu.cn/"))
    }

    @Test
    fun `usable or inconclusive web responses keep the session with one request and no login`() = runBlocking {
        for (status in listOf(200, 403, 503, null)) {
            var requests = 0
            var logins = 0
            val outcome = prepareTronclassWebSession(
                "web-test-user", "secret", "session=a",
                transport = QueryHttpTransport { request ->
                    requests++
                    assertEquals(tronclassHttpProbeUrl(TRONCLASS_HOME_URL), request.url)
                    assertEquals("session=a", request.headers["Cookie"])
                    QueryHttpResponse(request.url, status ?: throw IOException("offline"), null, "<html></html>", emptyMap())
                },
                login = { _, _ ->
                    logins++
                    LoginResult("session=b")
                },
            )
            assertEquals(1, requests)
            assertEquals(0, logins)
            assertEquals("session=a", outcome.cookieHeader)
            assertFalse(outcome.refreshed)
            assertEquals("", outcome.error)
        }
    }

    @Test
    fun `identity redirect reauthenticates once without a second probe on failure`() = runBlocking {
        for (loginSucceeds in listOf(true, false)) {
            var requests = 0
            var logins = 0
            val outcome = prepareTronclassWebSession(
                "web-test-user", "secret", "session=a",
                transport = QueryHttpTransport { request ->
                    requests++
                    QueryHttpResponse(request.url, 302, "https://c-identity.xmu.edu.cn/login", "", emptyMap())
                },
                login = { _, _ ->
                    logins++
                    if (!loginSucceeds) throw IOException("offline")
                    LoginResult("session=b")
                },
            )
            assertEquals(1, requests)
            assertEquals(1, logins)
            assertEquals(loginSucceeds, outcome.refreshed)
            assertEquals(if (loginSucceeds) "session=b" else "session=a", outcome.cookieHeader)
            assertEquals(loginSucceeds, outcome.error.isEmpty())
        }
    }

    @Test
    fun `session invalidation and blocked login discard stale refresh work`() = runBlocking {
        val transport = QueryHttpTransport { request ->
            QueryHttpResponse(request.url, 401, null, "", emptyMap())
        }
        val blocked = prepareTronclassWebSession(
            "web-test-user", "secret", "session=a",
            canRefresh = { false }, transport = transport,
            login = { _, _ -> throw AssertionError("blocked login was attempted") },
        )
        assertFalse(blocked.refreshed)

        val stale = prepareTronclassWebSession(
            "web-test-user", "secret", "session=a",
            transport = transport,
            login = { _, _ ->
                ProcessSessionRecovery.coordinator.invalidate()
                LoginResult("session=stale")
            },
        )
        assertEquals("session=a", stale.cookieHeader)
        assertFalse(stale.refreshed)
    }

    @Test
    fun `campus origin gets camera after system permission`() {
        assertEquals(TronclassCameraDecision.GRANT, camera())
        assertEquals(TronclassCameraDecision.ASK_SYSTEM, camera(systemPermissionGranted = false))
        assertEquals(TronclassCameraDecision.GRANT, camera(originHost = "c-mobile.xmu.edu.cn"))
        assertEquals(TronclassCameraDecision.DENY, camera(originScheme = "http"))
    }

    @Test
    fun `camera enhancement covers both exact HTTPS origins before scanner SPA navigation`() {
        assertEquals(setOf("https://lnt.xmu.edu.cn", "https://c-mobile.xmu.edu.cn"), TRONCLASS_CAMERA_ORIGINS)
        assertTrue(shouldEnhanceTronclassCamera("https://lnt.xmu.edu.cn/user/index#/rollcall"))
        assertTrue(shouldEnhanceTronclassCamera("https://c-mobile.xmu.edu.cn/"))
        assertTrue(shouldEnhanceTronclassCamera("https://c-mobile.xmu.edu.cn/scanner"))
        assertTrue(shouldEnhanceTronclassCamera("https://c-mobile.xmu.edu.cn/#/scanner"))
        assertTrue(shouldEnhanceTronclassCamera("HTTPS://C-MOBILE.XMU.EDU.CN:443/scanner"))
        assertFalse(shouldEnhanceTronclassCamera("https://lnt.xmu.edu.cn/login"))
        assertFalse(shouldEnhanceTronclassCamera("https://c-mobile.xmu.edu.cn/login"))
        assertFalse(shouldEnhanceTronclassCamera("https://c-mobile.xmu.edu.cn/#/login"))
        assertFalse(shouldEnhanceTronclassCamera("http://lnt.xmu.edu.cn/user/index"))
        assertFalse(shouldEnhanceTronclassCamera("http://c-mobile.xmu.edu.cn/scanner"))
        assertFalse(shouldEnhanceTronclassCamera("https://c-mobile.xmu.edu.cn:8443/scanner"))
        assertFalse(shouldEnhanceTronclassCamera("https://lnt.xmu.edu.cn.evil.example/"))
        assertFalse(shouldEnhanceTronclassCamera("https://c-mobile.xmu.edu.cn.evil.example/scanner"))
        assertFalse(shouldEnhanceTronclassCamera("https://other.xmu.edu.cn/scanner"))
        assertFalse(shouldEnhanceTronclassCamera("https://sub.c-mobile.xmu.edu.cn/scanner"))
        assertFalse(shouldEnhanceTronclassCamera("https://scanner.example/"))
        assertFalse(shouldEnhanceTronclassCamera(null))
    }

    @Test
    fun `third-party frames need explicit consent and insecure or foreign pages are denied`() {
        assertEquals(TronclassCameraDecision.ASK_USER, camera(originHost = "scanner.vendor.com"))
        // 非安全来源的第三方框架
        assertEquals(TronclassCameraDecision.DENY, camera(originScheme = "http", originHost = "scanner.vendor.com"))
        // 顶层页面不是校内站点
        assertEquals(TronclassCameraDecision.DENY, camera(originHost = "scanner.vendor.com", topLevelHost = "evil.com"))
        assertEquals(TronclassCameraDecision.DENY, camera(originHost = "lnt.xmu.edu.cn.evil.com", topLevelHost = null))
        // 只请求麦克风（或其他资源）一律不放行
        assertEquals(TronclassCameraDecision.DENY, camera(requestsVideo = false))
    }

    @Test
    fun `accept types are flattened and extensions mapped to mime types`() {
        assertEquals(
            listOf("image/*", ".pdf", "application/json"),
            normalizeFileChooserAcceptTypes(arrayOf("image/*,.pdf", "", " application/json ")),
        )
        assertEquals(emptyList<String>(), normalizeFileChooserAcceptTypes(null))

        val plan = planTronclassFileChooser(arrayOf(".pdf", ".docx", ".unknownext"), true, false, mimeOf)
        assertEquals(
            listOf("application/pdf", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
            plan.mimeTypes,
        )
        assertEquals("*/*", plan.pickerMimeType)
        assertTrue(plan.allowMultiple)
        assertEquals(TronclassCapture.NONE, plan.capture)
    }

    @Test
    fun `single mime type filters the picker exactly`() {
        val plan = planTronclassFileChooser(arrayOf("image/*"), false, false, mimeOf)
        assertEquals(listOf("image/*"), plan.mimeTypes)
        assertEquals("image/*", plan.pickerMimeType)
        assertFalse(plan.allowMultiple)
    }

    @Test
    fun `unknown extensions are ignored instead of leaving the picker empty`() {
        val plan = planTronclassFileChooser(arrayOf(".xyz"), false, false, mimeOf)
        assertTrue(plan.mimeTypes.isEmpty())
        assertEquals("*/*", plan.pickerMimeType)
    }

    @Test
    fun `camera option follows the capture attribute and the accepted kind`() {
        assertEquals(TronclassCapture.IMAGE, planTronclassFileChooser(arrayOf("image/*"), false, true, mimeOf).capture)
        assertEquals(TronclassCapture.VIDEO, planTronclassFileChooser(arrayOf("video/mp4"), false, true, mimeOf).capture)
        // 页面没要求拍摄：只选已有文件
        assertEquals(TronclassCapture.NONE, planTronclassFileChooser(arrayOf("image/*"), false, false, mimeOf).capture)
        // 要求拍摄但 accept 不是纯图片/视频（如文档）：无法用相机，退回纯选择器
        assertEquals(TronclassCapture.NONE, planTronclassFileChooser(arrayOf(".pdf"), false, true, mimeOf).capture)
        // capture 且未限定类型：按拍照处理
        assertEquals(TronclassCapture.IMAGE, planTronclassFileChooser(null, false, true, mimeOf).capture)
    }

    @Test
    fun `file chooser result resolves multi-select single-pick and camera capture`() {
        val clip = listOf("content://a/1", "content://a/2")
        assertEquals(
            clip,
            resolveTronclassChosenUris(true, null, clip, null, captureFileReady = false, allowMultiple = true),
        )
        assertEquals(listOf("content://a/1"), resolveTronclassChosenUris(true, "content://a/1", emptyList(), null, false, false))
        assertEquals(listOf("content://a/1"), resolveTronclassChosenUris(true, "content://a/1", emptyList(), null, false, true))
        // 相机应用不带 data 返回，回传预建的暂存 URI
        val capture = "content://com.xmu.assistant.fileprovider/tronclass_uploads/capture_1.jpg"
        assertEquals(listOf(capture), resolveTronclassChosenUris(true, null, emptyList(), capture, true, false))
        assertEquals(listOf(capture), resolveTronclassChosenUris(true, "content://camera/preview", emptyList(), capture, true, false))
        // 暂存文件没写出来（拍摄失败）不能把空文件交给网页
        assertTrue(resolveTronclassChosenUris(true, null, emptyList(), capture, false, false).isEmpty())
        // 用户取消
        assertTrue(resolveTronclassChosenUris(false, "content://a/1", emptyList(), capture, true, false).isEmpty())
    }

    @Test
    fun `download filename prefers rfc5987 then quoted header then plain value`() {
        assertEquals(
            "作业.pdf",
            parseContentDispositionFileName("attachment; filename=\"_%E4%BD%9C.pdf\"; filename*=UTF-8''%E4%BD%9C%E4%B8%9A.pdf"),
        )
        assertEquals("报告.docx", parseContentDispositionFileName("attachment; filename=\"报告.docx\""))
        assertEquals("report.pdf", parseContentDispositionFileName("attachment; filename=report.pdf"))
        assertNull(parseContentDispositionFileName("attachment"))
        assertNull(parseContentDispositionFileName(""))
        assertNull(parseContentDispositionFileName(null))
    }

    @Test
    fun `download filename falls back to the url and neutralizes path tricks`() {
        assertEquals("课件.zip", tronclassDownloadFileName("https://lnt.xmu.edu.cn/files/%E8%AF%BE%E4%BB%B6.zip?token=1#x", null))
        assertEquals("name.pdf", tronclassDownloadFileName("https://lnt.xmu.edu.cn/a", "attachment; filename=\"../../safe/name.pdf\""))
        assertEquals("报告.pdf", tronclassDownloadFileName("https://lnt.xmu.edu.cn/a", "attachment; filename=\"C:\\\\Users\\\\x\\\\报告.pdf\""))
        assertEquals("c.pdf", sanitizeDownloadFileName("a/b\\c.pdf"))
        assertEquals("a_b_c_.pdf", sanitizeDownloadFileName("a:b*c?.pdf"))
        assertEquals("tronclass_download", tronclassDownloadFileName("https://lnt.xmu.edu.cn/", null))
        assertEquals("tronclass_download", sanitizeDownloadFileName(".."))
        assertEquals("tronclass_download", sanitizeDownloadFileName("   "))
        // 文件名里的 + 不是空格
        assertEquals("a+b.pdf", tronclassDownloadFileName("https://lnt.xmu.edu.cn/a+b.pdf", null))
        val truncated = sanitizeDownloadFileName("a".repeat(300) + ".pdf")
        assertTrue("extension must survive truncation: $truncated", truncated.endsWith(".pdf"))
        assertTrue(truncated.length <= 120)
        val multibyte = sanitizeDownloadFileName("资料".repeat(60) + ".pdf")
        assertTrue(multibyte.endsWith(".pdf"))
        assertTrue(multibyte.toByteArray().size <= 240)
    }

    @Test
    fun `download name gets an extension from mime type only when it has none`() {
        val extOf: (String) -> String? = { if (it == "application/pdf") "pdf" else null }
        assertEquals("作业.pdf", ensureDownloadFileExtension("作业", "application/pdf", extOf))
        // 已有扩展名不改动；映射不出扩展名的 MIME 也不硬凑
        assertEquals("作业.pdf", ensureDownloadFileExtension("作业.pdf", "application/zip", extOf))
        assertEquals("作业", ensureDownloadFileExtension("作业", "application/octet-stream", extOf))
        assertEquals("作业", ensureDownloadFileExtension("作业", null, extOf))
        // 仅以点开头的名字不算已有扩展名
        assertEquals(".profile.pdf", ensureDownloadFileExtension(".profile", "application/pdf", extOf))
    }

    @Test
    fun `sso cookies round trip with owner and reject malformed payloads`() {
        val cookies = linkedMapOf(
            "https://lnt.xmu.edu.cn" to listOf("session=a; Path=/; Secure; HttpOnly"),
            "https://c-identity.xmu.edu.cn" to listOf("KEYCLOAK_IDENTITY=id1"),
        )
        assertEquals("stu1" to cookies, tronclassSsoCookiesFromJson(tronclassSsoCookiesToJson("stu1", cookies)))
        val empty = "" to emptyMap<String, List<String>>()
        assertEquals(empty, tronclassSsoCookiesFromJson(""))
        assertEquals(empty, tronclassSsoCookiesFromJson("{not json"))
        assertEquals(empty, tronclassSsoCookiesFromJson("{\"owner\":\"stu1\"}"))
        // 没有 name=value 形状的坏条目被丢弃，不让一条脏数据拖垮整个回填
        val dirty = tronclassSsoCookiesToJson("u", mapOf("https://lnt.xmu.edu.cn" to listOf("garbage", "a=1")))
        assertEquals(mapOf("https://lnt.xmu.edu.cn" to listOf("a=1")), tronclassSsoCookiesFromJson(dirty).second)
    }
}
