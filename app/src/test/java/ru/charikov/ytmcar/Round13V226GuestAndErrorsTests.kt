package ru.charikov.ytmcar

import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import ru.charikov.ytmcar.media.PlaybackService
import ru.charikov.ytmcar.player.MusicSourceMode
import ru.charikov.ytmcar.player.NewReleasesRepository
import ru.charikov.ytmcar.ui.ErrorContext
import ru.charikov.ytmcar.ui.ErrorKind
import ru.charikov.ytmcar.ui.GuestMode
import ru.charikov.ytmcar.ui.StreamResolveException
import ru.charikov.ytmcar.ui.UserFacingError
import ru.charikov.ytmcar.ui.UserFacingErrors
import ru.charikov.ytmcar.video.GuestVideoFeed
import ru.charikov.ytmcar.video.VideoFeedPage
import ru.charikov.ytmcar.video.VideoItem
import ru.charikov.ytmcar.video.YtVideoClient
import ru.charikov.ytmcar.ytm.YtmClient
import ru.charikov.ytmcar.ytm.YtmTrack
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Collections
import javax.net.ssl.SSLHandshakeException

class Round13V226GuestAndErrorsTests {

    private fun src(rel: String): String = listOf(
        File("src/main/java/ru/charikov/ytmcar/" + rel),
        File("app/src/main/java/ru/charikov/ytmcar/" + rel)
    ).first { it.exists() }.readText(Charsets.UTF_8)

    private fun assertFriendly(e: UserFacingError) {
        assertTrue(e.message, e.message.any { it in 'а'..'я' || it in 'А'..'Я' })
        assertTrue(e.hint, e.hint.any { it in 'а'..'я' || it in 'А'..'Я' })
        assertFalse(e.fullText, e.fullText.contains("Exception"))
        assertFalse(e.fullText, e.fullText.contains("HTTP"))
    }

    // ---------- UserFacingErrors ----------

    @Test
    fun authErrorsRequireLogin() {
        for (raw in listOf("HTTP 401", "YouTube TV HTTP 401", "TV HTTP 401", "Unauthorized", "UNAUTHENTICATED", "invalid_grant", "missing OAuth token")) {
            val e = UserFacingErrors.from(IllegalStateException(raw))
            assertEquals(raw, ErrorKind.LOGIN_REQUIRED, e.kind)
            assertEquals("Нужен вход в аккаунт YouTube", e.message)
            assertTrue(e.requiresLogin)
            assertTrue(e.hint.contains("google.com/device"))
            assertFriendly(e)
        }
        val expired = UserFacingErrors.fromHttp(401, ErrorContext.VIDEO, loggedIn = true)
        assertEquals(ErrorKind.SESSION_EXPIRED, expired.kind)
        assertEquals("Сессия YouTube истекла", expired.message)
        assertTrue(expired.requiresLogin)
    }

    @Test
    fun antiBotIsDetectedEvenWhenTruncated() {
        for (raw in listOf("LOGIN_REQUIRED", "Sign in to confirm you're not a bot", "Sign in to confirm you’re not a bot")) {
            val e = UserFacingErrors.fromMessage(raw, ErrorContext.STREAM)
            assertEquals(ErrorKind.ANTI_BOT, e.kind)
            assertEquals("YouTube запросил подтверждение аккаунта (антибот)", e.message)
            assertEquals("Войдите в свой аккаунт в «Настройках» или переключите VPN-сервер", e.hint)
            assertTrue(e.requiresLogin)
        }
        val truncated = StreamResolveException("[VISIONOS]: no playable formats (403/empty)", listOf("[VISIONOS]: no playable formats (403/empty)", "[IOS]: LOGIN_REQUIRED: x"))
        assertEquals(ErrorKind.ANTI_BOT, UserFacingErrors.from(truncated, ErrorContext.STREAM).kind)
    }

    @Test
    fun streamFailures() {
        for (raw in listOf("HTTP 403", "HTTP 410", "UNPLAYABLE: Video unavailable", "Поток вернул HTTP 403", "no playable formats (403/empty)")) {
            val e = UserFacingErrors.fromMessage(raw)
            assertEquals(raw, ErrorKind.STREAM, e.kind)
            assertEquals("Не удалось открыть поток", e.message)
            assertEquals("Попробуйте другой трек/ролик, переключите VPN-сервер или войдите в аккаунт", e.hint)
            assertFalse(e.requiresLogin)
        }
        assertEquals(ErrorKind.STREAM, UserFacingErrors.from(null, ErrorContext.STREAM).kind)
        assertEquals(ErrorKind.STREAM, PlaybackService.describePlaybackError(null, 403, "ERROR_CODE_IO_BAD_HTTP_STATUS").kind)
        assertEquals(ErrorKind.NETWORK, PlaybackService.describePlaybackError(null, null, "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED").kind)
    }

    @Test
    fun networkFailures() {
        val errors = listOf<Throwable>(
            IOException("Unexpected response code for CONNECT: 502"),
            IOException("Unexpected response code for CONNECT: 503"),
            IOException("Transient HTTP 504 (VISIONOS)"),
            SocketTimeoutException("timeout"),
            UnknownHostException("www.youtube.com"),
            ConnectException("refused"),
            SSLHandshakeException("bad"),
            RuntimeException("wrapped", SocketTimeoutException())
        )
        for (t in errors) {
            val e = UserFacingErrors.from(t, ErrorContext.SEARCH)
            assertEquals(t.toString(), ErrorKind.NETWORK, e.kind)
            assertEquals("Нет стабильного соединения с YouTube", e.message)
            assertEquals("Проверьте интернет или переключите VPN-сервер в «Настройках»", e.hint)
            assertFalse(e.requiresLogin)
        }
        assertEquals(ErrorKind.NETWORK, UserFacingErrors.fromMessage("[VISIONOS]: SocketTimeoutException: timeout", ErrorContext.STREAM).kind)
    }

    @Test
    fun vpnAndOauthErrors() {
        val cases = listOf(
            UserFacingErrors.vpnImport(),
            UserFacingErrors.vpnImport("awg"),
            UserFacingErrors.vpnImport("subscription UnknownHostException"),
            UserFacingErrors.from(IllegalStateException("Не найден нативный модуль libxray.so"), ErrorContext.VPN_CONNECT),
            UserFacingErrors.fromMessage("reachability timeout", ErrorContext.VPN_CONNECT),
            UserFacingErrors.fromMessage("permission", ErrorContext.VPN_CONNECT),
            UserFacingErrors.from(RuntimeException("boom"), ErrorContext.VPN_CONNECT),
            UserFacingErrors.fromMessage("access_denied", ErrorContext.OAUTH),
            UserFacingErrors.fromMessage("expired_token", ErrorContext.OAUTH),
            UserFacingErrors.from(UnknownHostException("oauth2.googleapis.com"), ErrorContext.OAUTH),
            UserFacingErrors.fromMessage("HTTP 400: invalid_client", ErrorContext.OAUTH),
            UserFacingErrors.fromMessage("x", ErrorContext.COOKIES)
        )
        cases.forEach { assertFriendly(it); assertFalse(it.requiresLogin) }
        assertEquals("Срок действия кода входа истёк", UserFacingErrors.fromMessage("expired_token", ErrorContext.OAUTH).message)
        assertEquals("Не удалось связаться с сервером входа Google", UserFacingErrors.from(SocketTimeoutException(), ErrorContext.OAUTH).message)
        assertEquals("Не удалось загрузить подписку VPN", UserFacingErrors.vpnImport("subscription").message)
    }

    @Test
    fun fallbackNeverLeaksJargon() {
        for (ctx in ErrorContext.values()) {
            assertFriendly(UserFacingErrors.from(IllegalStateException("weird internal state 42"), ctx))
            assertFriendly(UserFacingErrors.from(null, ctx))
        }
        assertEquals(ErrorKind.RATE_LIMIT, UserFacingErrors.fromHttp(429).kind)
        assertEquals(ErrorKind.SERVER, UserFacingErrors.fromHttp(500).kind)
        assertEquals("Не удалось выполнить поиск", UserFacingErrors.fromMessage("???", ErrorContext.SEARCH).message)
    }

    @Test
    fun mixedStreamFailurePrefersRejectionOverSingleTimeout() {
        val e = StreamResolveException("x", listOf("[VISIONOS]: Поток вернул HTTP 403", "[IOS]: SocketTimeoutException: timeout"))
        assertEquals(ErrorKind.STREAM, UserFacingErrors.from(e, ErrorContext.STREAM).kind)
        val all = StreamResolveException("x", listOf("[VISIONOS]: UnknownHostException: a", "[IOS]: SocketTimeoutException: timeout"))
        assertEquals(ErrorKind.NETWORK, UserFacingErrors.from(all, ErrorContext.STREAM).kind)
    }

    // ---------- Guest mode ----------

    @Test
    fun guestLoginStateAndCtaRouting() {
        assertTrue(GuestMode.showPlayerLoginButton("", ""))
        assertTrue(GuestMode.showPlayerLoginButton(null, "  "))
        assertFalse(GuestMode.showPlayerLoginButton("tok", ""))
        assertFalse(GuestMode.showPlayerLoginButton("", "SAPISID=x"))
        val r = GuestMode.loginRoute(false)
        assertEquals("settings", r.tab)
        assertTrue(r.focusLoginBlock)
        assertFalse(r.offerRelogin)
        assertTrue(GuestMode.loginRoute(true).offerRelogin)
    }

    @Test
    fun guestLibraryAndVideoGates() {
        assertEquals("Новинки", GuestMode.initialLibraryTab(false))
        assertEquals("Понравившиеся", GuestMode.initialLibraryTab(true))
        assertFalse(GuestMode.libraryTabNeedsLogin("Новинки", false))
        for (t in listOf("Понравившиеся", "Плейлисты", "История")) {
            assertTrue(GuestMode.libraryTabNeedsLogin(t, false))
            assertFalse(GuestMode.libraryTabNeedsLogin(t, true))
        }
        for (s in listOf("subs", "history", "playlists")) {
            assertTrue(GuestMode.videoSectionNeedsLogin(s, ""))
            assertFalse(GuestMode.videoSectionNeedsLogin(s, "tok"))
        }
        assertFalse(GuestMode.videoSectionNeedsLogin("home", ""))
        assertFalse(GuestMode.videoSectionNeedsLogin("search", ""))
        assertEquals("Чтобы видеть «Историю», войдите в аккаунт YouTube", GuestMode.videoLoginMessage("history"))
    }

    @Test
    fun guestMyTracksHighlightAndWaveSeed() {
        assertFalse(GuestMode.myTracksHighlighted(MusicSourceMode.LIBRARY, false, false))
        assertTrue(GuestMode.myTracksHighlighted(MusicSourceMode.TRACK_WAVE, false, true))
        assertTrue(GuestMode.myTracksHighlighted(MusicSourceMode.LIBRARY, true, false))
        assertFalse(GuestMode.myTracksHighlighted(MusicSourceMode.NEW_RELEASES, true, false))
        val long = YtmTrack("aaaaaaaaaaa", "Long mix", "Someone", durationSec = 3600)
        val blocked = YtmTrack("bbbbbbbbbbb", "गाना", "Artist", durationSec = 200)
        val ok = YtmTrack("ccccccccccc", "Levitating", "Dua Lipa", durationSec = 203)
        assertEquals(ok, GuestMode.pickWaveSeed(listOf(long, blocked, ok)))
        assertNull(GuestMode.pickWaveSeed(listOf(long)))
    }

    // ---------- Clients without login ----------

    private class Call(val url: String, val body: String, val auth: String?)

    private fun mock(calls: MutableList<Call>, handler: (Call) -> Pair<Int, String>): OkHttpClient =
        OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val buf = Buffer()
            req.body?.writeTo(buf)
            val c = Call(req.url.toString(), buf.readUtf8(), req.header("Authorization"))
            calls.add(c)
            val (code, body) = handler(c)
            resp(req, code, body)
        }.build()

    private fun resp(req: Request, code: Int, body: String): Response = Response.Builder()
        .request(req).protocol(Protocol.HTTP_1_1).code(code).message("mock")
        .body(body.toResponseBody("application/json".toMediaType())).build()

    private fun calls() = Collections.synchronizedList(ArrayList<Call>())

    private fun videoRenderer(id: String) =
        """{"videoRenderer":{"videoId":"$id","title":{"runs":[{"text":"Video $id"}]},"ownerText":{"runs":[{"text":"Ch"}]},"lengthText":{"simpleText":"5:00"}}}"""

    private fun cont(t: String) = """{"continuationItemRenderer":{"continuationEndpoint":{"continuationCommand":{"token":"$t"}}}}"""

    private fun lockup(id: String, type: String = "LOCKUP_CONTENT_TYPE_VIDEO") = """
        {"lockupViewModel":{"contentId":"$id","contentType":"$type",
          "contentImage":{"thumbnailViewModel":{"image":{"sources":[{"url":"https://i.ytimg.com/vi/$id/a.jpg","width":360}]},
            "overlays":[{"thumbnailBottomOverlayViewModel":{"badges":[{"thumbnailBadgeViewModel":{"text":"4:37"}}]}}]}},
          "metadata":{"lockupMetadataViewModel":{"title":{"content":"Lockup $id"},
            "image":{"decoratedAvatarViewModel":{"rendererContext":{"commandContext":{"onTap":{"innertubeCommand":{"browseEndpoint":{"browseId":"UCabc"}}}}}}},
            "metadata":{"contentMetadataViewModel":{"metadataRows":[
              {"metadataParts":[{"text":{"content":"Channel"}}]},
              {"metadataParts":[{"text":{"content":"1 млн"}},{"text":{"content":"2 дня назад"}}]}]}}}}}}
    """.trimIndent()

    @Test
    fun guestHomeFallsBackToPublicSearchMixAndPaginates() = runBlocking {
        val cs = calls()
        val http = mock(cs) { c ->
            val j = JSONObject(c.body)
            when {
                c.url.contains("/browse") -> 200 to """{"contents":{"feedNudgeRenderer":{}}}"""
                j.has("continuation") -> 200 to """{"items":[${videoRenderer("next" + j.getString("continuation"))}]}"""
                else -> {
                    val k = j.getString("query").hashCode().toString().replace("-", "m")
                    200 to """{"items":[${videoRenderer("v$k")},${videoRenderer("shared")},${cont("c$k")}]}"""
                }
            }
        }
        val client = YtVideoClient(httpClientProvider = { http }, oauthTokenProvider = { "" })
        val page = client.getHomeFeed().getOrThrow()
        assertEquals(4, page.videos.size)
        assertTrue(cs.all { it.auth == null && it.body.contains("\"WEB\"") })
        assertTrue(GuestVideoFeed.isGuestContinuation(page.continuation))
        val next = client.getHomeFeed(page.continuation).getOrThrow()
        assertEquals(3, next.videos.size)
        assertTrue(next.videos.all { it.videoId.startsWith("nextc") })
        assertNull(next.continuation)
    }

    @Test
    fun guestHomeUsesWebBrowseWhenItHasVideos() = runBlocking {
        val cs = calls()
        val http = mock(cs) { 200 to """{"items":[${lockup("abc")},${lockup("pl", "LOCKUP_CONTENT_TYPE_PLAYLIST")},${cont("tok1")}]}""" }
        val page = YtVideoClient(httpClientProvider = { http }, oauthTokenProvider = { "" }).getHomeFeed().getOrThrow()
        assertEquals(1, cs.size)
        val v = page.videos.single()
        assertEquals("abc", v.videoId)
        assertEquals("Channel", v.channelName)
        assertEquals("UCabc", v.channelId)
        assertEquals(277, v.durationSec)
        assertEquals("1 млн", v.viewsText)
        assertEquals(listOf(GuestVideoFeed.Source("browse", "tok1")), GuestVideoFeed.decode(page.continuation!!))
    }

    @Test
    fun guestHomeReportsNetworkFailure() = runBlocking {
        val http = OkHttpClient.Builder().addInterceptor { throw UnknownHostException("www.youtube.com") }.build()
        val res = YtVideoClient(httpClientProvider = { http }, oauthTokenProvider = { "" }).getHomeFeed()
        assertEquals(ErrorKind.NETWORK, UserFacingErrors.from(res.exceptionOrNull(), ErrorContext.VIDEO).kind)
    }

    @Test
    fun loggedInHomeStillUsesTv() = runBlocking {
        val cs = calls()
        val http = mock(cs) { 200 to """{"items":[{"tileRenderer":{"contentType":"TILE_CONTENT_TYPE_VIDEO","contentId":"tv1","metadata":{"tileMetadataRenderer":{"title":{"simpleText":"TV"}}}}}]}""" }
        val page = YtVideoClient(httpClientProvider = { http }, oauthTokenProvider = { "tok" }).getHomeFeed().getOrThrow()
        assertEquals("tv1", page.videos.single().videoId)
        assertEquals("Bearer tok", cs.single().auth)
        assertTrue(cs.single().body.contains("TVHTML5"))
    }

    @Test
    fun guestVideoSearchAndRelatedWork() = runBlocking {
        val cs = calls()
        val http = mock(cs) { c ->
            when {
                c.url.contains("/search") -> 200 to """{"items":[${videoRenderer("s1")}]}"""
                c.body.contains("TVHTML5") -> 401 to "{}"
                else -> 200 to """{"items":[${lockup("r1")}]}"""
            }
        }
        val client = YtVideoClient(httpClientProvider = { http }, oauthTokenProvider = { "" })
        assertEquals("s1", client.searchVideos("q").getOrThrow().videos.single().videoId)
        assertEquals("r1", client.getRelatedVideos("x").getOrThrow().single().videoId)
        assertTrue(cs.all { it.auth == null })
    }

    @Test
    fun guestFeedHelpers() {
        assertTrue(GuestVideoFeed.decode("guest1:not json").isEmpty())
        assertNull(GuestVideoFeed.encode(emptyList()))
        assertEquals(3, GuestVideoFeed.topicsFor(5).toSet().size)
        assertNotEquals(GuestVideoFeed.topicsFor(0), GuestVideoFeed.topicsFor(1))
        val a = VideoFeedPage(listOf(VideoItem("1", "a", ""), VideoItem("2", "b", "")))
        val b = VideoFeedPage(listOf(VideoItem("3", "c", ""), VideoItem("1", "a", "")))
        assertEquals(listOf("1", "3", "2"), GuestVideoFeed.merge(listOf("search" to a, "search" to b)).videos.map { it.videoId })
    }

    @Test
    fun guestMusicSearchRadioAndStreamNeedNoToken() = runBlocking {
        val cs = calls()
        val http = mock(cs) { c ->
            when {
                c.url.contains("/search") -> 200 to """{"contents":{"musicResponsiveListItemRenderer":{"playlistItemData":{"videoId":"dQw4w9WgXcQ"},"flexColumns":[{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Song"}]}}},{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Artist"},{"text":" • "},{"text":"3:32"}]}}}]}}}"""
                c.url.contains("/next") -> 200 to """{"items":[{"playlistPanelVideoRenderer":{"videoId":"radio1","title":{"runs":[{"text":"R"}]},"shortBylineText":{"runs":[{"text":"A"}]},"lengthText":{"runs":[{"text":"3:00"}]}}}]}"""
                c.url.contains("/player") -> 200 to """{"playabilityStatus":{"status":"OK"},"streamingData":{"adaptiveFormats":[{"mimeType":"audio/webm","url":"https://media.test/a","bitrate":128000,"contentLength":"1000"}]}}"""
                else -> 200 to "x"
            }
        }
        val ytm = YtmClient(cookieProvider = { "" }, oauthTokenProvider = { "" }, httpClientOverride = { http })
        assertEquals("dQw4w9WgXcQ", ytm.search("song").getOrThrow().single().videoId)
        assertEquals("radio1", ytm.getTrackRadio("dQw4w9WgXcQ").getOrThrow().tracks.single().videoId)
        assertTrue(ytm.resolveStreamCandidates("dQw4w9WgXcQ").getOrThrow().isNotEmpty())
        assertTrue(cs.all { it.auth == null })
    }

    @Test
    fun guestAntiBotStreamFailureIsFriendly() = runBlocking {
        val http = mock(calls()) { 200 to """{"playabilityStatus":{"status":"LOGIN_REQUIRED","reason":"Sign in to confirm you're not a bot"}}""" }
        val ytm = YtmClient(cookieProvider = { "" }, oauthTokenProvider = { "" }, httpClientOverride = { http })
        val m = UserFacingErrors.from(ytm.resolveStreamCandidates("abc").exceptionOrNull(), ErrorContext.STREAM)
        assertEquals(ErrorKind.ANTI_BOT, m.kind)
        val v = YtVideoClient(httpClientProvider = { http }, oauthTokenProvider = { "" })
        assertEquals(ErrorKind.ANTI_BOT, UserFacingErrors.from(v.resolveVideoStreams("abc").exceptionOrNull(), ErrorContext.STREAM).kind)
    }

    @Test
    fun libraryAndNewReleasesKeepFailureReason() = runBlocking {
        val http = mock(calls()) { 401 to "{}" }
        val ytm = YtmClient(cookieProvider = { "" }, oauthTokenProvider = { "tok" }, httpClientOverride = { http })
        val fetch = ytm.getLibraryDetailed("FEmusic_liked_videos").getOrThrow()
        assertTrue(fetch.items.isEmpty())
        assertEquals(ErrorKind.SESSION_EXPIRED, UserFacingErrors.from(fetch.error, ErrorContext.LIBRARY, true).kind)

        val down = OkHttpClient.Builder().addInterceptor { throw UnknownHostException("music.youtube.com") }.build()
        val guest = YtmClient(cookieProvider = { "" }, oauthTokenProvider = { "" }, httpClientOverride = { down })
        val repo = NewReleasesRepository(guest, { "" }, {}, { emptyList() })
        repo.load()
        assertEquals(ErrorKind.NETWORK, UserFacingErrors.from(repo.lastError, ErrorContext.MUSIC).kind)
    }

    // ---------- Wiring ----------

    @Test
    fun uiNoLongerShowsRawErrors() {
        val main = src("MainActivity.kt")
        val video = src("video/VideoTabController.kt")
        for (raw in listOf("Ошибка воспроизведения: ", "Поток не получен: ", "Ошибка поиска: ", "Ошибка подписки: ", "\"Ошибка: \" +")) {
            assertFalse(raw, main.contains(raw))
        }
        for (raw in listOf("\"Ошибка: \" + err", "Видео недоступно", "Ошибка воспроизведения видео")) {
            assertFalse(raw, video.contains(raw))
        }
        assertTrue(main.contains("onLoginRequested = { openLoginSettings() }"))
        assertTrue(video.contains("GuestMode.videoSectionNeedsLogin(section, prefs.ytmOAuthToken)"))
        assertTrue(video.contains("onLoginRequested()"))
    }
}
