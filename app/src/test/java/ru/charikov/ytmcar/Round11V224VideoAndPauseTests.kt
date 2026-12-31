package ru.charikov.ytmcar

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import ru.charikov.ytmcar.media.ChunkedRangeHelper
import ru.charikov.ytmcar.media.MediaButtonTogglePolicy
import ru.charikov.ytmcar.media.PlaybackService
import ru.charikov.ytmcar.video.ResolvedVideoStream
import ru.charikov.ytmcar.video.VideoThumbPolicy
import ru.charikov.ytmcar.video.YtVideoClient
import java.io.File

class Round11V224VideoAndPauseTests {

    private fun src(rel: String): String {
        val candidates = listOf(
            File("src/main/java/ru/charikov/ytmcar/" + rel),
            File("app/src/main/java/ru/charikov/ytmcar/" + rel)
        )
        return candidates.first { it.exists() }.readText(Charsets.UTF_8)
    }

    private fun section(text: String, startMarker: String, endMarker: String): String {
        val a = text.indexOf(startMarker)
        assertTrue("missing " + startMarker, a >= 0)
        val b = text.indexOf(endMarker, a + startMarker.length)
        assertTrue("missing " + endMarker, b > a)
        return text.substring(a, b)
    }

    @Test
    fun videoChunkSizeIsTwoMegabytesAndBounded() {
        assertEquals(2_097_152L, PlaybackService.VIDEO_CHUNK_SIZE_BYTES)
        val (header, len) = ChunkedRangeHelper.buildBoundedRangeHeader(0L, PlaybackService.VIDEO_CHUNK_SIZE_BYTES)
        assertEquals("bytes=0-2097151", header)
        assertEquals(2_097_152L, len)
        val (next, nextLen) = ChunkedRangeHelper.buildBoundedRangeHeader(2_097_152L, PlaybackService.VIDEO_CHUNK_SIZE_BYTES, totalLength = 3_000_000L)
        assertEquals("bytes=2097152-2999999", next)
        assertEquals(902_848L, nextLen)
        assertEquals(524_288L, ChunkedRangeHelper.DEFAULT_CHUNK_SIZE_BYTES)
    }

    @Test
    fun playVideoStreamUsesDedicatedChunkedFactory() {
        val service = src("media/PlaybackService.kt")
        assertTrue(service.contains("videoChunkedDataSourceFactoryInstance = ChunkedRangeHttpDataSource.Factory(okHttp, VIDEO_CHUNK_SIZE_BYTES)"))
        assertTrue(service.contains("chunkedDataSourceFactoryInstance = ChunkedRangeHttpDataSource.Factory(okHttp)"))
        val video = section(service, "fun playVideoStream(", "\n    }\n}")
        assertTrue(video.contains("videoChunkedDataSourceFactoryInstance ?: dataSourceFactoryInstance"))
        assertEquals(3, Regex("ProgressiveMediaSource\\.Factory\\(videoDsFactory\\)").findAll(video).count())
        assertFalse(video.contains("ProgressiveMediaSource.Factory(dsFactory)"))
        val music = section(service, "fun playMusicStream(", "fun playVideoStream(")
        assertTrue(music.contains("chunkedDataSourceFactoryInstance"))
        assertFalse(music.contains("videoChunkedDataSourceFactoryInstance"))
    }

    @Test
    fun loadControlUsesLargerPlaybackBuffers() {
        val service = src("media/PlaybackService.kt")
        val buf = section(service, "setBufferDurationsMs(", ")")
        assertTrue(buf.contains("30_000"))
        assertTrue(buf.contains("60_000"))
        assertTrue(buf.contains("2_500"))
        assertTrue(buf.contains("5_000"))
        assertFalse(service.contains("15_000, // minBufferMs"))
    }

    private fun probeClient(code: Int, ranges: MutableList<String?>): YtVideoClient {
        val ok = OkHttpClient.Builder().addInterceptor { chain ->
            ranges.add(chain.request().header("Range"))
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("mock")
                .body(ByteArray(64) { 1 }.toResponseBody("video/mp4".toMediaType()))
                .build()
        }.build()
        return YtVideoClient(httpClientProvider = { ok }, oauthTokenProvider = { "" })
    }

    @Test
    fun probeSendsBoundedRangeAndAccepts200And206() {
        val s = ResolvedVideoStream("720p", 720, "https://example.test/a", "https://example.test/b", "UA", "VISIONOS")
        val ranges = mutableListOf<String?>()
        assertNull(probeClient(200, ranges).probeStreamFailureReason(s))
        assertNull(probeClient(206, ranges).probeStreamFailureReason(s))
        assertEquals("Поток вернул HTTP 403", probeClient(403, ranges).probeStreamFailureReason(s))
        assertTrue(ranges.isNotEmpty())
        assertTrue(ranges.all { it == "bytes=0-4095" })
        assertEquals(5, ranges.size)
    }

    @Test
    fun http2IsEnabledAlongsideHttp11() {
        val service = src("media/PlaybackService.kt")
        val ytm = src("ytm/YtmClient.kt")
        assertTrue(service.contains(".protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))"))
        assertFalse(service.contains(".protocols(listOf(Protocol.HTTP_1_1))"))
        assertEquals(2, Regex("\\.protocols\\(listOf\\(Protocol\\.HTTP_2, Protocol\\.HTTP_1_1\\)\\)").findAll(ytm).count())
        assertFalse(ytm.contains(".protocols(listOf(Protocol.HTTP_1_1))"))
    }

    @Test
    fun thumbnailSemaphoreAndCompactRelatedThumbs() {
        assertEquals(3, VideoThumbPolicy.MAX_PARALLEL_THUMBS)
        val compact = VideoThumbPolicy.compactThumbCandidates(
            "https://i.ytimg.com/vi/abc123XYZ00/hqdefault.jpg",
            "abc123XYZ00"
        )
        assertTrue(compact.isNotEmpty())
        assertTrue(compact.any { it.contains("mqdefault") || it.contains("hqdefault") })
        assertFalse(compact.any { it.contains("maxresdefault") || it.contains("sddefault") })

        val video = src("video/VideoTabController.kt")
        assertTrue(video.contains("Semaphore(VideoThumbPolicy.MAX_PARALLEL_THUMBS)"))
        assertTrue(video.contains("thumbDownloadSemaphore.withPermit"))
        assertTrue(video.contains("preferCompactThumb = true, deferForPlayback = true"))
        assertTrue(video.contains("CoverUrlUpgrader.buildHdCoverCandidates(url, videoId)"))
        assertTrue(video.contains("loadThumbInto(poster, video.thumbnailUrl, video.videoId)"))
        assertTrue(video.contains("cancelRelatedThumbnailWork()"))
        assertTrue(video.contains("delay(VideoThumbPolicy.RELATED_THUMB_DELAY_MS)"))
    }

    @Test
    fun mediaButtonTogglePausesDuringLoadEvenWhenPlayerIdle() {
        assertTrue(
            MediaButtonTogglePolicy.shouldPauseOnPlayPauseToggle(
                isPlayerPlaying = false,
                isLoadingStream = true,
                isWaitingVpnForPlay = false,
                userPausedMusic = false,
                externalPauseActive = false
            )
        )
        assertTrue(
            MediaButtonTogglePolicy.shouldPauseOnPlayPauseToggle(
                isPlayerPlaying = false,
                isLoadingStream = false,
                isWaitingVpnForPlay = true,
                userPausedMusic = false,
                externalPauseActive = false
            )
        )
        assertFalse(
            MediaButtonTogglePolicy.shouldPauseOnPlayPauseToggle(
                isPlayerPlaying = false,
                isLoadingStream = true,
                isWaitingVpnForPlay = false,
                userPausedMusic = true,
                externalPauseActive = false
            )
        )
        assertFalse(
            MediaButtonTogglePolicy.shouldPauseOnPlayPauseToggle(
                isPlayerPlaying = false,
                isLoadingStream = true,
                isWaitingVpnForPlay = false,
                userPausedMusic = false,
                externalPauseActive = true
            )
        )
        assertTrue(
            MediaButtonTogglePolicy.shouldPauseOnPlayPauseToggle(
                isPlayerPlaying = true,
                isLoadingStream = false,
                isWaitingVpnForPlay = false,
                userPausedMusic = false,
                externalPauseActive = false
            )
        )

        val service = src("media/PlaybackService.kt")
        assertTrue(service.contains("onMediaButtonEvent"))
        assertTrue(service.contains("KEYCODE_MEDIA_PLAY_PAUSE"))
        assertTrue(service.contains("KEYCODE_HEADSETHOOK"))
        assertTrue(service.contains("MediaButtonTogglePolicy.shouldPauseOnPlayPauseToggle"))
        val main = src("MainActivity.kt")
        assertTrue(main.contains("PlaybackService.isMusicLoadingProvider = { isLoadingStream || isWaitingVpnForPlay }"))
        assertTrue(main.contains("PlaybackService.isUserPausedProvider = { userPausedMusic }"))
    }

    @Test
    fun explicitPauseDuringTransientFocusLossBlocksResume() {
        val audio = src("media/CarAudioController.kt")
        assertTrue(audio.contains("fun clearTransientPause()"))
        val resume = section(audio, "AudioFocusAction.RESUME -> {", "}")
        assertTrue(resume.contains("isExplicitlyPaused()"))
        assertTrue(resume.contains("if (!blocked)"))
        assertTrue(resume.contains("player.play()"))
        assertTrue(audio.contains("PlaybackService.isExternalPauseActive()"))
        val service = src("media/PlaybackService.kt")
        val pauseNote = section(service, "private fun noteExternalPauseCommand()", "private fun noteExternalPlayCommand()")
        assertTrue(pauseNote.contains("clearTransientPause()"))
    }

    @Test
    fun pausedPreparationDoesNotRequestAudioFocusFirst() {
        val service = src("media/PlaybackService.kt")
        val music = section(service, "fun playMusicStream(", "fun playVideoStream(")
        val suppressAt = music.indexOf("suppressAutoPlay = shouldSuppressMusicAutoPlay(epoch)")
        val focusAt = music.indexOf("requestFocusForPlayback()")
        assertTrue(suppressAt >= 0)
        assertTrue(focusAt > suppressAt)
        assertTrue(music.contains("if (!suppressAutoPlay)"))
        assertTrue(music.contains("abandonFocus()"))
    }
}
