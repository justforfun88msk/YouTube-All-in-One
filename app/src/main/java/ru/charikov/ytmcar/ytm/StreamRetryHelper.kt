package ru.charikov.ytmcar.ytm

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException

/**
 * Shared retry helper for transient VPN / local proxy (AmneziaWG / VLESS / Xray)
 * tunnel errors such as `Unexpected response code for CONNECT: 502`, 503/504,
 * socket timeouts, connection resets, and EOFs.
 */
object StreamRetryHelper {

    private val CONNECT_5XX_REGEX = Regex("connect:\\s*50[234]", RegexOption.IGNORE_CASE)
    private val TRANSIENT_HTTP_5XX_REGEX = Regex("transient\\s+http\\s+50[234]", RegexOption.IGNORE_CASE)

    fun isTransientProxyError(e: Throwable): Boolean {
        var cur: Throwable? = e
        var depth = 0
        while (cur != null && depth < 8) {
            if (cur is SocketTimeoutException || cur is ConnectException || cur is EOFException) {
                return true
            }
            if (cur is IOException) {
                val msg = cur.message.orEmpty().lowercase()
                if (
                    CONNECT_5XX_REGEX.containsMatchIn(msg) ||
                    TRANSIENT_HTTP_5XX_REGEX.containsMatchIn(msg) ||
                    msg.contains("connection reset") ||
                    msg.contains("broken pipe") ||
                    msg.contains("unexpected end of stream") ||
                    msg.contains("stream was reset") ||
                    msg.contains("software caused connection abort") ||
                    msg.contains("failed to connect")
                ) {
                    return true
                }
            }
            cur = cur.cause
            depth++
        }
        return false
    }

    fun shouldRetryTvPlayabilityStatus(status: String?): Boolean {
        val s = status?.trim()?.uppercase().orEmpty()
        return s == "UNPLAYABLE" || s == "LOGIN_REQUIRED"
    }

    suspend fun <T> executeWithTransientRetry(
        maxRetries: Int = 2,
        backoffMs: LongArray = longArrayOf(250L, 600L),
        delayFn: suspend (Long) -> Unit = { delay(it) },
        block: suspend (attempt: Int) -> T
    ): T {
        val safeMaxRetries = maxRetries.coerceAtLeast(0)
        var attempt = 0
        while (true) {
            try {
                return block(attempt)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Throwable) {
                if (attempt >= safeMaxRetries || !isTransientProxyError(e)) {
                    throw e
                }
                val waitMs = backoffMs.getOrElse(attempt) { backoffMs.lastOrNull() ?: 500L }
                if (waitMs > 0L) {
                    delayFn(waitMs)
                }
                attempt++
            }
        }
    }
}
