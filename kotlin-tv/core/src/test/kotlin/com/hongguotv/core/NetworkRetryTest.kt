package com.hongguotv.core

import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

class NetworkRetryTest {
    private val get=Request.Builder().url("https://example.com/video.mp4").build()

    @Test fun retriesTransientGetOnceAndReturnsSuccessfulResult() {
        var attempts=0
        val result=NetworkRetry.execute(get) {
            attempts++
            if(attempts==1) throw EOFException("unexpected end of stream")
            "ok"
        }
        assertEquals("ok",result)
        assertEquals(2,attempts)
    }

    @Test fun doesNotRetryPostRequests() {
        val post=Request.Builder().url("https://example.com/player").post("{}".toRequestBody()).build()
        var attempts=0
        try {
            NetworkRetry.execute(post) {
                attempts++
                throw SocketException("connection reset")
            }
        } catch(_: IOException) {}
        assertEquals(1,attempts)
    }

    @Test fun retriesTransientHttpStatusOnlyWhenRetryAfterIsAbsent() {
        var attempts=0
        val result=NetworkRetry.execute(get) {
            attempts++
            if(attempts==1) throw HttpStatusException(503,null,"service unavailable")
            "ok"
        }
        assertEquals("ok",result)
        assertEquals(2,attempts)

        attempts=0
        try {
            NetworkRetry.execute(get) {
                attempts++
                throw HttpStatusException(503,"5","service unavailable")
            }
        } catch(_: IOException) {}
        assertEquals(1,attempts)
    }

    @Test fun retriesSocketTimeoutButNeverGenericInterruption() {
        assertTrue(NetworkRetry.isRetryable(SocketTimeoutException("read timed out")))
        assertFalse(NetworkRetry.isRetryable(InterruptedIOException("request cancelled")))
    }

    @Test fun classifiesNetworkFailuresIntoRecoverableKinds() {
        assertEquals(NetworkErrorKind.HTTP_TRANSIENT, NetworkRetry.classify(HttpStatusException(503, null, "busy")))
        assertEquals(NetworkErrorKind.HTTP_TRANSIENT, NetworkRetry.classify(HttpStatusException(408, null, "timeout")))
        assertEquals(NetworkErrorKind.HTTP_RATE_LIMITED, NetworkRetry.classify(HttpStatusException(429, "1", "slow down")))
        assertEquals(NetworkErrorKind.HTTP_AUTH, NetworkRetry.classify(HttpStatusException(403, null, "forbidden")))
        assertEquals(NetworkErrorKind.HTTP_RANGE, NetworkRetry.classify(HttpStatusException(416, null, "range")))
        assertEquals(NetworkErrorKind.UNKNOWN, NetworkRetry.classify(HttpStatusException(418, null, "teapot")))
        assertEquals(NetworkErrorKind.CONNECT_TIMEOUT, NetworkRetry.classify(SocketTimeoutException("connect timed out")))
        assertEquals(NetworkErrorKind.READ_TIMEOUT, NetworkRetry.classify(SocketTimeoutException("read timed out")))
        assertEquals(NetworkErrorKind.DNS, NetworkRetry.classify(UnknownHostException("example.invalid")))
        assertEquals(NetworkErrorKind.DNS, NetworkRetry.classify(NoRouteToHostException("no route")))
        assertEquals(NetworkErrorKind.CONNECTION_RESET, NetworkRetry.classify(SocketException("Connection reset")))
        assertEquals(NetworkErrorKind.CONNECTION_RESET, NetworkRetry.classify(SocketException("Broken pipe")))
        assertEquals(NetworkErrorKind.CONNECTION_FAILED, NetworkRetry.classify(SocketException("Network is unreachable")))
        assertEquals(NetworkErrorKind.DATA_TRUNCATED, NetworkRetry.classify(EOFException("eof")))
        assertEquals(NetworkErrorKind.TLS, NetworkRetry.classify(SSLException("handshake failed")))
        assertEquals(NetworkErrorKind.CANCELLED, NetworkRetry.classify(InterruptedIOException("cancelled")))
        assertEquals(NetworkErrorKind.UNKNOWN, NetworkRetry.classify(IOException("mystery")))
    }

    @Test fun rateLimitRetriesOnlyForShortRetryAfter() {
        assertTrue(NetworkRetry.isRetryable(HttpStatusException(429, null, "slow down")))
        assertTrue(NetworkRetry.isRetryable(HttpStatusException(429, "1", "slow down")))
        assertTrue(NetworkRetry.isRetryable(HttpStatusException(429, "3", "slow down")))
        // Retry-After 过长（超过原地等待上限）或不可解析：不原地阻塞，交给上层换线。
        assertFalse(NetworkRetry.isRetryable(HttpStatusException(429, "60", "slow down")))
        assertFalse(NetworkRetry.isRetryable(HttpStatusException(503, ">3", "busy")))
        assertEquals(1000L, HttpStatusException(429, "1", "x").retryAfterMillis)
        assertEquals(null, HttpStatusException(429, "-1", "x").retryAfterMillis)
        assertEquals(null, HttpStatusException(429, "Wed, 21 Oct 2015 07:28:00 GMT", "x").retryAfterMillis)
    }

    @Test fun retryDelayHonoursShortRetryAfterAndExponentialBackoff() {
        assertEquals(300L, NetworkRetry.retryDelayMs(SocketException("reset"), 0))
        assertEquals(900L, NetworkRetry.retryDelayMs(SocketException("reset"), 1))
        assertEquals(1800L, NetworkRetry.retryDelayMs(SocketException("reset"), 2))
        assertEquals(1800L, NetworkRetry.retryDelayMs(SocketException("reset"), 9))
        assertEquals(2000L, NetworkRetry.retryDelayMs(HttpStatusException(429, "2", "x"), 0))
        assertEquals(NetworkRetry.MAX_RETRY_AFTER_MS, NetworkRetry.retryDelayMs(HttpStatusException(429, "60", "x"), 0))
    }

    @Test fun executeRetriesShortRateLimitButNotTlsOrCancellation() {
        var attempts = 0
        val result = NetworkRetry.execute(get) {
            attempts++
            if (attempts == 1) throw HttpStatusException(429, "0", "slow down")
            "ok"
        }
        assertEquals("ok", result)
        assertEquals(2, attempts)

        attempts = 0
        try {
            NetworkRetry.execute(get) {
                attempts++
                throw SSLException("certificate expired")
            }
        } catch (_: IOException) {}
        assertEquals(1, attempts)

        attempts = 0
        try {
            NetworkRetry.execute(get) {
                attempts++
                throw InterruptedIOException("cancelled")
            }
        } catch (_: IOException) {}
        assertEquals(1, attempts)
    }
}
