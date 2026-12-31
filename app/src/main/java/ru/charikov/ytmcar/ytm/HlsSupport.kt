package ru.charikov.ytmcar.ytm

import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URI

/** HLS detection and manifest validation for YouTube guest streams. */
object HlsSupport {
    const val MIME = "application/x-mpegURL"

    fun isHlsUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val u = url.lowercase()
        val path = u.substringBefore('?')
        return path.endsWith(".m3u8") || path.contains("/manifest/hls_variant") || path.contains("/manifest/hls_playlist")
    }

    fun isHls(url: String?, flagged: Boolean = false): Boolean = flagged || isHlsUrl(url)

    private fun resolve(base: String, ref: String): String = try {
        if (ref.startsWith("http")) ref else URI(base).resolve(ref).toString()
    } catch (_: Exception) { ref }

    private fun lines(manifest: String) = manifest.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()

    fun isManifest(body: String): Boolean = body.trimStart().startsWith("#EXTM3U")

    fun isMaster(manifest: String): Boolean = manifest.contains("#EXT-X-STREAM-INF")

    /** Best audio-only rendition of a master playlist (YouTube itag 234 preferred). */
    fun audioRendition(base: String, manifest: String): String? {
        val audio = lines(manifest).filter { it.startsWith("#EXT-X-MEDIA:") && it.contains("TYPE=AUDIO") }
            .mapNotNull { l -> Regex("URI=\"([^\"]+)\"").find(l)?.groupValues?.get(1)?.let { l to resolve(base, it) } }
        if (audio.isEmpty()) return null
        val preferred = audio.filter { it.first.contains("DEFAULT=YES") }.ifEmpty { audio }
        return (preferred.firstOrNull { it.first.contains("GROUP-ID=\"234\"") } ?: preferred.last()).second
    }

    fun firstVariant(base: String, manifest: String): String? {
        val ls = lines(manifest)
        val i = ls.indexOfFirst { it.startsWith("#EXT-X-STREAM-INF") }
        if (i < 0) return null
        return ls.drop(i + 1).firstOrNull { !it.startsWith("#") }?.let { resolve(base, it) }
    }

    fun segments(base: String, manifest: String): List<String> {
        if (!manifest.contains("#EXTINF")) return emptyList()
        return lines(manifest).filter { !it.startsWith("#") }.map { resolve(base, it) }
    }

    data class Probe(val playUrl: String?, val error: String?)

    /**
     * Fetches the manifest (HTTP 200), descends into a media playlist and checks that a late
     * segment is actually downloadable. With [audioOnly] the returned URL is the audio rendition.
     */
    fun probe(http: OkHttpClient, url: String, ua: String, audioOnly: Boolean): Probe {
        fun get(u: String): Pair<Int, String> = http.newCall(req(u, ua)).execute().use { r ->
            r.code to (if (r.code == 200) r.body?.string().orEmpty() else "")
        }
        return try {
            val (code, master) = get(url)
            if (code != 200) return Probe(null, "HLS HTTP $code")
            if (!isManifest(master)) return Probe(null, "HLS invalid manifest")
            var playUrl = url
            var mediaUrl = url
            var media = master
            if (isMaster(master)) {
                val audio = audioRendition(url, master)
                mediaUrl = (if (audioOnly) audio else null) ?: firstVariant(url, master) ?: audio
                    ?: return Probe(null, "HLS no variants")
                if (audioOnly && audio != null) playUrl = audio
                val (c2, body2) = get(mediaUrl)
                if (c2 != 200) return Probe(null, "HLS playlist HTTP $c2")
                media = body2
            }
            val segs = segments(mediaUrl, media)
            if (segs.isEmpty()) return Probe(null, "HLS no segments")
            val seg = segs[(segs.size * 3) / 4]
            http.newCall(req(seg, ua)).execute().use { r ->
                if (r.code != 200 && r.code != 206) return Probe(null, "HLS segment HTTP " + r.code)
                val n = r.body?.byteStream()?.read(ByteArray(1024)) ?: 0
                if (n <= 0) return Probe(null, "HLS empty segment")
            }
            if (!audioOnly && isMaster(master)) {
                val audio = audioRendition(url, master)
                if (audio != null && audio != mediaUrl) {
                    val (ca, ab) = get(audio)
                    if (ca != 200) return Probe(null, "HLS audio playlist HTTP $ca")
                    val aSegs = segments(audio, ab)
                    if (aSegs.isEmpty()) return Probe(null, "HLS no audio segments")
                    http.newCall(req(aSegs[(aSegs.size * 3) / 4], ua)).execute().use { r ->
                        if (r.code != 200 && r.code != 206) return Probe(null, "HLS audio segment HTTP " + r.code)
                    }
                }
            }
            Probe(playUrl, null)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Probe(null, ("HLS " + e.javaClass.simpleName + ": " + e.message.orEmpty()).take(90))
        }
    }

    private fun req(u: String, ua: String) = Request.Builder().url(u)
        .header("User-Agent", ua).header("Accept-Encoding", "identity").build()
}
