package ru.charikov.ytmcar.video

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import ru.charikov.ytmcar.ui.GuestMode
import ru.charikov.ytmcar.ui.StreamResolveException
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import ru.charikov.ytmcar.media.LoudnessNormalizer
import ru.charikov.ytmcar.vless.VpnLogBuffer
import ru.charikov.ytmcar.ytm.CookieAuthManager
import ru.charikov.ytmcar.ytm.StreamRetryHelper
import ru.charikov.ytmcar.ytm.TvJsDecipherer
import ru.charikov.ytmcar.ytm.YtmClient
import java.io.IOException
import java.net.URLDecoder

class YtVideoClient(
    private val httpClientProvider: () -> OkHttpClient,
    private val oauthTokenProvider: () -> String,
    private val tokenRefresher: (suspend () -> String?)? = null,
    private val decipherer: TvJsDecipherer? = null,
    private val cookieProvider: () -> String = { "" },
    private val poTokenProvider: ru.charikov.ytmcar.ytm.PoTokenProvider? = null
) {
    fun invalidateGuestPoToken() {
        poTokenProvider?.invalidate()
    }

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    fun httpClient(): OkHttpClient = httpClientProvider()

    /**
     * Drops the cached TV player JS program so the next TVHTML5 resolve re-fetches a fresh one.
     * Called when a TVHTML5 stream is rejected with HTTP 401/403/410 (mirrors Music mode).
     */
    fun invalidateTvDecipherer() {
        decipherer?.invalidate()
    }

    internal fun isTvHtml5Client(clientName: String?): Boolean =
        clientName?.uppercase()?.startsWith("TVHTML5") == true

    /** Pure decision: a TVHTML5 video stream rejected by HTTP 401/403/410 means the cached TV JS may be stale. */
    fun shouldInvalidateTvDeciphererOnPlaybackError(clientName: String?, httpCode: Int?): Boolean =
        isTvHtml5Client(clientName) && (httpCode == 401 || httpCode == 403 || httpCode == 410)

    private suspend fun freshOAuthToken(): String {
        val current = oauthTokenProvider().trim()
        if (tokenRefresher != null) {
            val refreshed = try { tokenRefresher.invoke()?.trim() } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; null }
            if (!refreshed.isNullOrEmpty()) return refreshed
        }
        return current
    }

    private fun tvContext(): JSONObject = JSONObject().apply {
        put("client", JSONObject().apply {
            put("clientName", "TVHTML5")
            put("clientVersion", "7.20261201.10.00")
            put("hl", "ru")
            put("gl", "US")
        })
    }

    private fun webContext(): JSONObject = JSONObject().apply {
        put("client", JSONObject().apply {
            put("clientName", "WEB")
            put("clientVersion", "2.20261201.01.00")
            put("hl", "ru")
            put("gl", "US")
        })
    }

    private suspend fun postTv(endpoint: String, payload: JSONObject): JSONObject {
        payload.put("context", tvContext())
        val token = freshOAuthToken()
        val reqBuilder = Request.Builder()
            .url("https://www.youtube.com/youtubei/v1/" + endpoint + "?prettyPrint=false")
            .post(payload.toString().toRequestBody(jsonMedia))
            .header("User-Agent", TV_LEANBACK_UA)
            .header("Origin", "https://www.youtube.com")
            .header("X-YouTube-Client-Name", "7")
            .header("X-YouTube-Client-Version", "7.20261201.10.00")
        if (token.isNotEmpty()) {
            reqBuilder.header("Authorization", "Bearer " + token)
        }
        httpClientProvider().newCall(reqBuilder.build()).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("YouTube TV HTTP " + resp.code)
            }
            return JSONObject(body)
        }
    }

    private fun postWeb(endpoint: String, payload: JSONObject): JSONObject {
        payload.put("context", webContext())
        val req = Request.Builder()
            .url("https://www.youtube.com/youtubei/v1/" + endpoint + "?prettyPrint=false")
            .post(payload.toString().toRequestBody(jsonMedia))
            .header("User-Agent", WEB_UA)
            .header("Origin", "https://www.youtube.com")
            .build()
        httpClientProvider().newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("YouTube Web HTTP " + resp.code)
            }
            return JSONObject(body)
        }
    }

    private val guestHomeRound = java.util.concurrent.atomic.AtomicInteger(0)

    suspend fun getHomeFeed(continuation: String? = null): Result<VideoFeedPage> = withContext(Dispatchers.IO) {
        try {
            if (GuestVideoFeed.isGuestContinuation(continuation)) {
                return@withContext Result.success(guestHomeContinuation(continuation!!))
            }
            if (continuation.isNullOrBlank() && GuestMode.useGuestVideoHome(oauthTokenProvider())) {
                return@withContext Result.success(guestHomeFeed())
            }
            val payload = JSONObject().apply {
                if (!continuation.isNullOrBlank()) put("continuation", continuation)
                else put("browseId", "FEwhat_to_watch")
            }
            Result.success(parseTvBrowsePage(postTv("browse", payload)))
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Result.failure(e)
        }
    }

    /** Guest «Главная»: anonymous WEB home, falling back to a mix of public topic searches. */
    private suspend fun guestHomeFeed(): VideoFeedPage {
        var webError: Exception? = null
        val web = try {
            GuestVideoFeed.parseWebPage(postWeb("browse", JSONObject().put("browseId", "FEwhat_to_watch")))
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            webError = e
            null
        }
        if (web != null && web.videos.isNotEmpty()) return GuestVideoFeed.merge(listOf("browse" to web))
        // A dead connection will fail the topic searches too; surface it right away.
        if (webError is java.net.UnknownHostException || webError is java.net.ConnectException ||
            webError is java.net.SocketTimeoutException) throw webError
        val topics = GuestVideoFeed.topicsFor(guestHomeRound.getAndIncrement())
        val pages = fetchGuestPages(topics.map { q ->
            "search" to JSONObject().put("query", q).put("params", GuestVideoFeed.VIDEO_ONLY_SEARCH_PARAMS)
        }, webError)
        val merged = GuestVideoFeed.merge(pages)
        if (merged.videos.isEmpty()) throw (webError ?: IllegalStateException("empty guest home feed"))
        return merged
    }

    private suspend fun guestHomeContinuation(token: String): VideoFeedPage {
        val sources = GuestVideoFeed.decode(token)
        if (sources.isEmpty()) return VideoFeedPage(emptyList())
        return GuestVideoFeed.merge(fetchGuestPages(sources.map { it.endpoint to JSONObject().put("continuation", it.token) }, null))
    }

    private suspend fun fetchGuestPages(requests: List<Pair<String, JSONObject>>, priorError: Exception?): List<Pair<String, VideoFeedPage>> {
        val results = coroutineScope {
            requests.map { (ep, payload) ->
                async(Dispatchers.IO) {
                    try {
                        Result.success(ep to GuestVideoFeed.parseWebPage(postWeb(ep, payload)))
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        Result.failure<Pair<String, VideoFeedPage>>(e)
                    }
                }
            }.awaitAll()
        }
        val ok = results.mapNotNull { it.getOrNull() }
        if (ok.isEmpty()) throw (results.firstNotNullOfOrNull { it.exceptionOrNull() } ?: priorError ?: IllegalStateException("empty guest home feed"))
        return ok
    }

    suspend fun getSubscriptions(continuation: String? = null): Result<VideoFeedPage> = withContext(Dispatchers.IO) {
        try {
            val payload = JSONObject().apply {
                if (!continuation.isNullOrBlank()) put("continuation", continuation)
                else put("browseId", "FEsubscriptions")
            }
            Result.success(parseTvBrowsePage(postTv("browse", payload)))
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Result.failure(e)
        }
    }

    suspend fun getChannelVideos(
        browseId: String,
        browseParams: String = "",
        continuation: String? = null
    ): Result<VideoFeedPage> = withContext(Dispatchers.IO) {
        try {
            val payload = JSONObject().apply {
                if (!continuation.isNullOrBlank()) {
                    put("continuation", continuation)
                } else {
                    put("browseId", browseId.ifBlank { "FEsubscriptions" })
                    if (browseParams.isNotBlank()) put("params", browseParams)
                }
            }
            Result.success(parseTvBrowsePage(postTv("browse", payload)))
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Result.failure(e)
        }
    }

    suspend fun getHistory(continuation: String? = null): Result<VideoFeedPage> = withContext(Dispatchers.IO) {
        try {
            val payload = JSONObject().apply {
                if (!continuation.isNullOrBlank()) put("continuation", continuation)
                else put("browseId", "FEhistory")
            }
            Result.success(parseTvBrowsePage(postTv("browse", payload)))
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Result.failure(e)
        }
    }

    suspend fun getPlaylists(): Result<List<VideoPlaylistItem>> = withContext(Dispatchers.IO) {
        try {
            val root = postTv("browse", JSONObject().put("browseId", "FElibrary"))
            val parsed = parseTvPlaylists(root).toMutableList()
            if (parsed.none { it.browseId.equals("VLWL", ignoreCase = true) }) {
                parsed.add(
                    0,
                    VideoPlaylistItem(
                        playlistId = "WL",
                        title = "Смотреть позже",
                        countText = "Плейлист",
                        thumbnailUrl = "",
                        browseId = "VLWL"
                    )
                )
            }
            Result.success(parsed)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Result.failure(e)
        }
    }

    suspend fun getPlaylistVideos(browseId: String, continuation: String? = null): Result<VideoFeedPage> = withContext(Dispatchers.IO) {
        try {
            val normalized = if (browseId.startsWith("VL") || browseId.startsWith("FE")) browseId else "VL" + browseId
            val payload = JSONObject().apply {
                if (!continuation.isNullOrBlank()) put("continuation", continuation)
                else put("browseId", normalized)
            }
            Result.success(parseTvBrowsePage(postTv("browse", payload)))
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Result.failure(e)
        }
    }

    suspend fun searchVideos(query: String, continuation: String? = null): Result<VideoFeedPage> = withContext(Dispatchers.IO) {
        try {
            val payload = JSONObject().apply {
                if (!continuation.isNullOrBlank()) put("continuation", continuation)
                else put("query", query)
            }
            Result.success(parseWebSearchPage(postWeb("search", payload)))
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Result.failure(e)
        }
    }

    suspend fun getRelatedVideos(videoId: String): Result<List<VideoItem>> = withContext(Dispatchers.IO) {
        try {
            val guest = GuestMode.useGuestVideoHome(oauthTokenProvider())
            val page = if (!guest) {
                parseTvBrowsePage(postTv("next", JSONObject().put("videoId", videoId)))
            } else {
                val tv = try {
                    parseTvBrowsePage(postTv("next", JSONObject().put("videoId", videoId)))
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    null
                }
                if (tv != null && tv.videos.any { it.videoId != videoId }) tv
                else GuestVideoFeed.parseWebPage(postWeb("next", JSONObject().put("videoId", videoId)))
            }
            Result.success(page.videos.filter { it.videoId != videoId }.take(25))
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Result.failure(e)
        }
    }

    suspend fun getVideoChapters(
        videoId: String,
        shortDescription: String = "",
        durationMs: Long = 0L
    ): List<VideoChapter> = withContext(Dispatchers.IO) {
        val fromNext = try {
            val root = postWeb("next", JSONObject().put("videoId", videoId))
            VideoChaptersParser.parseFromNextJson(root)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            emptyList()
        }
        VideoChaptersParser.mergeAndFallback(fromNext, shortDescription, durationMs)
    }

    private data class PlayerFetchResult(
        val streams: List<ResolvedVideoStream>,
        val storyboardSpec: String? = null,
        val shortDescription: String = "",
        val durationMs: Long = 0L,
        val error: String? = null
    )

    private fun extractMetaFromPlayerRoot(root: JSONObject): Triple<String?, String, Long> {
        val spec = root.optJSONObject("storyboards")
            ?.optJSONObject("playerStoryboardSpecRenderer")
            ?.optString("spec")
            ?.takeIf { it.isNotBlank() }
        val vd = root.optJSONObject("videoDetails")
        val desc = vd?.optString("shortDescription").orEmpty()
        val durMs = (vd?.optString("lengthSeconds")?.toLongOrNull() ?: 0L) * 1000L
        return Triple(spec, desc, durMs)
    }

    /**
     * Resolves playable 360p / 480p / 720p / 1080p video streams (both muxed and adaptive H.264/VP9 + audio).
     * Strategy:
     * 1. VISIONOS 1.02 (direct unencrypted URLs on residential/VPN IPs)
     * 2. TVHTML5 tv_samsung 5.20260707 + OAuth + signatureTimestamp + TvJsDecipherer (works everywhere with TV OAuth!)
     * 3. ANDROID_VR 1.65.10 (direct fallback)
     * 4. IOS 20.10.4 (last-resort fallback)
     */
    private fun playabilityFailureReason(root: JSONObject): String {
        val ps = root.optJSONObject("playabilityStatus")
        val status = ps?.optString("status").orEmpty().trim()
        val reason = ps?.optString("reason").orEmpty().trim()
        return when {
            status.isNotEmpty() && status != "OK" && reason.isNotEmpty() -> "$status: ${reason.take(60)}"
            status.isNotEmpty() && status != "OK" -> status
            else -> "no playable formats (403/empty)"
        }
    }

    private suspend fun executePlayerRequest(req: Request, clientLabel: String): Pair<Int, String> {
        return StreamRetryHelper.executeWithTransientRetry(maxRetries = 2) {
            httpClientProvider().newCall(req).execute().use { resp ->
                if (resp.code == 502 || resp.code == 503 || resp.code == 504) {
                    throw IOException("Transient HTTP " + resp.code + " (" + clientLabel + ")")
                }
                resp.code to resp.body?.string().orEmpty()
            }
        }
    }

    suspend fun resolveVideoStreams(
        videoId: String,
        preferredQuality: VideoQuality = VideoQuality.DEFAULT,
        excludedClients: Set<String> = emptySet(),
        preferredAudio: VideoAudioLanguage = VideoAudioLanguage.DEFAULT
    ): Result<VideoStreamBundle> = withContext(Dispatchers.IO) {
        val token = freshOAuthToken()
        val cookies = CookieAuthManager.normalizeCookies(cookieProvider()).trim()
        val hasCookies = cookies.isNotEmpty()
        VpnLogBuffer.append(ru.charikov.ytmcar.ui.SessionDiagnostics.videoRequestState(token.isNotEmpty(), hasCookies))
        if (token.isEmpty() && !hasCookies) {
            return@withContext resolveGuestVideo(videoId, preferredQuality, excludedClients, preferredAudio)
        }
        val hasTvAuth = (token.isNotEmpty() || hasCookies) && decipherer != null
        var lastErr = "Не удалось получить видеопоток"
        val clientOrder = orderedVideoClients(hasTvAuth = hasTvAuth, hasCookies = hasCookies, excludedClients = excludedClients)
        val clientErrors = mutableListOf<String>()

        for (clientName in clientOrder) {
            try {
                val fetched = when (clientName) {
                    "VISIONOS" -> fetchVisionOsVideoStreams(videoId, preferredAudio)
                    "TVHTML5" -> fetchTvHtml5VideoStreams(videoId, token, cookies, preferredAudio)
                    "ANDROID_VR" -> fetchAndroidVrVideoStreams(videoId, preferredAudio)
                    "IOS" -> fetchIosVideoStreams(videoId, preferredAudio)
                    "WEB_COOKIES" -> fetchWebCookieVideoStreams(videoId, cookies, preferredAudio)
                    else -> PlayerFetchResult(emptyList())
                }
                if (fetched.error != null) {
                    lastErr = fetched.error
                    clientErrors.add("[$clientName]: ${fetched.error}")
                }
                val streams = fetched.streams
                if (streams.isNotEmpty()) {
                    val descChapters = VideoChaptersParser.parseFromDescription(fetched.shortDescription, fetched.durationMs)
                    val chosen = VideoPlayerRules.selectStreamForQuality(streams, preferredQuality) ?: streams.first()
                    // #31: probe once; null means playable. Reuse that result for the error message.
                    val chosenProbeFailure = probeStreamFailureReason(chosen)
                    if (chosenProbeFailure == null) {
                        return@withContext Result.success(
                            VideoStreamBundle(
                                streams = streams,
                                selected = chosen,
                                storyboardSpec = fetched.storyboardSpec,
                                shortDescription = fetched.shortDescription,
                                durationMs = fetched.durationMs,
                                chapters = descChapters
                            )
                        )
                    }
                    // Try any other playable stream in the same response
                    for (alt in VideoPlayerRules.orderProvidedAudioAlternatives(streams)) {
                        if (alt != chosen && probeStreamFailureReason(alt) == null) {
                            return@withContext Result.success(
                                VideoStreamBundle(
                                    streams = streams,
                                    selected = alt,
                                    storyboardSpec = fetched.storyboardSpec,
                                    shortDescription = fetched.shortDescription,
                                    durationMs = fetched.durationMs,
                                    chapters = descChapters
                                )
                            )
                        }
                    }
                    // #25: report the real probe failure (HTTP status / timeout / network), not always "403".
                    val probeErr = chosenProbeFailure + " (" + chosen.clientName + ")"
                    lastErr = probeErr
                    clientErrors.add("[$clientName]: $probeErr")
                    if (isTvHtml5Client(chosen.clientName) || streams.any { isTvHtml5Client(it.clientName) }) {
                        // R2-F2: stale TV player JS -> invalidate so the next attempt re-deciphers.
                        invalidateTvDecipherer()
                    }
                } else if (fetched.error == null) {
                    clientErrors.add("[$clientName]: empty")
                }
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                // #29: a local timeout is a failure of this client, not cancellation of the caller.
                val msg = ("TimeoutCancellationException: " + (e.message ?: "timeout")).take(90)
                lastErr = msg
                clientErrors.add("[$clientName]: $msg")
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                val msg = (e.javaClass.simpleName + ": " + (e.message ?: "error")).take(90)
                lastErr = msg
                clientErrors.add("[$clientName]: $msg")
            }
        }
        for (ce in clientErrors) {
            VpnLogBuffer.append("Video stream fail " + ce)
        }
        val summary = if (clientErrors.isNotEmpty()) {
            clientErrors.joinToString("; ").take(180)
        } else {
            lastErr
        }
        Result.failure(StreamResolveException(summary, clientErrors.toList()))
    }

    @Volatile private var lastGuestClient: String? = null

    /** Guest-only resolution with deep probing and verified HLS fallback. */
    private suspend fun resolveGuestVideo(videoId: String, preferredQuality: VideoQuality, excludedClients: Set<String>, preferredAudio: VideoAudioLanguage): Result<VideoStreamBundle> {
        val http = httpClientProvider()
        val errors = mutableListOf<String>()
        val gs = ru.charikov.ytmcar.ytm.GuestStreams
        for (name in gs.attempts(gs.recoveryOrder(lastGuestClient, excludedClients, decipherer != null))) {
            kotlinx.coroutines.yield()
            val client = gs.CLIENTS.getValue(name)
            try {
                val fetched = gs.fetch(http, name, videoId, poTokenProvider, decipherer)
                val root = fetched.root
                if (root == null) {
                    errors.add("[$name]: " + fetched.error)
                    gs.log("video $name fail " + fetched.error)
                    continue
                }
                val (sb, desc, durMs) = extractMetaFromPlayerRoot(root)
                val sd = root.optJSONObject("streamingData")
                if (sd == null) {
                    val why = playabilityFailureReason(root)
                    errors.add("[$name]: $why")
                    gs.log("video $name fail $why")
                    continue
                }
                fun bundle(streams: List<ResolvedVideoStream>, sel: ResolvedVideoStream) = Result.success(VideoStreamBundle(
                    streams = streams, selected = sel, storyboardSpec = sb, shortDescription = desc, durationMs = durMs,
                    chapters = VideoChaptersParser.parseFromDescription(desc, durMs)))
                val dec = if (client.needsDecipher) decipherer else null
                val skipAdaptive = name == "TVHTML5_SIMPLY" && fetched.pot == null
                val source = if (skipAdaptive) JSONObject(root.toString()).also { it.optJSONObject("streamingData")?.remove("adaptiveFormats") } else root
                val direct = extractVideoStreams(source, client.userAgent, name, dec, preferredAudio).map { s ->
                    s.copy(
                        videoUrl = ru.charikov.ytmcar.ytm.PoTokenProvider.appendPot(s.videoUrl, fetched.pot),
                        audioUrl = s.audioUrl?.let { ru.charikov.ytmcar.ytm.PoTokenProvider.appendPot(it, fetched.pot) }
                    )
                }
                var probeErr: String? = null
                val pick = VideoPlayerRules.selectStreamForQuality(direct, preferredQuality)
                if (pick != null) {
                    probeErr = gs.deepProbe(http, pick.videoUrl, pick.userAgent)
                        ?: pick.audioUrl?.let { a -> gs.deepProbe(http, a, pick.userAgent)?.let { "Аудио: $it" } }
                    if (probeErr == null) {
                        lastGuestClient = name
                        gs.log("video $name ok direct " + pick.qualityLabel + " pot=" + (fetched.pot != null))
                        return bundle(direct, pick)
                    }
                    if (!pick.isMuxed) {
                        val mf = gs.muxedFormat(sd)
                        val mu = mf?.let { ru.charikov.ytmcar.ytm.PoTokenProvider.appendPot(gs.formatUrl(it, dec), fetched.pot) }.orEmpty()
                        if (mf != null && mu.isNotBlank() && gs.deepProbe(http, mu, client.userAgent) == null) {
                            val h = mf.optInt("height", 360).takeIf { it > 0 } ?: 360
                            val s = ResolvedVideoStream(h.toString() + "p", h, mu, null, client.userAgent, name,
                                isMuxed = true, loudnessDb = pick.loudnessDb)
                            gs.log("video $name ok muxed " + s.qualityLabel + " pot=" + (fetched.pot != null))
                            return bundle(listOf(s), s)
                        }
                    }
                }
                val hls = sd.optString("hlsManifestUrl").trim()
                if (hls.isNotEmpty()) {
                    val p = ru.charikov.ytmcar.ytm.HlsSupport.probe(http, hls, client.userAgent, audioOnly = false)
                    if (p.playUrl != null) {
                        lastGuestClient = name
                        gs.log("video $name ok HLS")
                        val h = preferredQuality.maxHeight.coerceIn(360, 1080)
                        val s = ResolvedVideoStream(h.toString() + "p", h, p.playUrl, null, client.userAgent, name + "_HLS",
                            isMuxed = true, loudnessDb = LoudnessNormalizer.parseLoudnessDb(root), isHls = true)
                        return bundle(listOf(s), s)
                    }
                    probeErr = probeErr ?: p.error
                }
                val why = probeErr ?: playabilityFailureReason(root)
                errors.add("[$name]: $why")
                gs.log("video $name fail $why")
                if (lastGuestClient == name) lastGuestClient = null
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                errors.add("[$name]: timeout")
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                val msg = (e.javaClass.simpleName + ": " + (e.message ?: "error")).take(90)
                errors.add("[$name]: $msg")
                gs.log("video $name fail $msg")
            }
        }
        for (ce in errors) VpnLogBuffer.append("Video stream fail $ce")
        val summary = if (errors.isNotEmpty()) errors.joinToString("; ").take(180) else "Не удалось получить видеопоток"
        return Result.failure(StreamResolveException(summary, errors.toList()))
    }

    private suspend fun fetchVisionOsVideoStreams(videoId: String, preferredAudio: VideoAudioLanguage): PlayerFetchResult {
        val payload = JSONObject().apply {
            put("videoId", videoId)
            put("contentCheckOk", true)
            put("racyCheckOk", true)
            put("context", JSONObject().apply {
                put("client", JSONObject().apply {
                    put("clientName", "VISIONOS")
                    put("clientVersion", "1.02")
                    put("deviceMake", "Apple")
                    put("deviceModel", "RealityDevice17,1")
                    put("osName", "visionOS")
                    put("osVersion", "26.5.23O471")
                    put("hl", "ru")
                    put("gl", "US")
                })
            })
        }
        val req = Request.Builder()
            .url("https://www.youtube.com/youtubei/v1/player?prettyPrint=false")
            .post(payload.toString().toRequestBody(jsonMedia))
            .header("User-Agent", YtmClient.VISIONOS_USER_AGENT)
            .header("X-YouTube-Client-Name", "101")
            .header("X-YouTube-Client-Version", "1.02")
            .build()
        val (code, body) = executePlayerRequest(req, "VISIONOS")
        if (code !in 200..299) return PlayerFetchResult(emptyList(), error = "VISIONOS HTTP " + code)
        val root = JSONObject(body)
        val (sb, desc, durMs) = extractMetaFromPlayerRoot(root)
        val streams = extractVideoStreams(root, YtmClient.VISIONOS_USER_AGENT, "VISIONOS", null, preferredAudio)
        val err = if (streams.isEmpty()) playabilityFailureReason(root) else null
        return PlayerFetchResult(streams, sb, desc, durMs, error = err)
    }

    private suspend fun fetchTvHtml5VideoStreams(videoId: String, initialToken: String, cookies: String, preferredAudio: VideoAudioLanguage): PlayerFetchResult {
        val dec = decipherer ?: return PlayerFetchResult(emptyList(), error = "TVHTML5 decipherer unavailable")
        if (initialToken.isEmpty() && cookies.isEmpty()) return PlayerFetchResult(emptyList())

        var sts = dec.getSignatureTimestampOrRetry()
        if (sts <= 0) {
            return PlayerFetchResult(emptyList(), error = "TVHTML5 player JS unavailable (sts=0)")
        }

        suspend fun runTvAttempt(
            clientName: String,
            clientVersion: String,
            stsVal: Int,
            tok: String,
            cookieHeader: String,
            visitorData: String?
        ): Pair<PlayerFetchResult, Pair<String, String?>> {
            val payload = JSONObject().apply {
                put("videoId", videoId)
                put("contentCheckOk", true)
                put("racyCheckOk", true)
                put("playbackContext", JSONObject().apply {
                    put("contentPlaybackContext", JSONObject().apply {
                        put("signatureTimestamp", stsVal)
                    })
                })
                put("context", JSONObject().apply {
                    put("client", JSONObject().apply {
                        put("clientName", clientName)
                        put("clientVersion", clientVersion)
                        put("userAgent", YtmClient.TV_SAMSUNG_USER_AGENT)
                        put("hl", "ru")
                        put("gl", "US")
                        if (!visitorData.isNullOrBlank()) {
                            put("visitorData", visitorData)
                        }
                    })
                    if (clientName == "TVHTML5_SIMPLY_EMBEDDED_PLAYER") {
                        put("thirdParty", JSONObject().apply {
                            put("embedUrl", "https://www.youtube.com/")
                        })
                    }
                })
            }
            val reqBuilder = Request.Builder()
                .url("https://www.youtube.com/youtubei/v1/player?prettyPrint=false")
                .post(payload.toString().toRequestBody(jsonMedia))
                .header("User-Agent", YtmClient.TV_SAMSUNG_USER_AGENT)
                .header("Origin", CookieAuthManager.YOUTUBE_ORIGIN)
                .header("Referer", "https://www.youtube.com/tv")
            if (tok.isNotEmpty()) {
                reqBuilder.header("Authorization", "Bearer " + tok)
            } else if (cookieHeader.isNotEmpty()) {
                for ((k, v) in CookieAuthManager.buildCookieAuthHeaders(cookieHeader, origin = CookieAuthManager.YOUTUBE_ORIGIN)) {
                    reqBuilder.header(k, v)
                }
            }
            val (code, body) = executePlayerRequest(reqBuilder.build(), clientName)
            if (code !in 200..299) {
                return PlayerFetchResult(emptyList(), error = "$clientName HTTP $code") to ("" to visitorData)
            }
            val root = JSONObject(body)
            val respVisitor = root.optJSONObject("responseContext")?.optString("visitorData")?.takeIf { it.isNotBlank() }
            val status = root.optJSONObject("playabilityStatus")?.optString("status").orEmpty()
            val (sb, desc, durMs) = extractMetaFromPlayerRoot(root)
            val streams = extractVideoStreams(root, YtmClient.TV_SAMSUNG_USER_AGENT, clientName, dec, preferredAudio)
            val err = if (streams.isEmpty()) playabilityFailureReason(root) else null
            return PlayerFetchResult(streams, sb, desc, durMs, error = err) to (status to (respVisitor ?: visitorData))
        }

        var currentToken = initialToken
        val (firstRes, firstMeta) = runTvAttempt(
            clientName = "TVHTML5",
            clientVersion = "5.20260707",
            stsVal = sts,
            tok = currentToken,
            cookieHeader = cookies,
            visitorData = null
        )
        if (firstRes.streams.isNotEmpty()) return firstRes

        var lastRes = firstRes
        var latestStatus = firstMeta.first
        var latestVisitor = firstMeta.second

        if (StreamRetryHelper.shouldRetryTvPlayabilityStatus(latestStatus)) {
            dec.invalidate()
            if (tokenRefresher != null && currentToken.isNotEmpty()) {
                val refreshed = try { tokenRefresher.invoke()?.trim().orEmpty() } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; "" }
                if (refreshed.isNotEmpty()) currentToken = refreshed
            }
            val freshSts = dec.getSignatureTimestamp()
            if (freshSts > 0) {
                sts = freshSts
                val (retryRes, retryMeta) = runTvAttempt(
                    clientName = "TVHTML5",
                    clientVersion = "5.20260707",
                    stsVal = sts,
                    tok = currentToken,
                    cookieHeader = cookies,
                    visitorData = latestVisitor
                )
                if (retryRes.streams.isNotEmpty()) return retryRes
                lastRes = retryRes
                latestStatus = retryMeta.first
                latestVisitor = retryMeta.second

                if (currentToken.isNotEmpty() && cookies.isNotEmpty() && StreamRetryHelper.shouldRetryTvPlayabilityStatus(latestStatus)) {
                    val (cookieTvRes, cookieTvMeta) = runTvAttempt(
                        clientName = "TVHTML5",
                        clientVersion = "5.20260707",
                        stsVal = sts,
                        tok = "",
                        cookieHeader = cookies,
                        visitorData = latestVisitor
                    )
                    if (cookieTvRes.streams.isNotEmpty()) return cookieTvRes
                    lastRes = cookieTvRes
                    latestStatus = cookieTvMeta.first
                    latestVisitor = cookieTvMeta.second
                }

                if (StreamRetryHelper.shouldRetryTvPlayabilityStatus(latestStatus)) {
                    val (embRes, _) = runTvAttempt(
                        clientName = "TVHTML5_SIMPLY_EMBEDDED_PLAYER",
                        clientVersion = "2.0",
                        stsVal = sts,
                        tok = currentToken,
                        cookieHeader = cookies,
                        visitorData = latestVisitor
                    )
                    if (embRes.streams.isNotEmpty()) return embRes
                    lastRes = embRes
                }
            }
        }
        return lastRes
    }

    private suspend fun fetchWebCookieVideoStreams(videoId: String, cookies: String, preferredAudio: VideoAudioLanguage): PlayerFetchResult {
        if (cookies.isEmpty()) return PlayerFetchResult(emptyList())
        val sts = decipherer?.getSignatureTimestamp() ?: 0
        val payload = JSONObject().apply {
            put("videoId", videoId)
            put("contentCheckOk", true)
            put("racyCheckOk", true)
            if (sts > 0) {
                put("playbackContext", JSONObject().apply {
                    put("contentPlaybackContext", JSONObject().apply {
                        put("signatureTimestamp", sts)
                    })
                })
            }
            put("context", webContext())
        }
        val reqBuilder = Request.Builder()
            .url(CookieAuthManager.YOUTUBE_ORIGIN + "/youtubei/v1/player?prettyPrint=false")
            .post(payload.toString().toRequestBody(jsonMedia))
            .header("User-Agent", YtmClient.WEB_USER_AGENT)
            .header("Referer", CookieAuthManager.YOUTUBE_ORIGIN + "/watch?v=" + videoId)
            .header("X-YouTube-Client-Name", "1")
            .header("X-YouTube-Client-Version", "2.20261201.01.00")
        for ((k, v) in CookieAuthManager.buildCookieAuthHeaders(cookies, origin = CookieAuthManager.YOUTUBE_ORIGIN)) {
            reqBuilder.header(k, v)
        }
        val (code, body) = executePlayerRequest(reqBuilder.build(), "WEB_COOKIES")
        if (code !in 200..299) return PlayerFetchResult(emptyList(), error = "WEB_COOKIES HTTP " + code)
        val root = JSONObject(body)
        val (sb, desc, durMs) = extractMetaFromPlayerRoot(root)
        val streams = extractVideoStreams(root, YtmClient.WEB_USER_AGENT, "WEB_COOKIES", decipherer, preferredAudio)
        val err = if (streams.isEmpty()) playabilityFailureReason(root) else null
        return PlayerFetchResult(streams, sb, desc, durMs, error = err)
    }

    private suspend fun fetchAndroidVrVideoStreams(videoId: String, preferredAudio: VideoAudioLanguage): PlayerFetchResult {
        val payload = JSONObject().apply {
            put("videoId", videoId)
            put("contentCheckOk", true)
            put("racyCheckOk", true)
            put("context", JSONObject().apply {
                put("client", JSONObject().apply {
                    put("clientName", "ANDROID_VR")
                    put("clientVersion", "1.65.10")
                    put("deviceMake", "Oculus")
                    put("deviceModel", "Quest 3")
                    put("androidSdkVersion", 32)
                    put("osName", "Android")
                    put("osVersion", "12L")
                    put("hl", "ru")
                    put("gl", "US")
                })
            })
        }
        val req = Request.Builder()
            .url("https://www.youtube.com/youtubei/v1/player?prettyPrint=false")
            .post(payload.toString().toRequestBody(jsonMedia))
            .header("User-Agent", YtmClient.ANDROID_VR_USER_AGENT)
            .header("X-YouTube-Client-Name", "28")
            .header("X-YouTube-Client-Version", "1.65.10")
            .build()
        val (code, body) = executePlayerRequest(req, "ANDROID_VR")
        if (code !in 200..299) return PlayerFetchResult(emptyList(), error = "ANDROID_VR HTTP " + code)
        val root = JSONObject(body)
        val (sb, desc, durMs) = extractMetaFromPlayerRoot(root)
        val streams = extractVideoStreams(root, YtmClient.ANDROID_VR_USER_AGENT, "ANDROID_VR", null, preferredAudio)
        val err = if (streams.isEmpty()) playabilityFailureReason(root) else null
        return PlayerFetchResult(streams, sb, desc, durMs, error = err)
    }

    private suspend fun fetchIosVideoStreams(videoId: String, preferredAudio: VideoAudioLanguage): PlayerFetchResult {
        val payload = JSONObject().apply {
            put("videoId", videoId)
            put("contentCheckOk", true)
            put("racyCheckOk", true)
            put("context", JSONObject().apply {
                put("client", JSONObject().apply {
                    put("clientName", "IOS")
                    put("clientVersion", "20.10.4")
                    put("deviceMake", "Apple")
                    put("deviceModel", "iPhone16,2")
                    put("osName", "iPhone")
                    put("osVersion", "18.3.2.22D82")
                    put("hl", "ru")
                    put("gl", "US")
                })
            })
        }
        val req = Request.Builder()
            .url("https://www.youtube.com/youtubei/v1/player?prettyPrint=false")
            .post(payload.toString().toRequestBody(jsonMedia))
            .header("User-Agent", YtmClient.IOS_USER_AGENT)
            .header("X-YouTube-Client-Name", "5")
            .header("X-YouTube-Client-Version", "20.10.4")
            .build()
        val (code, body) = executePlayerRequest(req, "IOS")
        if (code !in 200..299) return PlayerFetchResult(emptyList(), error = "IOS HTTP " + code)
        val root = JSONObject(body)
        val (sb, desc, durMs) = extractMetaFromPlayerRoot(root)
        val streams = extractVideoStreams(root, YtmClient.IOS_USER_AGENT, "IOS", null, preferredAudio)
        val err = if (streams.isEmpty()) playabilityFailureReason(root) else null
        return PlayerFetchResult(streams, sb, desc, durMs, error = err)
    }

    internal suspend fun extractVideoStreams(
        root: JSONObject,
        userAgent: String,
        clientName: String,
        dec: TvJsDecipherer?,
        preferredAudio: VideoAudioLanguage
    ): List<ResolvedVideoStream> {
        val sd = root.optJSONObject("streamingData") ?: return emptyList()
        val loudnessDb = LoudnessNormalizer.parseLoudnessDb(root)
        val formats = sd.optJSONArray("formats") ?: JSONArray()
        val adaptive = sd.optJSONArray("adaptiveFormats") ?: JSONArray()

        suspend fun resolveFmtUrl(f: JSONObject): String? {
            val direct = f.optString("url")
            if (direct.isNotBlank()) {
                return if (dec != null) (dec.decipher(direct, "", "") ?: direct) else direct
            }
            val cipher = f.optString("signatureCipher").ifBlank { f.optString("cipher") }
            if (cipher.isBlank() || dec == null) return null
            val parts = cipher.split("&").associate { kv ->
                val idx = kv.indexOf('=')
                if (idx > 0) kv.substring(0, idx) to URLDecoder.decode(kv.substring(idx + 1), "UTF-8")
                else kv to ""
            }
            val baseUrl = parts["url"] ?: return null
            val s = parts["s"].orEmpty()
            val sp = parts["sp"]?.ifBlank { "sig" } ?: "sig"
            return dec.decipher(baseUrl, sp, s)
        }

        // 1. Prefer the configured language/original among provided audio formats, then codec/bitrate.
        var bestAudioUrl: String? = null
        var bestAudioScore = -1L
        var bestAudioRank = 0
        for (i in 0 until adaptive.length()) {
            val f = adaptive.optJSONObject(i) ?: continue
            val mime = f.optString("mimeType").lowercase()
            if (!mime.startsWith("audio/")) continue
            val score = VideoAudioTrackPolicy.score(f, preferredAudio)
            if (score > bestAudioScore) {
                val u = resolveFmtUrl(f)
                if (!u.isNullOrBlank()) {
                    bestAudioScore = score
                    bestAudioRank = VideoAudioTrackPolicy.rank(f, preferredAudio)
                    bestAudioUrl = u
                }
            }
        }

        val results = mutableListOf<ResolvedVideoStream>()
        val targetHeights = setOf(360, 480, 720, 1080)

        // 2. Adaptive video-only formats (360p, 480p, 720p, 1080p) paired with bestAudioUrl
        if (!bestAudioUrl.isNullOrBlank()) {
            val bestPerHeight = mutableMapOf<Int, Pair<Int, ResolvedVideoStream>>()
            for (i in 0 until adaptive.length()) {
                val f = adaptive.optJSONObject(i) ?: continue
                val mime = f.optString("mimeType").lowercase()
                if (!mime.startsWith("video/")) continue
                val h = f.optInt("height", 0)
                if (h !in targetHeights) continue
                val codecRank = VideoCodecPreference.rank(mime)
                if (codecRank <= 0) continue // Skip AV1 and unknown codecs for Android 9 hardware decode
                val isAvc = codecRank >= 300
                val fps = f.optInt("fps", 30)
                val score = codecRank * 100 + fps
                val prev = bestPerHeight[h]
                if (prev == null || score > prev.first) {
                    val u = resolveFmtUrl(f)
                    if (!u.isNullOrBlank()) {
                        val label = f.optString("qualityLabel").ifBlank { h.toString() + "p" }
                        bestPerHeight[h] = score to ResolvedVideoStream(
                            qualityLabel = h.toString() + "p",
                            height = h,
                            videoUrl = u,
                            audioUrl = bestAudioUrl,
                            userAgent = userAgent,
                            clientName = clientName,
                            codec = if (isAvc) "avc1" else "vp9",
                            isMuxed = false,
                            loudnessDb = loudnessDb,
                            audioPreferenceRank = bestAudioRank
                        )
                    }
                }
            }
            bestPerHeight.values.sortedBy { it.second.height }.forEach { results.add(it.second) }
        }

        // 3. Muxed formats (itag=18 360p, itag=22 720p) as ultra-reliable fallback
        for (i in 0 until formats.length()) {
            val f = formats.optJSONObject(i) ?: continue
            val h = f.optInt("height", 0)
            if (h !in setOf(360, 480, 720)) continue
            val u = resolveFmtUrl(f) ?: continue
            val audioRank = VideoAudioTrackPolicy.rank(f, preferredAudio)
            if (results.none { it.height == h && it.audioPreferenceRank >= audioRank }) {
                results.add(
                    ResolvedVideoStream(
                        qualityLabel = h.toString() + "p",
                        height = h,
                        videoUrl = u,
                        audioUrl = null,
                        userAgent = userAgent,
                        clientName = clientName,
                        codec = "avc1",
                        isMuxed = true,
                        loudnessDb = loudnessDb,
                        audioPreferenceRank = audioRank
                    )
                )
            }
        }

        return results.sortedBy { it.height }
    }

    /**
     * Verifies that the video data source can play [stream].
     * The probe uses a small bounded Range (bytes=0-4095) and accepts HTTP 200 and HTTP 206,
     * matching chunked Range playback.
     */
    internal fun probeStreamPlayable(stream: ResolvedVideoStream): Boolean =
        probeStreamFailureReason(stream) == null

    /**
     * #25: Returns null when [stream] is playable, otherwise a human-readable reason of the actual
     * failure (e.g. "Поток вернул HTTP 403", "SocketTimeoutException: timeout").
     */
    internal fun probeStreamFailureReason(stream: ResolvedVideoStream): String? {
        fun checkUrl(u: String): String? {
            val req = Request.Builder()
                .url(u)
                .header("User-Agent", stream.userAgent)
                .header("Accept-Encoding", "identity")
                .header("Range", "bytes=0-4095")
                .build()
            return try {
                httpClientProvider().newCall(req).execute().use { resp ->
                    if (resp.code != 200 && resp.code != 206) return "Поток вернул HTTP " + resp.code
                    val buf = ByteArray(4096)
                    val read = resp.body?.byteStream()?.read(buf) ?: 0
                    if (read > 0) null else "Поток вернул пустой ответ (HTTP " + resp.code + ")"
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                (e.javaClass.simpleName + ": " + (e.message ?: "сетевая ошибка")).take(90)
            }
        }
        checkUrl(stream.videoUrl)?.let { return it }
        val audio = stream.audioUrl
        if (!audio.isNullOrBlank()) {
            checkUrl(audio)?.let { return "Аудио: " + it }
        }
        return null
    }

    companion object {
        fun orderedVideoClients(
            hasTvAuth: Boolean,
            hasCookies: Boolean = false,
            excludedClients: Set<String> = emptySet()
        ): List<String> {
            val excluded = excludedClients.map { it.trim().uppercase() }.toHashSet()
            val list = mutableListOf("VISIONOS")
            if (hasTvAuth || hasCookies) list.add("TVHTML5")
            list.add("ANDROID_VR")
            list.add("IOS")
            if (hasCookies) list.add("WEB_COOKIES")
            list.removeAll { it in excluded }
            return list
        }

        const val TV_LEANBACK_UA =
            "Mozilla/5.0 (PS4; Leanback Shell) Gecko/20100101 Firefox/65.0 LeanbackShell/01.00.01.75 Sony PS4/ (PS4, , no, CH)"
        const val WEB_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        fun parseTvBrowsePage(root: JSONObject): VideoFeedPage {
            val videos = mutableListOf<VideoItem>()
            val seenIds = HashSet<String>()
            val channels = mutableListOf<ChannelItem>()
            val seenCh = HashSet<String>()
            var continuation: String? = null

            fun walk(node: Any?) {
                when (node) {
                    is JSONObject -> {
                        val tile = node.optJSONObject("tileRenderer")
                        if (tile != null) {
                            parseTileVideo(tile)?.let { v ->
                                if (seenIds.add(v.videoId)) videos.add(v)
                            }
                        }
                        val tab = node.optJSONObject("tabRenderer")
                        if (tab != null) {
                            parseSubscriptionTab(tab)?.let { ch ->
                                if (seenCh.add(ch.browseParams.ifBlank { ch.channelId })) {
                                    channels.add(ch)
                                }
                            }
                        }
                        val keys = node.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            if (k != "tileRenderer") walk(node.opt(k))
                        }
                    }
                    is JSONArray -> {
                        for (i in 0 until node.length()) walk(node.opt(i))
                    }
                }
            }
            walk(root)
            continuation = findPageContinuation(root)
            return VideoFeedPage(videos = videos, channels = channels, continuation = continuation)
        }


        /**
         * Picks the continuation that loads the NEXT PAGE of the feed, not a horizontal
         * shelf continuation (those mostly repeat videos already shown) and not search chips.
         *
         * Priority:
         * 1. sectionListRenderer / sectionListContinuation .continuations
         * 2. gridRenderer / gridContinuation .continuations
         * 3. continuationItemRenderer -> continuationEndpoint.continuationCommand (WEB search)
         * 4. any other nextContinuationData that is not inside a horizontal shelf or chip bar
         */
        fun findPageContinuation(root: JSONObject): String? {
            var sectionTok: String? = null
            var gridTok: String? = null
            var itemTok: String? = null
            var fallbackTok: String? = null

            fun tokenOfContinuations(arr: JSONArray?): String? {
                if (arr == null) return null
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val t = o.optJSONObject("nextContinuationData")?.optString("continuation").orEmpty()
                    if (t.isNotBlank()) return t
                }
                return null
            }

            fun walk(node: Any?, inShelf: Boolean, inChip: Boolean) {
                when (node) {
                    is JSONObject -> {
                        node.optJSONObject("sectionListRenderer")?.let { sl ->
                            if (sectionTok == null) sectionTok = tokenOfContinuations(sl.optJSONArray("continuations"))
                        }
                        node.optJSONObject("sectionListContinuation")?.let { sl ->
                            if (sectionTok == null) sectionTok = tokenOfContinuations(sl.optJSONArray("continuations"))
                        }
                        node.optJSONObject("gridRenderer")?.let { gr ->
                            if (gridTok == null) gridTok = tokenOfContinuations(gr.optJSONArray("continuations"))
                        }
                        node.optJSONObject("gridContinuation")?.let { gr ->
                            if (gridTok == null) gridTok = tokenOfContinuations(gr.optJSONArray("continuations"))
                        }
                        node.optJSONObject("continuationItemRenderer")?.let { cir ->
                            val t = cir.optJSONObject("continuationEndpoint")
                                ?.optJSONObject("continuationCommand")
                                ?.optString("token").orEmpty()
                            if (t.isNotBlank() && itemTok == null) itemTok = t
                        }
                        if (!inShelf && !inChip && fallbackTok == null) {
                            val t = node.optJSONObject("nextContinuationData")?.optString("continuation").orEmpty()
                            if (t.isNotBlank()) fallbackTok = t
                        }
                        val keys = node.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            val childShelf = inShelf || k == "horizontalListRenderer" || k == "horizontalListContinuation"
                            val childChip = inChip || k == "chipCloudRenderer" || k == "chipBar"
                            walk(node.opt(k), childShelf, childChip)
                        }
                    }
                    is JSONArray -> {
                        for (i in 0 until node.length()) walk(node.opt(i), inShelf, inChip)
                    }
                }
            }
            walk(root, false, false)
            return sectionTok ?: gridTok ?: itemTok ?: fallbackTok
        }

        fun parseTvPlaylists(root: JSONObject): List<VideoPlaylistItem> {
            val out = mutableListOf<VideoPlaylistItem>()
            val seen = HashSet<String>()
            fun walk(node: Any?) {
                when (node) {
                    is JSONObject -> {
                        val tile = node.optJSONObject("tileRenderer")
                        if (tile != null && tile.optString("contentType") == "TILE_CONTENT_TYPE_PLAYLIST") {
                            val browseEp = tile.optJSONObject("onSelectCommand")?.optJSONObject("browseEndpoint")
                            val browseId = browseEp?.optString("browseId").orEmpty()
                            val pid = tile.optString("contentId").ifBlank { browseId.removePrefix("VL") }
                            if (browseId.isNotBlank() && seen.add(browseId)) {
                                val hdr = tile.optJSONObject("header")?.optJSONObject("tileHeaderRenderer")
                                val meta = tile.optJSONObject("metadata")?.optJSONObject("tileMetadataRenderer")
                                val title = readText(meta?.optJSONObject("title")).ifBlank { "Плейлист" }
                                val thumb = bestThumbnail(hdr?.optJSONObject("thumbnail")?.optJSONArray("thumbnails"))
                                val countText = extractOverlayBadgeText(hdr?.optJSONArray("thumbnailOverlays"))
                                out.add(
                                    VideoPlaylistItem(
                                        playlistId = pid,
                                        title = title,
                                        countText = countText,
                                        thumbnailUrl = thumb,
                                        browseId = browseId
                                    )
                                )
                            }
                        }
                        val keys = node.keys()
                        while (keys.hasNext()) walk(node.opt(keys.next()))
                    }
                    is JSONArray -> {
                        for (i in 0 until node.length()) walk(node.opt(i))
                    }
                }
            }
            walk(root)
            return out
        }

        fun parseWebSearchPage(root: JSONObject): VideoFeedPage {
            val videos = mutableListOf<VideoItem>()
            val seen = HashSet<String>()
            var continuation: String? = null
            fun walk(node: Any?) {
                when (node) {
                    is JSONObject -> {
                        val vr = node.optJSONObject("videoRenderer")
                        if (vr != null) {
                            val vid = vr.optString("videoId")
                            if (vid.isNotBlank() && seen.add(vid)) {
                                val title = readText(vr.optJSONObject("title"))
                                val chName = readText(vr.optJSONObject("ownerText"))
                                    .ifBlank { readText(vr.optJSONObject("longBylineText")) }
                                val chId = vr.optJSONObject("ownerText")
                                    ?.optJSONArray("runs")?.optJSONObject(0)
                                    ?.optJSONObject("navigationEndpoint")
                                    ?.optJSONObject("browseEndpoint")
                                    ?.optString("browseId").orEmpty()
                                val durText = readText(vr.optJSONObject("lengthText"))
                                val viewsText = readText(vr.optJSONObject("shortViewCountText"))
                                    .ifBlank { readText(vr.optJSONObject("viewCountText")) }
                                val pubText = readText(vr.optJSONObject("publishedTimeText"))
                                val thumb = bestThumbnail(vr.optJSONObject("thumbnail")?.optJSONArray("thumbnails"))
                                    .ifBlank { "https://i.ytimg.com/vi/" + vid + "/hqdefault.jpg" }
                                if (title.isNotBlank()) {
                                    videos.add(
                                        VideoItem(
                                            videoId = vid,
                                            title = title,
                                            channelName = chName,
                                            channelId = chId,
                                            thumbnailUrl = thumb,
                                            durationText = durText,
                                            durationSec = VideoPlayerRules.parseDurationTextToSec(durText),
                                            viewsText = viewsText,
                                            publishedText = pubText
                                        )
                                    )
                                }
                            }
                        }

                        val keys = node.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            if (k != "videoRenderer") walk(node.opt(k))
                        }
                    }
                    is JSONArray -> {
                        for (i in 0 until node.length()) walk(node.opt(i))
                    }
                }
            }
            walk(root)
            continuation = findPageContinuation(root)
            return VideoFeedPage(videos = videos, continuation = continuation)
        }

        private fun parseTileVideo(tile: JSONObject): VideoItem? {
            val watchEp = tile.optJSONObject("onSelectCommand")?.optJSONObject("watchEndpoint")
            val vid = watchEp?.optString("videoId").orEmpty().ifBlank {
                if (tile.optString("contentType") == "TILE_CONTENT_TYPE_VIDEO") tile.optString("contentId") else ""
            }
            if (vid.isBlank()) return null

            val hdr = tile.optJSONObject("header")?.optJSONObject("tileHeaderRenderer")
            val meta = tile.optJSONObject("metadata")?.optJSONObject("tileMetadataRenderer")
            val title = readText(meta?.optJSONObject("title"))
            if (title.isBlank()) return null

            var channelName = ""
            var viewsText = ""
            var publishedText = ""
            val lines = meta?.optJSONArray("lines")
            if (lines != null) {
                val parts = mutableListOf<String>()
                for (i in 0 until lines.length()) {
                    val items = lines.optJSONObject(i)?.optJSONObject("lineRenderer")?.optJSONArray("items") ?: continue
                    for (j in 0 until items.length()) {
                        val txt = readText(items.optJSONObject(j)?.optJSONObject("lineItemRenderer")?.optJSONObject("text")).trim()
                        if (txt.isNotBlank() && txt != "•" && txt != "·") {
                            parts.add(txt)
                        }
                    }
                }
                channelName = parts.getOrNull(0).orEmpty()
                viewsText = parts.getOrNull(1).orEmpty()
                publishedText = parts.getOrNull(2).orEmpty()
            }

            val overlays = hdr?.optJSONArray("thumbnailOverlays")
            var durationText = ""
            var watchedPercent = 0
            if (overlays != null) {
                for (i in 0 until overlays.length()) {
                    val ov = overlays.optJSONObject(i) ?: continue
                    ov.optJSONObject("thumbnailOverlayTimeStatusRenderer")?.let { ts ->
                        val t = readText(ts.optJSONObject("text"))
                        if (t.isNotBlank()) durationText = t
                    }
                    ov.optJSONObject("thumbnailOverlayResumePlaybackRenderer")?.let { rp ->
                        watchedPercent = rp.optInt("percentDurationWatched", 0).coerceIn(0, 100)
                    }
                }
            }
            val resumeTimeSec = watchEp?.optInt("startTimeSeconds", 0) ?: 0
            val thumb = bestThumbnail(hdr?.optJSONObject("thumbnail")?.optJSONArray("thumbnails"))
                .ifBlank { "https://i.ytimg.com/vi/" + vid + "/hqdefault.jpg" }

            return VideoItem(
                videoId = vid,
                title = title,
                channelName = channelName,
                thumbnailUrl = thumb,
                durationText = durationText,
                durationSec = VideoPlayerRules.parseDurationTextToSec(durationText),
                viewsText = viewsText,
                publishedText = publishedText,
                watchedPercent = watchedPercent,
                resumeTimeSec = resumeTimeSec
            )
        }

        private fun parseSubscriptionTab(tab: JSONObject): ChannelItem? {
            val title = tab.optString("title").trim()
            if (title.isBlank() || title.equals("Все", ignoreCase = true) || title.equals("All", ignoreCase = true)) {
                return null
            }
            val ep = tab.optJSONObject("endpoint")?.optJSONObject("browseEndpoint") ?: return null
            val browseId = ep.optString("browseId").ifBlank { "FEsubscriptions" }
            val params = ep.optString("params")
            if (params.isBlank() && browseId == "FEsubscriptions") return null
            val avatar = bestThumbnail(tab.optJSONObject("thumbnail")?.optJSONArray("thumbnails"))
            return ChannelItem(
                channelId = params.ifBlank { browseId },
                title = title,
                avatarUrl = avatar,
                browseId = browseId,
                browseParams = params
            )
        }

        private fun extractOverlayBadgeText(overlays: JSONArray?): String {
            if (overlays == null) return ""
            for (i in 0 until overlays.length()) {
                val ts = overlays.optJSONObject(i)?.optJSONObject("thumbnailOverlayTimeStatusRenderer")
                if (ts != null) {
                    val t = readText(ts.optJSONObject("text"))
                    if (t.isNotBlank()) return t
                }
            }
            return ""
        }

        private fun readText(obj: JSONObject?): String {
            if (obj == null) return ""
            val simple = obj.optString("simpleText")
            if (simple.isNotBlank()) return simple
            val runs = obj.optJSONArray("runs") ?: return ""
            val sb = StringBuilder()
            for (i in 0 until runs.length()) {
                sb.append(runs.optJSONObject(i)?.optString("text").orEmpty())
            }
            return sb.toString()
        }

        private fun bestThumbnail(arr: JSONArray?): String {
            if (arr == null || arr.length() == 0) return ""
            var bestUrl = ""
            var bestArea = -1L
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val u = o.optString("url")
                if (u.isBlank()) continue
                val area = o.optLong("width", 1L) * o.optLong("height", 1L)
                if (area >= bestArea) {
                    bestArea = area
                    bestUrl = if (u.startsWith("//")) "https:" + u else u
                }
            }
            return bestUrl
        }
    }
}
