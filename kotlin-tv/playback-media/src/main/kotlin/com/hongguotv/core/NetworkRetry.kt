// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import okhttp3.Request
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.NoRouteToHostException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/** HTTP status with retry metadata kept separate from user-facing error text. */
class HttpStatusException(
    val status: Int,
    val retryAfter: String?,
    message: String
) : IOException(message) {
    /** Retry-After 只接受非负秒数（HTTP-date 等不可靠值按不可解析处理，避免误等过长）。 */
    val retryAfterMillis: Long?
        get() = retryAfter?.trim()?.takeIf { it.isNotEmpty() }?.toLongOrNull()?.let { seconds ->
            if (seconds < 0L || seconds > 86_400L) null else seconds * 1000L
        }
}

/**
 * 网络异常的细分类：区分可重试的瞬时故障与「换地址/换线路才能恢复」的地址类故障，
 * 供 RemoteVideo 重试策略与播放器源重试共同使用。
 */
enum class NetworkErrorKind {
    CANCELLED,
    DNS,
    CONNECT_TIMEOUT,
    READ_TIMEOUT,
    CONNECTION_RESET,
    CONNECTION_FAILED,
    TLS,
    HTTP_TRANSIENT,
    HTTP_RATE_LIMITED,
    HTTP_AUTH,
    HTTP_RANGE,
    DATA_TRUNCATED,
    UNKNOWN,
}

/**
 * Retries only idempotent GETs and only failures known to be transient.
 * A fresh OkHttp Call must be created by [action] for every attempt.
 */
object NetworkRetry {
    /** Retry-After 超过该值就不再原地等待（交给播放器重新取流/换线更划算）。 */
    const val MAX_RETRY_AFTER_MS = 3_000L
    private val DEFAULT_BACKOFF_MS = longArrayOf(300L, 900L, 1_800L)

    fun classify(error: Throwable): NetworkErrorKind = when (error) {
        is HttpStatusException -> when (error.status) {
            408, 500, 502, 503, 504 -> NetworkErrorKind.HTTP_TRANSIENT
            429 -> NetworkErrorKind.HTTP_RATE_LIMITED
            401, 403, 404, 405, 410 -> NetworkErrorKind.HTTP_AUTH
            416 -> NetworkErrorKind.HTTP_RANGE
            else -> NetworkErrorKind.UNKNOWN
        }
        is SocketTimeoutException -> {
            val text = error.message.orEmpty().lowercase()
            if (text.contains("connect")) NetworkErrorKind.CONNECT_TIMEOUT else NetworkErrorKind.READ_TIMEOUT
        }
        is UnknownHostException, is NoRouteToHostException -> NetworkErrorKind.DNS
        is SocketException -> {
            val text = error.message.orEmpty().lowercase()
            if (text.contains("reset") || text.contains("broken pipe") ||
                text.contains("closed") || text.contains("aborted") || text.contains("eof")
            ) NetworkErrorKind.CONNECTION_RESET else NetworkErrorKind.CONNECTION_FAILED
        }
        is EOFException -> NetworkErrorKind.DATA_TRUNCATED
        is ProtocolException ->
            if (error.message?.contains("unexpected end of stream", ignoreCase = true) == true) {
                NetworkErrorKind.DATA_TRUNCATED
            } else NetworkErrorKind.UNKNOWN
        is SSLException -> NetworkErrorKind.TLS
        // InterruptedIOException also represents explicit cancellation/interruption.
        // Only SocketTimeoutException (handled above) is safe to retry.
        is InterruptedIOException -> NetworkErrorKind.CANCELLED
        else -> NetworkErrorKind.UNKNOWN
    }

    private fun retryAfterAcceptable(error: HttpStatusException): Boolean {
        val raw = error.retryAfter?.trim().orEmpty()
        if (raw.isEmpty()) return true
        val ms = error.retryAfterMillis ?: return false
        return ms <= MAX_RETRY_AFTER_MS
    }

    /** Returns true only for failures safe to retry for an idempotent GET. */
    fun isRetryable(error: IOException): Boolean = when (classify(error)) {
        NetworkErrorKind.HTTP_TRANSIENT ->
            (error as HttpStatusException).status in setOf(408, 500, 502, 503, 504) && retryAfterAcceptable(error)
        NetworkErrorKind.HTTP_RATE_LIMITED -> retryAfterAcceptable(error as HttpStatusException)
        NetworkErrorKind.DATA_TRUNCATED,
        NetworkErrorKind.CONNECTION_RESET,
        NetworkErrorKind.CONNECTION_FAILED,
        NetworkErrorKind.READ_TIMEOUT,
        NetworkErrorKind.CONNECT_TIMEOUT,
        NetworkErrorKind.DNS -> true
        NetworkErrorKind.CANCELLED,
        NetworkErrorKind.TLS,
        NetworkErrorKind.HTTP_AUTH,
        NetworkErrorKind.HTTP_RANGE,
        NetworkErrorKind.UNKNOWN -> false
    }

    /** 第 [attempt] 次失败后的等待时间（attempt 从 0 起）：优先遵守短 Retry-After，否则指数退避。 */
    fun retryDelayMs(error: IOException, attempt: Int): Long {
        val retryAfter = (error as? HttpStatusException)?.retryAfterMillis
        if (retryAfter != null) return retryAfter.coerceIn(0L, MAX_RETRY_AFTER_MS)
        return DEFAULT_BACKOFF_MS[attempt.coerceIn(0, DEFAULT_BACKOFF_MS.lastIndex)]
    }

    fun <T> execute(request: Request, maxAttempts: Int = 3, action: () -> T): T {
        require(maxAttempts in 1..3) { "maxAttempts must be between 1 and 3" }
        var retries = 0
        while (true) {
            RequestScope.ensureActive()
            try {
                return action()
            } catch (error: IOException) {
                RequestScope.ensureActive()
                if (request.method != "GET" || retries >= maxAttempts - 1 || !isRetryable(error)) throw error
                val delay = retryDelayMs(error, retries)
                retries++
                var remaining = delay
                while (remaining > 0) {
                    RequestScope.ensureActive()
                    val slice = minOf(50L, remaining)
                    try {
                        Thread.sleep(slice)
                    } catch (interrupted: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw InterruptedIOException("请求已取消").also { it.initCause(interrupted) }
                    }
                    remaining -= slice
                }
            }
        }
    }
}
