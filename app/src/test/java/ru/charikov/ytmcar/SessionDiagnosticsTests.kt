package ru.charikov.ytmcar

import org.junit.Assert.*
import org.junit.Test
import ru.charikov.ytmcar.ui.SessionDiagnostics
import ru.charikov.ytmcar.ui.SessionDiagnostics.OAuthState

class SessionDiagnosticsTests {
    @Test fun localExpiryIsNotServerAcceptance() {
        assertEquals(OAuthState.ABSENT, SessionDiagnostics.oauthState(false, 5000, 1000))
        assertEquals(OAuthState.VALID_LOCALLY, SessionDiagnostics.oauthState(true, 5000, 1000))
        assertEquals(OAuthState.EXPIRED, SessionDiagnostics.oauthState(true, 1000, 1000))
        assertEquals(OAuthState.EXPIRY_UNKNOWN, SessionDiagnostics.oauthState(true, 0, 1000))
    }
    @Test fun loggedInChallengeIsNotMisrepresentedAsMissingAccount() {
        val error = ru.charikov.ytmcar.ui.UserFacingErrors.from(
            ru.charikov.ytmcar.ui.StreamResolveException("HTTP 403", listOf("LOGIN_REQUIRED")),
            ru.charikov.ytmcar.ui.ErrorContext.STREAM, true
        )
        assertEquals(ru.charikov.ytmcar.ui.ErrorKind.ANTI_BOT, error.kind)
        assertTrue(error.message.contains("текущую сессию"))
        assertTrue(error.requiresLogin)
    }
    @Test fun safeDiagnosticSeparatesSessionSources() {
        assertEquals("OAuth=VALID_LOCALLY; cookies=absent", SessionDiagnostics.storedState(true, 5000, 1000, false))
        assertEquals("Video auth: OAuth=absent; cookies=absent", SessionDiagnostics.videoRequestState(false, false))
        assertEquals("Video auth: OAuth=present; cookies=absent", SessionDiagnostics.videoRequestState(true, false))
        assertEquals("Video auth: OAuth=absent; cookies=present", SessionDiagnostics.videoRequestState(false, true))
        assertEquals("Video auth: OAuth=present; cookies=present", SessionDiagnostics.videoRequestState(true, true))
    }
}
