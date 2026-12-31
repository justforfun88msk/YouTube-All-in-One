package ru.charikov.ytmcar.vless

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

enum class AutoVpnAction {
    /** Built-in Xray/AWG proxy is already running. */
    USE_EXISTING_BUILTIN,
    /** No saved VLESS or AmneziaWG profile; proceed directly. */
    NO_CONFIG_DIRECT,
    /** External head-unit system VPN is active AND reaches YouTube directly; avoid double-VPN conflict. */
    BYPASS_EXTERNAL_VPN,
    /** Start the configured built-in VPN tunnel. */
    START_BUILTIN_VPN
}

/**
 * Pure-Kotlin decision policy for auto-starting built-in VPN on playback / video / search.
 */
object AutoVpnPolicy {
    fun decide(
        builtinRunning: Boolean,
        hasSavedConfig: Boolean,
        externalSystemVpnActive: Boolean,
        externalDirectYouTubeReachable: Boolean
    ): AutoVpnAction {
        if (builtinRunning) return AutoVpnAction.USE_EXISTING_BUILTIN
        if (!hasSavedConfig) return AutoVpnAction.NO_CONFIG_DIRECT
        if (externalSystemVpnActive && externalDirectYouTubeReachable) {
            return AutoVpnAction.BYPASS_EXTERNAL_VPN
        }
        return AutoVpnAction.START_BUILTIN_VPN
    }
}

/**
 * Detects whether another app or the car head unit itself has an active Android system VPN
 * (when our own [SystemVpnService] is NOT running).
 */
object ExternalVpnDetector {
    fun isExternalSystemVpnActive(context: Context): Boolean {
        if (SystemVpnService.isSystemVpnActive) return false
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val activeNet = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(activeNet) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        } catch (_: Exception) {
            false
        }
    }
}

data class YouTubeProbeResult(
    val reachable: Boolean,
    val latencyMs: Long,
    val httpCode: Int = 0,
    val errorReason: String? = null
)

/**
 * Fast HEAD probe to https://www.youtube.com/generate_204 to verify real YouTube reachability
 * either directly (through an external system VPN) or through our local HTTP proxy (127.0.0.1:10809).
 */
object YouTubeReachabilityProbe {
    const val PROBE_URL = "https://www.youtube.com/generate_204"
    const val DIRECT_TIMEOUT_MS = 2_500L
    const val PROXY_TIMEOUT_MS = 5_000L

    suspend fun probeDirect(timeoutMs: Long = DIRECT_TIMEOUT_MS): YouTubeProbeResult =
        probe(Proxy.NO_PROXY, timeoutMs)

    suspend fun probeViaLocalProxy(
        port: Int = XrayManager.HTTP_PORT,
        timeoutMs: Long = PROXY_TIMEOUT_MS
    ): YouTubeProbeResult =
        probe(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", port)), timeoutMs)

    private val baseClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .followRedirects(false)
            .build()
    }

    private suspend fun probe(proxy: Proxy, timeoutMs: Long): YouTubeProbeResult = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        try {
            val client = baseClient.newBuilder()
                .proxy(proxy)
                .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .writeTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .build()
            val req = Request.Builder()
                .url(PROBE_URL)
                .head()
                .header("User-Agent", "Mozilla/5.0")
                .build()
            client.newCall(req).execute().use { resp ->
                val ms = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                val ok = resp.code == 204 || resp.code == 200
                if (ok) {
                    YouTubeProbeResult(reachable = true, latencyMs = ms, httpCode = resp.code)
                } else {
                    YouTubeProbeResult(
                        reachable = false,
                        latencyMs = ms,
                        httpCode = resp.code,
                        errorReason = "HTTP " + resp.code
                    )
                }
            }
        } catch (e: Exception) {
            val ms = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
            val reason = (e.javaClass.simpleName + ": " + (e.message ?: "timeout")).take(100)
            YouTubeProbeResult(reachable = false, latencyMs = ms, errorReason = reason)
        }
    }
}
