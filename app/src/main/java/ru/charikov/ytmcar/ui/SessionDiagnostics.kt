package ru.charikov.ytmcar.ui

/** Local state only; a stored credential is not proof of server acceptance. No secret is logged. */
object SessionDiagnostics {
    enum class OAuthState { ABSENT, VALID_LOCALLY, EXPIRED, EXPIRY_UNKNOWN }

    fun oauthState(hasToken: Boolean, expiresAtMs: Long, nowMs: Long): OAuthState = when {
        !hasToken -> OAuthState.ABSENT
        expiresAtMs <= 0L -> OAuthState.EXPIRY_UNKNOWN
        expiresAtMs <= nowMs -> OAuthState.EXPIRED
        else -> OAuthState.VALID_LOCALLY
    }

    fun storedState(hasToken: Boolean, expiresAtMs: Long, nowMs: Long, hasCookies: Boolean): String =
        "OAuth=" + oauthState(hasToken, expiresAtMs, nowMs).name + "; cookies=" + (if (hasCookies) "present" else "absent")

    fun videoRequestState(hasOAuth: Boolean, hasCookies: Boolean): String =
        "Video auth: OAuth=" + (if (hasOAuth) "present" else "absent") +
            "; cookies=" + (if (hasCookies) "present" else "absent")
}
