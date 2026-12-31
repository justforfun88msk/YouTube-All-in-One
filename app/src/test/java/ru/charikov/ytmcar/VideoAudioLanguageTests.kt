package ru.charikov.ytmcar

import org.json.JSONObject
import org.json.JSONArray
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import ru.charikov.ytmcar.video.*
import java.util.Locale

class VideoAudioLanguageTests {
    private fun fmt(
        id: String? = null, original: Boolean = false, default: Boolean = false,
        mime: String = "audio/mp4", bitrate: Int = 128000, label: String = ""
    ) = JSONObject().apply {
        put("mimeType", mime)
        put("bitrate", bitrate)
        if (id != null || original || default || label.isNotEmpty()) {
            put("audioTrack", JSONObject().apply {
                if (id != null) put("id", id)
                put("audioIsOriginal", original)
                put("audioIsDefault", default)
                put("displayName", label)
            })
        }
    }

    @Test fun defaultIsRussianRegardlessOfDeviceLocale() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.US)
            assertEquals(VideoAudioLanguage.RUSSIAN, VideoAudioLanguage.fromId(null))
            assertEquals(VideoAudioLanguage.RUSSIAN, VideoAudioLanguage.fromId("invalid"))
            assertEquals(VideoAudioLanguage.ENGLISH, VideoAudioLanguage.fromId("en"))
        } finally { Locale.setDefault(previous) }
    }

    @Test fun russianBeatsHigherBitrateEnglishDefault() {
        val ru = fmt("ru.3", mime = "audio/webm", bitrate = 70000)
        val en = fmt("en-US.4", default = true, bitrate = 256000)
        assertTrue(VideoAudioTrackPolicy.score(ru, VideoAudioLanguage.RUSSIAN) >
            VideoAudioTrackPolicy.score(en, VideoAudioLanguage.RUSSIAN))
        assertTrue(VideoAudioTrackPolicy.score(en, VideoAudioLanguage.ENGLISH) >
            VideoAudioTrackPolicy.score(ru, VideoAudioLanguage.ENGLISH))
    }

    @Test fun originalBeatsAnotherDubIfPreferredAbsent() {
        val original = fmt("fr.4", original = true, mime = "audio/webm")
        val dubbed = fmt("en.3", default = true)
        assertTrue(VideoAudioTrackPolicy.score(original, VideoAudioLanguage.RUSSIAN) >
            VideoAudioTrackPolicy.score(dubbed, VideoAudioLanguage.RUSSIAN))
        assertTrue(VideoAudioTrackPolicy.score(original, VideoAudioLanguage.ORIGINAL) >
            VideoAudioTrackPolicy.score(dubbed, VideoAudioLanguage.ORIGINAL))
    }

    @Test fun recognizesOriginalDisplayLabelButNotAmbiguousText() {
        assertTrue(VideoAudioTrack.fromFormat(fmt("fr.1", label = "French (Original)")).original)
        assertTrue(VideoAudioTrack.fromFormat(fmt("fr.1", label = "Французский (оригинал)")).original)
        assertFalse(VideoAudioTrack.fromFormat(fmt("en.1", label = "Original commentary")).original)
    }

    @Test fun languageNormalizationAndUnknownTrack() {
        assertEquals("ru", VideoAudioTrack.primaryLanguage("ru-RU.3"))
        assertEquals("ru", VideoAudioTrack.primaryLanguage("rus"))
        assertEquals("en", VideoAudioTrack.primaryLanguage("EN_us"))
        assertNull(VideoAudioTrack.primaryLanguage(null))
        assertNull(VideoAudioTrack.primaryLanguage("und"))
        assertNull(VideoAudioTrack.primaryLanguage("123.no"))
        assertFalse(VideoAudioTrack.fromFormat(fmt()).knownTrack)
    }

    @Test fun defaultIsFallbackWhenOriginalNotIdentified() {
        assertTrue(VideoAudioTrackPolicy.score(fmt("es", default = true), VideoAudioLanguage.RUSSIAN) >
            VideoAudioTrackPolicy.score(fmt("en"), VideoAudioLanguage.RUSSIAN))
    }

    @Test fun compatibleCodecBeatsBitrateWithinSameLanguage() {
        assertTrue(VideoAudioTrackPolicy.score(fmt("ru", mime="audio/mp4", bitrate=64000), VideoAudioLanguage.RUSSIAN) >
            VideoAudioTrackPolicy.score(fmt("ru", mime="audio/webm", bitrate=256000), VideoAudioLanguage.RUSSIAN))
        assertTrue(VideoAudioTrackPolicy.score(fmt(), VideoAudioLanguage.RUSSIAN) >
            VideoAudioTrackPolicy.score(fmt(mime="audio/webm"), VideoAudioLanguage.RUSSIAN))
    }

    @Test fun qualityDoesNotForceWrongAudioWhenPreferredAvailable() {
        val preferred = ResolvedVideoStream("720p", 720, "fixture-720", "fixture-ru", "", "fixture", audioPreferenceRank = 4)
        val wrong = ResolvedVideoStream("360p", 360, "fixture-360", null, "", "fixture", audioPreferenceRank = 2)
        assertEquals(preferred, VideoPlayerRules.selectStreamForQuality(listOf(wrong, preferred), VideoQuality.Q360))
    }

    @Test fun previousQualitySelectionRemainsWhenEqualLanguage() {
        val high = ResolvedVideoStream("720p",720,"fixture-720","audio","","fixture",audioPreferenceRank=4)
        val low = ResolvedVideoStream("360p",360,"fixture-360","audio","","fixture",audioPreferenceRank=4)
        assertEquals(low, VideoPlayerRules.selectStreamForQuality(listOf(high,low), VideoQuality.Q360))
    }
    @Test fun originalHlsLabelBeatsDefaultEnglishWhenRussianAbsent() {
        val original = VideoAudioTrack.fromLocalTrack("ja", "Japanese (Original)", false, false, false)
        val english = VideoAudioTrack.fromLocalTrack("en", "English", false, false, true)
        assertTrue(original.preferenceRank(VideoAudioLanguage.RUSSIAN) >
            english.preferenceRank(VideoAudioLanguage.RUSSIAN))
        assertTrue(original.preferenceRank(VideoAudioLanguage.ORIGINAL) >
            english.preferenceRank(VideoAudioLanguage.ORIGINAL))
        assertTrue(english.preferenceRank(VideoAudioLanguage.ENGLISH) >
            original.preferenceRank(VideoAudioLanguage.ENGLISH))
    }

    @Test fun sameRequestedLanguageDoesNotReduceResolution() {
        val high = ResolvedVideoStream("1080p",1080,"fixture-1080","ru-dub","","fixture",audioPreferenceRank=4)
        val low = ResolvedVideoStream("360p",360,"fixture-360","ru-original","","fixture",audioPreferenceRank=6)
        assertEquals(high, VideoPlayerRules.selectStreamForQuality(listOf(high,low), VideoQuality.Q1080))
    }
    @Test fun parserChoosesPreferredAudioFromProvidedFixtureWithoutNetwork() = runBlocking {
        val client = YtVideoClient(
            httpClientProvider = { error("Fixture parser must not open a network connection") },
            oauthTokenProvider = { "" }
        )
        val en = fmt("en.3", default=true, bitrate=256000).put("url", "https://example.invalid/english")
        val ru = fmt("ru.3", bitrate=64000).put("url", "https://example.invalid/russian")
        val fr = fmt("fr.2", original=true).put("url", "https://example.invalid/original")
        val picture = JSONObject().put("mimeType", "video/mp4; codecs=avc1").put("height", 720)
            .put("url", "https://example.invalid/picture")
        val root = JSONObject().put("streamingData", JSONObject()
            .put("adaptiveFormats", JSONArray().put(en).put(fr).put(ru).put(picture)))
        val selected = client.extractVideoStreams(root, "fixture", "fixture", null, VideoAudioLanguage.RUSSIAN).single()
        assertEquals("https://example.invalid/russian", selected.audioUrl)
        val fallback = client.extractVideoStreams(root, "fixture", "fixture", null, VideoAudioLanguage.GERMAN).single()
        assertEquals("https://example.invalid/original", fallback.audioUrl)
        assertEquals("https://example.invalid/english", client.extractVideoStreams(root, "fixture", "fixture", null, VideoAudioLanguage.ENGLISH).single().audioUrl)
    }
    @Test fun providedAlternativesKeepPreferredThenOriginalBeforeDefault() {
        val default = ResolvedVideoStream("360p",360,"default",null,"","fixture",audioPreferenceRank=2)
        val original = ResolvedVideoStream("720p",720,"original",null,"","fixture",audioPreferenceRank=3)
        val preferred = ResolvedVideoStream("1080p",1080,"preferred",null,"","fixture",audioPreferenceRank=4)
        assertEquals(listOf(preferred,original,default),
            VideoPlayerRules.orderProvidedAudioAlternatives(listOf(default,original,preferred)))
    }
}
