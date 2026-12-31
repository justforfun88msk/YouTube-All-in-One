package ru.charikov.ytmcar.ytm

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.UUID

object DeviceAuthManager {
    private const val DEVICE_CODE_URL = "https://www.youtube.com/o/oauth2/device/code"
    private const val TOKEN_URL = "https://www.youtube.com/o/oauth2/token"
    private const val SCOPE = "http://gdata.youtube.com https://www.googleapis.com/auth/youtube-paid-content"
    private const val TV_UA = "Mozilla/5.0 (PS4; Leanback Shell) Gecko/20100101 Firefox/65.0 LeanbackShell/01.00.01.75 Sony PS4/ (PS4, , no, CH)"

    private val oauthId = ru.charikov.ytmcar.BuildConfig.DEVICE_CLIENT_ID
    private val oauthSecret = ru.charikov.ytmcar.BuildConfig.DEVICE_CLIENT_SECRET

    suspend fun requestDeviceCode(client: OkHttpClient): Result<DeviceCodeSession> = withContext(Dispatchers.IO) {
        try {
            check(oauthId.isNotBlank() && oauthSecret.isNotBlank()) {
                "OAuth для этой сборки не настроен. Используйте гостевой режим."
            }
            postDeviceCode(client, oauthId, oauthSecret)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun postDeviceCode(client: OkHttpClient, clientId: String, clientSecret: String): Result<DeviceCodeSession> {
        val body = FormBody.Builder()
            .add("client_id", clientId)
            .add("scope", SCOPE)
            .add("device_id", UUID.randomUUID().toString())
            .add("device_model", "ytlr::")
            .build()
        val req = Request.Builder()
            .url(DEVICE_CODE_URL)
            .post(body)
            .header("User-Agent", TV_UA)
            .build()
        client.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                return Result.failure(IllegalStateException("HTTP " + resp.code + ": " + text.take(160)))
            }
            val j = JSONObject(text)
            if (j.has("error")) {
                return Result.failure(IllegalStateException(j.optString("error_description", j.optString("error"))))
            }
            return Result.success(
                DeviceCodeSession(
                    deviceCode = j.getString("device_code"),
                    userCode = j.getString("user_code"),
                    verificationUrl = j.optString("verification_url", "https://www.google.com/device"),
                    intervalSec = j.optInt("interval", 5),
                    expiresInSec = j.optInt("expires_in", 1800),
                    clientId = clientId,
                    clientSecret = clientSecret
                )
            )
        }
    }

    suspend fun pollToken(
        client: OkHttpClient,
        session: DeviceCodeSession
    ): Result<OAuthTokenResult> = withContext(Dispatchers.IO) {
        try {
            val fb = FormBody.Builder()
                .add("client_id", session.clientId)
                .add("client_secret", session.clientSecret)
                .add("code", session.deviceCode)
                .add("grant_type", "http://oauth.net/grant_type/device/1.0")
                .build()
            val req = Request.Builder()
                .url(TOKEN_URL)
                .post(fb)
                .header("User-Agent", TV_UA)
                .build()
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                val j = JSONObject(text)
                if (j.has("access_token")) {
                    Result.success(
                        OAuthTokenResult(
                            accessToken = j.getString("access_token"),
                            refreshToken = j.optString("refresh_token"),
                            expiresInSec = j.optLong("expires_in", 3600L)
                        )
                    )
                } else {
                    Result.failure(IllegalStateException(j.optString("error", "authorization_pending")))
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun refreshAccessToken(
        client: OkHttpClient,
        refreshToken: String,
        clientId: String = oauthId,
        clientSecret: String = oauthSecret
    ): Result<OAuthTokenResult> = withContext(Dispatchers.IO) {
        try {
            val fb = FormBody.Builder()
                .add("client_id", clientId.ifBlank { oauthId })
                .add("client_secret", clientSecret.ifBlank { oauthSecret })
                .add("refresh_token", refreshToken)
                .add("grant_type", "refresh_token")
                .build()
            val req = Request.Builder()
                .url(TOKEN_URL)
                .post(fb)
                .header("User-Agent", TV_UA)
                .build()
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                val j = JSONObject(text)
                if (j.has("access_token")) {
                    Result.success(
                        OAuthTokenResult(
                            accessToken = j.getString("access_token"),
                            refreshToken = j.optString("refresh_token", refreshToken).ifBlank { refreshToken },
                            expiresInSec = j.optLong("expires_in", 3600L)
                        )
                    )
                } else {
                    Result.failure(IllegalStateException(j.optString("error", "refresh_failed")))
                }
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}

/** Decides whether an OAuth access token obtained by a refresh may still be stored. */
object OAuthRefreshGuard {
    fun shouldCommitRefreshedToken(
        startGen: Long,
        currentGen: Long,
        startRefreshToken: String,
        currentRefreshToken: String
    ): Boolean =
        startGen == currentGen &&
            currentRefreshToken.isNotBlank() &&
            startRefreshToken.trim() == currentRefreshToken.trim()
}
