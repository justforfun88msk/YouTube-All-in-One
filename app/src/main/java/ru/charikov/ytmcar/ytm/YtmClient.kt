package ru.charikov.ytmcar.ytm

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import ru.charikov.ytmcar.media.LoudnessNormalizer
import ru.charikov.ytmcar.player.TrackRating
import ru.charikov.ytmcar.vless.VpnLogBuffer
import ru.charikov.ytmcar.vless.XrayManager
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

enum class StreamClient {
    VISIONOS,
    TVHTML5,
    ANDROID_VR,
    IOS,
    WEB_COOKIES,
    TVHTML5_SIMPLY_EMBEDDED_PLAYER,
    TVHTML5_SIMPLY,
    MWEB,
    WEB
}

class YtmClient(
    private val cookieProvider: () -> String,
    private val oauthTokenProvider: () -> String,
    private val tokenRefresher: (suspend () -> String?)? = null,
    private val decipherer: TvJsDecipherer? = null,
    private val httpClientOverride: (() -> OkHttpClient)? = null,
    private val poTokenProvider: PoTokenProvider? = null
) {
    fun invalidateGuestPoToken() {
        poTokenProvider?.invalidate()
    }

    @Volatile
    var lastWorkingClient: StreamClient? = null


    fun markClientFailed(clientName: String) {
        val current = lastWorkingClient ?: return
        if (clientName.startsWith(current.name, ignoreCase = true) &&
            !(current == StreamClient.TVHTML5 && clientName.startsWith("TVHTML5_SIMPLY", ignoreCase = true))) {
            lastWorkingClient = null
        }
    }

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private val ipv4FirstDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val all = Dns.SYSTEM.lookup(hostname)
            val v4 = all.filterIsInstance<Inet4Address>()
            val rest = all.filterNot { it is Inet4Address }
            return if (v4.isNotEmpty()) v4 + rest else all
        }
    }

    private val directClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .dns(ipv4FirstDns)
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    private val proxiedClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .proxy(XrayManager.httpProxy())
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    fun buildHttpClient(useProxy: Boolean = XrayManager.isRunning): OkHttpClient {
        httpClientOverride?.let { return it.invoke() }
        return if (useProxy && XrayManager.isRunning) proxiedClient else directClient
    }

    private suspend fun freshOAuthToken(): String {
        val current = oauthTokenProvider().trim()
        if (tokenRefresher != null) {
            val refreshed = try { tokenRefresher.invoke()?.trim() } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; null }
            if (!refreshed.isNullOrEmpty()) return refreshed
        }
        return current
    }

    private fun webRemixContext(): JSONObject = JSONObject().apply {
        put("client", JSONObject().apply {
            put("clientName", "WEB_REMIX")
            put("clientVersion", "1.20261201.01.00")
            put("hl", "ru")
            put("gl", "US")
        })
    }

    private fun tvHtml5Context(): JSONObject = JSONObject().apply {
        put("client", JSONObject().apply {
            put("clientName", "TVHTML5")
            put("clientVersion", "7.20261201.10.00")
            put("hl", "ru")
            put("gl", "US")
        })
    }

    private fun postWebRemix(endpoint: String, payload: JSONObject): JSONObject {
        val origin = "https://music.youtube.com"
        val url = origin + "/youtubei/v1/" + endpoint + "?prettyPrint=false"
        val reqBuilder = Request.Builder()
            .url(url)
            .post(payload.toString().toRequestBody(jsonMedia))
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")
            .header("Origin", origin)
            .header("Referer", origin + "/")
            .header("X-YouTube-Client-Name", "67")
            .header("X-YouTube-Client-Version", "1.20261201.01.00")

        val cookies = cookieProvider().trim()
        if (cookies.isNotEmpty()) {
            reqBuilder.header("Cookie", cookies)
            CookieAuthManager.buildSapisidHash(cookies)?.let {
                reqBuilder.header("Authorization", it)
            }
        }

        buildHttpClient().newCall(reqBuilder.build()).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("YTM HTTP " + resp.code)
            }
            return JSONObject(body)
        }
    }

    private suspend fun postTvInnerTube(endpoint: String, payload: JSONObject): JSONObject {
        val token = freshOAuthToken()
        val url = "https://www.youtube.com/youtubei/v1/" + endpoint + "?prettyPrint=false"
        val reqBuilder = Request.Builder()
            .url(url)
            .post(payload.toString().toRequestBody(jsonMedia))
            .header("User-Agent", "Mozilla/5.0 (PS4; Leanback Shell) Gecko/20100101 Firefox/65.0 LeanbackShell/01.00.01.75 Sony PS4/ (PS4, , no, CH)")
            .header("Origin", "https://www.youtube.com")
            .header("X-YouTube-Client-Name", "7")
            .header("X-YouTube-Client-Version", "7.20261201.10.00")
        if (token.isNotEmpty()) {
            reqBuilder.header("Authorization", "Bearer " + token)
        }
        buildHttpClient().newCall(reqBuilder.build()).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("TV HTTP " + resp.code)
            }
            return JSONObject(body)
        }
    }

    suspend fun search(query: String, filter: String = "Все"): Result<List<YtmTrack>> = withContext(Dispatchers.IO) {
        try {
            val payload = JSONObject().apply {
                put("context", webRemixContext())
                put("query", query)
                when (filter) {
                    "Все", "Треки" -> put("params", "EgWKAQIIAWoMEA4QChADEAQQCRAF")
                    "Альбомы" -> put("params", "EgWKAQIYAWoMEA4QChADEAQQCRAF")
                    "Плейлисты" -> put("params", "Eg-KAQwIABAAGAAgACgBMABqChAEEAMQCRAFEAo%3D")
                    "Исполнители" -> put("params", "EgWKAQIgAWoKEAkQBRAKEAMQBA%3D%3D")
                }
            }
            val json = postWebRemix("search", payload)
            Result.success(parseTracksFromJson(json))
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Result.failure(e)
        }
    }

    suspend fun getNextQueue(videoId: String): Result<List<YtmTrack>> = withContext(Dispatchers.IO) {
        try {
            val payload = JSONObject().apply {
                put("context", webRemixContext())
                put("videoId", videoId)
                put("playlistId", "RDAMVM" + videoId)
                put("isAudioOnly", true)
            }
            val json = postWebRemix("next", payload)
            Result.success(parseNextTracks(json))
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Result.failure(e)
        }
    }

    suspend fun getLibrary(
        browseId: String = "FEmusic_liked_videos",
        targetCount: Int = defaultLibraryTargetCount(browseId),
        maxPages: Int = defaultLibraryMaxPages(browseId)
    ): Result<List<YtmTrack>> = getLibraryDetailed(browseId, targetCount, maxPages).map { it.items }

    /**
     * #23: Like [getLibrary], but reports whether the returned list is the COMPLETE library
     * or only a PARTIAL prefix (a continuation page failed, the page cap was hit, or only a
     * non-paginated fallback answered). Callers must never replace a confirmed cache with a
     * partial result.
     */
    suspend fun getLibraryDetailed(
        browseId: String = "FEmusic_liked_videos",
        targetCount: Int = defaultLibraryTargetCount(browseId),
        maxPages: Int = defaultLibraryMaxPages(browseId)
    ): Result<LibraryFetch> = withContext(Dispatchers.IO) {
        try {
            var bestPartial: LibraryFetch? = null
            var fetchError: Throwable? = null
            var anyAnswered = false
            fun considerPartial(p: PaginatedResult<YtmTrack>) {
                if (p.items.isNotEmpty() && (bestPartial == null || p.items.size > bestPartial!!.items.size)) {
                    bestPartial = LibraryFetch(p.items, complete = false)
                }
            }

            val cookies = cookieProvider().trim()
            if (cookies.isNotEmpty()) {
                val cookieRes = try {
                    val firstJson = postWebRemix("browse", JSONObject().apply {
                        put("context", webRemixContext())
                        put("browseId", browseId)
                    })
                    paginateUniqueDetailed(
                        firstBatch = parseTracksFromJson(firstJson),
                        firstContinuation = extractContinuationToken(firstJson),
                        targetCount = targetCount,
                        maxPages = maxPages,
                        idSelector = { it.videoId },
                        fetchNextPage = { cont ->
                            val nextJson = try {
                                postWebRemix("browse", JSONObject().apply {
                                    put("context", webRemixContext())
                                    put("continuation", cont)
                                })
                            } catch (e: Exception) {
                                if (e is kotlinx.coroutines.CancellationException) throw e
                                null
                            }
                            if (nextJson == null) null else parseTracksFromJson(nextJson) to extractContinuationToken(nextJson)
                        }
                    )
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    fetchError = e
                    null
                }
                if (cookieRes != null) {
                    anyAnswered = true
                    if (cookieRes.items.isNotEmpty() && cookieRes.complete) {
                        return@withContext Result.success(LibraryFetch(cookieRes.items, complete = true))
                    }
                    considerPartial(cookieRes)
                }
            }

            val token = freshOAuthToken()
            if (token.isNotEmpty()) {
                // For Liked Songs, NEVER use VLLL (regular YouTube Liked Videos, which mixes non-music videos!).
                // FEmusic_liked_videos on TVHTML5 returns up to 200 pure YouTube Music liked songs in 1 call;
                // VLLM (Liked Music) is the paginated music-only fallback.
                val candidateBrowseIds = when (browseId) {
                    "FEmusic_liked_videos" -> listOf("FEmusic_liked_videos", "VLLM")
                    "FEmusic_history" -> listOf("FEhistory")
                    "FEmusic_liked_playlists" -> listOf("FEmusic_liked_playlists")
                    else -> listOf(browseId)
                }

                for (tvBrowseId in candidateBrowseIds) {
                    val tv = fetchTvBrowsePaginated(tvBrowseId, targetCount, maxPages)
                    if (tv.error != null) fetchError = tv.error else anyAnswered = true
                    if (tv.items.isNotEmpty() && tv.complete) {
                        return@withContext Result.success(LibraryFetch(tv.items, complete = true))
                    }
                    considerPartial(tv)
                }

                // Fallback to Data API v3 only if TVHTML5 browse returned empty
                if (bestPartial == null && browseId == "FEmusic_liked_videos") {
                    val likedMusic = fetchDataApiPlaylistItems(token, "LM")
                    // Data API fallback is a single 50-item page: never treat it as the full library.
                    if (likedMusic.isNotEmpty()) return@withContext Result.success(LibraryFetch(likedMusic, complete = false))
                }
                if (bestPartial == null && browseId == "FEmusic_liked_playlists") {
                    val firstPlId = fetchFirstUserPlaylistId(token)
                    if (firstPlId != null) {
                        val plTracks = fetchDataApiPlaylistItems(token, firstPlId)
                        if (plTracks.isNotEmpty()) return@withContext Result.success(LibraryFetch(plTracks, complete = false))
                    }
                }
                bestPartial?.let { return@withContext Result.success(it) }
                return@withContext Result.success(LibraryFetch(emptyList(), complete = true, error = libraryErrorToReport(fetchError, anyAnswered)))
            }

            bestPartial?.let { return@withContext Result.success(it) }
            Result.success(LibraryFetch(emptyList(), complete = false, error = libraryErrorToReport(fetchError, anyAnswered)))
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Result.failure(e)
        }
    }

    /** An unsupported browse id must not look like a failure when another source answered. */
    private fun libraryErrorToReport(error: Throwable?, anyAnswered: Boolean): Throwable? {
        if (error == null) return null
        if (!anyAnswered) return error
        return if (ru.charikov.ytmcar.ui.UserFacingErrors.from(error).requiresLogin) error else null
    }

    private suspend fun fetchTvBrowsePaginated(
        tvBrowseId: String,
        targetCount: Int,
        maxPages: Int = DEFAULT_BROWSE_MAX_PAGES
    ): PaginatedResult<YtmTrack> {
        return try {
            val firstJson = postTvInnerTube("browse", JSONObject().apply {
                put("context", tvHtml5Context())
                put("browseId", tvBrowseId)
            })
            paginateUniqueDetailed(
                firstBatch = parseTvTracksFromJson(firstJson),
                firstContinuation = extractContinuationToken(firstJson),
                targetCount = targetCount,
                maxPages = maxPages,
                idSelector = { it.videoId },
                fetchNextPage = { cont ->
                    val nextJson = try {
                        postTvInnerTube("browse", JSONObject().apply {
                            put("context", tvHtml5Context())
                            put("continuation", cont)
                        })
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        null
                    }
                    if (nextJson == null) null else parseTvTracksFromJson(nextJson) to extractContinuationToken(nextJson)
                }
            )
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            PaginatedResult(emptyList(), complete = false, error = e)
        }
    }

    private fun fetchDataApiPlaylistItems(token: String, playlistId: String): List<YtmTrack> {
        return try {
            val url = "https://www.googleapis.com/youtube/v3/playlistItems?part=snippet,contentDetails&playlistId=" +
                playlistId + "&maxResults=50"
            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer " + token)
                .build()
            buildHttpClient().newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                parseDataApiPlaylistItems(JSONObject(resp.body?.string().orEmpty()))
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            emptyList()
        }
    }

    private fun fetchFirstUserPlaylistId(token: String): String? {
        return try {
            val url = "https://www.googleapis.com/youtube/v3/playlists?part=snippet&mine=true&maxResults=10"
            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer " + token)
                .build()
            buildHttpClient().newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val items = JSONObject(resp.body?.string().orEmpty()).optJSONArray("items") ?: return null
                if (items.length() > 0) items.optJSONObject(0)?.optString("id")?.ifBlank { null } else null
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            null
        }
    }

    suspend fun setTrackRating(videoId: String, rating: TrackRating): Result<Boolean> {
        val action = when (rating) {
            TrackRating.LIKED -> "like"
            TrackRating.DISLIKED -> "dislike"
            TrackRating.INDIFFERENT -> "remove"
        }
        return rateTrack(videoId, action)
    }

    suspend fun rateTrack(videoId: String, action: String): Result<Boolean> = withContext(Dispatchers.IO) {
        try {
            val cookies = cookieProvider().trim()
            if (cookies.isNotEmpty()) {
                val endpoint = when (action) {
                    "like" -> "like/like"
                    "dislike" -> "like/dislike"
                    else -> "like/removelike"
                }
                val payload = JSONObject().apply {
                    put("context", webRemixContext())
                    put("target", JSONObject().put("videoId", videoId))
                }
                postWebRemix(endpoint, payload)
                return@withContext Result.success(true)
            }
            val token = freshOAuthToken()
            if (token.isNotEmpty()) {
                val endpoint = when (action) {
                    "like" -> "like/like"
                    "dislike" -> "like/dislike"
                    else -> "like/removelike"
                }
                val payload = JSONObject().apply {
                    put("context", tvHtml5Context())
                    put("target", JSONObject().put("videoId", videoId))
                }
                postTvInnerTube(endpoint, payload)
                return@withContext Result.success(true)
            }
            Result.success(false)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Result.failure(e)
        }
    }

    /**
     * Resolves ranked playable audio stream candidates using ytm-alice's proven strategy:
     * 1. VISIONOS 1.02 (ytm-alice default: full-file HTTP 200 + seeking HTTP 206, no cookies/PO token)
     * 2. TVHTML5 tv_samsung 5.20260707 + TV OAuth + signatureTimestamp + JS decipher (up to 344kbps Opus itag=774)
     * 3. ANDROID_VR 1.65.10 (no-JS direct fallback)
     * 4. IOS 20.10.4 (last-resort fallback + HLS manifest)
     *
     * Probes with plain GET (HTTP 200, matching ExoPlayer open) and 128KB Range (HTTP 206)
     * using each client's exact User-Agent + Accept-Encoding: identity.
     */
    suspend fun resolveStreamUrl(videoId: String): Result<String> =
        resolveStreamCandidates(videoId).map { it.first().url }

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
            buildHttpClient().newCall(req).execute().use { resp ->
                if (resp.code == 502 || resp.code == 503 || resp.code == 504) {
                    throw IOException("Transient HTTP " + resp.code + " (" + clientLabel + ")")
                }
                resp.code to resp.body?.string().orEmpty()
            }
        }
    }

    suspend fun resolveStreamCandidates(
        videoId: String,
        forceProbe: Boolean = false,
        excludedClients: Set<String> = emptySet(),
        prefetch: Boolean = false
    ): Result<List<StreamCandidate>> = withContext(Dispatchers.IO) {
        val token = freshOAuthToken()
        val cookies = CookieAuthManager.normalizeCookies(cookieProvider()).trim()
        val hasCookies = cookies.isNotEmpty()
        if (token.isEmpty() && !hasCookies) {
            return@withContext resolveGuestCandidates(videoId, excludedClients, prefetch)
        }
        var lastErr = "Не удалось получить аудиопоток"
        val hasTvAuth = (token.isNotEmpty() || hasCookies) && decipherer != null
        val order = orderedStreamClients(lastWorkingClient, hasTvAuth, excludedClients, hasCookies = hasCookies)

        val fallbackRange = mutableListOf<StreamCandidate>()
        val clientErrors = mutableListOf<String>()

        for (client in order) {
            val isSticky = false // Sticky client still tried FIRST; always probe to skip 403 formats like itag=774
            try {
                val (fullOk, rangeOk, err) = when (client) {
                    StreamClient.VISIONOS -> tryVisionOsClient(videoId, skipProbe = isSticky)
                    StreamClient.TVHTML5 -> tryTvHtml5Client(videoId, token, cookies, skipProbe = isSticky)
                    StreamClient.ANDROID_VR -> tryAndroidVrClient(videoId, skipProbe = isSticky)
                    StreamClient.IOS -> tryIosClient(videoId, skipProbe = isSticky)
                    StreamClient.WEB_COOKIES -> tryWebRemixCookieClient(videoId, cookies, skipProbe = isSticky)
                    else -> Triple(emptyList(), emptyList(), null)
                }
                if (err != null) {
                    lastErr = err
                    clientErrors.add("[${client.name}]: $err")
                }
                if (fullOk.isNotEmpty()) {
                    lastWorkingClient = client
                    return@withContext Result.success(fullOk + rangeOk + fallbackRange)
                }
                if (rangeOk.isNotEmpty()) {
                    if (isSticky) {
                        return@withContext Result.success(rangeOk + fallbackRange)
                    }
                    fallbackRange.addAll(rangeOk)
                } else {
                    if (lastWorkingClient == client) {
                        lastWorkingClient = null
                    }
                    if (err == null) {
                        clientErrors.add("[${client.name}]: empty")
                    }
                }
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                // #29: a local timeout is a failure of this client, not cancellation of the caller.
                if (lastWorkingClient == client) {
                    lastWorkingClient = null
                }
                val msg = ("TimeoutCancellationException: " + (e.message ?: "timeout")).take(90)
                lastErr = msg
                clientErrors.add("[${client.name}]: $msg")
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (lastWorkingClient == client) {
                    lastWorkingClient = null
                }
                val msg = (e.javaClass.simpleName + ": " + (e.message ?: "error")).take(90)
                lastErr = msg
                clientErrors.add("[${client.name}]: $msg")
            }
        }

        if (fallbackRange.isNotEmpty()) {
            Result.success(fallbackRange)
        } else {
            for (ce in clientErrors) {
                VpnLogBuffer.append("Stream fail " + ce)
            }
            val summary = if (clientErrors.isNotEmpty()) {
                clientErrors.joinToString("; ").take(180)
            } else {
                lastErr
            }
            Result.failure(ru.charikov.ytmcar.ui.StreamResolveException(summary, clientErrors.toList()))
        }
    }

    /** Guest-only resolution: deep-probed direct audio, otherwise a verified HLS audio rendition. */
    private suspend fun resolveGuestCandidates(videoId: String, excludedClients: Set<String>, prefetch: Boolean = false): Result<List<StreamCandidate>> {
        val http = buildHttpClient()
        val errors = mutableListOf<String>()
        val full = GuestStreams.recoveryOrder(lastWorkingClient?.name, excludedClients, decipherer != null)
        // Background prefetch stays cheap; a miss is resolved fully when the track is played.
        val order = if (prefetch) full.take(2) else full
        // Muxed 360p fallbacks, tried only when no audio-only stream works.
        val muxed = mutableListOf<Triple<String, JSONObject, String?>>()
        val tail = setOf("TVHTML5_SIMPLY_EMBEDDED_PLAYER", "WEB", "TVHTML5")
        val attempts = GuestStreams.attempts(order)
        val muxedAt = attempts.indexOfLast { it !in tail } + 1
        for ((idx, name) in (attempts + "").withIndex()) {
            if (idx == muxedAt) {
                for ((mName, m, pot) in muxed.filter { it.first == "TVHTML5_SIMPLY" || it.first == "MWEB" }) {
                    val client = GuestStreams.CLIENTS.getValue(mName)
                    try {
                        val url = PoTokenProvider.appendPot(GuestStreams.formatUrl(m, if (client.needsDecipher) decipherer else null), pot)
                        if (url.isBlank()) continue
                        val len = GuestStreams.contentLengthOf(url, m.optString("contentLength").toLongOrNull() ?: -1L)
                        val err = GuestStreams.deepProbe(http, url, client.userAgent, len)
                        if (err == null) {
                            GuestStreams.log("music $mName ok muxed pot=" + (pot != null))
                            val loud = if (m.isNull("__loudness")) null else m.optDouble("__loudness").toFloat()
                            return Result.success(listOf(StreamCandidate(url, client.userAgent, mName, m.optString("mimeType"),
                                m.optInt("bitrate", m.optInt("averageBitrate", 0)), len, loud, requiresChunkedRange = true)))
                        }
                        errors.add("[$mName muxed]: $err")
                        GuestStreams.log("music $mName muxed fail $err")
                    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                        errors.add("[$mName muxed]: timeout")
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        errors.add("[$mName muxed]: " + e.javaClass.simpleName)
                    }
                }
            }
            if (name.isEmpty()) break
            kotlinx.coroutines.yield()
            val client = GuestStreams.CLIENTS.getValue(name)
            try {
                val fetched = GuestStreams.fetch(http, name, videoId, poTokenProvider, decipherer)
                val root = fetched.root
                if (root == null) {
                    errors.add("[$name]: " + fetched.error)
                    GuestStreams.log("music $name fail " + fetched.error)
                    continue
                }
                val sd = root.optJSONObject("streamingData")
                if (sd == null) {
                    val why = playabilityFailureReason(root)
                    errors.add("[$name]: $why")
                    GuestStreams.log("music $name fail $why")
                    continue
                }
                val loudness = LoudnessNormalizer.parseLoudnessDb(root)
                val formats = mutableListOf<JSONObject>()
                sd.optJSONArray("adaptiveFormats")?.let { a ->
                    for (i in 0 until a.length()) {
                        val f = a.optJSONObject(i) ?: continue
                        if (f.optString("mimeType").startsWith("audio/") &&
                            (f.optString("url").isNotBlank() || f.optString("signatureCipher").isNotBlank())) formats.add(f)
                    }
                }
                formats.sortWith(compareBy<JSONObject> { if (it.optInt("itag") == 774 || it.optInt("itag") == 141) 1 else 0 }
                    .thenByDescending { it.optInt("bitrate", it.optInt("averageBitrate", 0)) })
                var probeErr: String? = null
                val f = formats.firstOrNull()
                GuestStreams.muxedFormat(sd)?.let { m ->
                    m.put("__loudness", loudness?.toDouble() ?: JSONObject.NULL)
                    muxed.add(Triple(name, m, fetched.pot))
                }
                // Without a PO token the adaptive streams of this client are rejected; go to muxed.
                val skipAdaptive = name == "TVHTML5_SIMPLY" && fetched.pot == null
                if (f != null && !skipAdaptive) {
                    var url = GuestStreams.formatUrl(f, if (client.needsDecipher) decipherer else null)
                    if (url.isNotBlank()) {
                        url = PoTokenProvider.appendPot(url, fetched.pot)
                        val len = f.optString("contentLength").toLongOrNull() ?: -1L
                        probeErr = GuestStreams.deepProbe(http, url, client.userAgent, len)
                        if (probeErr == null) {
                            lastWorkingClient = StreamClient.valueOf(name)
                            GuestStreams.log("music $name ok direct pot=" + (fetched.pot != null))
                            return Result.success(listOf(StreamCandidate(url, client.userAgent, name, f.optString("mimeType"),
                                f.optInt("bitrate", f.optInt("averageBitrate", 0)), len, loudness, requiresChunkedRange = true)))
                        }
                    }
                }
                val hls = sd.optString("hlsManifestUrl").trim()
                if (hls.isNotEmpty()) {
                    val p = HlsSupport.probe(http, hls, client.userAgent, audioOnly = true)
                    if (p.playUrl != null) {
                        lastWorkingClient = StreamClient.valueOf(name)
                        GuestStreams.log("music $name ok HLS")
                        return Result.success(listOf(StreamCandidate(p.playUrl, client.userAgent, name + "_HLS", HlsSupport.MIME,
                            128000, -1L, loudness, isHls = true)))
                    }
                    probeErr = probeErr ?: p.error
                }
                val why = probeErr ?: if (skipAdaptive) "no PO token" else playabilityFailureReason(root)
                errors.add("[$name]: $why")
                GuestStreams.log("music $name fail $why")
                if (lastWorkingClient?.name == name) lastWorkingClient = null
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                errors.add("[$name]: timeout")
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                val msg = (e.javaClass.simpleName + ": " + (e.message ?: "error")).take(90)
                errors.add("[$name]: $msg")
                GuestStreams.log("music $name fail $msg")
            }
        }
        if (!prefetch) for (ce in errors) VpnLogBuffer.append("Stream fail $ce")
        val summary = if (errors.isNotEmpty()) errors.joinToString("; ").take(180) else "Не удалось получить аудиопоток"
        return Result.failure(ru.charikov.ytmcar.ui.StreamResolveException(summary, errors.toList()))
    }

    private suspend fun tryVisionOsClient(videoId: String, skipProbe: Boolean): Triple<List<StreamCandidate>, List<StreamCandidate>, String?> {
        val visPayload = JSONObject().apply {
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
            .post(visPayload.toString().toRequestBody(jsonMedia))
            .header("User-Agent", VISIONOS_USER_AGENT)
            .header("X-YouTube-Client-Name", "101")
            .header("X-YouTube-Client-Version", "1.02")
            .build()
        val (code, body) = executePlayerRequest(req, "VISIONOS")
        if (code !in 200..299) return Triple(emptyList(), emptyList(), "VISIONOS HTTP " + code)
        val root = JSONObject(body)
        val found = extractDirectFormats(root, VISIONOS_USER_AGENT, "VISIONOS", skipProbe = skipProbe)
        val full = found.filter { it.first }.map { it.second }
        val range = found.filter { !it.first }.map { it.second }
        val err = if (full.isEmpty() && range.isEmpty()) playabilityFailureReason(root) else null
        return Triple(full, range, err)
    }

    private suspend fun tryTvHtml5Client(
        videoId: String,
        initialToken: String,
        cookies: String,
        skipProbe: Boolean
    ): Triple<List<StreamCandidate>, List<StreamCandidate>, String?> {
        val dec = decipherer ?: return Triple(emptyList(), emptyList(), "TVHTML5 decipherer unavailable")
        if (initialToken.isEmpty() && cookies.isEmpty()) return Triple(emptyList(), emptyList(), null)

        var sts = dec.getSignatureTimestampOrRetry()
        if (sts <= 0) {
            return Triple(emptyList(), emptyList(), "TVHTML5 player JS unavailable (sts=0)")
        }

        suspend fun runTvAttempt(
            clientName: String,
            clientVersion: String,
            stsVal: Int,
            tok: String,
            cookieHeader: String,
            visitorData: String?
        ): Pair<Triple<List<StreamCandidate>, List<StreamCandidate>, String?>, Pair<String, String?>> {
            val tvPayload = JSONObject().apply {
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
                        put("userAgent", TV_SAMSUNG_USER_AGENT)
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
                .post(tvPayload.toString().toRequestBody(jsonMedia))
                .header("User-Agent", TV_SAMSUNG_USER_AGENT)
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
                return Triple(emptyList<StreamCandidate>(), emptyList<StreamCandidate>(), "$clientName HTTP $code") to ("" to visitorData)
            }
            val root = JSONObject(body)
            val respVisitor = root.optJSONObject("responseContext")?.optString("visitorData")?.takeIf { it.isNotBlank() }
            val status = root.optJSONObject("playabilityStatus")?.optString("status").orEmpty()
            val found = extractCipherFormats(root, TV_SAMSUNG_USER_AGENT, clientName, skipProbe = skipProbe)
            val full = found.filter { it.first }.map { it.second }
            val range = found.filter { !it.first }.map { it.second }
            val err = if (full.isEmpty() && range.isEmpty()) playabilityFailureReason(root) else null
            return Triple(full, range, err) to (status to (respVisitor ?: visitorData))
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
        if (firstRes.first.isNotEmpty() || firstRes.second.isNotEmpty()) return firstRes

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
                if (retryRes.first.isNotEmpty() || retryRes.second.isNotEmpty()) return retryRes
                lastRes = retryRes
                latestStatus = retryMeta.first
                latestVisitor = retryMeta.second

                // If both OAuth and cookies are configured and OAuth TVHTML5 still hit UNPLAYABLE/LOGIN_REQUIRED, try cookie-backed TVHTML5
                if (currentToken.isNotEmpty() && cookies.isNotEmpty() && StreamRetryHelper.shouldRetryTvPlayabilityStatus(latestStatus)) {
                    val (cookieTvRes, cookieTvMeta) = runTvAttempt(
                        clientName = "TVHTML5",
                        clientVersion = "5.20260707",
                        stsVal = sts,
                        tok = "",
                        cookieHeader = cookies,
                        visitorData = latestVisitor
                    )
                    if (cookieTvRes.first.isNotEmpty() || cookieTvRes.second.isNotEmpty()) return cookieTvRes
                    lastRes = cookieTvRes
                    latestStatus = cookieTvMeta.first
                    latestVisitor = cookieTvMeta.second
                }

                // Fallback to TVHTML5_SIMPLY_EMBEDDED_PLAYER when tv_samsung is rejected with UNPLAYABLE/LOGIN_REQUIRED
                if (StreamRetryHelper.shouldRetryTvPlayabilityStatus(latestStatus)) {
                    val (embRes, _) = runTvAttempt(
                        clientName = "TVHTML5_SIMPLY_EMBEDDED_PLAYER",
                        clientVersion = "2.0",
                        stsVal = sts,
                        tok = currentToken,
                        cookieHeader = cookies,
                        visitorData = latestVisitor
                    )
                    if (embRes.first.isNotEmpty() || embRes.second.isNotEmpty()) return embRes
                    lastRes = embRes
                }
            }
        }
        return lastRes
    }

    private suspend fun tryWebRemixCookieClient(
        videoId: String,
        cookies: String,
        skipProbe: Boolean
    ): Triple<List<StreamCandidate>, List<StreamCandidate>, String?> {
        if (cookies.isEmpty()) return Triple(emptyList(), emptyList(), null)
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
            put("context", webRemixContext())
        }
        val reqBuilder = Request.Builder()
            .url(CookieAuthManager.MUSIC_ORIGIN + "/youtubei/v1/player?prettyPrint=false")
            .post(payload.toString().toRequestBody(jsonMedia))
            .header("User-Agent", WEB_USER_AGENT)
            .header("Referer", CookieAuthManager.MUSIC_ORIGIN + "/")
            .header("X-YouTube-Client-Name", "67")
            .header("X-YouTube-Client-Version", "1.20261201.01.00")
        for ((k, v) in CookieAuthManager.buildCookieAuthHeaders(cookies, origin = CookieAuthManager.MUSIC_ORIGIN)) {
            reqBuilder.header(k, v)
        }
        val (code, body) = executePlayerRequest(reqBuilder.build(), "WEB_COOKIES")
        if (code !in 200..299) return Triple(emptyList(), emptyList(), "WEB_COOKIES HTTP " + code)
        val root = JSONObject(body)
        val found = if (decipherer != null) {
            extractCipherFormats(root, WEB_USER_AGENT, "WEB_COOKIES", skipProbe = skipProbe)
        } else {
            extractDirectFormats(root, WEB_USER_AGENT, "WEB_COOKIES", skipProbe = skipProbe)
        }
        val full = found.filter { it.first }.map { it.second }
        val range = found.filter { !it.first }.map { it.second }
        val err = if (full.isEmpty() && range.isEmpty()) playabilityFailureReason(root) else null
        return Triple(full, range, err)
    }

    private suspend fun tryAndroidVrClient(videoId: String, skipProbe: Boolean): Triple<List<StreamCandidate>, List<StreamCandidate>, String?> {
        val vrPayload = JSONObject().apply {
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
            .post(vrPayload.toString().toRequestBody(jsonMedia))
            .header("User-Agent", ANDROID_VR_USER_AGENT)
            .header("X-YouTube-Client-Name", "28")
            .header("X-YouTube-Client-Version", "1.65.10")
            .build()
        val (code, body) = executePlayerRequest(req, "ANDROID_VR")
        if (code !in 200..299) return Triple(emptyList(), emptyList(), "ANDROID_VR HTTP " + code)
        val root = JSONObject(body)
        val found = extractDirectFormats(root, ANDROID_VR_USER_AGENT, "ANDROID_VR", skipProbe = skipProbe)
        val full = found.filter { it.first }.map { it.second }
        val range = found.filter { !it.first }.map { it.second }
        val err = if (full.isEmpty() && range.isEmpty()) playabilityFailureReason(root) else null
        return Triple(full, range, err)
    }

    private suspend fun tryIosClient(videoId: String, skipProbe: Boolean): Triple<List<StreamCandidate>, List<StreamCandidate>, String?> {
        val iosPayload = JSONObject().apply {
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
            .post(iosPayload.toString().toRequestBody(jsonMedia))
            .header("User-Agent", IOS_USER_AGENT)
            .header("X-YouTube-Client-Name", "5")
            .header("X-YouTube-Client-Version", "20.10.4")
            .build()
        val (code, body) = executePlayerRequest(req, "IOS")
        if (code !in 200..299) return Triple(emptyList(), emptyList(), "IOS HTTP " + code)
        val root = JSONObject(body)
        val found = extractDirectFormats(root, IOS_USER_AGENT, "IOS", skipProbe = skipProbe)
        val full = found.filter { it.first }.map { it.second }
        val range = found.filter { !it.first }.map { it.second }
        val err = if (full.isEmpty() && range.isEmpty()) playabilityFailureReason(root) else null
        return Triple(full, range, err)
    }

    /**
     * Probes a candidate audio URL using the EXACT headers PlaybackService sends:
     * 1. Plain GET (no Range) -> HTTP 200 (full-file playback, preferred!)
     * 2. Range: bytes=0-131071 -> HTTP 206 (chunked playback fallback)
     * Returns Pair(passedFullGet, passedAny).
     */
    private fun probeStreamUrl(url: String, ua: String): Pair<Boolean, Boolean> {
        val http = buildHttpClient()
        try {
            val plainReq = Request.Builder()
                .url(url)
                .header("User-Agent", ua)
                .header("Accept-Encoding", "identity")
                .build()
            http.newCall(plainReq).execute().use { r ->
                if (r.code == 200) {
                    val buf = ByteArray(4096)
                    val read = r.body?.byteStream()?.read(buf) ?: 0
                    if (read > 0) return true to true
                }
            }
        } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e;}

        try {
            val rangeReq = Request.Builder()
                .url(url)
                .header("User-Agent", ua)
                .header("Accept-Encoding", "identity")
                .header("Range", "bytes=0-131071")
                .build()
            http.newCall(rangeReq).execute().use { r ->
                if (r.code == 200 || r.code == 206) {
                    val buf = ByteArray(4096)
                    val read = r.body?.byteStream()?.read(buf) ?: 0
                    if (read > 0) return false to true
                }
            }
        } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e;}
        return false to false
    }

    private fun extractDirectFormats(root: JSONObject, ua: String, clientName: String, skipProbe: Boolean): List<Pair<Boolean, StreamCandidate>> {
        val streamingData = root.optJSONObject("streamingData") ?: return emptyList()
        val loudnessDb = LoudnessNormalizer.parseLoudnessDb(root)
        val rawCandidates = mutableListOf<StreamCandidate>()
        val adaptive = streamingData.optJSONArray("adaptiveFormats")
        if (adaptive != null) {
            for (i in 0 until adaptive.length()) {
                val f = adaptive.optJSONObject(i) ?: continue
                val mime = f.optString("mimeType")
                val url = f.optString("url")
                if (mime.startsWith("audio/") && url.isNotBlank()) {
                    val bitrate = f.optInt("bitrate", f.optInt("averageBitrate", 0))
                    val len = f.optString("contentLength").toLongOrNull() ?: -1L
                    rawCandidates.add(StreamCandidate(url, ua, clientName, mime, bitrate, len, loudnessDb))
                }
            }
        }
        rawCandidates.sortByDescending { it.bitrate }
        val verified = mutableListOf<Pair<Boolean, StreamCandidate>>()
        if (skipProbe && rawCandidates.isNotEmpty()) {
            // Fast path for sticky working client: skip extra TLS+GET probe and let ExoPlayer start immediately
            for (cand in rawCandidates.take(3)) {
                verified.add(true to cand)
            }
        } else {
            var rangeCount = 0
            for (cand in rawCandidates) {
                val (fullGet, anyOk) = probeStreamUrl(cand.url, ua)
                if (anyOk) {
                    verified.add(fullGet to cand.copy(requiresChunkedRange = !fullGet))
                    if (fullGet) break
                    rangeCount++
                    if (rangeCount >= 2) break
                }
            }
        }
        val hls = streamingData.optString("hlsManifestUrl").trim()
        if (hls.isNotEmpty()) {
            verified.add(false to StreamCandidate(hls, ua, clientName + "_HLS", "application/x-mpegURL", 128000, -1L, loudnessDb))
        }
        return verified
    }

    private suspend fun extractCipherFormats(root: JSONObject, ua: String, clientName: String, skipProbe: Boolean): List<Pair<Boolean, StreamCandidate>> {
        val dec = decipherer ?: return emptyList()
        val streamingData = root.optJSONObject("streamingData") ?: return emptyList()
        val loudnessDb = LoudnessNormalizer.parseLoudnessDb(root)
        val adaptive = streamingData.optJSONArray("adaptiveFormats") ?: return emptyList()
        val rawList = mutableListOf<Triple<Int, JSONObject, Long>>()
        for (i in 0 until adaptive.length()) {
            val f = adaptive.optJSONObject(i) ?: continue
            val mime = f.optString("mimeType")
            if (mime.startsWith("audio/")) {
                val bitrate = f.optInt("bitrate", f.optInt("averageBitrate", 0))
                val len = f.optString("contentLength").toLongOrNull() ?: -1L
                rawList.add(Triple(bitrate, f, len))
            }
        }
        // Prioritize standard stereo Opus/AAC formats (e.g. itag=251/140) over 5.1/DRM-gated 344kbps formats
        // that frequently return HTTP 403 without a PO token, while still picking highest bitrate within each tier.
        rawList.sortWith(
            compareByDescending<Triple<Int, JSONObject, Long>> { (br, f, _) ->
                val itag = f.optInt("itag", 0)
                val mime = f.optString("mimeType").lowercase()
                when {
                    itag == 251 -> 3 // Best standard Opus (always 200/206 without PO-token)
                    itag == 140 -> 2 // Standard AAC 128kbps
                    (mime.contains("opus") || mime.contains("mp4a")) && itag != 774 && itag != 141 && br <= 200_000 -> 1
                    else -> 0
                }
            }.thenByDescending { it.first }
        )
        val verified = mutableListOf<Pair<Boolean, StreamCandidate>>()
        val fallbackUnprobed = mutableListOf<Pair<Boolean, StreamCandidate>>()
        for ((bitrate, f, len) in rawList) {
            val mime = f.optString("mimeType")
            var resolvedUrl = f.optString("url")
            if (resolvedUrl.isBlank()) {
                val cipher = f.optString("signatureCipher")
                val params = parseQueryParams(cipher)
                val rawUrl = params["url"] ?: continue
                val s = params["s"] ?: continue
                val sp = params["sp"] ?: "sig"
                resolvedUrl = dec.decipher(rawUrl, sp, s) ?: continue
            } else {
                // Direct TVHTML5 URLs still carry an obfuscated n= challenge parameter; transform it via TvJsDecipherer!
                resolvedUrl = dec.decipher(resolvedUrl, "", "") ?: resolvedUrl
            }
            val cand = StreamCandidate(resolvedUrl, ua, clientName, mime, bitrate, len, loudnessDb)
            if (skipProbe) {
                verified.add(true to cand)
                break
            }
            val (fullGet, anyOk) = probeStreamUrl(resolvedUrl, ua)
            if (anyOk) {
                verified.add(fullGet to cand.copy(requiresChunkedRange = !fullGet))
                if (verified.count { it.first } >= 2) break
            } else {
                fallbackUnprobed.add(false to cand)
            }
        }
        return verified
    }

    private fun parseQueryParams(query: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (part in query.split("&")) {
            val eq = part.indexOf('=')
            if (eq > 0) {
                val k = java.net.URLDecoder.decode(part.substring(0, eq), "UTF-8")
                val v = java.net.URLDecoder.decode(part.substring(eq + 1), "UTF-8")
                out[k] = v
            }
        }
        return out
    }


    data class RadioBatch(
        val tracks: List<YtmTrack>,
        val continuation: String?
    )

    /**
     * Native track radio. Prefers authenticated TVHTML5 when an OAuth token exists,
     * otherwise WEB_REMIX (cookies if the user imported them).
     */
    suspend fun getTrackRadio(videoId: String, continuation: String? = null): Result<RadioBatch> = withContext(Dispatchers.IO) {
        try {
            // Layer 3 (seed protection): ask YouTube Music WEB_REMIX first. Its RDAMVM "next" returns the
            // music-only playlist panel (playlistPanelVideoRenderer with lengthText + musicVideoType).
            // TVHTML5 "next" (client 7.x) mixes unrelated YouTube recommendation shelves into the response.
            val webRemix = try {
                val payload = JSONObject().apply {
                    put("context", webRemixContext())
                    if (!continuation.isNullOrBlank()) {
                        put("continuation", continuation)
                    } else {
                        put("videoId", videoId)
                        put("playlistId", "RDAMVM" + videoId)
                        put("enablePersistentPlaylistPanel", true)
                        put("isAudioOnly", true)
                    }
                }
                postWebRemix("next", payload)
            } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; null }
            if (webRemix != null) {
                val tracks = parseNextTracks(webRemix)
                if (tracks.isNotEmpty()) {
                    return@withContext Result.success(RadioBatch(tracks, extractRadioContinuation(webRemix)))
                }
            }
            val token = freshOAuthToken()
            if (token.isNotEmpty() && continuation == null) {
                val tv = try {
                    postTvInnerTube("next", JSONObject().apply {
                        put("context", tvHtml5Context())
                        put("videoId", videoId)
                        put("playlistId", "RDAMVM" + videoId)
                        put("enablePersistentPlaylistPanel", true)
                        put("isAudioOnly", true)
                    })
                } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; null }
                if (tv != null) {
                    // Never use the generic TV parser here: it walks recommendation shelves too.
                    val tracks = parseTvRadioTracks(tv).ifEmpty { parseNextTracks(tv) }
                    if (tracks.isNotEmpty()) {
                        return@withContext Result.success(RadioBatch(tracks, extractRadioContinuation(tv)))
                    }
                }
            }
            if (webRemix != null) {
                return@withContext Result.success(RadioBatch(emptyList(), extractRadioContinuation(webRemix)))
            }
            val payload = JSONObject().apply {
                put("context", webRemixContext())
                if (!continuation.isNullOrBlank()) {
                    put("continuation", continuation)
                } else {
                    put("videoId", videoId)
                    put("playlistId", "RDAMVM" + videoId)
                    put("enablePersistentPlaylistPanel", true)
                    put("isAudioOnly", true)
                }
            }
            val json = postWebRemix("next", payload)
            val tracks = parseNextTracks(json).ifEmpty { parseTracksFromJson(json) }
            Result.success(RadioBatch(tracks, extractRadioContinuation(json)))
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Result.failure(e)
        }
    }

    suspend fun browseNewReleaseSlice(gl: String, hl: String): Result<NewReleaseBrowse> = withContext(Dispatchers.IO) {
        try {
            val json = postWebRemix("browse", JSONObject().apply {
                put("context", webRemixContext(hl, gl))
                put("browseId", "FEmusic_new_releases")
            })
            val parsed = parseNewReleaseBrowse(json)
            val resolved = resolveReleaseAlbums(parsed, gl, hl)
            Result.success(resolved)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Result.failure(e)
        }
    }

    suspend fun browsePersonalizedNewReleases(): Result<List<YtmTrack>> = withContext(Dispatchers.IO) {
        try {
            val cookies = cookieProvider().trim()
            if (cookies.isEmpty()) return@withContext Result.success(emptyList())
            val json = postWebRemix("browse", JSONObject().apply {
                put("context", webRemixContext("ru", "US"))
                put("browseId", "FEmusic_new_releases")
            })
            val parsed = parseNewReleaseBrowse(json)
            Result.success(resolveReleaseAlbums(parsed, "US", "ru").tracks)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Result.failure(e)
        }
    }

    private fun webRemixContext(hl: String, gl: String): JSONObject = JSONObject().apply {
        put("client", JSONObject().apply {
            put("clientName", "WEB_REMIX")
            put("clientVersion", "1.20261201.01.00")
            put("hl", hl)
            put("gl", gl)
        })
    }

    data class NewReleaseBrowse(
        val tracks: List<YtmTrack>,
        val albumBrowseIds: List<String>
    )

    private val releaseAlbumGate = kotlinx.coroutines.sync.Semaphore(3)
    private val releaseLeadCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, YtmTrack>>()

    private suspend fun resolveReleaseAlbums(parsed: NewReleaseBrowse, gl: String, hl: String): NewReleaseBrowse {
        val leads = mutableListOf<YtmTrack>()
        val ids = parsed.albumBrowseIds.take(4)
        kotlinx.coroutines.coroutineScope {
            val deferred = ids.map { id ->
                async(Dispatchers.IO) {
                    releaseAlbumGate.acquire()
                    try {
                        val hit = releaseLeadCache[id]
                        if (hit != null && System.currentTimeMillis() - hit.first < 600_000L) hit.second
                        else resolveLeadTrack(id, gl, hl)?.also {
                            if (releaseLeadCache.size > 64) releaseLeadCache.clear()
                            releaseLeadCache[id] = System.currentTimeMillis() to it
                        }
                    } finally {
                        releaseAlbumGate.release()
                    }
                }
            }
            for (d in deferred) d.await()?.let { leads.add(it) }
        }
        val out = mutableListOf<YtmTrack>()
        val seen = HashSet<String>()
        // Album tracks carry a real duration, so they lead the slice.
        for (t in leads + parsed.tracks) {
            if (t.videoId.isNotBlank() && seen.add(t.videoId)) out.add(t)
        }
        return NewReleaseBrowse(out, emptyList())
    }

    private fun resolveLeadTrack(browseId: String, gl: String, hl: String): YtmTrack? {
        return try {
            val id = if (browseId.startsWith("VL") || browseId.startsWith("MPRE")) browseId else browseId
            val json = postWebRemix("browse", JSONObject().apply {
                put("context", webRemixContext(hl, gl))
                put("browseId", id)
            })
            parseAlbumLeadTrack(json)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            null
        }
    }

    private fun extractRadioContinuation(root: JSONObject): String? {
        var found: String? = null
        fun walk(node: Any?) {
            if (found != null) return
            when (node) {
                is JSONObject -> {
                    val radio = node.optJSONObject("nextRadioContinuationData")?.optString("continuation").orEmpty()
                    if (radio.isNotBlank()) { found = radio; return }
                    val keys = node.keys()
                    while (keys.hasNext() && found == null) walk(node.opt(keys.next()))
                }
                is JSONArray -> for (i in 0 until node.length()) {
                    if (found != null) return
                    walk(node.opt(i))
                }
            }
        }
        walk(root)
        return found ?: extractContinuationToken(root)
    }

    companion object {
        fun parseNewReleaseBrowse(root: JSONObject): NewReleaseBrowse {
            val tracks = mutableListOf<YtmTrack>()
            val albums = mutableListOf<String>()
            val seenTracks = HashSet<String>()
            val seenAlbums = HashSet<String>()
            fun walk(node: Any?) {
                when (node) {
                    is JSONObject -> {
                        val two = node.optJSONObject("musicTwoRowItemRenderer")
                        if (two != null) {
                            val nav = two.optJSONObject("navigationEndpoint")
                            val watchId = nav?.optJSONObject("watchEndpoint")?.optString("videoId").orEmpty()
                            val browseId = nav?.optJSONObject("browseEndpoint")?.optString("browseId").orEmpty()
                            val title = readText(two.optJSONObject("title")).ifBlank { "Без названия" }
                            val artist = artistFromSubtitle(two.optJSONObject("subtitle"))
                            if (watchId.isNotBlank() && seenTracks.add(watchId)) {
                                val thumbs = two.optJSONObject("thumbnailRenderer")
                                    ?.optJSONObject("musicThumbnailRenderer")
                                    ?.optJSONObject("thumbnail")
                                    ?.optJSONArray("thumbnails")
                                val type = extractMusicVideoType(nav).ifBlank { extractMusicVideoType(two.optJSONObject("thumbnailOverlay")) }
                                tracks.add(YtmTrack(watchId, title, artist, "", twoRowDuration(two), bestThumb(thumbs), musicVideoType = type))
                            } else if (browseId.startsWith("MPRE") || browseId.startsWith("VL") || browseId.startsWith("RDCLAK") || browseId.startsWith("OLAK")) {
                                val normalized = if (browseId.startsWith("RDCLAK") || browseId.startsWith("OLAK")) "VL" + browseId else browseId
                                // Do not spend album lookups on releases the content filter would drop anyway.
                                val allowed = normalized.startsWith("VLRD") ||
                                    ru.charikov.ytmcar.player.NewReleasesContentFilter.isAllowed(YtmTrack(normalized, title, artist))
                                if (allowed && seenAlbums.add(normalized)) albums.add(normalized)
                            }
                        }
                        val keys = node.keys()
                        while (keys.hasNext()) walk(node.opt(keys.next()))
                    }
                    is JSONArray -> for (i in 0 until node.length()) walk(node.opt(i))
                }
            }
            walk(root)
            // Also collect responsive list tracks (explore trending etc.)
            for (t in parseTracksFromJson(root)) {
                if (t.videoId.isNotBlank() && seenTracks.add(t.videoId)) tracks.add(t)
            }
            return NewReleaseBrowse(tracks, albums)
        }

        private fun twoRowDuration(two: JSONObject): Int {
            val runs = two.optJSONObject("subtitle")?.optJSONArray("runs") ?: return 0
            for (i in 0 until runs.length()) {
                val d = parseDuration(runs.optJSONObject(i)?.optString("text").orEmpty())
                if (d > 0) return d
            }
            return 0
        }

        /** Lead track of an album/playlist page; album rows inherit artist, album and cover from the header. */
        fun parseAlbumLeadTrack(root: JSONObject): YtmTrack? {
            val tracks = parseTracksFromJson(root)
            val lead = tracks.firstOrNull { ru.charikov.ytmcar.player.MusicOnlyFilter.isMusicTrack(it) } ?: tracks.firstOrNull() ?: return null
            val header = findFirstObject(root, "musicResponsiveHeaderRenderer") ?: findFirstObject(root, "musicDetailHeaderRenderer") ?: return lead
            val albumTitle = readText(header.optJSONObject("title"))
            val strap = header.optJSONObject("straplineTextOne")
            val headerArtist = artistFromSubtitle(strap).ifBlank {
                if (header.has("secondSubtitle") && strap == null && header.optJSONObject("facepile") == null) artistFromSubtitle(header.optJSONObject("subtitle")) else ""
            }
            val headerThumb = bestThumb(header.optJSONObject("thumbnail")
                ?.let { it.optJSONObject("musicThumbnailRenderer") ?: it.optJSONObject("croppedSquareThumbnailRenderer") }
                ?.optJSONObject("thumbnail")?.optJSONArray("thumbnails"))
            val isAlbum = headerArtist.isNotBlank()
            return lead.copy(
                artist = if ((lead.artist.isBlank() || lead.artist == "YouTube Music") && isAlbum) headerArtist else lead.artist,
                album = if (lead.album.isBlank() && isAlbum) albumTitle else lead.album,
                thumbnailUrl = lead.thumbnailUrl.ifBlank { headerThumb }
            )
        }

        private fun findFirstObject(node: Any?, key: String): JSONObject? {
            when (node) {
                is JSONObject -> {
                    node.optJSONObject(key)?.let { return it }
                    val keys = node.keys()
                    while (keys.hasNext()) findFirstObject(node.opt(keys.next()), key)?.let { return it }
                }
                is JSONArray -> for (i in 0 until node.length()) findFirstObject(node.opt(i), key)?.let { return it }
            }
            return null
        }

        private fun artistFromSubtitle(subtitle: JSONObject?): String {
            val runs = subtitle?.optJSONArray("runs") ?: return ""
            val skip = setOf("Single", "Album", "EP", "Сингл", "Альбом", "Video", "Видео", "Mix", "Микс", "•", "·")
            for (i in 0 until runs.length()) {
                val run = runs.optJSONObject(i) ?: continue
                val text = run.optString("text").trim()
                if (text.isEmpty() || text in skip) continue
                val browse = run.optJSONObject("navigationEndpoint")?.optJSONObject("browseEndpoint")?.optString("browseId").orEmpty()
                if (browse.startsWith("UC") || browse.isBlank()) {
                    if (!text.contains("views", true) && !text.contains("просмотр", true)) return text
                }
            }
            return ""
        }

        const val LIKED_LIBRARY_TARGET_COUNT = 5000
        const val LIKED_LIBRARY_MAX_PAGES = 40
        const val MAX_CONSECUTIVE_EMPTY_PAGES = 3
        const val DEFAULT_BROWSE_TARGET_COUNT = 200
        const val DEFAULT_BROWSE_MAX_PAGES = 6

        fun defaultLibraryTargetCount(browseId: String): Int =
            if (browseId == "FEmusic_liked_videos") LIKED_LIBRARY_TARGET_COUNT else DEFAULT_BROWSE_TARGET_COUNT

        fun defaultLibraryMaxPages(browseId: String): Int =
            if (browseId == "FEmusic_liked_videos") LIKED_LIBRARY_MAX_PAGES else DEFAULT_BROWSE_MAX_PAGES

        /**
         * Paginates continuation responses until [targetCount], [maxPages], null/blank continuation,
         * [MAX_CONSECUTIVE_EMPTY_PAGES] consecutive empty/duplicate-only pages, a failed page, or a
         * repeated continuation token (cycle guard). A single empty/duplicate-only page with a new
         * unseen continuation does NOT stop pagination (#23).
         */
        suspend fun <T> paginateUnique(
            firstBatch: List<T>,
            firstContinuation: String?,
            targetCount: Int,
            maxPages: Int,
            idSelector: (T) -> String,
            fetchNextPage: suspend (String) -> Pair<List<T>, String?>?
        ): List<T> = paginateUniqueDetailed(
            firstBatch, firstContinuation, targetCount, maxPages, idSelector, fetchNextPage
        ).items

        suspend fun <T> paginateUniqueDetailed(
            firstBatch: List<T>,
            firstContinuation: String?,
            targetCount: Int,
            maxPages: Int,
            idSelector: (T) -> String,
            fetchNextPage: suspend (String) -> Pair<List<T>, String?>?
        ): PaginatedResult<T> {
            val collected = mutableListOf<T>()
            val seen = HashSet<String>()
            fun addUnique(batch: List<T>): Int {
                var added = 0
                for (item in batch) {
                    val id = idSelector(item)
                    if (id.isNotBlank() && seen.add(id)) {
                        collected.add(item)
                        added++
                    }
                }
                return added
            }
            addUnique(firstBatch)
            val seenContinuations = HashSet<String>()
            var cont = firstContinuation?.takeIf { it.isNotBlank() }
            var pages = 1
            var consecutiveEmpty = 0
            var complete = true
            while (cont != null && collected.size < targetCount && pages < maxPages) {
                if (!seenContinuations.add(cont)) break // repeated token: cycle guard, end reached
                pages++
                val next = fetchNextPage(cont)
                if (next == null) {
                    // Network/HTTP failure on a continuation page: the list is PARTIAL.
                    complete = false
                    break
                }
                val added = addUnique(next.first)
                consecutiveEmpty = if (added > 0) 0 else consecutiveEmpty + 1
                cont = next.second?.takeIf { it.isNotBlank() }
                if (consecutiveEmpty >= MAX_CONSECUTIVE_EMPTY_PAGES && cont != null) {
                    // Gave up while the server still offered more pages.
                    complete = false
                    break
                }
            }
            if (complete && cont != null && collected.size < targetCount && pages >= maxPages) {
                complete = false // page cap hit while more pages remain
            }
            return PaginatedResult(collected, complete)
        }

        const val VISIONOS_USER_AGENT = "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Safari/605.1.15"
        const val TV_SAMSUNG_USER_AGENT = "Mozilla/5.0 (SMART-TV; Linux; Tizen 2.4.0) AppleWebKit/538.1 (KHTML, like Gecko) Version/2.4.0 TV Safari/538.1"
        const val ANDROID_VR_USER_AGENT = "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"
        const val IOS_USER_AGENT = "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)"
        const val WEB_USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        /**
         * Returns stream clients ordered with the sticky lastWorkingClient first
         * so track switches skip clients that consistently fail on this account/network.
         */
        fun baseClientName(clientName: String): String =
            clientName.substringBefore("_HLS").trim().uppercase()

        fun orderedStreamClients(
            lastWorking: StreamClient?,
            hasTvAuth: Boolean,
            excludedClients: Set<String> = emptySet(),
            hasCookies: Boolean = false
        ): List<StreamClient> {
            val excluded = excludedClients.map { baseClientName(it) }.toSet()
            val base = mutableListOf(StreamClient.VISIONOS)
            if (hasTvAuth || hasCookies) base.add(StreamClient.TVHTML5)
            base.add(StreamClient.ANDROID_VR)
            base.add(StreamClient.IOS)
            if (hasCookies) base.add(StreamClient.WEB_COOKIES)
            base.removeAll { it.name in excluded }
            if (lastWorking != null && base.contains(lastWorking)) {
                base.remove(lastWorking)
                base.add(0, lastWorking)
            }
            return base
        }

        fun extractContinuationToken(root: JSONObject): String? {
            var found: String? = null
            fun walk(node: Any?) {
                if (found != null) return
                when (node) {
                    is JSONObject -> {
                        val cc = node.optJSONObject("continuationCommand")
                        val t1 = cc?.optString("token").orEmpty()
                        if (t1.isNotBlank()) { found = t1; return }
                        val ncd = node.optJSONObject("nextContinuationData")
                        val t2 = ncd?.optString("continuation").orEmpty()
                        if (t2.isNotBlank()) { found = t2; return }
                        val keys = node.keys()
                        while (keys.hasNext() && found == null) {
                            walk(node.opt(keys.next()))
                        }
                    }
                    is JSONArray -> {
                        for (i in 0 until node.length()) {
                            if (found != null) return
                            walk(node.opt(i))
                        }
                    }
                }
            }
            walk(root)
            return found
        }

        fun parseDataApiPlaylistItems(j: JSONObject): List<YtmTrack> {
            val items = j.optJSONArray("items") ?: return emptyList()
            val list = mutableListOf<YtmTrack>()
            for (i in 0 until items.length()) {
                val it = items.optJSONObject(i) ?: continue
                val sn = it.optJSONObject("snippet") ?: continue
                val vid = it.optJSONObject("contentDetails")?.optString("videoId")
                    ?.ifBlank { null }
                    ?: sn.optJSONObject("resourceId")?.optString("videoId")
                    ?: continue
                val title = sn.optString("title").trim()
                if (title.isBlank() || title == "Deleted video" || title == "Private video") continue
                val artist = sn.optString("videoOwnerChannelTitle")
                    .ifBlank { sn.optString("channelTitle") }
                    .removeSuffix(" - Topic")
                    .ifBlank { "YouTube Music" }
                val thumbs = sn.optJSONObject("thumbnails")
                // Data API keys: default/medium/high/standard/maxres -> pick largest area
                var thumb = ""
                var thumbArea = -1L
                if (thumbs != null) {
                    val keys = thumbs.keys()
                    while (keys.hasNext()) {
                        val t = thumbs.optJSONObject(keys.next()) ?: continue
                        val u = t.optString("url").trim()
                        if (u.isEmpty()) continue
                        val area = t.optLong("width", 0L) * t.optLong("height", 0L)
                        if (area >= thumbArea) {
                            thumbArea = area
                            thumb = u
                        }
                    }
                }
                list.add(YtmTrack(vid, title, artist, "", 0, thumb))
            }
            return list
        }

        fun parseTracksFromJson(root: JSONObject): List<YtmTrack> {
            val out = mutableListOf<YtmTrack>()
            val seen = HashSet<String>()
            walkForRenderers(root, out, seen)
            return out
        }

        /**
         * Parses TVHTML5 / YouTube browse responses across all renderer shapes:
         * tileRenderer (simpleText or runs!), gridVideoRenderer, playlistVideoRenderer,
         * compactVideoRenderer, videoRenderer.
         */
        fun extractMusicVideoType(node: Any?): String {
            var found = ""
            fun walk(n: Any?) {
                if (found.isNotEmpty()) return
                when (n) {
                    is JSONObject -> {
                        val t = n.optJSONObject("watchEndpointMusicSupportedConfigs")
                            ?.optJSONObject("watchEndpointMusicConfig")
                            ?.optString("musicVideoType").orEmpty()
                        if (t.isNotBlank()) { found = t; return }
                        val keys = n.keys()
                        while (keys.hasNext() && found.isEmpty()) walk(n.opt(keys.next()))
                    }
                    is JSONArray -> for (i in 0 until n.length()) {
                        if (found.isNotEmpty()) return
                        walk(n.opt(i))
                    }
                }
            }
            walk(node)
            return found
        }

        private fun tileDurationText(tile: JSONObject): String {
            val overlays = tile.optJSONObject("header")?.optJSONObject("tileHeaderRenderer")?.optJSONArray("thumbnailOverlays")
                ?: return ""
            for (i in 0 until overlays.length()) {
                val ts = overlays.optJSONObject(i)?.optJSONObject("thumbnailOverlayTimeStatusRenderer") ?: continue
                val t = readText(ts.optJSONObject("text"))
                if (t.isNotBlank()) return t
            }
            return ""
        }

        /**
         * Radio-only TVHTML5 parser. TV client 7.x "next" returns the radio queue as
         * playlistPanelVideoWrapperRenderer (primary tile + optional ATV counterpart) inside the first shelf,
         * followed by unrelated YouTube recommendation shelves. Only wrapper tiles are radio tracks.
         * Falls back to tiles that carry a musicVideoType when no wrappers exist.
         */
        fun parseTvRadioTracks(root: JSONObject): List<YtmTrack> {
            val out = mutableListOf<YtmTrack>()
            val seen = HashSet<String>()
            fun addTile(tile: JSONObject?) {
                if (tile == null) return
                val contentType = tile.optString("contentType")
                if (contentType.isNotBlank() && contentType != "TILE_CONTENT_TYPE_VIDEO") return
                val vid = tile.optJSONObject("onSelectCommand")?.optJSONObject("watchEndpoint")?.optString("videoId").orEmpty()
                if (vid.isBlank() || !seen.add(vid)) return
                val meta = tile.optJSONObject("metadata")?.optJSONObject("tileMetadataRenderer")
                val title = readText(meta?.optJSONObject("title")).ifBlank { readText(tile.optJSONObject("title")) }.ifBlank { "Без названия" }
                val artist = readText(
                    meta?.optJSONArray("lines")?.optJSONObject(0)
                        ?.optJSONObject("lineRenderer")?.optJSONArray("items")
                        ?.optJSONObject(0)?.optJSONObject("lineItemRenderer")
                        ?.optJSONObject("text")
                ).removeSuffix(" - Topic").ifBlank { "YouTube Music" }
                val dur = parseDuration(tileDurationText(tile))
                val thumbs = tile.optJSONObject("header")?.optJSONObject("tileHeaderRenderer")
                    ?.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
                out.add(YtmTrack(vid, title, artist, "", dur, bestThumb(thumbs), musicVideoType = extractMusicVideoType(tile)))
            }
            val wrappers = mutableListOf<JSONObject>()
            fun findWrappers(n: Any?) {
                when (n) {
                    is JSONObject -> {
                        n.optJSONObject("playlistPanelVideoWrapperRenderer")?.let { wrappers.add(it) }
                        val keys = n.keys()
                        while (keys.hasNext()) findWrappers(n.opt(keys.next()))
                    }
                    is JSONArray -> for (i in 0 until n.length()) findWrappers(n.opt(i))
                }
            }
            findWrappers(root)
            for (w in wrappers) {
                addTile(w.optJSONObject("primaryRenderer")?.optJSONObject("tileRenderer"))
            }
            if (out.isEmpty()) {
                fun findMusicTiles(n: Any?) {
                    when (n) {
                        is JSONObject -> {
                            val tile = n.optJSONObject("tileRenderer")
                            if (tile != null && extractMusicVideoType(tile).isNotBlank()) addTile(tile)
                            val keys = n.keys()
                            while (keys.hasNext()) findMusicTiles(n.opt(keys.next()))
                        }
                        is JSONArray -> for (i in 0 until n.length()) findMusicTiles(n.opt(i))
                    }
                }
                findMusicTiles(root)
            }
            return out
        }

        fun parseTvTracksFromJson(root: JSONObject): List<YtmTrack> {
            val out = mutableListOf<YtmTrack>()
            val seen = HashSet<String>()
            fun walk(node: Any?) {
                when (node) {
                    is JSONObject -> {
                        // 1. tileRenderer (TVHTML5 primary renderer; title is often simpleText!)
                        val tile = node.optJSONObject("tileRenderer")
                        if (tile != null) {
                            val vid = tile.optJSONObject("onSelectCommand")
                                ?.optJSONObject("watchEndpoint")
                                ?.optString("videoId").orEmpty()
                            if (vid.isNotBlank() && seen.add(vid)) {
                                val meta = tile.optJSONObject("metadata")?.optJSONObject("tileMetadataRenderer")
                                val title = readText(meta?.optJSONObject("title"))
                                    .ifBlank { readText(tile.optJSONObject("title")) }
                                    .ifBlank { "Без названия" }
                                val artist = readText(
                                    meta?.optJSONArray("lines")?.optJSONObject(0)
                                        ?.optJSONObject("lineRenderer")?.optJSONArray("items")
                                        ?.optJSONObject(0)?.optJSONObject("lineItemRenderer")
                                        ?.optJSONObject("text")
                                ).removeSuffix(" - Topic").ifBlank { "YouTube Music" }
                                val thumbs = tile.optJSONObject("header")?.optJSONObject("tileHeaderRenderer")
                                    ?.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
                                    ?: tile.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
                                val thumb = bestThumb(thumbs)
                                out.add(YtmTrack(vid, title, artist, "", 0, thumb))
                            }
                        }

                        // 2. gridVideoRenderer / playlistVideoRenderer / compactVideoRenderer / videoRenderer
                        for (key in listOf("gridVideoRenderer", "playlistVideoRenderer", "compactVideoRenderer", "videoRenderer")) {
                            val vr = node.optJSONObject(key) ?: continue
                            val vid = vr.optString("videoId")
                            if (vid.isNotBlank() && seen.add(vid)) {
                                val title = readText(vr.optJSONObject("title")).ifBlank { "Без названия" }
                                val artist = readText(vr.optJSONObject("shortBylineText"))
                                    .ifBlank { readText(vr.optJSONObject("ownerText")) }
                                    .ifBlank { readText(vr.optJSONObject("longBylineText")) }
                                    .removeSuffix(" - Topic")
                                    .ifBlank { "YouTube Music" }
                                val dur = parseDuration(readText(vr.optJSONObject("lengthText")))
                                val thumb = bestThumb(vr.optJSONObject("thumbnail")?.optJSONArray("thumbnails"))
                                out.add(YtmTrack(vid, title, artist, "", dur, thumb))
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

        /** Picks the thumbnail with the largest width*height (ties -> later element). */
        fun bestThumb(thumbs: JSONArray?): String {
            if (thumbs == null || thumbs.length() == 0) return ""
            var bestUrl = ""
            var bestArea = -1L
            for (i in 0 until thumbs.length()) {
                val t = thumbs.optJSONObject(i) ?: continue
                val url = t.optString("url").trim()
                if (url.isEmpty()) continue
                val area = t.optLong("width", 0L) * t.optLong("height", 0L)
                if (area >= bestArea) {
                    bestArea = area
                    bestUrl = url
                }
            }
            return bestUrl
        }

        private fun walkForRenderers(node: Any?, out: MutableList<YtmTrack>, seen: HashSet<String>) {
            when (node) {
                is JSONObject -> {
                    val mrlir = node.optJSONObject("musicResponsiveListItemRenderer")
                    if (mrlir != null) {
                        extractResponsiveTrack(mrlir)?.let { t ->
                            if (seen.add(t.videoId)) out.add(t)
                        }
                    }
                    val keys = node.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        if (k != "musicResponsiveListItemRenderer") {
                            walkForRenderers(node.opt(k), out, seen)
                        }
                    }
                }
                is JSONArray -> {
                    for (i in 0 until node.length()) {
                        walkForRenderers(node.opt(i), out, seen)
                    }
                }
            }
        }

        private fun extractResponsiveTrack(item: JSONObject): YtmTrack? {
            val videoId = item.optJSONObject("playlistItemData")?.optString("videoId")
                ?.ifBlank { null }
                ?: item.optJSONObject("overlay")
                    ?.optJSONObject("musicItemThumbnailOverlayRenderer")
                    ?.optJSONObject("content")
                    ?.optJSONObject("musicPlayButtonRenderer")
                    ?.optJSONObject("playNavigationEndpoint")
                    ?.optJSONObject("watchEndpoint")
                    ?.optString("videoId")
                ?.ifBlank { null }
                ?: return null

            val flexCols = item.optJSONArray("flexColumns") ?: return null
            val title = readText(flexCols.optJSONObject(0)
                ?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")
                ?.optJSONObject("text"))
                .ifBlank { return null }

            val subRuns = flexCols.optJSONObject(1)
                ?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")
                ?.optJSONObject("text")
                ?.optJSONArray("runs")

            val mediaTypeLabels = setOf(
                "Композиция", "Песня", "Видео", "Трек", "Сингл", "Альбом", "Плейлист", "Эпизод", "Подкаст",
                "Song", "Video", "Track", "Single", "Album", "Playlist", "Episode", "Podcast"
            )
            var durationSec = 0
            val ucArtists = mutableListOf<String>()
            val filtered = mutableListOf<String>()
            var album = ""
            if (subRuns != null) {
                for (i in 0 until subRuns.length()) {
                    val run = subRuns.optJSONObject(i) ?: continue
                    val txt = run.optString("text").trim()
                    if (txt.isEmpty() || txt == "•" || txt == "·") continue
                    val browseId = run.optJSONObject("navigationEndpoint")
                        ?.optJSONObject("browseEndpoint")
                        ?.optString("browseId").orEmpty()
                    val parsedDur = parseDuration(txt)
                    if (parsedDur > 0) {
                        durationSec = parsedDur
                    } else if (browseId.startsWith("UC")) {
                        ucArtists.add(txt)
                    } else if (browseId.startsWith("MPRE")) {
                        if (album.isBlank()) album = txt
                    } else if (txt !in mediaTypeLabels) {
                        filtered.add(txt)
                    }
                }
            }
            if (durationSec <= 0) {
                val fixedCols = item.optJSONArray("fixedColumns")
                if (fixedCols != null) {
                    for (i in 0 until fixedCols.length()) {
                        val text = readText(fixedCols.optJSONObject(i)
                            ?.optJSONObject("musicResponsiveListItemFixedColumnRenderer")
                            ?.optJSONObject("text"))
                        val d = parseDuration(text)
                        if (d > 0) { durationSec = d; break }
                    }
                }
            }
            if (durationSec <= 0) {
                for (c in 2 until flexCols.length()) {
                    val runs = flexCols.optJSONObject(c)?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")
                        ?.optJSONObject("text")?.optJSONArray("runs") ?: continue
                    for (i in 0 until runs.length()) {
                        val d = parseDuration(runs.optJSONObject(i)?.optString("text").orEmpty())
                        if (d > 0) { durationSec = d; break }
                    }
                    if (durationSec > 0) break
                }
            }
            val artist = if (ucArtists.isNotEmpty()) {
                ucArtists.joinToString(", ")
            } else {
                filtered.getOrNull(0) ?: "YouTube Music"
            }
            if (album.isBlank() && ucArtists.isEmpty()) {
                album = filtered.getOrNull(1) ?: ""
            }

            val thumbs = item.optJSONObject("thumbnail")
                ?.optJSONObject("musicThumbnailRenderer")
                ?.optJSONObject("thumbnail")
                ?.optJSONArray("thumbnails")
            val thumbUrl = bestThumb(thumbs)

            val type = extractMusicVideoType(item.optJSONObject("overlay")).ifBlank { extractMusicVideoType(flexCols.optJSONObject(0)) }
            return YtmTrack(videoId, title, artist, album, durationSec, thumbUrl, musicVideoType = type)
        }

        private fun parseNextTracks(root: JSONObject): List<YtmTrack> {
            val out = mutableListOf<YtmTrack>()
            val seen = HashSet<String>()
            fun walk(node: Any?) {
                when (node) {
                    is JSONObject -> {
                        val pv = node.optJSONObject("playlistPanelVideoRenderer")
                        if (pv != null) {
                            val vid = pv.optString("videoId")
                            if (vid.isNotBlank() && seen.add(vid)) {
                                val title = readText(pv.optJSONObject("title"))
                                val artist = readText(pv.optJSONObject("shortBylineText"))
                                val dur = parseDuration(readText(pv.optJSONObject("lengthText")))
                                val thumb = bestThumb(pv.optJSONObject("thumbnail")?.optJSONArray("thumbnails"))
                                out.add(YtmTrack(vid, title, artist, "", dur, thumb, musicVideoType = extractMusicVideoType(pv)))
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

        fun readText(obj: JSONObject?): String {
            if (obj == null) return ""
            val simple = obj.optString("simpleText").trim()
            if (simple.isNotEmpty()) return simple
            val runs = obj.optJSONArray("runs") ?: return ""
            val sb = StringBuilder()
            for (i in 0 until runs.length()) {
                sb.append(runs.optJSONObject(i)?.optString("text").orEmpty())
            }
            return sb.toString().trim()
        }

        fun parseDuration(text: String): Int {
            val m = Regex("^(\\d+):(\\d{2})(?::(\\d{2}))?$").matchEntire(text.trim()) ?: return 0
            val a = m.groupValues[1].toIntOrNull() ?: 0
            val b = m.groupValues[2].toIntOrNull() ?: 0
            val c = m.groupValues[3].toIntOrNull()
            return if (c != null) a * 3600 + b * 60 + c else a * 60 + b
        }
    }
}

/** Result of a paginated browse: [complete] is false when pagination stopped early (failed page, cap). */
data class PaginatedResult<T>(val items: List<T>, val complete: Boolean, val error: Throwable? = null)

/** Library fetch outcome (#23): [complete] = the whole library was loaded without errors. */
data class LibraryFetch(val items: List<YtmTrack>, val complete: Boolean, val error: Throwable? = null)
