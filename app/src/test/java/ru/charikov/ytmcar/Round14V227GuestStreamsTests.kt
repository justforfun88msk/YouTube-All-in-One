package ru.charikov.ytmcar

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import ru.charikov.ytmcar.media.StreamRecoveryPolicy
import ru.charikov.ytmcar.player.MusicOnlyFilter
import ru.charikov.ytmcar.player.NewReleasesRepository
import ru.charikov.ytmcar.player.WaveAutoStartPolicy
import ru.charikov.ytmcar.video.YtVideoClient
import ru.charikov.ytmcar.ytm.GuestStreams
import ru.charikov.ytmcar.ytm.HlsSupport
import ru.charikov.ytmcar.ytm.PoTokenMinter
import ru.charikov.ytmcar.ytm.PoTokenProvider
import ru.charikov.ytmcar.ytm.YtmClient
import java.io.File
import java.util.Base64
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

class Round14V227GuestStreamsTests {

    private class Call(val url: String, val body: String, val range: String?, val ua: String?, val visitor: String?)

    private fun mock(calls: MutableList<Call> = Collections.synchronizedList(ArrayList()), handler: (Call) -> Pair<Int, String>): OkHttpClient =
        OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val buf = Buffer()
            req.body?.writeTo(buf)
            val c = Call(req.url.toString(), buf.readUtf8(), req.header("Range"), req.header("User-Agent"), req.header("X-Goog-Visitor-Id"))
            calls.add(c)
            val (code, body) = handler(c)
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code).message("mock")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()

    private fun src(rel: String): String = listOf(
        File("src/main/java/ru/charikov/ytmcar/" + rel),
        File("app/src/main/java/ru/charikov/ytmcar/" + rel)
    ).first { it.exists() }.readText(Charsets.UTF_8)

    // ---------- Новинки ----------

    private fun row(id: String, title: String, artist: String, dur: String, type: String = "MUSIC_VIDEO_TYPE_ATV"): String {
        val artistCol = if (artist.isEmpty()) "{}" else """{"text":{"runs":[{"text":"$artist","navigationEndpoint":{"browseEndpoint":{"browseId":"UCartist"}}}]}}"""
        return """{"musicResponsiveListItemRenderer":{"playlistItemData":{"videoId":"$id"},
          "overlay":{"musicItemThumbnailOverlayRenderer":{"content":{"musicPlayButtonRenderer":{"playNavigationEndpoint":{"watchEndpoint":{"videoId":"$id","watchEndpointMusicSupportedConfigs":{"watchEndpointMusicConfig":{"musicVideoType":"$type"}}}}}}}},
          "flexColumns":[{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"$title"}]}}},{"musicResponsiveListItemFlexColumnRenderer":$artistCol}],
          "fixedColumns":[{"musicResponsiveListItemFixedColumnRenderer":{"text":{"runs":[{"text":"$dur"}]}}}]}}"""
    }

    private fun twoRowVideo(id: String, title: String, artist: String, type: String = "MUSIC_VIDEO_TYPE_OMV") =
        """{"musicTwoRowItemRenderer":{"title":{"runs":[{"text":"$title"}]},"subtitle":{"runs":[{"text":"$artist","navigationEndpoint":{"browseEndpoint":{"browseId":"UCx"}}}]},
          "navigationEndpoint":{"watchEndpoint":{"videoId":"$id","watchEndpointMusicSupportedConfigs":{"watchEndpointMusicConfig":{"musicVideoType":"$type"}}}}}}"""

    private fun twoRowAlbum(id: String, title: String, artist: String) =
        """{"musicTwoRowItemRenderer":{"title":{"runs":[{"text":"$title"}]},"subtitle":{"runs":[{"text":"Album"},{"text":" • "},{"text":"$artist","navigationEndpoint":{"browseEndpoint":{"browseId":"UCy"}}}]},
          "navigationEndpoint":{"browseEndpoint":{"browseId":"$id"}}}}"""

    private fun album(id: String) = """{"contents":{"twoColumnBrowseResultsRenderer":{"tabs":[{"tabRenderer":{"content":{"musicResponsiveHeaderRenderer":{
          "title":{"runs":[{"text":"Night Drive"}]},"straplineTextOne":{"runs":[{"text":"Coldplay","navigationEndpoint":{"browseEndpoint":{"browseId":"UCc"}}}]},
          "thumbnail":{"musicThumbnailRenderer":{"thumbnail":{"thumbnails":[{"url":"https://img.test/a.jpg","width":544,"height":544}]}}}}}}}],
          "secondaryContents":{"items":[${row(id, "Intro", "", "0:12")},${row(id + "b", "Midnight", "", "3:41")}]}}}}"""

    @Test
    fun fixedColumnsDurationAndTypeAreParsed() {
        val t = YtmClient.parseTracksFromJson(JSONObject(row("abcdefghijk", "Song", "Artist", "3:36"))).single()
        assertEquals(216, t.durationSec)
        assertEquals("MUSIC_VIDEO_TYPE_ATV", t.musicVideoType)
        assertTrue(MusicOnlyFilter.isMusicTrack(t))
    }

    @Test
    fun newReleaseBrowseKeepsMusicAndDropsTheRest() {
        val root = JSONObject("""{"items":[${twoRowVideo("vid00000001", "Love Was a Lie", "ZYARA")},
            ${twoRowVideo("vid00000002", "Weekly Podcast", "Host", "MUSIC_VIDEO_TYPE_PODCAST_EPISODE")},
            ${twoRowVideo("vid00000003", "Stand up night", "Comic")},
            ${row("vid00000004", "Long Mix", "DJ", "14:00")},
            ${row("vid00000005", "Good Song", "Band", "3:10")},
            ${twoRowAlbum("MPREb_1", "Night Drive", "Coldplay")},
            ${twoRowAlbum("MPREb_2", "2 AM Feels Hindi", "Arijit Singh")}]}""")
        val parsed = YtmClient.parseNewReleaseBrowse(root)
        assertEquals(listOf("MPREb_1"), parsed.albumBrowseIds)
        val kept = NewReleasesRepository.clean(parsed.tracks).map { it.videoId }
        assertEquals(listOf("vid00000001", "vid00000005"), kept)
    }

    @Test
    fun albumLeadInheritsHeaderMetadata() {
        val lead = YtmClient.parseAlbumLeadTrack(JSONObject(album("alb0000000")))!!
        assertEquals("Midnight", lead.title)
        assertEquals("Coldplay", lead.artist)
        assertEquals("Night Drive", lead.album)
        assertEquals(221, lead.durationSec)
        assertTrue(lead.thumbnailUrl.isNotBlank())
        assertTrue(MusicOnlyFilter.isMusicTrack(lead))
    }

    @Test
    fun repositoryLoadsParsedReleasesAndCachesThem() = runBlocking {
        val http = mock { c ->
            val bid = JSONObject(c.body).getString("browseId")
            if (bid == "FEmusic_new_releases") 200 to """{"items":[${twoRowAlbum("MPREb_1", "Night Drive", "Coldplay")}]}"""
            else 200 to album("alb0000000")
        }
        var disk = ""
        val repo = NewReleasesRepository(YtmClient({ "" }, { "" }, httpClientOverride = { http }), { disk }, { disk = it }, { emptyList() })
        val b = repo.load()
        assertEquals("Midnight", b.usGlobal.single().title)
        assertTrue(disk.isNotBlank())
        assertNotNull(repo.cachedIfFresh())
    }

    @Test
    fun repositoryNeverCachesEmptyAndRefetchesEmptyCache() = runBlocking {
        val hits = AtomicInteger()
        var empty = true
        val http = mock {
            hits.incrementAndGet()
            if (empty) 200 to """{"items":[${row("long0000000", "Long Mix", "DJ", "20:00")}]}"""
            else 200 to """{"items":[${row("good0000000", "Good Song", "Band", "3:00")}]}"""
        }
        var disk = """{"savedAtMs":1000,"version":2,"personal":"[]","us":"[]","europe":"[]","russia":"[]"}"""
        var writes = 0
        val repo = NewReleasesRepository(YtmClient({ "" }, { "" }, httpClientOverride = { http }), { disk }, { disk = it; writes++ }, { emptyList() }, { 2000L })
        assertNull(repo.cachedIfFresh())
        assertTrue(NewReleasesRepository.isEmpty(repo.load()))
        assertTrue(hits.get() > 0)
        assertEquals(0, writes)
        assertNull(repo.cachedIfFresh())
        empty = false
        assertEquals(1, repo.load().usGlobal.size)
        assertEquals(1, writes)
    }

    // ---------- PO token ----------

    private class FakeMinter(val closed: AtomicInteger = AtomicInteger()) : PoTokenMinter {
        override suspend fun mint(identifier: String) = "pot-$identifier"
        override fun close() { closed.incrementAndGet() }
    }

    @Test
    fun poTokenHelpers() {
        val url = "https://rr1---sn-x.googlevideo.com/videoplayback?itag=251&clen=100"
        val withPot = PoTokenProvider.appendPot(url, "ab+c/d=")
        assertTrue(withPot.endsWith("&pot=ab%2Bc%2Fd%3D"))
        assertEquals(1, Regex("pot=").findAll(PoTokenProvider.appendPot(withPot, "zzz")).count())
        assertEquals(url, PoTokenProvider.appendPot(url, null))
        assertEquals("https://media.test/a", PoTokenProvider.appendPot("https://media.test/a", "x"))
        val hls = "https://manifest.googlevideo.com/api/manifest/hls_variant/expire/1"
        assertEquals(hls, PoTokenProvider.appendPot(hls, "x"))

        val p = JSONObject("""{"context":{"client":{"clientName":"WEB"}}}""")
        PoTokenProvider.applyToPlayerPayload(p, "VIS", "TOK")
        assertEquals("VIS", p.getJSONObject("context").getJSONObject("client").getString("visitorData"))
        assertEquals("TOK", p.getJSONObject("serviceIntegrityDimensions").getString("poToken"))

        assertEquals("YWJj", PoTokenProvider.encodeToken("97,98,99"))
        assertEquals("-_8=", PoTokenProvider.encodeToken("251,255"))
        assertEquals("new Uint8Array([0,255])", PoTokenProvider.toJsUint8(byteArrayOf(0, -1)))
    }

    @Test
    fun botGuardChallengeAndIntegrityParsing() {
        val inner = JSONArray().put("bfkj").put(JSONArray().put(JSONObject.NULL).put("var x=1;")).put(JSONObject.NULL)
            .put("hash").put("PROGRAM").put("vmName").toString()
        val scrambled = Base64.getEncoder().encodeToString(inner.toByteArray().map { (it - 97).toByte() }.toByteArray())
        val ch = PoTokenProvider.parseChallenge(JSONArray().put(JSONObject.NULL).put(scrambled).toString())
        assertEquals("var x=1;", ch.interpreterJs)
        assertEquals("PROGRAM", ch.program)
        assertEquals("vmName", ch.globalName)
        val (bytes, ttl) = PoTokenProvider.parseIntegrityToken("""["YWJj",43200,100]""")
        assertEquals("abc", String(bytes))
        assertEquals(43200L, ttl)
    }

    @Test
    fun poTokenIsSingleFlightCachedAndInvalidatable() = runBlocking {
        val created = AtomicInteger()
        val closed = AtomicInteger()
        var now = 1_000L
        val p = PoTokenProvider(null, { OkHttpClient() }, clock = { now },
            minterFactory = { created.incrementAndGet(); delay(20); FakeMinter(closed) },
            visitorFetcher = { "VIS" })
        val all = (1..5).map { async { p.get("vid$it") } }.awaitAll()
        assertEquals(1, created.get())
        assertEquals("pot-VIS", all[0]!!.streamingPoToken)
        assertEquals("pot-vid1", all[0]!!.playerPoToken)
        now += PoTokenProvider.TTL_MS + 1
        assertNotNull(p.get("vid1"))
        assertEquals(2, created.get())
        assertEquals(1, closed.get())
        p.invalidate()
        assertEquals(2, closed.get())
        assertNotNull(p.get("vid1"))
        assertEquals(3, created.get())
        p.close()
        assertNull(p.get("vid1"))
    }

    @Test
    fun poTokenFailuresFallBackAndCancellationPropagates() = runBlocking {
        val tries = AtomicInteger()
        val failing = PoTokenProvider(null, { OkHttpClient() }, minterFactory = { tries.incrementAndGet(); error("no webview") }, visitorFetcher = { "V" })
        assertNull(failing.get("a"))
        assertNull(failing.get("b"))
        assertEquals(1, tries.get())
        val slow = PoTokenProvider(null, { OkHttpClient() }, timeoutMs = 50, minterFactory = { delay(5_000); FakeMinter() }, visitorFetcher = { "V" })
        assertNull(slow.get("a"))
        val cancel = PoTokenProvider(null, { OkHttpClient() }, minterFactory = { throw CancellationException("stop") }, visitorFetcher = { "V" })
        try { cancel.get("a"); fail("cancellation must propagate") } catch (_: CancellationException) {}
        assertNull(PoTokenProvider(null, { OkHttpClient() }).get("a"))
    }

    // ---------- HLS ----------

    private val master = """#EXTM3U
#EXT-X-MEDIA:URI="https://manifest.googlevideo.com/api/manifest/hls_playlist/itag/233",TYPE=AUDIO,GROUP-ID="233"
#EXT-X-MEDIA:URI="https://manifest.googlevideo.com/api/manifest/hls_playlist/itag/234",TYPE=AUDIO,GROUP-ID="234"
#EXT-X-STREAM-INF:BANDWIDTH=300000,RESOLUTION=426x240
https://manifest.googlevideo.com/api/manifest/hls_playlist/itag/229
"""
    private val media = "#EXTM3U\n#EXTINF:5,\nhttps://seg.test/1\n#EXTINF:5,\nhttps://seg.test/2\n#EXT-X-ENDLIST\n"
    private val hlsUrl = "https://manifest.googlevideo.com/api/manifest/hls_variant/expire/1/file/index.m3u8"

    @Test
    fun hlsDetectionAndParsing() {
        assertTrue(HlsSupport.isHlsUrl("https://manifest.googlevideo.com/api/manifest/hls_variant/expire/1/id/2"))
        assertTrue(HlsSupport.isHlsUrl("https://x.test/a/index.m3u8?x=1"))
        assertFalse(HlsSupport.isHlsUrl("https://rr1.googlevideo.com/videoplayback?itag=251"))
        assertTrue(HlsSupport.isHls("https://x.test/opaque", true))
        assertTrue(HlsSupport.audioRendition(hlsUrl, master)!!.endsWith("/234"))
        assertTrue(HlsSupport.firstVariant(hlsUrl, master)!!.endsWith("/229"))
        assertEquals(2, HlsSupport.segments(hlsUrl, media).size)
    }

    @Test
    fun hlsProbeRequiresPlayableSegments() {
        fun client(seg: Int, body: String = media) = mock { c ->
            when {
                c.url.contains("hls_variant") -> 200 to master
                c.url.contains("hls_playlist") -> 200 to body
                else -> seg to "data"
            }
        }
        assertTrue(HlsSupport.probe(client(200), hlsUrl, "UA", audioOnly = true).playUrl!!.endsWith("/234"))
        assertEquals(hlsUrl, HlsSupport.probe(client(200), hlsUrl, "UA", audioOnly = false).playUrl)
        assertEquals("HLS segment HTTP 403", HlsSupport.probe(client(403), hlsUrl, "UA", false).error)
        assertEquals("HLS no segments", HlsSupport.probe(client(200, "#EXTM3U\n"), hlsUrl, "UA", false).error)
        assertEquals("HLS HTTP 403", HlsSupport.probe(mock { 403 to "" }, hlsUrl, "UA", false).error)
    }

    // ---------- Guest chain ----------

    private fun player(client: String, hls: Boolean = false): String {
        val base = "https://rr1.googlevideo.com/videoplayback?c=$client&clen=4000000"
        val h = if (hls) ""","hlsManifestUrl":"$hlsUrl"""" else ""
        return """{"playabilityStatus":{"status":"OK"},"streamingData":{"adaptiveFormats":[
          {"itag":251,"mimeType":"audio/webm","url":"$base&a=1","bitrate":130000,"contentLength":"4000000"},
          {"itag":136,"mimeType":"video/mp4; codecs=\"avc1.4d401f\"","url":"$base&v=1","bitrate":900000,"height":720,"qualityLabel":"720p"}]$h}}"""
    }

    private fun clientOf(c: Call) = JSONObject(c.body).getJSONObject("context").getJSONObject("client").getString("clientName")

    @Test
    fun guestOrderContainsResilientClients() {
        val o = GuestStreams.order(null, emptySet(), true)
        assertTrue(o.containsAll(listOf("ANDROID_VR", "TVHTML5_SIMPLY_EMBEDDED_PLAYER", "IOS", "VISIONOS", "MWEB", "WEB")))
        assertEquals("IOS", GuestStreams.order("IOS", emptySet(), true).first())
        assertFalse(GuestStreams.order(null, setOf("VISIONOS_HLS"), true).contains("VISIONOS"))
        assertEquals(listOf("VISIONOS", "ANDROID_VR", "IOS"), GuestStreams.order(null, emptySet(), false))
        assertEquals(2, GuestStreams.probeRanges(4_000_000L).size)
        assertEquals(3_999_999L, GuestStreams.probeRanges(4_000_000L).last().last)
    }

    @Test
    fun guestMusicSkipsClientThatFailsLateAndUsesPoToken() = runBlocking {
        val calls = Collections.synchronizedList(ArrayList<Call>())
        val http = mock(calls) { c ->
            if (c.url.contains("/player")) 200 to player(clientOf(c))
            else if (c.url.contains("c=IOS")) 206 to "x"
            else if (c.range!!.startsWith("bytes=0-")) 206 to "x" else 403 to ""
        }
        val pot = PoTokenProvider(null, { http }, minterFactory = { FakeMinter() }, visitorFetcher = { "VIS" })
        val ytm = YtmClient({ "" }, { "" }, httpClientOverride = { http }, poTokenProvider = pot)
        val cand = ytm.resolveStreamCandidates("abcdefghijk").getOrThrow().single()
        assertEquals("IOS", cand.clientName)
        assertTrue(cand.url.contains("&pot=pot-VIS"))
        assertTrue(cand.requiresChunkedRange)
        val ios = calls.first { it.url.contains("/player") && clientOf(it) == "IOS" }
        assertEquals("pot-abcdefghijk", JSONObject(ios.body).getJSONObject("serviceIntegrityDimensions").getString("poToken"))
        assertEquals("VIS", ios.visitor)
        assertTrue(calls.filter { it.url.contains("c=IOS") }.all { it.ua == YtmClient.IOS_USER_AGENT })
    }

    @Test
    fun guestFallsBackToHlsForMusicAndVideo() = runBlocking {
        val http = mock { c ->
            when {
                c.url.contains("/player") -> 200 to player(clientOf(c), hls = true)
                c.url.contains("hls_variant") -> 200 to master
                c.url.contains("hls_playlist") -> 200 to media
                c.url.contains("seg.test") -> 200 to "seg"
                else -> 403 to ""
            }
        }
        val m = YtmClient({ "" }, { "" }, httpClientOverride = { http }).resolveStreamCandidates("abcdefghijk").getOrThrow().single()
        assertTrue(m.isHls)
        assertEquals("VISIONOS_HLS", m.clientName)
        assertTrue(m.url.endsWith("/234"))
        val v = YtVideoClient({ http }, { "" }).resolveVideoStreams("abcdefghijk").getOrThrow().selected
        assertTrue(v.isHls)
        assertEquals(hlsUrl, v.videoUrl)
        assertNull(v.audioUrl)
    }

    @Test
    fun tvSimplyUsesPoTokenAndFallsBackToMuxed() = runBlocking {
        val js = "var signatureTimestamp:20802;function dc(a,b,c){a.set(\"alr\",\"yes\");c&&(a)}" + " ".repeat(50_100)
        val http = mock { c ->
            when {
                c.url.endsWith("/tv") -> 200 to """{"jsUrl":"/s/player/x/base.js"}"""
                c.url.endsWith("base.js") -> 200 to js
                c.url.contains("/player") -> {
                    val cl = clientOf(c)
                    if (cl != "TVHTML5_SIMPLY") 200 to """{"playabilityStatus":{"status":"LOGIN_REQUIRED"}}"""
                    else {
                        val b = "https://rr1.googlevideo.com/videoplayback?c=$cl&clen=4000000"
                        200 to """{"playabilityStatus":{"status":"OK"},"streamingData":{"formats":[
                          {"itag":18,"mimeType":"video/mp4; codecs=\"avc1.42001E, mp4a.40.2\"","url":"$b&mime=video%2Fmp4&itag=18","height":360,"bitrate":400000,"contentLength":"4000000"}],
                          "adaptiveFormats":[{"itag":140,"mimeType":"audio/mp4","url":"$b&itag=140","bitrate":130000,"contentLength":"4000000"},
                          {"itag":136,"mimeType":"video/mp4; codecs=\"avc1.4d401f\"","url":"$b&itag=136","bitrate":900000,"height":720}]}}"""
                    }
                }
                c.url.contains("itag=18") || c.url.contains("pot=pot-VIS") -> 206 to "x"
                else -> 403 to ""
            }
        }
        val dec = ru.charikov.ytmcar.ytm.TvJsDecipherer(null, { http }, { _, u, _, _ -> u + "&n=ok" })
        val pot = PoTokenProvider(null, { http }, minterFactory = { FakeMinter() }, visitorFetcher = { "VIS" })
        val m = YtmClient({ "" }, { "" }, decipherer = dec, httpClientOverride = { http }, poTokenProvider = pot)
            .resolveStreamCandidates("abcdefghijk").getOrThrow().single()
        assertEquals("TVHTML5_SIMPLY", m.clientName)
        assertTrue(m.url.contains("itag=140&n=ok&pot=pot-VIS"))
        val v = YtVideoClient({ http }, { "" }, decipherer = dec, poTokenProvider = pot).resolveVideoStreams("abcdefghijk").getOrThrow().selected
        assertEquals(720, v.height)
        assertTrue(v.videoUrl.contains("pot=pot-VIS") && v.audioUrl!!.contains("pot=pot-VIS"))

        val noPot = YtmClient({ "" }, { "" }, decipherer = dec, httpClientOverride = { http }).resolveStreamCandidates("abcdefghijk").getOrThrow().single()
        assertTrue(GuestStreams.isMuxedUrl(noPot.url))
        val vNoPot = YtVideoClient({ http }, { "" }, decipherer = dec).resolveVideoStreams("abcdefghijk").getOrThrow().selected
        assertTrue(vNoPot.isMuxed)
        assertEquals(360, vNoPot.height)
    }

    @Test
    fun loggedInPlaybackDoesNotTouchGuestPoToken() = runBlocking {
        val calls = Collections.synchronizedList(ArrayList<Call>())
        val http = mock(calls) { c -> if (c.url.contains("/player")) 200 to player(clientOf(c)) else 200 to "x" }
        val pot = PoTokenProvider(null, { http }, minterFactory = { fail("guest token in logged-in mode"); FakeMinter() },
            visitorFetcher = { fail("guest visitor in logged-in mode"); "V" })
        val cand = YtmClient({ "" }, { "tok" }, httpClientOverride = { http }, poTokenProvider = pot).resolveStreamCandidates("abcdefghijk").getOrThrow().first()
        assertFalse(cand.url.contains("pot="))
        val v = YtVideoClient({ http }, { "tok" }, poTokenProvider = pot).resolveVideoStreams("abcdefghijk").getOrThrow().selected
        assertFalse(v.videoUrl.contains("pot="))
        assertTrue(calls.none { it.body.contains("serviceIntegrityDimensions") })
    }

    // ---------- Recovery & wave ----------

    @Test
    fun recoveryIsCappedAndExcludesFailedClients() {
        val r = StreamRecoveryPolicy()
        assertNull(r.next(500, "VISIONOS", 10))
        assertNull(r.next(null, "VISIONOS", 10))
        val a = r.next(403, "VISIONOS_HLS", 61_000)!!
        assertEquals(1, a.number)
        assertEquals(setOf("VISIONOS"), a.excludedClients)
        assertEquals(61_000L, a.resumePosMs)
        val b = r.next(410, "IOS", -5)!!
        assertEquals(setOf("VISIONOS", "IOS"), b.excludedClients)
        assertEquals(0L, b.resumePosMs)
        assertNull(r.next(403, "ANDROID_VR", 1))
        r.reset()
        assertEquals(setOf("WEB"), r.next(401, "WEB", 1)!!.excludedClients)
        assertEquals(403, StreamRecoveryPolicy.codeFromMessage("Response code: 403"))
        assertEquals(410, StreamRecoveryPolicy.codeFromMessage("HTTP 410 Gone"))
        assertNull(StreamRecoveryPolicy.codeFromMessage("Source error"))
        val ro = GuestStreams.recoveryOrder(null, setOf("VISIONOS_HLS"), true)
        assertEquals("TVHTML5_SIMPLY", ro[0])
        assertEquals("VISIONOS", ro[2])
        assertEquals(GuestStreams.ORDER.toSet(), ro.toSet())
    }

    @Test
    fun recoveryAndHlsAreWired() {
        val main = src("MainActivity.kt")
        val video = src("video/VideoTabController.kt")
        val svc = src("media/PlaybackService.kt")
        assertTrue(main.contains("PlaybackService.musicRecovery.next(httpCode, failedCand?.clientName, fallbackStartMs)"))
        assertTrue(main.contains("PlaybackService.musicRecovery.reset()"))
        assertTrue(main.contains("isHls = cand.isHls"))
        assertTrue(video.contains("videoRecovery.next(httpCode, failedStream?.clientName, resumePosMs)"))
        assertEquals(3, Regex("isHls = (bundle.selected|chosenStream).isHls").findAll(video).count())
        assertEquals(2, Regex("HlsMediaSource.Factory").findAll(svc).count())
    }

    @Test
    fun waveAutoStartRules() {
        assertTrue(WaveAutoStartPolicy.expectsInternalPauseEvent(true, false))
        assertFalse(WaveAutoStartPolicy.expectsInternalPauseEvent(false, true))
        assertTrue(WaveAutoStartPolicy.expectsInternalPauseEvent(null, true))
        fun f(wave: Boolean = true, same: Boolean = true, has: Boolean = true, pwr: Boolean = false, ext: Boolean = false, user: Boolean = false, focus: Boolean = false) =
            WaveAutoStartPolicy.shouldForceStart(wave, same, has, pwr, ext, user, focus)
        assertTrue(f())
        assertFalse(f(wave = false)); assertFalse(f(same = false)); assertFalse(f(has = false))
        assertFalse(f(pwr = true)); assertFalse(f(ext = true)); assertFalse(f(user = true)); assertFalse(f(focus = true))
        val main = src("MainActivity.kt")
        val wave = main.substringAfter("private fun startTrackWave()").substringBefore("private fun returnToLibraryPlaylist()")
        assertTrue(wave.contains("playTrackAt(0, keepWave = true)"))
        assertTrue(wave.contains("waveAutoStartReqId = playRequestId.get()"))
        assertTrue(main.contains("ensureWaveAutoStarted(ctrl)"))
    }
}
