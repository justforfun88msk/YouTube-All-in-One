package ru.charikov.ytmcar.ui

import java.net.URI
import java.net.URLEncoder
import java.net.URLDecoder
import java.util.Locale

/** Presentation state only. No device-access token, refresh token or client secret reaches the wizard. */
object WizardAuthPresentation {
    enum class Phase { IDLE, REQUESTING, WAITING, CONFIRMED, FAILED }
    enum class Screen { GUEST, REQUESTING, QR, FINAL_CHECK, CODE_EXPIRED, CONFIRMED, SAVED, SAVED_EXPIRED, SAVED_UNKNOWN, FAILED }

    data class Code(val userCode: String, val verificationUrl: String, val deadlineElapsedMs: Long) {
        val qrTarget: String? get() = WizardAuthPresentation.qrTarget(verificationUrl, userCode)
        fun remainingSeconds(nowElapsedMs: Long): Long =
            ((deadlineElapsedMs - nowElapsedMs).coerceAtLeast(0L) + 999L) / 1000L
    }

    data class Snapshot(
        val oauth: SessionDiagnostics.OAuthState,
        val hasCookies: Boolean = false,
        val phase: Phase = Phase.IDLE,
        val serverConfirmed: Boolean = false,
        val code: Code? = null,
        val detail: String = "",
        val pollInFlight: Boolean = false
    )

    data class ViewState(val screen: Screen, val canFinish: Boolean, val canRequest: Boolean, val code: Code?)

    /** QR links only to trusted HTTPS verification destinations; manual user code always remains visible. */
    fun qrTarget(verificationUrl: String, userCode: String): String? {
        if (verificationUrl.length > 512 || !userCode.matches(Regex("[A-Za-z0-9 -]{1,64}"))
            || userCode.isBlank()) return null
        val uri = runCatching { URI(verificationUrl.trim()) }.getOrNull() ?: return null
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        if (!uri.scheme.equals("https", ignoreCase = true) || uri.userInfo != null ||
            uri.port !in listOf(-1, 443)) return null
        // Only known device-confirmation destinations. Avoid generic redirect/short-link paths.
        val base = when {
            host in setOf("google.com", "www.google.com", "accounts.google.com") &&
                uri.rawPath == "/device" -> "https://www.google.com/device"
            host in setOf("youtube.com", "www.youtube.com") &&
                uri.rawPath == "/activate" -> "https://www.youtube.com/activate"
            else -> return null
        }
        val seen = mutableSetOf<String>()
        for (part in uri.rawQuery.orEmpty().split('&').filter { it.isNotEmpty() }) {
            val key = part.substringBefore('=')
            val value = runCatching { URLDecoder.decode(part.substringAfter('=', ""), "UTF-8") }.getOrNull()
                ?: return null
            if (!seen.add(key)) return null
            when (key) {
                "user_code" -> if (value != userCode) return null
                "hl" -> if (!value.matches(Regex("[A-Za-z0-9-]{1,16}"))) return null
                else -> return null
            }
        }
        // Canonical link, using the same code shown to the person. Never relay arbitrary query/fragment.
        return base + "?user_code=" + URLEncoder.encode(userCode, "UTF-8")
    }

    fun codeDeadline(nowElapsedMs: Long, expiresInSec: Int): Long? =
        if (expiresInSec <= 0 || nowElapsedMs < 0 || nowElapsedMs > Long.MAX_VALUE - expiresInSec * 1000L) null
        else nowElapsedMs + expiresInSec * 1000L

    /** Reject impossible expiry or empty tokens before reporting a server-confirmed login. */
    fun validTokenExpiry(nowWallMs: Long, nonBlankToken: Boolean, expirySec: Long): Long? {
        if (!nonBlankToken || nowWallMs <= 0 || expirySec <= 0 || expirySec > (Long.MAX_VALUE - nowWallMs) / 1000L) return null
        return nowWallMs + expirySec * 1000L
    }

    fun view(snapshot: Snapshot, nowElapsedMs: Long): ViewState {
        val valid = snapshot.oauth == SessionDiagnostics.OAuthState.VALID_LOCALLY
        val screen = when (snapshot.phase) {
            Phase.REQUESTING -> Screen.REQUESTING
            Phase.WAITING -> if (snapshot.code != null && snapshot.code.deadlineElapsedMs > nowElapsedMs &&
                snapshot.code.qrTarget != null) Screen.QR
                else if (snapshot.pollInFlight) Screen.FINAL_CHECK else Screen.CODE_EXPIRED
            Phase.FAILED -> Screen.FAILED
            else -> when (snapshot.oauth) {
                SessionDiagnostics.OAuthState.VALID_LOCALLY ->
                    if (snapshot.serverConfirmed) Screen.CONFIRMED else Screen.SAVED
                SessionDiagnostics.OAuthState.EXPIRED -> Screen.SAVED_EXPIRED
                SessionDiagnostics.OAuthState.EXPIRY_UNKNOWN -> Screen.SAVED_UNKNOWN
                SessionDiagnostics.OAuthState.ABSENT -> Screen.GUEST
            }
        }
        val pending = screen == Screen.REQUESTING || screen == Screen.QR || screen == Screen.FINAL_CHECK
        return ViewState(
            screen, canFinish = valid && !pending && snapshot.phase != Phase.WAITING,
            canRequest = !pending && !valid, code = snapshot.code.takeIf { screen == Screen.QR }
        )
    }
}
