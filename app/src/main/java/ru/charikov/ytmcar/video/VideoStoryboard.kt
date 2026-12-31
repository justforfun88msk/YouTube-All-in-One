package ru.charikov.ytmcar.video

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

data class VideoChapter(
    val title: String,
    val startMs: Long,
    val thumbnailUrl: String = ""
)

data class StoryboardLevel(
    val levelIndex: Int,
    val frameWidth: Int,
    val frameHeight: Int,
    val frameCount: Int,
    val cols: Int,
    val rows: Int,
    val intervalMs: Long,
    val nameTemplate: String,
    val sigh: String
) {
    val framesPerSheet: Int get() = (cols * rows).coerceAtLeast(1)
}

data class StoryboardFrameRef(
    val sheetUrl: String,
    val sheetIndex: Int,
    val col: Int,
    val row: Int,
    val frameWidth: Int,
    val frameHeight: Int,
    val frameIndex: Int,
    val cropX: Int,
    val cropY: Int
)

/**
 * Pure-Kotlin parser for YouTube's `storyboards.playerStoryboardSpecRenderer.spec` string.
 * Format: `baseUrl|w#h#count#cols#rows#intervalMs#nameTemplate#sigh|...`
 */
data class VideoStoryboardSpec(
    val baseUrl: String,
    val levels: List<StoryboardLevel>
) {
    fun selectBestLevel(maxWidthPx: Int = 320): StoryboardLevel? {
        if (levels.isEmpty()) return null
        val eligible = levels.filter { it.frameWidth <= maxWidthPx }
        if (eligible.isNotEmpty()) {
            // Prefer legible ~160x90 (highest width <= maxWidthPx), preferring multi-sheet ($M) levels
            return eligible.maxWithOrNull(
                compareBy<StoryboardLevel> { it.frameWidth }
                    .thenBy { if (it.nameTemplate.contains("\$M")) 1 else 0 }
                    .thenBy { it.levelIndex }
            )
        }
        return levels.minByOrNull { it.frameWidth }
    }

    fun effectiveIntervalMs(level: StoryboardLevel, durationMs: Long): Long {
        if (level.intervalMs > 0L) return level.intervalMs
        if (durationMs > 0L && level.frameCount > 0) {
            return (durationMs / level.frameCount).coerceAtLeast(1_000L)
        }
        return 10_000L
    }

    fun buildSheetUrl(level: StoryboardLevel, sheetIndex: Int): String {
        val name = level.nameTemplate.replace("\$M", sheetIndex.toString())
        var url = baseUrl
            .replace("\$L", level.levelIndex.toString())
            .replace("\$N", name)
            .replace("\$M", sheetIndex.toString())
        if (level.sigh.isNotBlank() && !url.contains("sigh=")) {
            val sep = if (url.contains("?")) "&" else "?"
            url = url + sep + "sigh=" + level.sigh
        }
        return url
    }

    fun frameAt(
        positionMs: Long,
        durationMs: Long,
        level: StoryboardLevel? = selectBestLevel()
    ): StoryboardFrameRef? {
        val lv = level ?: return null
        if (lv.frameCount <= 0 || lv.cols <= 0 || lv.rows <= 0) return null
        val interval = effectiveIntervalMs(lv, durationMs).coerceAtLeast(1L)
        val clampedPos = positionMs.coerceAtLeast(0L)
        val frameIdx = (clampedPos / interval).toInt().coerceIn(0, lv.frameCount - 1)
        val perSheet = lv.framesPerSheet
        val sheetIdx = frameIdx / perSheet
        val idxInSheet = frameIdx % perSheet
        val row = idxInSheet / lv.cols
        val col = idxInSheet % lv.cols
        return StoryboardFrameRef(
            sheetUrl = buildSheetUrl(lv, sheetIdx),
            sheetIndex = sheetIdx,
            col = col,
            row = row,
            frameWidth = lv.frameWidth,
            frameHeight = lv.frameHeight,
            frameIndex = frameIdx,
            cropX = col * lv.frameWidth,
            cropY = row * lv.frameHeight
        )
    }

    companion object {
        fun parse(spec: String?): VideoStoryboardSpec? {
            if (spec.isNullOrBlank()) return null
            val parts = spec.split("|")
            if (parts.size < 2) return null
            val baseUrl = parts[0].trim()
            if (!baseUrl.startsWith("http")) return null
            val levels = mutableListOf<StoryboardLevel>()
            for (i in 1 until parts.size) {
                val fields = parts[i].split("#")
                if (fields.size < 8) continue
                val w = fields[0].toIntOrNull() ?: continue
                val h = fields[1].toIntOrNull() ?: continue
                val count = fields[2].toIntOrNull() ?: continue
                val cols = fields[3].toIntOrNull() ?: continue
                val rows = fields[4].toIntOrNull() ?: continue
                val intervalMs = fields[5].toLongOrNull() ?: 0L
                val nameTpl = fields[6].trim()
                val sigh = fields[7].trim()
                if (w > 0 && h > 0 && count > 0 && cols > 0 && rows > 0 && nameTpl.isNotEmpty()) {
                    levels.add(
                        StoryboardLevel(
                            levelIndex = i - 1,
                            frameWidth = w,
                            frameHeight = h,
                            frameCount = count,
                            cols = cols,
                            rows = rows,
                            intervalMs = intervalMs,
                            nameTemplate = nameTpl,
                            sigh = sigh
                        )
                    )
                }
            }
            return if (levels.isEmpty()) null else VideoStoryboardSpec(baseUrl, levels)
        }
    }
}

/**
 * Pure-Kotlin parser for YouTube video chapters:
 * 1) Structured JSON markers from InnerTube `next` response
 *    (`multiMarkersPlayerBarRenderer.markersMap`, `chapterRenderer`, `macroMarkersListEntity`)
 * 2) Fallback timestamp parser on `videoDetails.shortDescription`
 */
object VideoChaptersParser {

    fun parseFromNextJson(root: JSONObject?): List<VideoChapter> {
        if (root == null) return emptyList()

        // 1. Prefer markersMap -> DESCRIPTION_CHAPTERS / AUTO_CHAPTERS
        val fromMarkersMap = mutableListOf<VideoChapter>()
        collectFromMarkersMap(root, fromMarkersMap)
        if (fromMarkersMap.isNotEmpty()) return normalize(fromMarkersMap)

        // 2. Fallback: any chapterRenderer in the JSON tree
        val fromChapterRenderers = mutableListOf<VideoChapter>()
        collectChapterRenderers(root, fromChapterRenderers)
        if (fromChapterRenderers.isNotEmpty()) return normalize(fromChapterRenderers)

        // 3. Fallback: macroMarkersListEntity
        val fromMacroMarkers = mutableListOf<VideoChapter>()
        collectMacroMarkers(root, fromMacroMarkers)
        return normalize(fromMacroMarkers)
    }

    private fun collectFromMarkersMap(node: Any?, out: MutableList<VideoChapter>) {
        when (node) {
            is JSONObject -> {
                val map = node.optJSONArray("markersMap")
                if (map != null) {
                    var best: List<VideoChapter>? = null
                    for (i in 0 until map.length()) {
                        val entry = map.optJSONObject(i) ?: continue
                        val key = entry.optString("key").uppercase()
                        if (!key.contains("CHAPTER")) continue
                        val chArr = entry.optJSONObject("value")?.optJSONArray("chapters") ?: continue
                        val parsed = mutableListOf<VideoChapter>()
                        for (j in 0 until chArr.length()) {
                            val cr = chArr.optJSONObject(j)?.optJSONObject("chapterRenderer") ?: continue
                            parseChapterRenderer(cr)?.let { parsed.add(it) }
                        }
                        if (parsed.isNotEmpty()) {
                            if (key.contains("DESCRIPTION")) {
                                out.addAll(parsed)
                                return
                            }
                            if (best == null) best = parsed
                        }
                    }
                    if (best != null) {
                        out.addAll(best)
                        return
                    }
                }
                val keys = node.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    collectFromMarkersMap(node.opt(k), out)
                    if (out.isNotEmpty()) return
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    collectFromMarkersMap(node.opt(i), out)
                    if (out.isNotEmpty()) return
                }
            }
        }
    }

    private fun collectChapterRenderers(node: Any?, out: MutableList<VideoChapter>) {
        when (node) {
            is JSONObject -> {
                val cr = node.optJSONObject("chapterRenderer")
                if (cr != null) {
                    parseChapterRenderer(cr)?.let { out.add(it) }
                }
                val keys = node.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (k != "chapterRenderer") collectChapterRenderers(node.opt(k), out)
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    collectChapterRenderers(node.opt(i), out)
                }
            }
        }
    }

    private fun collectMacroMarkers(node: Any?, out: MutableList<VideoChapter>) {
        when (node) {
            is JSONObject -> {
                val entity = node.optJSONObject("macroMarkersListEntity")
                if (entity != null) {
                    val markers = entity.optJSONObject("markersList")?.optJSONArray("markers")
                    if (markers != null) {
                        for (i in 0 until markers.length()) {
                            val m = markers.optJSONObject(i) ?: continue
                            val title = readText(m.optJSONObject("title")).trim()
                            val startMs = m.optString("startMillis").toLongOrNull()
                                ?: m.optLong("startMillis", -1L)
                            if (title.isNotEmpty() && startMs >= 0L) {
                                val thumb = bestThumbnailUrl(m.optJSONObject("thumbnailDetails"))
                                out.add(VideoChapter(title, startMs, thumb))
                            }
                        }
                    }
                }
                val keys = node.keys()
                while (keys.hasNext()) {
                    collectMacroMarkers(node.opt(keys.next()), out)
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    collectMacroMarkers(node.opt(i), out)
                }
            }
        }
    }

    private fun parseChapterRenderer(cr: JSONObject): VideoChapter? {
        val title = readText(cr.optJSONObject("title")).trim()
        val startMs = cr.optLong("timeRangeStartMillis", -1L)
        if (title.isEmpty() || startMs < 0L) return null
        val thumb = bestThumbnailUrl(cr.optJSONObject("thumbnail"))
        return VideoChapter(title = title, startMs = startMs, thumbnailUrl = thumb)
    }

    private fun readText(obj: JSONObject?): String {
        if (obj == null) return ""
        val simple = obj.optString("simpleText")
        if (simple.isNotEmpty()) return simple
        val runs = obj.optJSONArray("runs") ?: return ""
        val sb = StringBuilder()
        for (i in 0 until runs.length()) {
            sb.append(runs.optJSONObject(i)?.optString("text").orEmpty())
        }
        return sb.toString()
    }

    private fun bestThumbnailUrl(obj: JSONObject?): String {
        val arr = obj?.optJSONArray("thumbnails") ?: return ""
        if (arr.length() == 0) return ""
        return arr.optJSONObject(arr.length() - 1)?.optString("url").orEmpty()
    }

        private val TIMESTAMP_REGEX = Regex("""(?:^|[\s\[(])(?:(\d{1,2}):)?(\d{1,2}):(\d{2})(?:[\s\])\-–—:|•]|$)""")

    fun parseFromDescription(description: String?, durationMs: Long = 0L): List<VideoChapter> {
        if (description.isNullOrBlank()) return emptyList()
        val found = mutableListOf<VideoChapter>()
        for (rawLine in description.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val m = TIMESTAMP_REGEX.find(line) ?: continue
            val h = m.groupValues[1].toLongOrNull() ?: 0L
            val min = m.groupValues[2].toLongOrNull() ?: continue
            val sec = m.groupValues[3].toLongOrNull() ?: continue
            if (sec >= 60L || (m.groupValues[1].isNotEmpty() && min >= 60L)) continue
            val startMs = ((h * 3600L) + (min * 60L) + sec) * 1000L
            if (durationMs > 0L && startMs >= durationMs) continue

            val before = line.substring(0, m.range.first).trim()
            val after = line.substring(m.range.last + 1).trim()
            val rawTitle = if (after.isNotEmpty()) after else before
            val cleanTitle = rawTitle
                .trimStart('-', '–', '—', ':', '|', '•', '.', ')', ']', ' ')
                .trimEnd('-', '–', '—', ':', '|', '•', '(', '[', ' ')
                .trim()
            if (cleanTitle.isNotEmpty()) {
                found.add(VideoChapter(title = cleanTitle, startMs = startMs))
            }
        }
        val normalized = normalize(found)
        return if (normalized.size >= 2) normalized else emptyList()
    }

    fun mergeAndFallback(
        nextChapters: List<VideoChapter>,
        description: String?,
        durationMs: Long = 0L
    ): List<VideoChapter> {
        return if (nextChapters.isNotEmpty()) normalize(nextChapters)
        else parseFromDescription(description, durationMs)
    }

    fun chapterAt(chapters: List<VideoChapter>, positionMs: Long): VideoChapter? {
        if (chapters.isEmpty()) return null
        val pos = positionMs.coerceAtLeast(0L)
        var active: VideoChapter? = null
        for (c in chapters) {
            if (c.startMs <= pos) active = c else break
        }
        return active
    }

    private fun normalize(list: List<VideoChapter>): List<VideoChapter> {
        if (list.isEmpty()) return emptyList()
        val seen = HashSet<Long>()
        return list
            .filter { it.startMs >= 0L && it.title.isNotBlank() }
            .sortedBy { it.startMs }
            .filter { seen.add(it.startMs) }
    }
}

/**
 * RAM-only YouTube storyboard sprite-sheet loader & frame cropper.
 * Uses a ~7 MB in-memory LruCache with ZERO disk writes and coalesces
 * concurrent requests for the same sprite sheet URL.
 */
class VideoStoryboardLoader(
    private val httpClientProvider: () -> OkHttpClient
) {
    private val maxCacheBytes = 7 * 1024 * 1024
    private val sheetCache = object : LruCache<String, Bitmap>(maxCacheBytes) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount.coerceAtLeast(1)
    }
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<Bitmap?>>()

    suspend fun loadFrame(
        spec: VideoStoryboardSpec,
        positionMs: Long,
        durationMs: Long
    ): Bitmap? {
        val ref = spec.frameAt(positionMs, durationMs) ?: return null
        val sheet = loadSheet(ref.sheetUrl) ?: return null
        return cropFrame(sheet, ref)
    }

    private suspend fun loadSheet(url: String): Bitmap? {
        sheetCache.get(url)?.let { return it }

        val existing = inFlight[url]
        if (existing != null) return existing.await()

        val deferred = CompletableDeferred<Bitmap?>()
        val prev = inFlight.putIfAbsent(url, deferred)
        if (prev != null) return prev.await()

        return try {
            val bmp = withContext(Dispatchers.IO) {
                try {
                    val req = Request.Builder()
                        .url(url)
                        .header("User-Agent", "Mozilla/5.0 (SMART-TV; LINUX; Tizen 6.0) AppleWebKit/537.36")
                        .build()
                    httpClientProvider().newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@withContext null
                        val bytes = resp.body?.bytes() ?: return@withContext null
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    }
                } catch (_: Exception) {
                    null
                }
            }
            if (bmp != null) sheetCache.put(url, bmp)
            deferred.complete(bmp)
            bmp
        } catch (e: Exception) {
            deferred.complete(null)
            null
        } finally {
            inFlight.remove(url, deferred)
        }
    }

    private fun cropFrame(sheet: Bitmap, ref: StoryboardFrameRef): Bitmap? {
        if (sheet.isRecycled || sheet.width <= 0 || sheet.height <= 0) return null
        val x = ref.cropX.coerceIn(0, (sheet.width - 1).coerceAtLeast(0))
        val y = ref.cropY.coerceIn(0, (sheet.height - 1).coerceAtLeast(0))
        val w = ref.frameWidth.coerceAtMost(sheet.width - x)
        val h = ref.frameHeight.coerceAtMost(sheet.height - y)
        if (w <= 0 || h <= 0) return null
        return try {
            Bitmap.createBitmap(sheet, x, y, w, h)
        } catch (_: Exception) {
            null
        }
    }

    fun clear() {
        sheetCache.evictAll()
    }
}
