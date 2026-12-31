package ru.charikov.ytmcar

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import ru.charikov.ytmcar.video.*

class VideoDefaultQualityTests {
    private fun stream(height: Int, hls: Boolean = false, audioRank: Int = 4) =
        ResolvedVideoStream("${height}p", height, "https://example.invalid/$height", "https://example.invalid/audio",
            "fixture", "fixture", isHls = hls, audioPreferenceRank = audioRank)

    @Test fun newAndLegacyDefaultIs720() {
        assertEquals(VideoQuality.Q720, VideoQuality.DEFAULT)
        for (value in listOf(null, "", "auto", "720p", "wrong")) {
            assertEquals(VideoQuality.Q720, VideoQuality.fromId(value))
        }
        assertEquals("720p (рекомендуется)", VideoQuality.DEFAULT.recommendedLabel())
    }

    @Test fun choicesRoundTripAndLabels() {
        assertEquals(listOf(360,480,720,1080), VideoQuality.USER_CHOICES.map { it.maxHeight })
        for (quality in VideoQuality.USER_CHOICES) {
            assertEquals(quality, VideoQuality.fromId(quality.id))
            assertEquals("${quality.maxHeight}p", quality.shortLabel())
        }
    }

    @Test fun chooses480AndFallsBackToAvailableResolution() {
        val all = listOf(stream(360),stream(480),stream(720),stream(1080))
        assertEquals(480, VideoPlayerRules.selectStreamForQuality(all,VideoQuality.Q480)?.height)
        assertEquals(360, VideoPlayerRules.selectStreamForQuality(all.filter { it.height != 480 },VideoQuality.Q480)?.height)
        assertEquals(720, VideoPlayerRules.selectStreamForQuality(all.filter { it.height >= 720 },VideoQuality.Q480)?.height)
        assertEquals(720, VideoPlayerRules.selectStreamForQuality(all,VideoQuality.DEFAULT)?.height)
    }

    @Test fun samePreferredLanguageStillTakesPriority() {
        assertEquals(720, VideoPlayerRules.selectStreamForQuality(
            listOf(stream(480,audioRank=2),stream(720,audioRank=4)),VideoQuality.Q480)?.height)
    }

    @Test fun adaptiveLocalCapCanChangeWithoutNewUrl() {
        val hls = stream(720, hls=true)
        val changed = VideoPlayerRules.applyLocalQualityTarget(hls,VideoQuality.Q480)
        assertEquals(480, changed.height)
        assertEquals("до 480p", changed.qualityLabel)
        assertEquals(hls.videoUrl,changed.videoUrl)
        assertTrue(changed.isHls)
        val fixed = stream(360)
        assertEquals(fixed,VideoPlayerRules.applyLocalQualityTarget(fixed,VideoQuality.Q480))
    }

    @Test fun suppliedFormatMetadataIncludes480WithoutNetwork() = runBlocking {
        val client = YtVideoClient(httpClientProvider={ error("Fixture cannot open network") }, oauthTokenProvider={ "" })
        val audio = JSONObject().put("mimeType","audio/mp4; codecs=mp4a").put("url","https://example.invalid/audio")
        val adaptive = JSONArray().put(audio)
        for (height in listOf(360,480,720,1080)) {
            adaptive.put(JSONObject().put("mimeType","video/mp4; codecs=avc1")
                .put("height",height).put("url","https://example.invalid/v$height"))
        }
        val root = JSONObject().put("streamingData",JSONObject().put("adaptiveFormats",adaptive))
        val supplied = client.extractVideoStreams(root,"fixture","fixture",null,VideoAudioLanguage.RUSSIAN)
        assertEquals(setOf(360,480,720,1080), supplied.map { it.height }.toSet())
        assertEquals("https://example.invalid/v480",VideoPlayerRules.selectStreamForQuality(supplied,VideoQuality.Q480)?.videoUrl)
    }
}
