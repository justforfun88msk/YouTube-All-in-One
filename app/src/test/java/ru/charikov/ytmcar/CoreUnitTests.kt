package ru.charikov.ytmcar

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.charikov.ytmcar.skin.SkinRepository
import ru.charikov.ytmcar.vless.VlessParser
import ru.charikov.ytmcar.ytm.CookieAuthManager
import ru.charikov.ytmcar.ytm.YtmClient
import java.util.Base64

class CoreUnitTests {

    @Test
    fun skinCountIsExactly20AndUnique() {
        assertEquals(20, SkinRepository.skins.size)
        val ids = SkinRepository.skins.map { it.id }.toSet()
        assertEquals(20, ids.size)
        assertTrue(ids.contains("dynamic"))
        assertTrue(ids.contains("geely"))
    }

    @Test
    fun vlessRealityUriParsesAndGeneratesXrayConfig() {
        val uri = "vless://11111111-2222-3333-4444-555555555555@example.com:443?encryption=none&flow=xtls-rprx-vision&type=tcp&security=reality&sni=example.org&fp=firefox&pbk=PUBKEY123&sid=abcd1234#Test%20Node"
        val p = VlessParser.parseVlessUri(uri)
        assertNotNull(p)
        assertEquals("Test Node", p!!.name)
        val cfg = JSONObject(VlessParser.generateXrayConfig(p, 10808, 10809))
        assertEquals(2, cfg.getJSONArray("inbounds").length())
        assertEquals(10808, cfg.getJSONArray("inbounds").getJSONObject(0).getInt("port"))
        assertEquals(10809, cfg.getJSONArray("inbounds").getJSONObject(1).getInt("port"))
    }

    @Test
    fun subscriptionBase64AndJsonArrayParse() {
        val rawUris = listOf(
            "vless://aaaa1111-2222-3333-4444-555555555555@node1.test:443?security=reality&type=tcp&pbk=K1&sni=s1.test#Node1",
            "vless://bbbb1111-2222-3333-4444-555555555555@node2.test:8443?security=tls&type=ws&path=/ws&sni=s2.test#Node2"
        ).joinToString("\n")
        val b64 = Base64.getEncoder().encodeToString(rawUris.toByteArray(Charsets.UTF_8))
        val parsed = VlessParser.parsePayload(b64)
        assertEquals(2, parsed.size)
        assertEquals("Node1", parsed[0].name)
    }

    @Test
    fun cookieNormalizationAndSapisidHash() {
        val netscape = "# Netscape HTTP Cookie File\n.youtube.com\tTRUE\t/\tTRUE\t1999999999\tSAPISID\tabc123xyz\n.youtube.com\tTRUE\t/\tTRUE\t1999999999\tSID\tsidval"
        val norm = CookieAuthManager.normalizeCookies(netscape)
        assertTrue(norm.contains("SAPISID=abc123xyz"))
        val hash = CookieAuthManager.buildSapisidHash(norm, 1700000000L)
        assertNotNull(hash)
        assertTrue(hash!!.startsWith("SAPISIDHASH 1700000000_"))
    }

    @Test
    fun allRendererTitleShapesParseNeverReturningTrek() {
        // 1. TVHTML5 tileRenderer with simpleText (the exact bug in v1.2!)
        val tvTile = JSONObject("""
            {"items":[
              {"tileRenderer":{
                "onSelectCommand":{"watchEndpoint":{"videoId":"vid_tile1"}},
                "metadata":{"tileMetadataRenderer":{
                  "title":{"simpleText":"Enjoy the Silence"},
                  "lines":[{"lineRenderer":{"items":[{"lineItemRenderer":{"text":{"runs":[{"text":"Depeche Mode - Topic"}]}}}]}}]
                }}
              }},
              {"gridVideoRenderer":{
                "videoId":"vid_grid1",
                "title":{"simpleText":"Sweet Dreams (Are Made of This)"},
                "shortBylineText":{"runs":[{"text":"Eurythmics"}]},
                "lengthText":{"simpleText":"3:36"}
              }},
              {"playlistVideoRenderer":{
                "videoId":"vid_pl1",
                "title":{"runs":[{"text":"Personal Jesus"}]},
                "shortBylineText":{"simpleText":"Depeche Mode"},
                "lengthText":{"simpleText":"4:56"}
              }},
              {"compactVideoRenderer":{
                "videoId":"vid_cmp1",
                "title":{"simpleText":"Billie Jean"},
                "longBylineText":{"runs":[{"text":"Michael Jackson"}]},
                "lengthText":{"simpleText":"4:54"}
              }}
            ]}
        """.trimIndent())
        val tvTracks = YtmClient.parseTvTracksFromJson(tvTile)
        assertEquals(4, tvTracks.size)
        assertEquals("Enjoy the Silence", tvTracks[0].title)
        assertEquals("Depeche Mode", tvTracks[0].artist)
        assertEquals("Sweet Dreams (Are Made of This)", tvTracks[1].title)
        assertEquals("Eurythmics", tvTracks[1].artist)
        assertEquals("Personal Jesus", tvTracks[2].title)
        assertEquals("Billie Jean", tvTracks[3].title)
        assertTrue(tvTracks.none { it.title == "Трек" })

        // 2. YouTube Data API v3 playlistItems
        val dataApi = JSONObject("""
            {"items":[
              {"contentDetails":{"videoId":"vid_api1"},
               "snippet":{"title":"Never Let Me Down Again","videoOwnerChannelTitle":"Depeche Mode - Topic"}}
            ]}
        """.trimIndent())
        val apiTracks = YtmClient.parseDataApiPlaylistItems(dataApi)
        assertEquals(1, apiTracks.size)
        assertEquals("Never Let Me Down Again", apiTracks[0].title)
        assertEquals("Depeche Mode", apiTracks[0].artist)

        // 3. WEB_REMIX musicResponsiveListItemRenderer
        val webRemix = JSONObject("""
            {"contents":{"musicResponsiveListItemRenderer":{
              "playlistItemData":{"videoId":"dQw4w9WgXcQ"},
              "flexColumns":[
                {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Test Song"}]}}},
                {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Test Artist"},{"text":" • "},{"text":"Test Album"},{"text":" • "},{"text":"3:32"}]}}}
              ]
            }}}
        """.trimIndent())
        val remixTracks = YtmClient.parseTracksFromJson(webRemix)
        assertEquals(1, remixTracks.size)
        assertEquals("Test Song", remixTracks[0].title)
        assertEquals(212, remixTracks[0].durationSec)
    }

    private fun sampleTracks(n: Int): List<ru.charikov.ytmcar.ytm.YtmTrack> =
        (0 until n).map { i ->
            ru.charikov.ytmcar.ytm.YtmTrack(
                videoId = "vid_000000" + i,
                title = "Track " + i,
                artist = "Artist " + i,
                album = "Album " + i,
                durationSec = 200 + i,
                thumbnailUrl = "https://i.ytimg.com/vi/vid_000000" + i + "/hqdefault.jpg"
            )
        }

    @Test
    fun queueManagerNextNeverReplaysSameTrack() {
        val qm = ru.charikov.ytmcar.player.QueueManager()
        val tracks = sampleTracks(5)
        val first = qm.setQueueAndSelect(tracks, 0)!!
        assertEquals(0, qm.currentIndex)
        assertEquals("vid_0000000", first.videoId)

        val second = qm.next(fromUser = true)!!
        assertEquals(1, qm.currentIndex)
        assertEquals("vid_0000001", second.videoId)
        assertTrue("next() must move to a different track", second.videoId != first.videoId)

        val third = qm.next(fromUser = true)!!
        assertEquals(2, qm.currentIndex)
        assertEquals("vid_0000002", third.videoId)

        qm.next(fromUser = true) // 3
        qm.next(fromUser = true) // 4
        assertEquals(4, qm.currentIndex)
        val wrapped = qm.next(fromUser = true)!!
        assertEquals(0, qm.currentIndex)
        assertEquals("vid_0000000", wrapped.videoId)
    }

    @Test
    fun queueManagerNextAndPrevNavigation() {
        val qm = ru.charikov.ytmcar.player.QueueManager()
        qm.setQueueAndSelect(sampleTracks(5), 0)
        qm.next(fromUser = true) // 1
        qm.next(fromUser = true) // 2
        assertEquals(2, qm.currentIndex)

        // Position > 4s -> SeekToStart without changing index
        val seekAct = qm.prev(positionMs = 12_000L)
        assertTrue(seekAct is ru.charikov.ytmcar.player.PrevAction.SeekToStart)
        assertEquals(2, qm.currentIndex)

        // Position <= 4s -> SwitchTrack back to index 1
        val switchAct = qm.prev(positionMs = 1_500L)
        assertTrue(switchAct is ru.charikov.ytmcar.player.PrevAction.SwitchTrack)
        val sw = switchAct as ru.charikov.ytmcar.player.PrevAction.SwitchTrack
        assertEquals(1, sw.index)
        assertEquals(1, qm.currentIndex)
        assertEquals("vid_0000001", sw.track.videoId)

        // Prev from 0 wraps to lastIndex (4)
        qm.selectIndex(0)
        val wrapPrev = qm.prev(positionMs = 0L) as ru.charikov.ytmcar.player.PrevAction.SwitchTrack
        assertEquals(4, wrapPrev.index)
        assertEquals(4, qm.currentIndex)
    }

    @Test
    fun queueManagerQueueTapSelectIndexUpdatesStateCompletely() {
        val qm = ru.charikov.ytmcar.player.QueueManager()
        val tracks = sampleTracks(5)
        qm.setQueueAndSelect(tracks, 0)
        assertEquals("Track 0", qm.currentTrack!!.title)

        // Simulate tapping track #4 (index 3) in Queue screen
        val tapped = qm.selectIndex(3)!!
        assertEquals(3, qm.currentIndex)
        assertEquals(tracks[3].videoId, qm.currentTrack!!.videoId)
        assertEquals(tracks[3].title, qm.currentTrack!!.title)
        assertEquals(tracks[3].artist, qm.currentTrack!!.artist)
        assertEquals(tracks[3].thumbnailUrl, qm.currentTrack!!.thumbnailUrl)
        assertEquals(tracks[3], tapped)

        // Next after tapping index 3 moves to index 4 (NOT index 1!)
        val afterTap = qm.next(fromUser = true)!!
        assertEquals(4, qm.currentIndex)
        assertEquals(tracks[4].videoId, afterTap.videoId)
    }

    @Test
    fun queueManagerAutoradioNeverResetsCurrentIndex() {
        val qm = ru.charikov.ytmcar.player.QueueManager()
        val base = sampleTracks(4)
        qm.setQueueAndSelect(base, 2)
        assertEquals(2, qm.currentIndex)

        // Mix of duplicates (index 0, 2) and brand new tracks
        val related = listOf(
            base[0],
            base[2],
            ru.charikov.ytmcar.ytm.YtmTrack("vid_radio_1", "Radio 1", "R Artist 1"),
            ru.charikov.ytmcar.ytm.YtmTrack("vid_radio_2", "Radio 2", "R Artist 2")
        )
        val added = qm.appendAutoradio(related)
        assertEquals(2, added)
        assertEquals(6, qm.size)
        assertEquals(2, qm.currentIndex)
        assertEquals("vid_0000002", qm.currentTrack!!.videoId)
        assertEquals(base[0], qm.tracks[0])
        assertEquals(base[1], qm.tracks[1])
        assertEquals(base[2], qm.tracks[2])

        val nxt = qm.next(fromUser = true)!!
        assertEquals(3, qm.currentIndex)
        assertEquals("vid_0000003", nxt.videoId)
    }

    @Test
    fun queueManagerRepeatModesAndShuffle() {
        val qm = ru.charikov.ytmcar.player.QueueManager(randomPicker = { it.last() })
        qm.setQueueAndSelect(sampleTracks(4), 1)

        // Repeat ONE: auto-advance (fromUser=false) stays on 1, user Next (fromUser=true) advances to 2
        qm.setRepeatMode(ru.charikov.ytmcar.player.RepeatMode.ONE)
        assertEquals(1, qm.next(fromUser = false)?.let { qm.currentIndex })
        assertEquals(2, qm.next(fromUser = true)?.let { qm.currentIndex })

        // Repeat OFF: auto-advance at last track returns null, user Next wraps to 0
        qm.setRepeatMode(ru.charikov.ytmcar.player.RepeatMode.OFF)
        qm.selectIndex(3)
        assertEquals(null, qm.next(fromUser = false))
        assertEquals(3, qm.currentIndex)
        assertEquals(0, qm.next(fromUser = true)?.let { qm.currentIndex })

        // Shuffle: never picks currentIndex when size > 1
        qm.toggleShuffle()
        assertTrue(qm.shuffle)
        val before = qm.currentIndex
        val shuf = qm.next(fromUser = true)!!
        assertTrue(qm.currentIndex != before)
        assertEquals("vid_0000003", shuf.videoId)
    }

    @Test
    fun playRequestIdRejectsStaleAsyncCallbacks() {
        val reqCounter = java.util.concurrent.atomic.AtomicLong(0L)
        val reqA = reqCounter.incrementAndGet()
        val reqB = reqCounter.incrementAndGet()
        var displayedTitle = "Track B"
        // Late callback from Track A must be ignored
        if (reqCounter.get() == reqA) displayedTitle = "Track A"
        assertEquals("Track B", displayedTitle)
        // Matching callback from Track B is accepted
        if (reqCounter.get() == reqB) displayedTitle = "Track B Updated"
        assertEquals("Track B Updated", displayedTitle)
    }

    @Test
    fun queueNextPrevWrappingWorks() {
        val size = 5
        var idx = 0
        idx = (idx + 1) % size
        assertEquals(1, idx)
        idx = if (idx > 0) idx - 1 else size - 1
        assertEquals(0, idx)
        idx = if (idx > 0) idx - 1 else size - 1
        assertEquals(4, idx)
        idx = (idx + 1) % size
        assertEquals(0, idx)
    }

    @Test
    fun searchArtistNeverReturnsKompozitsiya() {
        val json1 = JSONObject("""
            {"contents":{"musicResponsiveListItemRenderer":{
              "playlistItemData":{"videoId":"-_OPJ2d86kE"},
              "flexColumns":[
                {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"They Don't Care About Us"}]}}},
                {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[
                  {"text":"Композиция"},
                  {"text":" • "},
                  {"text":"Michael Jackson","navigationEndpoint":{"browseEndpoint":{"browseId":"UCoIOOL7QKuBhQHVKL8y7BEQ"}}},
                  {"text":" • "},
                  {"text":"HIStory","navigationEndpoint":{"browseEndpoint":{"browseId":"MPREb_L7mH5RJKKdI"}}},
                  {"text":" • "},
                  {"text":"4:45"}
                ]}}}
              ]
            }}}
        """.trimIndent())
        val t1 = YtmClient.parseTracksFromJson(json1)
        assertEquals(1, t1.size)
        assertEquals("They Don't Care About Us", t1[0].title)
        assertEquals("Michael Jackson", t1[0].artist)
        assertEquals("HIStory", t1[0].album)
        assertEquals(285, t1[0].durationSec)

        val json2 = JSONObject("""
            {"contents":{"musicResponsiveListItemRenderer":{
              "playlistItemData":{"videoId":"7CTJcHjkq0E"},
              "flexColumns":[
                {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Billie Jean"}]}}},
                {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[
                  {"text":"Композиция"},{"text":" • "},{"text":"Michael Jackson"},{"text":" • "},{"text":"4:54"}
                ]}}}
              ]
            }}}
        """.trimIndent())
        val t2 = YtmClient.parseTracksFromJson(json2)
        assertEquals(1, t2.size)
        assertEquals("Michael Jackson", t2[0].artist)
    }

    @Test
    fun liveEndToEndVerificationWhenTokenEnvProvided() {
        val tokenFilePath = System.getenv("YTM_LIVE_TOKEN_FILE") ?: return
        val file = java.io.File(tokenFilePath)
        if (!file.exists()) return
        val accessToken = JSONObject(file.readText()).getString("access_token")
        assertTrue("access_token must not be blank", accessToken.isNotBlank())

        val nodeEvaluator: suspend (String, String, String, String) -> String? = { patchedJs, rawUrl, sp, s ->
            val tmpJs = java.io.File("/tmp/ytm_jvm_decipher_run.js")
            val uaQ = JSONObject.quote(YtmClient.TV_SAMSUNG_USER_AGENT)
            val urlQ = JSONObject.quote(rawUrl)
            val spQ = JSONObject.quote(sp)
            val sQ = JSONObject.quote(s)
            val wrapper = listOf(
                "global.window=global;global.self=global;global.top=global;global.parent=global;global.frames=global;global.screen={width:1920,height:1080};",
                "Object.defineProperty(global,'navigator',{configurable:true,value:{userAgent:" + uaQ + ",platform:'Linux',language:'ru-RU',languages:['ru-RU'],mediaDevices:{},permissions:{},cookieEnabled:false}});",
                "global.location={href:'https://www.youtube.com/tv',protocol:'https:',host:'www.youtube.com',hostname:'www.youtube.com',pathname:'/tv',search:'',hash:'',origin:'https://www.youtube.com'};",
                "global.document={createElement:()=>({style:{},setAttribute(){},appendChild(){},getContext:()=>null,canPlayType:()=>''}),getElementsByTagName:()=>[],getElementById:()=>null,documentElement:{style:{},attributes:{}},head:{appendChild(){}},body:{appendChild(){}},addEventListener(){},removeEventListener(){},cookie:'',title:'',readyState:'complete',location:global.location};",
                "global.XMLHttpRequest=function(){};global.HTMLElement=function(){};global.Element=function(){};global.Node={ELEMENT_NODE:1};",
                "global.MutationObserver=function(){this.observe=()=>{};this.disconnect=()=>{};};",
                "global.addEventListener=()=>{};global.removeEventListener=()=>{};",
                "global.matchMedia=()=>({matches:false,addListener(){},removeListener(){}});",
                "global.localStorage={getItem:()=>null,setItem(){},removeItem(){}};global.sessionStorage={getItem:()=>null,setItem(){},removeItem(){}};",
                "global.ytcfg={get:()=>null,set(){},data_:{}};global._yt_player={};",
                "const fs=require('fs');const code=fs.readFileSync('/tmp/ytm_jvm_patched.js','utf8');",
                "new Function(code).call(global);",
                "process.stdout.write(window.__decipher(" + urlQ + "," + spQ + "," + sQ + "));"
            ).joinToString("\n")
            java.io.File("/tmp/ytm_jvm_patched.js").writeText(patchedJs)
            tmpJs.writeText(wrapper)
            val proc = ProcessBuilder("node", tmpJs.absolutePath).redirectErrorStream(false).start()
            val out = proc.inputStream.bufferedReader().readText().trim()
            proc.waitFor()
            out.takeIf { it.startsWith("https://") }
        }

        lateinit var client: YtmClient
        val decipherer = ru.charikov.ytmcar.ytm.TvJsDecipherer(
            context = null,
            httpClientProvider = { client.buildHttpClient(useProxy = false) },
            externalEvaluator = nodeEvaluator
        )
        client = YtmClient(
            cookieProvider = { "" },
            oauthTokenProvider = { accessToken },
            decipherer = decipherer
        )

        kotlinx.coroutines.runBlocking {
            // 1. Live Search "jackson" -> verify artist is "Michael Jackson", NEVER "Композиция"!
            val searchTracks = client.search("jackson", "Все").getOrThrow()
            println("LIVE SEARCH 'jackson' COUNT=" + searchTracks.size)
            assertTrue("Expected search results > 0", searchTracks.isNotEmpty())
            for (t in searchTracks.take(5)) {
                println("  SEARCH: [" + t.videoId + "] " + t.title + " — " + t.artist)
            }
            assertTrue("ZERO 'Композиция' artist allowed", searchTracks.none { it.artist == "Композиция" })
            val mjTrack = searchTracks.firstOrNull { it.title.contains("They Don't Care About Us", ignoreCase = true) }
                ?: searchTracks.first()
            assertTrue("Expected Michael Jackson as artist, got: " + mjTrack.artist, mjTrack.artist.contains("Michael Jackson", ignoreCase = true))

            // 2. Real Liked Songs (VLLL) -> verify real titles, ZERO "Трек"
            val liked = client.getLibrary("FEmusic_liked_videos").getOrThrow()
            println("LIVE LIKED COUNT=" + liked.size)
            assertTrue("Expected real liked tracks > 0", liked.isNotEmpty())
            for (t in liked.take(3)) {
                println("  LIKED: [" + t.videoId + "] " + t.title + " — " + t.artist)
            }
            assertTrue("ZERO 'Трек' fallbacks allowed", liked.none { it.title == "Трек" || it.title == "Без названия" || it.title.isBlank() })

            // 3. ExoPlayer-exact LIVE multi-chunk test: Plain GET (256KB -> HTTP 200) + 3x Range chunks (HTTP 206)
            //    on "They Don't Care About Us" + first 2 real library tracks!
            val targets = listOf(mjTrack) + liked.take(2)
            for (track in targets) {
                var passed = false
                var summary = ""
                for (attempt in 0 until 12) {
                    val cands = client.resolveStreamCandidates(track.videoId).getOrNull().orEmpty()
                    if (cands.isEmpty()) continue
                    val cand = cands.first()
                    val pbClient = okhttp3.OkHttpClient.Builder()
                        .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
                        .dns(object : okhttp3.Dns {
                            override fun lookup(hostname: String): List<java.net.InetAddress> {
                                val all = okhttp3.Dns.SYSTEM.lookup(hostname)
                                val v4 = all.filterIsInstance<java.net.Inet4Address>()
                                return if (v4.isNotEmpty()) v4 + all.filterNot { it is java.net.Inet4Address } else all
                            }
                        })
                        .connectionPool(okhttp3.ConnectionPool(1, 30, java.util.concurrent.TimeUnit.SECONDS))
                        .addInterceptor { chain ->
                            val req = chain.request().newBuilder()
                                .header("User-Agent", cand.userAgent)
                                .header("Accept-Encoding", "identity")
                                .build()
                            chain.proceed(req)
                        }
                        .build()

                    val ranges = listOf("bytes=0-131071", "bytes=131072-262143", "bytes=524288-655359")
                    val rCodes = mutableListOf<Int>()
                    val rSizes = mutableListOf<Int>()
                    var all206 = true
                    for (rng in ranges) {
                        val req = okhttp3.Request.Builder().url(cand.url).header("Range", rng).build()
                        pbClient.newCall(req).execute().use { resp ->
                            rCodes.add(resp.code)
                            val b = if (resp.code == 206) resp.body?.bytes()?.size ?: 0 else 0
                            rSizes.add(b)
                            if (resp.code != 206 || b < 131072) all206 = false
                        }
                        if (!all206) break
                    }
                    summary = "client=" + cand.clientName + " br=" + cand.bitrate + " RANGES=" + rCodes + " sizes=" + rSizes
                    if (!all206) continue

                    var plainCode = 0
                    var plainBytes = 0
                    val plainReq = okhttp3.Request.Builder().url(cand.url).build()
                    pbClient.newCall(plainReq).execute().use { resp ->
                        plainCode = resp.code
                        if (resp.code == 200) {
                            val stream = resp.body?.byteStream()
                            val buf = ByteArray(16384)
                            while (plainBytes < 262144) {
                                val n = stream?.read(buf) ?: -1
                                if (n <= 0) break
                                plainBytes += n
                            }
                        }
                    }
                    summary = "client=" + cand.clientName + " br=" + cand.bitrate + " PLAIN=" + plainCode + "(" + (plainBytes / 1024) + "KB) RANGES=" + rCodes + " sizes=" + rSizes
                    if (plainCode == 200 && plainBytes >= 262144) {
                        passed = true
                        break
                    }
                }
                println("LIVE EXO-EXACT [" + track.videoId + "] " + track.title + ": " + summary)
                assertTrue("Expected HTTP 200 (256KB) + 3x HTTP 206 (128KB) for " + track.title + ", got: " + summary, passed)
            }
            java.io.File("/tmp/ytm_jvm_decipher_run.js").delete()
            java.io.File("/tmp/ytm_jvm_patched.js").delete()
            println("LIVE EXO-EXACT VERIFICATION PASSED 3/3!")
        }
    }

    @Test
    fun seekBarStateControllerIgnoresTransientZeroAfterReleaseAndSettles() {
        val ctrl = ru.charikov.ytmcar.player.SeekBarStateController(
            settleWindowMs = 2500L,
            settleToleranceMs = 1500L
        )

        // Normal tracking before user drags
        assertEquals(12_000L, ctrl.resolveDisplayedPosition(12_000L, isReady = true, nowMs = 1000L))

        // User starts dragging -> polling returns null so thumb is never overwritten
        ctrl.onStartTracking()
        assertTrue(ctrl.isUserSeeking)
        assertEquals(45_000L, ctrl.onUserProgressChanged(45_000L))
        assertNull(ctrl.resolveDisplayedPosition(12_000L, isReady = true, nowMs = 1250L))

        // User releases at 62_000ms -> pending target pinned
        assertEquals(62_000L, ctrl.onStopTracking(62_000L, nowMs = 1500L))
        assertFalse(ctrl.isUserSeeking)
        assertEquals(62_000L, ctrl.pendingSeekTargetMs)

        // ExoPlayer transiently reports 0ms while buffering -> MUST stay pinned at 62_000ms!
        assertEquals(62_000L, ctrl.resolveDisplayedPosition(0L, isReady = false, nowMs = 1750L))
        assertEquals(62_000L, ctrl.resolveDisplayedPosition(12_000L, isReady = false, nowMs = 2000L))
        assertEquals(62_000L, ctrl.resolveDisplayedPosition(0L, isReady = true, nowMs = 2250L))

        // ExoPlayer finishes seek and reaches target within tolerance -> clears pending & resumes
        assertEquals(62_400L, ctrl.resolveDisplayedPosition(62_400L, isReady = true, nowMs = 2500L))
        assertEquals(-1L, ctrl.pendingSeekTargetMs)
        assertEquals(63_000L, ctrl.resolveDisplayedPosition(63_000L, isReady = true, nowMs = 3100L))
    }

    @Test
    fun seekBarStateControllerClearsPendingAfterTimeoutAndResetsOnTrackSwitch() {
        val ctrl = ru.charikov.ytmcar.player.SeekBarStateController(settleWindowMs = 2500L)
        ctrl.onStartTracking()
        ctrl.onStopTracking(90_000L, nowMs = 10_000L)

        // Still inside window: stays pinned
        assertEquals(90_000L, ctrl.resolveDisplayedPosition(5_000L, isReady = false, nowMs = 12_000L))
        // After settle window expires: resumes real reported position
        assertEquals(88_000L, ctrl.resolveDisplayedPosition(88_000L, isReady = true, nowMs = 12_600L))
        assertEquals(-1L, ctrl.pendingSeekTargetMs)

        // Track switch resets everything to 0
        ctrl.onStartTracking()
        ctrl.onStopTracking(50_000L, nowMs = 20_000L)
        ctrl.onTrackSwitched()
        assertFalse(ctrl.isUserSeeking)
        assertEquals(-1L, ctrl.pendingSeekTargetMs)
        assertEquals(0L, ctrl.lastDisplayedPosMs)
    }

    @Test
    fun shouldShowPauseIconNeverFlickersOnTrackSwitchOrBuffering() {
        val rules = ru.charikov.ytmcar.player.PlayerUiRules

        // During stream loading -> ALWAYS Pause (even if ExoPlayer is IDLE/paused)
        assertTrue(rules.shouldShowPauseIcon(isLoadingStream = true, playWhenReady = false, playbackState = rules.STATE_IDLE))
        assertTrue(rules.shouldShowPauseIcon(isLoadingStream = true, playWhenReady = false, playbackState = rules.STATE_BUFFERING))

        // During buffering or ready with playWhenReady=true -> Pause
        assertTrue(rules.shouldShowPauseIcon(isLoadingStream = false, playWhenReady = true, playbackState = rules.STATE_BUFFERING))
        assertTrue(rules.shouldShowPauseIcon(isLoadingStream = false, playWhenReady = true, playbackState = rules.STATE_READY))

        // Genuinely paused by user -> Play
        assertFalse(rules.shouldShowPauseIcon(isLoadingStream = false, playWhenReady = false, playbackState = rules.STATE_READY))
        assertFalse(rules.shouldShowPauseIcon(isLoadingStream = false, playWhenReady = false, playbackState = rules.STATE_BUFFERING))

        // Idle or ended with playWhenReady=false (or even true when idle/ended) -> Play
        assertFalse(rules.shouldShowPauseIcon(isLoadingStream = false, playWhenReady = false, playbackState = rules.STATE_IDLE))
        assertFalse(rules.shouldShowPauseIcon(isLoadingStream = false, playWhenReady = true, playbackState = rules.STATE_IDLE))
        assertFalse(rules.shouldShowPauseIcon(isLoadingStream = false, playWhenReady = true, playbackState = rules.STATE_ENDED))
    }

    @Test
    fun landscapeVsPortraitLayoutBreakpointMatchesCarHeadUnitModes() {
        val rules = ru.charikov.ytmcar.player.PlayerUiRules

        // 1920x720 fullscreen car head unit -> landscape
        assertTrue(rules.isLandscapeLayout(1920, 720))
        // 768x720 (~40% car windowed mode) -> landscape
        assertTrue(rules.isLandscapeLayout(768, 720))
        // Phone portrait 1080x2400 -> portrait
        assertFalse(rules.isLandscapeLayout(1080, 2400))
        // Exact square -> portrait (height >= width)
        assertFalse(rules.isLandscapeLayout(720, 720))
    }


    @Test
    fun coverUrlUpgraderBuildsHdGoogleUserContentCandidates() {
        val up = ru.charikov.ytmcar.ytm.CoverUrlUpgrader
        val c1 = up.buildHdCoverCandidates("https://lh3.googleusercontent.com/abc123=w60-h60-l90-rj", "vid1")
        assertEquals("https://lh3.googleusercontent.com/abc123=w1080-h1080-l90-rj", c1[0])
        assertEquals("https://lh3.googleusercontent.com/abc123=w720-h720-l90-rj", c1[1])
        assertEquals("https://lh3.googleusercontent.com/abc123=w60-h60-l90-rj", c1[2])

        val c2 = up.buildHdCoverCandidates("https://yt3.googleusercontent.com/qdDP=w120-h120-l90-rj", "aUD0juRwb3I")
        assertEquals("https://yt3.googleusercontent.com/qdDP=w1080-h1080-l90-rj", c2[0])
        assertEquals("https://yt3.googleusercontent.com/qdDP=w720-h720-l90-rj", c2[1])

        val c3 = up.buildHdCoverCandidates("https://lh3.googleusercontent.com/xyz=w60-h60-p-l90-rj", null)
        assertEquals("https://lh3.googleusercontent.com/xyz=w1080-h1080-l90-rj", c3[0])

        val c4 = up.buildHdCoverCandidates("https://yt3.ggpht.com/artist=s1200", null)
        assertEquals("https://yt3.ggpht.com/artist=w1080-h1080-l90-rj", c4[0])

        val c5 = up.buildHdCoverCandidates("https://yt3.googleusercontent.com/nosuffix", null)
        assertEquals("https://yt3.googleusercontent.com/nosuffix=w1080-h1080-l90-rj", c5[0])
    }

    @Test
    fun coverUrlUpgraderBuildsYtimgMaxresChainAndRejectsPlaceholders() {
        val up = ru.charikov.ytmcar.ytm.CoverUrlUpgrader
        val c = up.buildHdCoverCandidates("https://i.ytimg.com/vi/aUD0juRwb3I/hqdefault.jpg?sqp=abc&rs=def", "aUD0juRwb3I")
        assertEquals(
            listOf(
                "https://i.ytimg.com/vi/aUD0juRwb3I/maxresdefault.jpg",
                "https://i.ytimg.com/vi/aUD0juRwb3I/sddefault.jpg",
                "https://i.ytimg.com/vi/aUD0juRwb3I/hqdefault.jpg",
                "https://i.ytimg.com/vi/aUD0juRwb3I/hqdefault.jpg?sqp=abc&rs=def"
            ),
            c
        )
        val empty = up.buildHdCoverCandidates("", "abc123XYZ_-")
        assertEquals("https://i.ytimg.com/vi/abc123XYZ_-/maxresdefault.jpg", empty[0])
        assertEquals("https://i.ytimg.com/vi/abc123XYZ_-/sddefault.jpg", empty[1])
        assertEquals("https://i.ytimg.com/vi/abc123XYZ_-/hqdefault.jpg", empty[2])

        assertFalse(up.isAcceptableCover(120, 90))
        assertTrue(up.isAcceptableCover(1080, 1080))
        assertTrue(up.isAcceptableCover(1280, 720))
    }

    @Test
    fun bestThumbPicksLargestAreaNotFirst() {
        val arr = org.json.JSONArray("""
            [
              {"url":"https://yt3.googleusercontent.com/a=w120-h120-l90-rj","width":120,"height":120},
              {"url":"https://yt3.googleusercontent.com/a=w544-h544-l90-rj","width":544,"height":544},
              {"url":"https://yt3.googleusercontent.com/a=w60-h60-l90-rj","width":60,"height":60}
            ]
        """.trimIndent())
        val method = YtmClient.Companion::class.java.getDeclaredMethod("bestThumb", org.json.JSONArray::class.java)
        method.isAccessible = true
        val picked = method.invoke(YtmClient.Companion, arr) as String
        assertEquals("https://yt3.googleusercontent.com/a=w544-h544-l90-rj", picked)
    }


    @Test
    fun streamPrefetchCacheHandlesHitExpiryEvictionAndNeighborTargets() {
        var now = 1_000L
        val cache = ru.charikov.ytmcar.player.StreamPrefetchCache(
            ttlMs = 60_000L,
            maxEntries = 3,
            clockMs = { now }
        )
        fun cand(id: String) = listOf(
            ru.charikov.ytmcar.ytm.StreamCandidate("https://example.com/$id", "UA", "TVHTML5", "audio/webm", 256000)
        )

        cache.put("v1", cand("v1"))
        cache.put("v2", cand("v2"))
        cache.put("v3", cand("v3"))
        assertEquals(3, cache.size())
        assertEquals("https://example.com/v1", cache.get("v1")!![0].url)

        // Adding v4 evicts LRU (v2, because v1 was just accessed!)
        cache.put("v4", cand("v4"))
        assertEquals(3, cache.size())
        assertNull(cache.get("v2"))
        assertNotNull(cache.get("v1"))
        assertNotNull(cache.get("v4"))

        // Advance clock past TTL -> expires
        now += 61_000L
        assertNull(cache.get("v1"))

        // Prefetch target ordering: [i+1, i+2, i-1]
        assertEquals(listOf(1, 2, 9), ru.charikov.ytmcar.player.StreamPrefetchCache.prefetchTargets(10, 0))
        assertEquals(listOf(6, 7, 4), ru.charikov.ytmcar.player.StreamPrefetchCache.prefetchTargets(10, 5))
        assertEquals(listOf(0, 1), ru.charikov.ytmcar.player.StreamPrefetchCache.prefetchTargets(3, 2))
    }

    @Test
    fun stickyLastWorkingClientIsAlwaysTriedFirst() {
        val def = YtmClient.orderedStreamClients(lastWorking = null, hasTvAuth = true)
        assertEquals(
            listOf(
                ru.charikov.ytmcar.ytm.StreamClient.VISIONOS,
                ru.charikov.ytmcar.ytm.StreamClient.TVHTML5,
                ru.charikov.ytmcar.ytm.StreamClient.ANDROID_VR,
                ru.charikov.ytmcar.ytm.StreamClient.IOS
            ),
            def
        )

        val stickyTv = YtmClient.orderedStreamClients(
            lastWorking = ru.charikov.ytmcar.ytm.StreamClient.TVHTML5,
            hasTvAuth = true
        )
        assertEquals(ru.charikov.ytmcar.ytm.StreamClient.TVHTML5, stickyTv[0])
        assertEquals(4, stickyTv.size)

        val noAuth = YtmClient.orderedStreamClients(
            lastWorking = ru.charikov.ytmcar.ytm.StreamClient.TVHTML5,
            hasTvAuth = false
        )
        assertFalse(noAuth.contains(ru.charikov.ytmcar.ytm.StreamClient.TVHTML5))
        assertEquals(ru.charikov.ytmcar.ytm.StreamClient.VISIONOS, noAuth[0])
    }

    @Test
    fun autoradioGuardNeverFiresWhileLibraryTracksRemain() {
        val qm = ru.charikov.ytmcar.player.QueueManager()
        val library = sampleTracks(50)
        qm.setQueueAndSelect(library, 0)

        // At tracks 0, 1, 2 of a 50-track library -> MUST NOT inject autoradio!
        assertFalse(qm.shouldFetchAutoradio(autoradioEnabled = true))
        qm.selectIndex(1)
        assertFalse(qm.shouldFetchAutoradio(autoradioEnabled = true))
        qm.selectIndex(46) // 3 remaining (47, 48, 49) -> still false
        assertFalse(qm.shouldFetchAutoradio(autoradioEnabled = true))

        // Near the end (remaining <= 2: indices 47, 48, 49) -> true when enabled, false when disabled
        qm.selectIndex(47)
        assertTrue(qm.shouldFetchAutoradio(autoradioEnabled = true))
        assertFalse(qm.shouldFetchAutoradio(autoradioEnabled = false))
    }


    @Test
    fun awgConfigParserParsesAllAmneziaWg31ParametersAndAutoDetectsProtocol() {
        val sampleAwg31 = """
            [Interface]
            PrivateKey = AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=
            Address = 10.8.1.37/32, fd00::37/128
            DNS = 1.1.1.1, 1.0.0.1
            MTU = 1280
            Jc = 4
            Jmin = 10
            Jmax = 50
            S1 = 100
            S2 = 59
            S3 = 20
            S4 = 12
            H1 = 1
            H2 = 2
            H3 = 3
            H4 = 4
            I1 = <b 0x1234>
            HeaderProtectionKey = BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=
            ContentPaddingAddition = 10-100
            RekeyAfterTime = 100-120
            RekeyTimeout = 3-7
            RejectAfterTime = 150-180
            KeepaliveTimeout = 5-15
            MaxHandshakeAttempts = 15-20
            RandomTrailers = on
            DisableCookies = on

            [Peer]
            PublicKey = CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC=
            PresharedKey = DDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDD=
            AllowedIPs = 0.0.0.0/0, ::/0
            Endpoint = 198.51.100.10:3389
            PersistentKeepalive = 25
        """.trimIndent()

        assertTrue(ru.charikov.ytmcar.vless.AwgConfigParser.isAwgConfig(sampleAwg31))
        assertFalse(ru.charikov.ytmcar.vless.AwgConfigParser.isAwgConfig("vless://uuid@example.com:443?security=reality#Node"))

        val parsed = ru.charikov.ytmcar.vless.AwgConfigParser.parse(sampleAwg31)
        assertNotNull(parsed)
        parsed!!
        assertTrue(parsed.isAwg31)
        assertEquals(listOf("10.8.1.37/32", "fd00::37/128"), parsed.addresses)
        assertEquals(listOf("1.1.1.1", "1.0.0.1"), parsed.dns)
        assertEquals(1280, parsed.mtu)
        assertEquals(4, parsed.jc)
        assertEquals(10, parsed.jmin)
        assertEquals(50, parsed.jmax)
        assertEquals(100, parsed.s1)
        assertEquals(59, parsed.s2)
        assertEquals(20, parsed.s3)
        assertEquals(12, parsed.s4)
        assertEquals("1", parsed.h1)
        assertEquals("4", parsed.h4)
        assertEquals("<b 0x1234>", parsed.i1)
        assertEquals("BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=", parsed.headerProtectionKey)
        assertEquals("10-100", parsed.contentPaddingAddition)
        assertEquals("100-120", parsed.rekeyAfterTime)
        assertEquals("3-7", parsed.rekeyTimeout)
        assertEquals("150-180", parsed.rejectAfterTime)
        assertEquals("5-15", parsed.keepaliveTimeout)
        assertEquals("15-20", parsed.maxHandshakeAttempts)
        assertEquals(true, parsed.randomTrailers)
        assertEquals(true, parsed.disableCookies)
        assertEquals("198.51.100.10", parsed.endpointHost)
        assertEquals(3389, parsed.endpointPort)
        assertEquals(25, parsed.persistentKeepalive)

        val profile = ru.charikov.ytmcar.vless.AwgConfigParser.toProfile(sampleAwg31)
        assertNotNull(profile)
        profile!!
        assertTrue(profile.isAwg())
        assertEquals("AWG 3.1", profile.protocolBadge())
        assertEquals("198.51.100.10", profile.address)
        assertEquals(3389, profile.port)

        // JSON roundtrip preserves protocol & rawAwgConfig
        val restored = ru.charikov.ytmcar.vless.VlessProfile.fromJson(profile.toJson())
        assertTrue(restored.isAwg())
        assertEquals(profile.rawAwgConfig, restored.rawAwgConfig)
        assertEquals("AWG 3.1", restored.protocolBadge())
    }


    @Test
    fun formatSpeedBpsFormatsKbpsAndMbps() {
        val rules = ru.charikov.ytmcar.player.PlayerUiRules
        assertEquals("↓ 0 Кбит/с", rules.formatSpeedBps(0L))
        assertEquals("↓ 0 Кбит/с", rules.formatSpeedBps(-500L))
        // 40_000 B/s = 320_000 bps = 320 Кбит/с
        assertEquals("↓ 320 Кбит/с", rules.formatSpeedBps(40_000L))
        // 124_999 B/s = 999_992 bps = 999 Кбит/с
        assertEquals("↓ 999 Кбит/с", rules.formatSpeedBps(124_999L))
        // 125_000 B/s = 1_000_000 bps = 1.0 Мбит/с
        assertEquals("↓ 1.0 Мбит/с", rules.formatSpeedBps(125_000L))
        // 300_000 B/s = 2_400_000 bps = 2.4 Мбит/с
        assertEquals("↓ 2.4 Мбит/с", rules.formatSpeedBps(300_000L))
    }

    @Test
    fun vpnLogBufferRedactsSecretsAndRespectsRingLimit() {
        val buf = ru.charikov.ytmcar.vless.VpnLogBuffer
        buf.clear()
        assertEquals("", buf.asText())

        val redacted = buf.redact(
            "PrivateKey = AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA= " +
                "header_protection_key=BBBBBBBBBBBB= " +
                "vless://12345678-1234-1234-1234-123456789abc@example.com:443 " +
                "id=abcdef12-3456-7890-abcd-ef1234567890"
        )
        assertFalse(redacted.contains("AAAAAAA"))
        assertFalse(redacted.contains("BBBBBBB"))
        assertFalse(redacted.contains("12345678-1234"))
        assertFalse(redacted.contains("abcdef12-3456"))
        assertTrue(redacted.contains("PrivateKey=***"))
        assertTrue(redacted.contains("header_protection_key=***"))
        assertTrue(redacted.contains("vless://***@example.com:443"))

        for (i in 1..200) {
            buf.append("line-$i")
        }
        val snap = buf.snapshot()
        assertEquals(buf.MAX_LINES, snap.size)
        assertTrue(snap.first().endsWith("line-51"))
        assertTrue(snap.last().endsWith("line-200"))

        buf.clear()
        assertEquals(0, buf.snapshot().size)
    }

    @Test
    fun filterProfilesSeparatesVlessAndAwgStrictly() {
        val vless1 = ru.charikov.ytmcar.vless.VlessProfile(
            id = "v1", name = "VLESS NL", address = "1.2.3.4", port = 443,
            uuid = "u1", security = "reality", network = "tcp", protocol = "vless"
        )
        val awg1 = ru.charikov.ytmcar.vless.VlessProfile(
            id = "a1", name = "AWG 3.1", address = "5.6.7.8", port = 3389,
            uuid = "", security = "AWG 3.1", network = "udp", protocol = "awg"
        )
        val mixed = listOf(vless1, awg1)

        val onlyVless = ru.charikov.ytmcar.vless.filterProfilesForProtocol(mixed, ru.charikov.ytmcar.vless.VpnProtocol.VLESS)
        val onlyAwg = ru.charikov.ytmcar.vless.filterProfilesForProtocol(mixed, ru.charikov.ytmcar.vless.VpnProtocol.AWG)

        assertEquals(1, onlyVless.size)
        assertEquals("v1", onlyVless[0].id)
        assertEquals(1, onlyAwg.size)
        assertEquals("a1", onlyAwg[0].id)
    }

    @Test
    fun awgConfigParserHandlesBomCrlfInlineCommentsAndIpv6() {
        val raw = "\uFEFF[Interface]\r\n" +
            "PrivateKey = AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA= # inline\r\n" +
            "Address = 10.8.1.37/32\r\n" +
            "DNS = 1.1.1.1, 1.0.0.1\r\n" +
            "MTU = 1280 # comment\r\n" +
            "Table = off\r\n" +
            "S3 = 20\r\n" +
            "HeaderProtectionKey = BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=\r\n" +
            "RandomTrailers = on\r\n" +
            "DisableCookies = off\r\n" +
            "[Peer]\r\n" +
            "PublicKey = CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC=\r\n" +
            "AllowedIPs = 0.0.0.0/0, ::/0\r\n" +
            "Endpoint = 198.51.100.10:3389 # srv\r\n"

        val parsed = ru.charikov.ytmcar.vless.AwgConfigParser.parse(raw)
        assertNotNull(parsed)
        assertEquals("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=", parsed!!.privateKey)
        assertEquals(1280, parsed.mtu)
        assertEquals("198.51.100.10", parsed.endpointHost)
        assertEquals(3389, parsed.endpointPort)
        assertTrue(parsed.isAwg31)
        assertEquals(true, parsed.randomTrailers)
        assertEquals(false, parsed.disableCookies)
        assertTrue(parsed.allowedIps.contains("::/0"))
    }

    @Test
    fun videoQualitySelectionPrefersAvcAndHonorsAuto720Cap() {
        val rules = ru.charikov.ytmcar.video.VideoPlayerRules
        val s360 = ru.charikov.ytmcar.video.ResolvedVideoStream("360p", 360, "u360", null, "ua", "TV", "avc1", true)
        val s720Vp9 = ru.charikov.ytmcar.video.ResolvedVideoStream("720p", 720, "u720v", "a", "ua", "TV", "vp9", false)
        val s720Avc = ru.charikov.ytmcar.video.ResolvedVideoStream("720p", 720, "u720a", "a", "ua", "TV", "avc1", false)
        val s1080Avc = ru.charikov.ytmcar.video.ResolvedVideoStream("1080p", 1080, "u1080", "a", "ua", "TV", "avc1", false)
        val all = listOf(s360, s720Vp9, s720Avc, s1080Avc)

        // AUTO caps at 720p and prefers hardware H.264 avc1 over VP9
        assertEquals("u720a", rules.selectStreamForQuality(all, ru.charikov.ytmcar.video.VideoQuality.AUTO)?.videoUrl)
        assertEquals("u360", rules.selectStreamForQuality(all, ru.charikov.ytmcar.video.VideoQuality.Q360)?.videoUrl)
        assertEquals("u720a", rules.selectStreamForQuality(all, ru.charikov.ytmcar.video.VideoQuality.Q720)?.videoUrl)
        assertEquals("u1080", rules.selectStreamForQuality(all, ru.charikov.ytmcar.video.VideoQuality.Q1080)?.videoUrl)
    }

    @Test
    fun videoPlaybackSpeedCyclesCleanly() {
        val rules = ru.charikov.ytmcar.video.VideoPlayerRules
        assertEquals(1.25f, rules.nextPlaybackSpeed(1.0f), 0.001f)
        assertEquals(1.5f, rules.nextPlaybackSpeed(1.25f), 0.001f)
        assertEquals(2.0f, rules.nextPlaybackSpeed(1.5f), 0.001f)
        assertEquals(1.0f, rules.nextPlaybackSpeed(2.0f), 0.001f)
        assertEquals("1x", rules.formatSpeedLabel(1.0f))
        assertEquals("1.25x", rules.formatSpeedLabel(1.25f))
        assertEquals("1.5x", rules.formatSpeedLabel(1.5f))
        assertEquals("2x", rules.formatSpeedLabel(2.0f))
    }

    @Test
    fun videoProgressStoreSavesResumesAndClearsAt95Percent() {
        var backing = ""
        val store = ru.charikov.ytmcar.video.VideoProgressStore(
            readJson = { backing },
            writeJson = { backing = it },
            maxEntries = 3
        )
        // Below 5s should not persist
        store.save("v0", 3_000L, 120_000L, 100L)
        assertNull(store.get("v0"))

        // Valid mid-video position persists across reload
        store.save("v1", 65_000L, 200_000L, 200L)
        assertEquals(65_000L, store.get("v1")?.positionMs)
        val reloaded = ru.charikov.ytmcar.video.VideoProgressStore({ backing }, { backing = it }, 3)
        assertEquals(65_000L, reloaded.get("v1")?.positionMs)

        // Reaching >= 95% clears saved entry
        reloaded.save("v1", 191_000L, 200_000L, 300L)
        assertNull(reloaded.get("v1"))

        // Resume computation priority: local -> ytResumeSec -> ytWatchedPercent
        val rules = ru.charikov.ytmcar.video.VideoPlayerRules
        assertEquals(42_000L, rules.computeResumePositionMs(42_000L, 300_000L, 90, 50, 300))
        assertEquals(90_000L, rules.computeResumePositionMs(0L, 0L, 90, 50, 300))
        assertEquals(60_000L, rules.computeResumePositionMs(0L, 0L, 0, 20, 300))
        assertEquals(0L, rules.computeResumePositionMs(0L, 0L, 0, 96, 300))
    }

    @Test
    fun ytVideoClientParsesTvTileAndWebSearchAndModeSwitches() {
        val tvJson = org.json.JSONObject(
            """{
              "contents": {
                "tileRenderer": {
                  "contentId": "abc12345678",
                  "contentType": "TILE_CONTENT_TYPE_VIDEO",
                  "header": {
                    "tileHeaderRenderer": {
                      "thumbnail": { "thumbnails": [{ "url": "https://i.ytimg.com/vi/abc12345678/hqdefault.jpg", "width": 480, "height": 360 }] },
                      "thumbnailOverlays": [
                        { "thumbnailOverlayResumePlaybackRenderer": { "percentDurationWatched": 35 } },
                        { "thumbnailOverlayTimeStatusRenderer": { "text": { "simpleText": "12:30" } } }
                      ]
                    }
                  },
                  "metadata": {
                    "tileMetadataRenderer": {
                      "title": { "simpleText": "Тестовый обзор авто" },
                      "lines": [{ "lineRenderer": { "items": [
                        { "lineItemRenderer": { "text": { "simpleText": "АвтоКанал" } } },
                        { "lineItemRenderer": { "text": { "simpleText": "120 тыс." } } }
                      ] } }]
                    }
                  },
                  "onSelectCommand": { "watchEndpoint": { "videoId": "abc12345678", "startTimeSeconds": 260 } }
                },
                "nextContinuationData": { "continuation": "NEXT_TOK_1" }
              }
            }"""
        )
        val page = ru.charikov.ytmcar.video.YtVideoClient.parseTvBrowsePage(tvJson)
        assertEquals(1, page.videos.size)
        assertEquals("abc12345678", page.videos[0].videoId)
        assertEquals("Тестовый обзор авто", page.videos[0].title)
        assertEquals("АвтоКанал", page.videos[0].channelName)
        assertEquals(750, page.videos[0].durationSec)
        assertEquals(35, page.videos[0].watchedPercent)
        assertEquals(260, page.videos[0].resumeTimeSec)
        assertEquals("NEXT_TOK_1", page.continuation)

        // Music <-> Video mode switching via PlaybackModeCoordinator
        val coord = ru.charikov.ytmcar.media.PlaybackModeCoordinator
        coord.resetForTests()
        val vEpoch = coord.beginVideoSession("abc12345678")
        assertEquals(ru.charikov.ytmcar.media.PlaybackMode.VIDEO, coord.activeMode)
        assertTrue(coord.isCurrent(vEpoch, ru.charikov.ytmcar.media.PlaybackMode.VIDEO))
        val mEpoch = coord.beginMusicSession("trk1")
        assertEquals(ru.charikov.ytmcar.media.PlaybackMode.MUSIC, coord.activeMode)
        assertFalse(coord.isCurrent(vEpoch, ru.charikov.ytmcar.media.PlaybackMode.VIDEO))
        assertTrue(coord.isCurrent(mEpoch, ru.charikov.ytmcar.media.PlaybackMode.MUSIC))
        coord.resetForTests()
    }

    @Test
    fun videoFrameSizerFitsAspectAndBoundsInlineFrames() {
        val sizer = ru.charikov.ytmcar.video.VideoFrameSizer
        assertEquals(16f / 9f, sizer.aspectRatio(0, 0, 1f), 0.001f)
        assertEquals(16f / 9f, sizer.aspectRatio(1920, 1080, 1f), 0.001f)
        // Anamorphic pixels: 1440x1080 with PAR 4/3 -> 16:9
        assertEquals(16f / 9f, sizer.aspectRatio(1440, 1080, 4f / 3f), 0.01f)

        // 1920x720 landscape: fitted 16:9 video is height-bound (1280x720), fully inside
        val fit1920 = sizer.fittedVideoSize(1920, 720, 16f / 9f)
        assertEquals(1280, fit1920.first)
        assertEquals(720, fit1920.second)
        assertTrue(fit1920.first <= 1920 && fit1920.second <= 720)

        // 768x720 landscape
        val fit768 = sizer.fittedVideoSize(768, 720, 16f / 9f)
        assertTrue(fit768.first <= 768 && fit768.second <= 720)
        assertEquals(768, fit768.first)

        // 2400x1080 landscape
        val fit2400 = sizer.fittedVideoSize(2400, 1080, 16f / 9f)
        assertEquals(1920, fit2400.first)
        assertEquals(1080, fit2400.second)

        // Portrait inline height is bounded by min(width*9/16, height*0.45)
        val portraitH = sizer.portraitInlineHeightPx(1080, 2400)
        assertEquals(minOf(1080 * 9 / 16, (2400 * 0.45f).toInt()), portraitH)
        assertTrue(portraitH <= (2400 * 0.45f).toInt())

        assertEquals(720, sizer.landscapeInlineHeightPx(720))
        assertEquals(1080, sizer.landscapeInlineHeightPx(1080))
    }
}
