package com.xmu.assistant

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TronclassWebViewPageTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun `sign-in always lands on the tronclass home instead of a course detail page`() {
        // 用户反馈：直达课程详情页反而要层层返回找课，统一落畅课首页
        assertEquals("https://lnt.xmu.edu.cn/user/index#/", TRONCLASS_HOME_URL)
        assertEquals("https://lnt.xmu.edu.cn/user/index", tronclassHttpProbeUrl(TRONCLASS_HOME_URL))
        assertEquals("https://lnt.xmu.edu.cn/user/index", tronclassHttpProbeUrl("https://lnt.xmu.edu.cn/user/index#/"))
    }

    @Test
    fun `cookie parser preserves valid name value pairs and rejects malformed parts`() {
        assertEquals(
            listOf("session=abc123", "route=xyz"),
            extractTronclassCookiePairs("session=abc123; ; =bad; route=xyz"),
        )
        assertEquals(emptyList<String>(), extractTronclassCookiePairs(""))
    }

    @Test
    fun `cookie jar exports sso cookies grouped by origin for webview injection`() {
        val jar = SimpleCookieJar()
        jar.read(mapOf("Set-Cookie" to listOf("KEYCLOAK_IDENTITY=id1; Path=/auth/realms/xmu/; Secure; HttpOnly")), "https://c-identity.xmu.edu.cn/auth/realms/xmu/")
        jar.read(mapOf("Set-Cookie" to listOf("session=lnt1; Path=/; Secure; HttpOnly")), "https://lnt.xmu.edu.cn/api/login")
        val byOrigin = jar.allCookiesByOrigin()
        assertEquals(listOf("KEYCLOAK_IDENTITY=id1; Path=/auth/realms/xmu/; Secure; HttpOnly"), byOrigin["https://c-identity.xmu.edu.cn"])
        assertEquals(listOf("session=lnt1; Path=/; Secure; HttpOnly"), byOrigin["https://lnt.xmu.edu.cn"])
    }

    @Test
    fun `cookie jar keeps the parent domain attribute so subdomains receive the cookie in webview`() {
        val jar = SimpleCookieJar()
        jar.read(
            mapOf("Set-Cookie" to listOf("SHARED=s1; Domain=.xmu.edu.cn; Path=/; Secure; HttpOnly")),
            "https://c-identity.xmu.edu.cn/auth/realms/xmu/",
        )
        val byOrigin = jar.allCookiesByOrigin()
        // 丢掉 Domain 会被 WebView 写成只属于 xmu.edu.cn 主机的 host-only Cookie，任何子域都收不到
        assertEquals(listOf("SHARED=s1; Path=/; Domain=xmu.edu.cn; Secure; HttpOnly"), byOrigin["https://xmu.edu.cn"])
    }

    @Test
    fun `session cache restores persisted cookies after process restart and isolates accounts`() {
        val disk = mutableMapOf<String, Pair<String, Map<String, List<String>>>>()
        TronclassWebSessionCache.attach(
            TronclassWebSessionStore(
                load = { disk["sso"] ?: ("" to emptyMap<String, List<String>>()) },
                save = { owner, cookies -> disk["sso"] = owner to cookies },
                clear = { disk.clear() },
            ),
        )
        try {
            TronclassWebSessionCache.clear()
            val cookies = mapOf("https://lnt.xmu.edu.cn" to listOf("session=a"))
            TronclassWebSessionCache.update("userA", cookies)
            assertEquals("userA" to cookies, disk["sso"])

            // 进程重启：内存清空、仅剩落盘 → 回填，不必为同步会话重新 CAS 登录
            TronclassWebSessionCache.resetMemoryForTest()
            assertEquals(cookies, TronclassWebSessionCache.get("userA"))
            // 换号登录不得复用上一账号落盘的会话
            assertEquals(emptyMap<String, List<String>>(), TronclassWebSessionCache.get("userB"))

            TronclassWebSessionCache.clear()
            assertTrue(disk.isEmpty())
        } finally {
            TronclassWebSessionCache.clear()
            TronclassWebSessionCache.attach(null)
        }
    }

    @Test
    fun `encrypted settings store tronclass sso cookies and drop them with the session`() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val prefs = context.getSharedPreferences("test_tronclass_sso", android.content.Context.MODE_PRIVATE)
        val settings = AssistantSettings.forTest(context, prefs)
        val cookies = mapOf("https://lnt.xmu.edu.cn" to listOf("session=a", "route=b"))
        settings.saveTronclassWebSsoCookies("stu1", cookies)
        assertEquals("stu1" to cookies, settings.tronclassWebSsoCookies())
        settings.clearSession()
        assertEquals("" to emptyMap<String, List<String>>(), settings.tronclassWebSsoCookies())
    }

    @Test
    fun `web session cache isolates cookies per user and clears cleanly`() {
        TronclassWebSessionCache.clear()
        TronclassWebSessionCache.update("userA", mapOf("https://lnt.xmu.edu.cn" to listOf("session=a")))
        assertEquals(mapOf("https://lnt.xmu.edu.cn" to listOf("session=a")), TronclassWebSessionCache.get("userA"))
        assertTrue(TronclassWebSessionCache.get("userB").isEmpty())
        TronclassWebSessionCache.clear()
        assertTrue(TronclassWebSessionCache.get("userA").isEmpty())
    }

    @Test
    fun `allowed host check restricts webview navigation and sanitizes webview user agent`() {
        assertTrue(isAllowedTronclassHost("lnt.xmu.edu.cn"))
        assertTrue(isAllowedTronclassHost("c-mobile.xmu.edu.cn"))
        assertTrue(isAllowedTronclassHost("c-identity.xmu.edu.cn"))
        assertFalse(isAllowedTronclassHost("lnt.xmu.edu.cn.evil.com"))
        assertFalse(isAllowedTronclassHost("example.com"))
        assertFalse(isAllowedTronclassHost(null))
        assertEquals(
            "Mozilla/5.0 (Linux; Android 14) Chrome/120.0.0.0 Mobile Safari/537.36",
            sanitizeWebViewUserAgent("Mozilla/5.0 (Linux; Android 14; wv) Chrome/120.0.0.0 Mobile Safari/537.36"),
        )
    }

    @Test
    fun `logged out webview page renders login prompt without initializing webview`() {
        composeRule.setContent {
            XmuMobileTheme {
                TronclassRollcallPage(
                    loggedIn = false,
                    cookieHeader = "",
                    targetEvent = null,
                    onBack = {},
                    onOpenStatus = {},
                    prepareSession = { _, _, _ -> throw AssertionError("logged-out page ran a session probe") },
                )
            }
        }
        composeRule.onNodeWithText("请先登录").assertExists()
    }

    @Test
    fun `prepareTronclassWebSession skips blocking html probe when verified and sso cache is warm`() = kotlinx.coroutines.runBlocking {
        TronclassWebSessionCache.clear()
        val sso = mapOf("https://lnt.xmu.edu.cn" to listOf("session=warm"))
        TronclassWebSessionCache.update("stu1", sso)
        try {
            var probed = 0
            val outcome = prepareTronclassWebSession(
                username = "stu1",
                password = "secret",
                cookieHeader = "session=warm",
                transport = QueryHttpTransport {
                    probed += 1
                    error("probe transport must not be called when skipProbeIfVerified is true")
                },
                login = { _, _ -> error("login must not be called") },
                skipProbeIfVerified = true,
            )
            assertEquals(0, probed)
            assertEquals("session=warm", outcome.cookieHeader)
            assertEquals(sso, outcome.ssoCookies)
            assertFalse(outcome.refreshed)
        } finally {
            TronclassWebSessionCache.clear()
        }
    }
}
