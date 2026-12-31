package ru.charikov.ytmcar.vless

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.util.Base64
import java.util.UUID

object VlessParser {

    fun parsePayload(rawInput: String): List<VlessProfile> {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return emptyList()

        if (trimmed.startsWith("[")) {
            return parseXrayJsonArray(trimmed)
        }
        if (trimmed.startsWith("{")) {
            return try {
                parseSingleXrayJson(JSONObject(trimmed), 0)?.let { listOf(it) } ?: emptyList()
            } catch (_: Exception) {
                emptyList()
            }
        }
        val text = if (trimmed.contains("vless://", ignoreCase = true)) {
            trimmed
        } else {
            decodeBase64Safe(trimmed) ?: trimmed
        }
        return text.lines()
            .map { it.trim() }
            .filter { it.startsWith("vless://", ignoreCase = true) }
            .mapNotNull { parseVlessUri(it) }
    }

    fun parseVlessUri(uriStr: String): VlessProfile? {
        return try {
            val cleaned = uriStr.trim()
            if (!cleaned.startsWith("vless://", ignoreCase = true)) return null
            val withoutScheme = cleaned.substring(8)
            val hashIdx = withoutScheme.indexOf('#')
            val mainPart = if (hashIdx >= 0) withoutScheme.substring(0, hashIdx) else withoutScheme
            val remark = if (hashIdx >= 0) urlDecode(withoutScheme.substring(hashIdx + 1)).ifBlank { "VLESS" } else "VLESS"

            val queryIdx = mainPart.indexOf('?')
            val authority = if (queryIdx >= 0) mainPart.substring(0, queryIdx) else mainPart
            val queryStr = if (queryIdx >= 0) mainPart.substring(queryIdx + 1) else ""

            val atIdx = authority.lastIndexOf('@')
            if (atIdx <= 0) return null
            val uuid = authority.substring(0, atIdx)
            val hostPort = authority.substring(atIdx + 1)

            val host: String
            val port: Int
            if (hostPort.startsWith("[")) {
                val close = hostPort.indexOf(']')
                host = hostPort.substring(1, close)
                port = hostPort.substring(close + 2).toIntOrNull() ?: 443
            } else {
                val colon = hostPort.lastIndexOf(':')
                if (colon <= 0) return null
                host = hostPort.substring(0, colon)
                port = hostPort.substring(colon + 1).toIntOrNull() ?: 443
            }

            val params = parseQuery(queryStr)
            VlessProfile(
                id = UUID.randomUUID().toString(),
                name = remark,
                address = host,
                port = port,
                uuid = uuid,
                security = params["security"] ?: "none",
                network = params["type"] ?: "tcp",
                flow = params["flow"] ?: "",
                sni = params["sni"] ?: params["servername"] ?: "",
                fingerprint = params["fp"] ?: "chrome",
                publicKey = params["pbk"] ?: "",
                shortId = params["sid"] ?: "",
                spiderX = params["spx"] ?: "",
                alpn = params["alpn"] ?: "",
                path = params["path"] ?: "",
                host = params["host"] ?: "",
                serviceName = params["serviceName"] ?: "",
                rawUri = cleaned
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun parseXrayJsonArray(raw: String): List<VlessProfile> {
        return try {
            val arr = JSONArray(raw)
            val result = mutableListOf<VlessProfile>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                parseSingleXrayJson(obj, i)?.let { result.add(it) }
            }
            result
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun parseSingleXrayJson(obj: JSONObject, index: Int): VlessProfile? {
        val outbounds = obj.optJSONArray("outbounds") ?: return null
        var vlessOut: JSONObject? = null
        for (i in 0 until outbounds.length()) {
            val o = outbounds.optJSONObject(i) ?: continue
            if (o.optString("protocol").equals("vless", ignoreCase = true)) {
                vlessOut = o
                break
            }
        }
        val out = vlessOut ?: outbounds.optJSONObject(0) ?: return null
        val settings = out.optJSONObject("settings")
        val vnext = settings?.optJSONArray("vnext")?.optJSONObject(0)
        val user = vnext?.optJSONArray("users")?.optJSONObject(0)

        val address = vnext?.optString("address")?.ifBlank { null } ?: settings?.optString("address").orEmpty()
        val port = vnext?.optInt("port", 443) ?: settings?.optInt("port", 443) ?: 443
        val uuid = user?.optString("id")?.ifBlank { null } ?: settings?.optString("id").orEmpty()
        val flow = user?.optString("flow")?.ifBlank { null } ?: settings?.optString("flow").orEmpty()
        if (address.isBlank() || uuid.isBlank()) return null

        val stream = out.optJSONObject("streamSettings")
        val reality = stream?.optJSONObject("realitySettings")
        val tls = stream?.optJSONObject("tlsSettings")
        val ws = stream?.optJSONObject("wsSettings")
        val grpc = stream?.optJSONObject("grpcSettings")

        val remarks = obj.optString("remarks").ifBlank { "Сервер #" + (index + 1) }
        return VlessProfile(
            id = UUID.randomUUID().toString(),
            name = remarks,
            address = address,
            port = port,
            uuid = uuid,
            security = stream?.optString("security", "none") ?: "none",
            network = stream?.optString("network", "tcp") ?: "tcp",
            flow = flow,
            sni = reality?.optString("serverName") ?: tls?.optString("serverName") ?: "",
            fingerprint = reality?.optString("fingerprint") ?: tls?.optString("fingerprint") ?: "chrome",
            publicKey = reality?.optString("publicKey")?.ifBlank { null } ?: reality?.optString("password").orEmpty(),
            shortId = reality?.optString("shortId") ?: "",
            spiderX = reality?.optString("spiderX") ?: "",
            path = ws?.optString("path") ?: "",
            host = ws?.optJSONObject("headers")?.optString("Host") ?: "",
            serviceName = grpc?.optString("serviceName") ?: ""
        )
    }

    /**
     * Generates Xray-core v26+ compatible JSON config with flat VLESS outbound settings
     * and local SOCKS5 + HTTP inbounds.
     */
    fun generateXrayConfig(profile: VlessProfile, socksPort: Int = 10808, httpPort: Int = 10809): String {
        val inbounds = JSONArray().apply {
            put(JSONObject().apply {
                put("tag", "socks-in")
                put("listen", "127.0.0.1")
                put("port", socksPort)
                put("protocol", "socks")
                put("settings", JSONObject().apply {
                    put("auth", "noauth")
                    put("udp", true)
                })
                put("sniffing", JSONObject().apply {
                    put("enabled", true)
                    put("destOverride", JSONArray().put("http").put("tls").put("quic"))
                })
            })
            put(JSONObject().apply {
                put("tag", "http-in")
                put("listen", "127.0.0.1")
                put("port", httpPort)
                put("protocol", "http")
            })
        }

        val vlessSettings = JSONObject().apply {
            put("address", profile.address)
            put("port", profile.port)
            put("id", profile.uuid)
            put("encryption", "none")
            if (profile.flow.isNotBlank()) put("flow", profile.flow)
        }

        val streamSettings = JSONObject().apply {
            put("network", profile.network.ifBlank { "tcp" })
            put("security", profile.security.ifBlank { "none" })

            when (profile.security.lowercase()) {
                "reality" -> {
                    put("realitySettings", JSONObject().apply {
                        put("show", false)
                        put("fingerprint", profile.fingerprint.ifBlank { "chrome" })
                        if (profile.sni.isNotBlank()) put("serverName", profile.sni)
                        if (profile.publicKey.isNotBlank()) put("password", profile.publicKey)
                        put("shortId", profile.shortId)
                        put("spiderX", profile.spiderX.ifBlank { "/" })
                    })
                }
                "tls" -> {
                    put("tlsSettings", JSONObject().apply {
                        if (profile.sni.isNotBlank()) put("serverName", profile.sni)
                        if (profile.fingerprint.isNotBlank()) put("fingerprint", profile.fingerprint)
                        if (profile.alpn.isNotBlank()) {
                            val arr = JSONArray()
                            profile.alpn.split(",").map { it.trim() }.filter { it.isNotEmpty() }.forEach { arr.put(it) }
                            put("alpn", arr)
                        }
                    })
                }
            }

            when (profile.network.lowercase()) {
                "ws" -> {
                    put("wsSettings", JSONObject().apply {
                        put("path", profile.path.ifBlank { "/" })
                        if (profile.host.isNotBlank()) {
                            put("headers", JSONObject().put("Host", profile.host))
                        }
                    })
                }
                "grpc" -> {
                    put("grpcSettings", JSONObject().apply {
                        put("serviceName", profile.serviceName)
                    })
                }
                "httpupgrade" -> {
                    put("httpupgradeSettings", JSONObject().apply {
                        put("path", profile.path.ifBlank { "/" })
                        if (profile.host.isNotBlank()) put("host", profile.host)
                    })
                }
                "xhttp", "splithttp" -> {
                    put("xhttpSettings", JSONObject().apply {
                        put("path", profile.path.ifBlank { "/" })
                        if (profile.host.isNotBlank()) put("host", profile.host)
                    })
                }
            }
        }

        val proxyOutbound = JSONObject().apply {
            put("tag", "proxy")
            put("protocol", "vless")
            put("settings", vlessSettings)
            put("streamSettings", streamSettings)
        }
        val directOutbound = JSONObject().apply {
            put("tag", "direct")
            put("protocol", "freedom")
        }

        val config = JSONObject().apply {
            put("log", JSONObject().put("loglevel", "warning"))
            put("inbounds", inbounds)
            put("outbounds", JSONArray().put(proxyOutbound).put(directOutbound))
        }
        return config.toString(2)
    }

    private fun parseQuery(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()
        val map = mutableMapOf<String, String>()
        for (pair in query.split("&")) {
            val eq = pair.indexOf('=')
            if (eq > 0) {
                val k = urlDecode(pair.substring(0, eq))
                val v = urlDecode(pair.substring(eq + 1))
                map[k] = v
            }
        }
        return map
    }

    private fun urlDecode(s: String): String = try {
        URLDecoder.decode(s, "UTF-8")
    } catch (_: Exception) {
        s
    }

    private fun decodeBase64Safe(s: String): String? {
        val clean = s.replace("\\s+".toRegex(), "")
        return try {
            String(Base64.getDecoder().decode(clean), Charsets.UTF_8)
        } catch (_: Exception) {
            try {
                String(Base64.getUrlDecoder().decode(clean), Charsets.UTF_8)
            } catch (_: Exception) {
                null
            }
        }
    }
}
