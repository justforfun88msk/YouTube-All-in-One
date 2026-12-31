package ru.charikov.ytmcar

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.EncodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Assert.*
import org.junit.Test
import ru.charikov.ytmcar.ui.SessionDiagnostics.OAuthState
import ru.charikov.ytmcar.ui.WizardAuthPresentation as Auth

class WizardAuthPresentationTests {
    private val code = Auth.Code("TEST-CODE", "https://www.google.com/device", 10_000)
    private fun snapshot(
        phase: Auth.Phase, oauth: OAuthState = OAuthState.ABSENT,
        verified: Boolean = false, deviceCode: Auth.Code? = null, cookies: Boolean = false
    ) = Auth.Snapshot(oauth, cookies, phase, verified, deviceCode)

    @Test fun guestCannotFinishAsAuthorized() {
        val view = Auth.view(snapshot(Auth.Phase.IDLE), 100)
        assertEquals(Auth.Screen.GUEST, view.screen)
        assertFalse(view.canFinish)
        assertTrue(view.canRequest)
        assertNull(view.code)
    }

    @Test fun requestingBlocksDuplicateAndFalseCompletionEvenWithSavedSession() {
        val view = Auth.view(snapshot(Auth.Phase.REQUESTING, OAuthState.VALID_LOCALLY), 100)
        assertEquals(Auth.Screen.REQUESTING, view.screen)
        assertFalse(view.canFinish)
        assertFalse(view.canRequest)
        assertNull(view.code)
    }

    @Test fun waitingShowsQrAndNotDone() {
        val view = Auth.view(snapshot(Auth.Phase.WAITING, deviceCode = code), 1_000)
        assertEquals(Auth.Screen.QR, view.screen)
        assertEquals(code, view.code)
        assertFalse(view.canFinish)
        assertFalse(view.canRequest)
        assertEquals(9L, code.remainingSeconds(1_000))
    }

    @Test fun codeExpiresAndCannotBeDisplayedOrComplete() {
        val view = Auth.view(snapshot(Auth.Phase.WAITING, OAuthState.VALID_LOCALLY, deviceCode = code), 10_000)
        assertEquals(Auth.Screen.CODE_EXPIRED, view.screen)
        assertNull(view.code)
        assertFalse(view.canFinish)
        assertFalse(view.canRequest)
        assertEquals(0L, code.remainingSeconds(11_000))
    }

    @Test fun onlyFreshServerConfirmationShowsConnected() {
        val fresh = Auth.view(snapshot(Auth.Phase.CONFIRMED, OAuthState.VALID_LOCALLY, verified = true), 100)
        assertEquals(Auth.Screen.CONFIRMED, fresh.screen)
        assertTrue(fresh.canFinish)
        assertNull(fresh.code)
        val saved = Auth.view(snapshot(Auth.Phase.IDLE, OAuthState.VALID_LOCALLY), 100)
        assertEquals(Auth.Screen.SAVED, saved.screen)
        assertTrue(saved.canFinish)
        assertFalse(saved.canRequest)
        assertFalse(fresh.canRequest)
        val expired = Auth.view(snapshot(Auth.Phase.CONFIRMED, OAuthState.EXPIRED, verified = true), 100)
        assertEquals(Auth.Screen.SAVED_EXPIRED, expired.screen)
        assertFalse(expired.canFinish)
    }

    @Test fun cookieOnlyIsNotConfirmedOauth() {
        val view = Auth.view(snapshot(Auth.Phase.IDLE, cookies = true), 100)
        assertEquals(Auth.Screen.GUEST, view.screen)
        assertFalse(view.canFinish)
    }

    @Test fun denialCanRetryAndRetainsOldSavedSessionWithoutClaimingSuccess() {
        val error = Auth.view(snapshot(Auth.Phase.FAILED), 100)
        assertEquals(Auth.Screen.FAILED, error.screen)
        assertTrue(error.canRequest)
        assertFalse(error.canFinish)
        val saved = Auth.view(snapshot(Auth.Phase.FAILED, OAuthState.VALID_LOCALLY), 100)
        assertEquals(Auth.Screen.FAILED, saved.screen)
        assertTrue(saved.canFinish)
        assertFalse(saved.canRequest)
    }

    @Test fun qrUsesTrustedHttpsAndEncodesCode() {
        assertEquals("https://www.google.com/device?user_code=AB-CD+EF",
            Auth.qrTarget("https://www.google.com/device", "AB-CD EF"))
        assertEquals("https://www.google.com/device?user_code=ABC",
            Auth.qrTarget("https://www.google.com/device?hl=ru#fragment", "ABC"))
        assertEquals("https://www.google.com/device?user_code=ABC",
            Auth.qrTarget("https://www.google.com/device?user_code=ABC", "ABC"))
        assertNull(Auth.qrTarget("http://www.google.com/device", "ABC"))
        assertNull(Auth.qrTarget("https://google.com.evil.example/device", "ABC"))
        assertNull(Auth.qrTarget("https://evil.example@google.com/device", "ABC"))
        assertNull(Auth.qrTarget("https://www.google.com:12345/device", "ABC"))
        assertNull(Auth.qrTarget("https://www.google.com/device", ""))
        assertNull(Auth.qrTarget("https://www.google.com/device", "A+B"))
        assertNull(Auth.qrTarget("https://www.google.com/device?user_code=DIFFERENT", "ABC"))
        assertNull(Auth.qrTarget("https://www.google.com/url?q=https://example.invalid", "ABC"))
        assertNull(Auth.qrTarget("https://www.google.com/device?continue=https://example.invalid", "ABC"))
        assertNull(Auth.qrTarget("https://g.co/redirect", "ABC"))
    }

    @Test fun rejectsUnexpectedUrlAndExpiredOrInvalidTokenPayload() {
        val bad = Auth.Code("TEST","https://example.invalid/device",10_000)
        val state = Auth.view(snapshot(Auth.Phase.WAITING, deviceCode=bad),100)
        assertNull(state.code)
        assertEquals(Auth.Screen.CODE_EXPIRED,state.screen)
        assertNull(Auth.codeDeadline(10,0))
        assertEquals(5010L, Auth.codeDeadline(10,5))
        assertNull(Auth.validTokenExpiry(1000L, false, 3600L))
        assertNull(Auth.validTokenExpiry(1000L, true, 0))
        assertNull(Auth.validTokenExpiry(1000L, true, Long.MAX_VALUE))
        assertEquals(3_601_000L, Auth.validTokenExpiry(1000L,true,3600L))
    }

    @Test fun qrActuallyDecodesTheVerificationLink() {
        val expected = code.qrTarget!!
        val matrix = QRCodeWriter().encode(expected, BarcodeFormat.QR_CODE, 384, 384,
            mapOf(EncodeHintType.MARGIN to 4, EncodeHintType.CHARACTER_SET to "UTF-8"))
        val pixels = IntArray(matrix.width * matrix.height) { i ->
            if (matrix.get(i % matrix.width, i / matrix.width)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        }
        val decoded = QRCodeReader().decode(BinaryBitmap(HybridBinarizer(RGBLuminanceSource(matrix.width,matrix.height,pixels))))
        assertEquals(expected, decoded.text)
    }
    @Test fun expiredWhileFinalPollInFlightWaitsWithoutStaleQrOrDuplicateRequest() {
        val finalPoll = snapshot(Auth.Phase.WAITING, deviceCode=code).copy(pollInFlight=true)
        val view = Auth.view(finalPoll, 10_001)
        assertEquals(Auth.Screen.FINAL_CHECK,view.screen)
        assertNull(view.code)
        assertFalse(view.canFinish)
        assertFalse(view.canRequest)
    }
}
