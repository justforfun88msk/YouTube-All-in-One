package ru.charikov.ytmcar.video

import org.json.JSONArray
import org.json.JSONObject

/** Public (unauthenticated) home feed for guests: WEB browse first, then a mix of public topic searches. */
object GuestVideoFeed {
    const val PREFIX = "guest1:"
    const val VIDEO_ONLY_SEARCH_PARAMS = "EgIQAQ=="

    val TOPICS = listOf(
        "автомобили обзор",
        "путешествия по миру",
        "документальный фильм",
        "технологии новинки",
        "юмор шоу",
        "official trailer 2026",
        "science documentary",
        "кулинария рецепты"
    )

    data class Source(val endpoint: String, val token: String)

    fun topicsFor(round: Int, count: Int = 3): List<String> {
        val start = Math.floorMod(round, TOPICS.size) * count
        return (0 until count.coerceAtMost(TOPICS.size)).map { TOPICS[(start + it) % TOPICS.size] }
    }

    fun isGuestContinuation(token: String?): Boolean = token?.startsWith(PREFIX) == true

    fun encode(sources: List<Source>): String? {
        val clean = sources.filter { it.token.isNotBlank() && (it.endpoint == "browse" || it.endpoint == "search") }
        if (clean.isEmpty()) return null
        val arr = JSONArray()
        clean.forEach { arr.put(JSONObject().put("e", it.endpoint).put("t", it.token)) }
        return PREFIX + arr.toString()
    }

    fun decode(token: String): List<Source> {
        if (!isGuestContinuation(token)) return emptyList()
        return try {
            val arr = JSONArray(token.removePrefix(PREFIX))
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val e = o.optString("e")
                val t = o.optString("t")
                if ((e == "browse" || e == "search") && t.isNotBlank()) Source(e, t) else null
            }.take(4)
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** Round-robin merge of several pages, dropping duplicates and wrapping continuations. */
    fun merge(pages: List<Pair<String, VideoFeedPage>>): VideoFeedPage {
        val out = ArrayList<VideoItem>()
        val seen = HashSet<String>()
        val max = pages.maxOfOrNull { it.second.videos.size } ?: 0
        for (i in 0 until max) {
            for ((_, p) in pages) {
                val v = p.videos.getOrNull(i) ?: continue
                if (v.videoId.isNotBlank() && seen.add(v.videoId)) out.add(v)
            }
        }
        val next = pages.mapNotNull { (ep, p) -> p.continuation?.takeIf { it.isNotBlank() }?.let { Source(ep, it) } }
        return VideoFeedPage(videos = out, continuation = encode(next))
    }

    /** Parses WEB videoRenderer and lockupViewModel items. */
    fun parseWebPage(root: JSONObject): VideoFeedPage {
        val base = YtVideoClient.parseWebSearchPage(root)
        val lockups = ArrayList<VideoItem>()
        val seen = base.videos.mapTo(HashSet()) { it.videoId }
        fun walk(node: Any?) {
            when (node) {
                is JSONObject -> {
                    val l = node.optJSONObject("lockupViewModel")
                    if (l != null) {
                        parseLockup(l)?.let { if (seen.add(it.videoId)) lockups.add(it) }
                        return
                    }
                    val keys = node.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        if (k != "videoRenderer" && k != "topbar" && k != "frameworkUpdates") walk(node.opt(k))
                    }
                }
                is JSONArray -> for (i in 0 until node.length()) walk(node.opt(i))
            }
        }
        walk(root)
        return VideoFeedPage(videos = base.videos + lockups, continuation = base.continuation)
    }

    private fun parseLockup(l: JSONObject): VideoItem? {
        if (l.optString("contentType") != "LOCKUP_CONTENT_TYPE_VIDEO") return null
        val id = l.optString("contentId")
        if (id.isBlank()) return null
        val meta = l.optJSONObject("metadata")?.optJSONObject("lockupMetadataViewModel") ?: return null
        val title = meta.optJSONObject("title")?.optString("content").orEmpty()
        if (title.isBlank()) return null
        val rows = meta.optJSONObject("metadata")?.optJSONObject("contentMetadataViewModel")?.optJSONArray("metadataRows")
        val rowTexts = ArrayList<List<String>>()
        if (rows != null) for (i in 0 until rows.length()) {
            val parts = rows.optJSONObject(i)?.optJSONArray("metadataParts") ?: continue
            val texts = (0 until parts.length()).mapNotNull {
                parts.optJSONObject(it)?.optJSONObject("text")?.optString("content")?.takeIf { s -> s.isNotBlank() }
            }
            if (texts.isNotEmpty()) rowTexts.add(texts)
        }
        val channel = if (rowTexts.size >= 2) rowTexts[0].first() else ""
        val stats = if (rowTexts.size >= 2) rowTexts[1] else rowTexts.firstOrNull().orEmpty()
        val channelId = meta.optJSONObject("image")?.optJSONObject("decoratedAvatarViewModel")
            ?.optJSONObject("rendererContext")?.optJSONObject("commandContext")?.optJSONObject("onTap")
            ?.optJSONObject("innertubeCommand")?.optJSONObject("browseEndpoint")?.optString("browseId").orEmpty()
        val thumbVm = l.optJSONObject("contentImage")?.optJSONObject("thumbnailViewModel")
        val sources = thumbVm?.optJSONObject("image")?.optJSONArray("sources")
        var thumb = ""
        var best = -1
        if (sources != null) for (i in 0 until sources.length()) {
            val o = sources.optJSONObject(i) ?: continue
            val u = o.optString("url")
            val w = o.optInt("width")
            if (u.isNotBlank() && w >= best) { best = w; thumb = if (u.startsWith("//")) "https:$u" else u }
        }
        var dur = ""
        val overlays = thumbVm?.optJSONArray("overlays")
        if (overlays != null) for (i in 0 until overlays.length()) {
            val badges = overlays.optJSONObject(i)?.optJSONObject("thumbnailBottomOverlayViewModel")?.optJSONArray("badges") ?: continue
            for (j in 0 until badges.length()) {
                val t = badges.optJSONObject(j)?.optJSONObject("thumbnailBadgeViewModel")?.optString("text").orEmpty()
                if (t.isNotBlank() && dur.isEmpty()) dur = t
            }
        }
        return VideoItem(
            videoId = id,
            title = title,
            channelName = channel,
            channelId = channelId,
            thumbnailUrl = thumb.ifBlank { "https://i.ytimg.com/vi/$id/hqdefault.jpg" },
            durationText = dur,
            durationSec = VideoPlayerRules.parseDurationTextToSec(dur),
            viewsText = stats.getOrNull(0).orEmpty(),
            publishedText = stats.getOrNull(1).orEmpty()
        )
    }
}
