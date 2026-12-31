package ru.charikov.ytmcar.ytm

/**
 * Builds an ordered list of maximum-resolution cover URLs for a track.
 * The loader tries each candidate in order and only accepts a decoded image
 * of at least [MIN_ACCEPT_PX] x [MIN_ACCEPT_PX] (YouTube serves a 120x90 grey
 * placeholder, or HTTP 404, for missing maxresdefault images).
 */
object CoverUrlUpgrader {
    const val MIN_ACCEPT_PX = 300

    private val YTIMG_VI = Regex("""https?://i\d*\.ytimg\.com/vi(?:_webp)?/([A-Za-z0-9_-]{6,})/""")

    fun isGoogleUserContent(url: String): Boolean {
        val u = url.lowercase()
        return u.contains("googleusercontent.com/") || u.contains("ggpht.com/")
    }

    fun extractYtimgVideoId(url: String): String? = YTIMG_VI.find(url)?.groupValues?.getOrNull(1)

    fun upgradeGoogleUserContent(url: String, size: String): String {
        val qIdx = url.indexOf('?')
        val path = if (qIdx >= 0) url.substring(0, qIdx) else url
        val query = if (qIdx >= 0) url.substring(qIdx) else ""
        // Size params live after the last '/' (e.g. .../abc=w120-h120-l90-rj)
        val slash = path.lastIndexOf('/')
        val head = path.substring(0, slash + 1)
        var tail = path.substring(slash + 1)
        val eq = tail.indexOf('=')
        tail = if (eq >= 0) tail.substring(0, eq) + "=" + size else tail + "=" + size
        return head + tail + query
    }

    fun buildHdCoverCandidates(rawUrl: String, videoId: String?): List<String> {
        val raw = rawUrl.trim()
        val out = LinkedHashSet<String>()
        val ytimgId = extractYtimgVideoId(raw)
        when {
            raw.isNotEmpty() && isGoogleUserContent(raw) -> {
                out.add(upgradeGoogleUserContent(raw, "w1080-h1080-l90-rj"))
                out.add(upgradeGoogleUserContent(raw, "w720-h720-l90-rj"))
                out.add(raw)
            }
            ytimgId != null -> {
                out.add("https://i.ytimg.com/vi/" + ytimgId + "/maxresdefault.jpg")
                out.add("https://i.ytimg.com/vi/" + ytimgId + "/sddefault.jpg")
                out.add("https://i.ytimg.com/vi/" + ytimgId + "/hqdefault.jpg")
                out.add(raw)
            }
            raw.isEmpty() && !videoId.isNullOrBlank() -> {
                out.add("https://i.ytimg.com/vi/" + videoId + "/maxresdefault.jpg")
                out.add("https://i.ytimg.com/vi/" + videoId + "/sddefault.jpg")
                out.add("https://i.ytimg.com/vi/" + videoId + "/hqdefault.jpg")
            }
            else -> {
                if (raw.isNotEmpty()) out.add(raw)
            }
        }
        return out.toList()
    }

    fun isAcceptableCover(width: Int, height: Int): Boolean =
        width >= MIN_ACCEPT_PX && height >= MIN_ACCEPT_PX
}
