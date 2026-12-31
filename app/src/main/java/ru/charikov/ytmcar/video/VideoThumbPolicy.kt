package ru.charikov.ytmcar.video

/**
 * Thumbnail download policy for the Video tab.
 * Small cards use a compact image and never walk maxresdefault -> sddefault -> hqdefault.
 */
object VideoThumbPolicy {
    const val MAX_PARALLEL_THUMBS: Int = 3
    const val RELATED_THUMB_DELAY_MS: Long = 1_200L

    fun compactThumbCandidates(url: String, videoId: String?): List<String> {
        val raw = url.trim()
        val out = LinkedHashSet<String>()
        if (raw.isNotEmpty()) out.add(raw)
        val id = videoId?.trim().orEmpty().ifBlank { extractYtimgId(raw) }
        if (id.isNotBlank()) {
            out.add("https://i.ytimg.com/vi/" + id + "/mqdefault.jpg")
            out.add("https://i.ytimg.com/vi/" + id + "/hqdefault.jpg")
        }
        return out.filterNot { it.contains("maxresdefault") || it.contains("sddefault") }
    }

    private fun extractYtimgId(url: String): String {
        val marker = "/vi/"
        val at = url.indexOf(marker)
        if (at < 0) return ""
        val rest = url.substring(at + marker.length)
        val slash = rest.indexOf('/')
        return if (slash > 0) rest.substring(0, slash) else rest
    }
}
