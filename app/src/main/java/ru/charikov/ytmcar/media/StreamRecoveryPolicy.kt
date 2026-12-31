package ru.charikov.ytmcar.media

import ru.charikov.ytmcar.ytm.YtmClient

/** Bounded mid-stream recovery after HTTP 401/403/410 for one track or video. */
class StreamRecoveryPolicy(private val maxAttempts: Int = MAX_ATTEMPTS) {
    data class Attempt(val number: Int, val excludedClients: Set<String>, val resumePosMs: Long)

    var attempts: Int = 0
        private set
    private val excluded = LinkedHashSet<String>()

    fun reset() {
        attempts = 0
        excluded.clear()
    }

    /** Returns the next recovery attempt, or null when the error is not recoverable or the cap is reached. */
    fun next(httpCode: Int?, failedClient: String?, resumePosMs: Long): Attempt? {
        if (!isRecoverable(httpCode) || attempts >= maxAttempts) return null
        attempts++
        failedClient?.takeIf { it.isNotBlank() }?.let { excluded.add(YtmClient.baseClientName(it)) }
        return Attempt(attempts, excluded.toSet(), resumePosMs.coerceAtLeast(0L))
    }

    companion object {
        const val MAX_ATTEMPTS = 2
        fun isRecoverable(httpCode: Int?): Boolean = httpCode == 401 || httpCode == 403 || httpCode == 410

        fun codeFromMessage(message: String?): Int? {
            if (message == null) return null
            return Regex("(?:Response code: |^HTTP )(\\d{3})\\b").find(message)?.groupValues?.get(1)?.toIntOrNull()
        }
    }
}
