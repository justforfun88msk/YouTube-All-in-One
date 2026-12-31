package ru.charikov.ytmcar.ytm

import java.security.MessageDigest

object CookieAuthManager {
    const val MUSIC_ORIGIN = "https://music.youtube.com"
    const val YOUTUBE_ORIGIN = "https://www.youtube.com"
    private const val ORIGIN = MUSIC_ORIGIN

    fun normalizeCookies(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val lines = trimmed.lines().mapNotNull { rawLine ->
            val line = rawLine.trim()
            when {
                line.isEmpty() -> null
                line.startsWith("#HttpOnly_", ignoreCase = true) -> line.substring("#HttpOnly_".length)
                line.startsWith("#") -> null
                else -> line
            }
        }
        val pairs = LinkedHashMap<String, String>()

        val looksLikeNetscape = lines.any { it.contains("\t") && it.split("\t").size >= 7 }
        if (looksLikeNetscape) {
            for (line in lines) {
                val cols = line.split("\t")
                if (cols.size >= 7) {
                    if (isAllowedCookieDomain(cols[0])) {
                        val name = cols[5].trim()
                        val value = cols[6].trim()
                        if (name.isNotEmpty()) pairs[name] = value
                    }
                }
            }
        } else {
            val single = trimmed.removePrefix("Cookie:").removePrefix("cookie:").trim()
            for (part in single.split(";")) {
                val eq = part.indexOf('=')
                if (eq > 0) {
                    val k = part.substring(0, eq).trim()
                    val v = part.substring(eq + 1).trim()
                    if (k.isNotEmpty()) pairs[k] = v
                }
            }
        }
        return pairs.entries.joinToString("; ") { it.key + "=" + it.value }
    }

    fun isAllowedCookieDomain(rawDomain: String): Boolean {
        val host = rawDomain.trim().lowercase().trimStart('.')
        if (host.isEmpty()) return false
        return host == "youtube.com" || host.endsWith(".youtube.com") ||
            host == "google.com" || host.endsWith(".google.com")
    }

    fun extractSapisid(cookieHeader: String): String? {
        for (part in cookieHeader.split(";")) {
            val eq = part.indexOf('=')
            if (eq > 0) {
                val k = part.substring(0, eq).trim()
                if (k == "SAPISID" || k == "__Secure-3PAPISID") {
                    return part.substring(eq + 1).trim()
                }
            }
        }
        return null
    }

    fun buildSapisidHash(
        cookieHeader: String,
        timestampSec: Long = System.currentTimeMillis() / 1000L,
        origin: String = ORIGIN
    ): String? {
        val sapisid = extractSapisid(cookieHeader) ?: return null
        val input = "$timestampSec $sapisid $origin"
        val digest = MessageDigest.getInstance("SHA-1").digest(input.toByteArray(Charsets.UTF_8))
        val hex = digest.joinToString("") { "%02x".format(it) }
        return "SAPISIDHASH " + timestampSec + "_" + hex
    }

    fun buildCookieAuthHeaders(
        rawCookies: String,
        origin: String = YOUTUBE_ORIGIN,
        timestampSec: Long = System.currentTimeMillis() / 1000L
    ): Map<String, String> {
        val cookies = normalizeCookies(rawCookies).trim()
        if (cookies.isEmpty()) return emptyMap()
        val headers = LinkedHashMap<String, String>()
        headers["Cookie"] = cookies
        headers["Origin"] = origin
        headers["X-Origin"] = origin
        buildSapisidHash(cookies, timestampSec = timestampSec, origin = origin)?.let {
            headers["Authorization"] = it
        }
        return headers
    }
}
