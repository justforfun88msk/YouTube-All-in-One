package ru.charikov.ytmcar.vless

import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * Thread-safe ring buffer for live VPN connection logs with automatic redaction
 * of private keys, preshared keys, header protection keys, and VLESS UUIDs.
 */
object VpnLogBuffer {
    const val MAX_LINES = 150

    private val lock = Any()
    private val lines = ArrayDeque<String>(MAX_LINES)
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val keyValueRegex = Regex(
        """(?i)\b(private_?key|preshared_?key|header_?protection_?key|secret|password)\s*[:=]\s*([^\s,;"']+)"""
    )
    private val uuidRegex = Regex(
        """(?i)\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\b"""
    )
    private val vlessUriRegex = Regex(
        """(?i)vless://[^@\s]+@"""
    )

    @Volatile
    var onChanged: (() -> Unit)? = null

    fun redact(raw: String): String {
        var out = raw
        out = keyValueRegex.replace(out) { m -> m.groupValues[1] + "=***" }
        out = vlessUriRegex.replace(out, "vless://***@")
        out = uuidRegex.replace(out, "***-uuid-***")
        return out
    }

    fun append(rawLine: String) {
        val cleaned = rawLine.trim()
        if (cleaned.isEmpty()) return
        val safe = redact(cleaned)
        synchronized(lock) {
            val ts = timeFmt.format(Date())
            val entry = "$ts $safe"
            while (lines.size >= MAX_LINES) {
                lines.removeFirst()
            }
            lines.addLast(entry)
        }
        onChanged?.invoke()
    }

    fun snapshot(): List<String> = synchronized(lock) { lines.toList() }

    fun asText(): String = synchronized(lock) { lines.joinToString("\n") }

    fun clear() {
        synchronized(lock) { lines.clear() }
        onChanged?.invoke()
    }
}
