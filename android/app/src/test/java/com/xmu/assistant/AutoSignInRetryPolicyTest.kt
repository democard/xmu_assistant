package com.xmu.assistant

import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoSignInRetryPolicyTest {
    @Test
    fun `backoff doubles from 5 seconds and caps at 60`() {
        assertEquals(5L, AutoSignInRetryPolicy.delaySecondsForAttempt(0))
        assertEquals(5L, AutoSignInRetryPolicy.delaySecondsForAttempt(1))
        assertEquals(10L, AutoSignInRetryPolicy.delaySecondsForAttempt(2))
        assertEquals(20L, AutoSignInRetryPolicy.delaySecondsForAttempt(3))
        assertEquals(40L, AutoSignInRetryPolicy.delaySecondsForAttempt(4))
        assertEquals(60L, AutoSignInRetryPolicy.delaySecondsForAttempt(5))
        assertEquals(60L, AutoSignInRetryPolicy.delaySecondsForAttempt(10))
        assertEquals(10, AutoSignInRetryPolicy.RETRY_MAX_ATTEMPTS)
        assertEquals(300_000L, AutoSignInRetryPolicy.PUSH_AUTH_REFRESH_COOLDOWN_MS)
    }

    @Test
    fun `http 408 429 and gateway 5xx are retryable while client auth errors are not`() {
        listOf(408, 429, 500, 502, 503, 504).forEach { code ->
            assertTrue("$code should retry", AutoSignInRetryPolicy.isRetryable(RollcallHttpException(code)))
        }
        listOf(400, 401, 403, 404, 409, 422).forEach { code ->
            assertFalse("$code must not auto retry as network flake", AutoSignInRetryPolicy.isRetryable(RollcallHttpException(code)))
        }
    }

    @Test
    fun `connection timeouts socket resets and ssl eof are retryable but certificate errors are not`() {
        assertTrue(AutoSignInRetryPolicy.isRetryable(SocketTimeoutException("read timed out")))
        assertTrue(AutoSignInRetryPolicy.isRetryable(ConnectException("refused")))
        assertTrue(AutoSignInRetryPolicy.isRetryable(UnknownHostException("lnt.xmu.edu.cn")))
        assertTrue(AutoSignInRetryPolicy.isRetryable(SocketException("Connection reset")))
        assertTrue(AutoSignInRetryPolicy.isRetryable(SSLException("Unexpected EOF while reading")))
        assertTrue(AutoSignInRetryPolicy.isRetryable(IllegalStateException("wrapper", SocketTimeoutException())))
        assertFalse(AutoSignInRetryPolicy.isRetryable(SSLHandshakeException("PKIX path building failed")))
        assertFalse(AutoSignInRetryPolicy.isRetryable(SSLException("Certificate expired")))
        assertFalse(AutoSignInRetryPolicy.isRetryable(MainSessionExpiredException()))
    }

    @Test
    fun `engine non 2xx error preserves IllegalStateException type and retryable code`() {
        val transport = QueryHttpTransport { QueryHttpResponse(url = it.url, code = 503, location = null, body = "", headers = emptyMap()) }
        val error = runCatching { RollcallEngine("session=x", transport).pollOnce() }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
        assertEquals("网络失败：503", error?.message)
        assertTrue(AutoSignInRetryPolicy.isRetryable(error!!))
    }
}
