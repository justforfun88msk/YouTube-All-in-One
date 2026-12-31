package ru.charikov.ytmcar.vless

data class AwgParsedConfig(
    val privateKey: String,
    val addresses: List<String>,
    val dns: List<String>,
    val mtu: Int,
    val jc: Int?,
    val jmin: Int?,
    val jmax: Int?,
    val s1: Int?,
    val s2: Int?,
    val s3: Int?,
    val s4: Int?,
    val h1: String?,
    val h2: String?,
    val h3: String?,
    val h4: String?,
    val i1: String?,
    val i2: String?,
    val i3: String?,
    val i4: String?,
    val i5: String?,
    val headerProtectionKey: String,
    val contentPaddingAddition: String,
    val rekeyAfterTime: String,
    val rekeyTimeout: String,
    val rejectAfterTime: String,
    val keepaliveTimeout: String,
    val maxHandshakeAttempts: String,
    val randomTrailers: Boolean?,
    val disableCookies: Boolean?,
    val publicKey: String,
    val presharedKey: String,
    val allowedIps: List<String>,
    val endpointHost: String,
    val endpointPort: Int,
    val persistentKeepalive: Int?
) {
    val isAwg31: Boolean
        get() = headerProtectionKey.isNotBlank() ||
            contentPaddingAddition.isNotBlank() ||
            s3 != null || s4 != null ||
            randomTrailers != null || disableCookies != null
}

object AwgConfigParser {

    fun isAwgConfig(raw: String): Boolean {
        val text = raw.trim()
        if (text.isEmpty()) return false
        val hasInterface = text.contains("[Interface]", ignoreCase = true)
        val hasPeer = text.contains("[Peer]", ignoreCase = true)
        val hasKeys = text.contains("PrivateKey", ignoreCase = true) &&
            text.contains("PublicKey", ignoreCase = true)
        return hasInterface && hasPeer && hasKeys
    }

    fun parse(raw: String): AwgParsedConfig? {
        if (!isAwgConfig(raw)) return null
        var section = ""

        var privateKey = ""
        val addresses = mutableListOf<String>()
        val dns = mutableListOf<String>()
        var mtu = 1280
        var jc: Int? = null
        var jmin: Int? = null
        var jmax: Int? = null
        var s1: Int? = null
        var s2: Int? = null
        var s3: Int? = null
        var s4: Int? = null
        var h1: String? = null
        var h2: String? = null
        var h3: String? = null
        var h4: String? = null
        var i1: String? = null
        var i2: String? = null
        var i3: String? = null
        var i4: String? = null
        var i5: String? = null
        var headerProtectionKey = ""
        var contentPaddingAddition = ""
        var rekeyAfterTime = ""
        var rekeyTimeout = ""
        var rejectAfterTime = ""
        var keepaliveTimeout = ""
        var maxHandshakeAttempts = ""
        var randomTrailers: Boolean? = null
        var disableCookies: Boolean? = null

        var publicKey = ""
        var presharedKey = ""
        val allowedIps = mutableListOf<String>()
        var endpointHost = ""
        var endpointPort = 51820
        var persistentKeepalive: Int? = null

        val normalized = raw.removePrefix("\uFEFF")
        for (rawLine in normalized.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) continue
            if (line.startsWith("[") && line.endsWith("]")) {
                section = line.substring(1, line.length - 1).trim().lowercase()
                continue
            }
            val eq = line.indexOf('=')
            if (eq <= 0) continue
            val key = line.substring(0, eq).trim().lowercase()
            val rawVal = line.substring(eq + 1).trim()
            val value = stripInlineComment(rawVal)
            if (value.isEmpty()) continue

            when (section) {
                "interface" -> when (key) {
                    "privatekey" -> privateKey = value
                    "address" -> value.split(",").map { it.trim() }.filter { it.isNotEmpty() }.forEach { addresses.add(it) }
                    "dns" -> value.split(",").map { it.trim() }.filter { it.isNotEmpty() }.forEach { dns.add(it) }
                    "mtu" -> value.toIntOrNull()?.let { if (it in 576..65535) mtu = it }
                    "jc" -> jc = value.toIntOrNull()
                    "jmin" -> jmin = value.toIntOrNull()
                    "jmax" -> jmax = value.toIntOrNull()
                    "s1" -> s1 = value.toIntOrNull()
                    "s2" -> s2 = value.toIntOrNull()
                    "s3" -> s3 = value.toIntOrNull()
                    "s4" -> s4 = value.toIntOrNull()
                    "h1" -> h1 = value
                    "h2" -> h2 = value
                    "h3" -> h3 = value
                    "h4" -> h4 = value
                    "i1" -> i1 = value
                    "i2" -> i2 = value
                    "i3" -> i3 = value
                    "i4" -> i4 = value
                    "i5" -> i5 = value
                    "headerprotectionkey", "header_protection_key" -> headerProtectionKey = value
                    "contentpaddingaddition", "content_padding_addition" -> contentPaddingAddition = value
                    "rekeyaftertime", "rekey_after_time" -> rekeyAfterTime = value
                    "rekeytimeout", "rekey_timeout" -> rekeyTimeout = value
                    "rejectaftertime", "reject_after_time" -> rejectAfterTime = value
                    "keepalivetimeout", "keepalive_timeout" -> keepaliveTimeout = value
                    "maxhandshakeattempts", "max_handshake_attempts" -> maxHandshakeAttempts = value
                    "randomtrailers", "random_trailers" -> randomTrailers = parseBool(value)
                    "disablecookies", "disable_cookies" -> disableCookies = parseBool(value)
                }
                "peer" -> when (key) {
                    "publickey" -> publicKey = value
                    "presharedkey" -> presharedKey = value
                    "allowedips" -> value.split(",").map { it.trim() }.filter { it.isNotEmpty() }.forEach { allowedIps.add(it) }
                    "endpoint" -> {
                        val (h, p) = splitEndpoint(value)
                        endpointHost = h
                        endpointPort = p
                    }
                    "persistentkeepalive" -> persistentKeepalive = value.toIntOrNull()
                }
            }
        }

        if (privateKey.isBlank() || publicKey.isBlank() || endpointHost.isBlank()) return null

        return AwgParsedConfig(
            privateKey = privateKey,
            addresses = addresses,
            dns = dns,
            mtu = mtu,
            jc = jc, jmin = jmin, jmax = jmax,
            s1 = s1, s2 = s2, s3 = s3, s4 = s4,
            h1 = h1, h2 = h2, h3 = h3, h4 = h4,
            i1 = i1, i2 = i2, i3 = i3, i4 = i4, i5 = i5,
            headerProtectionKey = headerProtectionKey,
            contentPaddingAddition = contentPaddingAddition,
            rekeyAfterTime = rekeyAfterTime,
            rekeyTimeout = rekeyTimeout,
            rejectAfterTime = rejectAfterTime,
            keepaliveTimeout = keepaliveTimeout,
            maxHandshakeAttempts = maxHandshakeAttempts,
            randomTrailers = randomTrailers,
            disableCookies = disableCookies,
            publicKey = publicKey,
            presharedKey = presharedKey,
            allowedIps = allowedIps,
            endpointHost = endpointHost,
            endpointPort = endpointPort,
            persistentKeepalive = persistentKeepalive
        )
    }

    fun toProfile(raw: String, suggestedName: String = ""): VlessProfile? {
        val parsed = parse(raw) ?: return null
        val protoLabel = if (parsed.isAwg31) "AWG 3.1" else "AWG"
        val name = suggestedName.trim().ifBlank { "AmneziaWG · " + parsed.endpointHost }
        return VlessProfile(
            id = "awg-" + (parsed.endpointHost + ":" + parsed.endpointPort + ":" + parsed.publicKey).hashCode().toUInt().toString(16),
            name = name,
            address = parsed.endpointHost,
            port = parsed.endpointPort,
            uuid = "",
            security = protoLabel,
            network = "udp",
            publicKey = parsed.publicKey,
            protocol = "awg",
            rawAwgConfig = raw.trim()
        )
    }

    private fun stripInlineComment(v: String): String {
        val spIdx = v.indexOf(" #")
        val tbIdx = v.indexOf("\t#")
        val cut = when {
            spIdx >= 0 && tbIdx >= 0 -> minOf(spIdx, tbIdx)
            spIdx >= 0 -> spIdx
            tbIdx >= 0 -> tbIdx
            else -> -1
        }
        return if (cut >= 0) v.substring(0, cut).trim() else v
    }

    private fun parseBool(v: String): Boolean? {
        return when (v.trim().lowercase()) {
            "on", "true", "1", "yes" -> true
            "off", "false", "0", "no" -> false
            else -> null
        }
    }

    private fun splitEndpoint(raw: String): Pair<String, Int> {
        val s = raw.trim()
        if (s.startsWith("[")) {
            val end = s.indexOf(']')
            if (end > 1) {
                val host = s.substring(1, end)
                val port = s.substring(end + 1).removePrefix(":").toIntOrNull() ?: 51820
                return host to port
            }
        }
        val colon = s.lastIndexOf(':')
        if (colon > 0) {
            val host = s.substring(0, colon).trim()
            val port = s.substring(colon + 1).trim().toIntOrNull() ?: 51820
            return host to port
        }
        return s to 51820
    }
}
