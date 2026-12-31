package ru.charikov.ytmcar.vless

import org.json.JSONArray
import org.json.JSONObject

enum class VpnProtocol(val id: String, val label: String) {
    VLESS("vless", "VLESS"),
    AWG("awg", "AmneziaWG 3.1");

    companion object {
        fun fromId(id: String?): VpnProtocol = entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: VLESS
    }
}

fun filterProfilesForProtocol(profiles: List<VlessProfile>, protocol: VpnProtocol): List<VlessProfile> {
    return when (protocol) {
        VpnProtocol.AWG -> profiles.filter { it.isAwg() }
        VpnProtocol.VLESS -> profiles.filter { !it.isAwg() }
    }
}

enum class VlessMode(val id: String, val label: String) {
    APP_ONLY("app", "Только для этого приложения"),
    SYSTEM_VPN("system", "Для всей системы");

    companion object {
        fun fromId(id: String?): VlessMode = entries.firstOrNull { it.id == id } ?: APP_ONLY
    }
}

data class VlessProfile(
    val id: String,
    val name: String,
    val address: String,
    val port: Int,
    val uuid: String,
    val security: String,
    val network: String,
    val flow: String = "",
    val sni: String = "",
    val fingerprint: String = "chrome",
    val publicKey: String = "",
    val shortId: String = "",
    val spiderX: String = "",
    val alpn: String = "",
    val path: String = "",
    val host: String = "",
    val serviceName: String = "",
    val rawUri: String = "",
    val rawXrayJson: String = "",
    val protocol: String = "vless",
    val rawAwgConfig: String = ""
) {
    fun isAwg(): Boolean = protocol.equals("awg", ignoreCase = true)

    fun protocolBadge(): String = if (isAwg()) security.ifBlank { "AWG 3.1" } else "VLESS"

    fun summary(): String {
        if (isAwg()) {
            return protocolBadge() + " · UDP"
        }
        val sec = security.ifBlank { "none" }.uppercase()
        val net = network.ifBlank { "tcp" }.uppercase()
        return "$sec · $net"
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("address", address)
        put("port", port)
        put("uuid", uuid)
        put("security", security)
        put("network", network)
        put("flow", flow)
        put("sni", sni)
        put("fingerprint", fingerprint)
        put("publicKey", publicKey)
        put("shortId", shortId)
        put("spiderX", spiderX)
        put("alpn", alpn)
        put("path", path)
        put("host", host)
        put("serviceName", serviceName)
        put("rawUri", rawUri)
        put("rawXrayJson", rawXrayJson)
        put("protocol", protocol)
        put("rawAwgConfig", rawAwgConfig)
    }

    companion object {
        fun fromJson(o: JSONObject): VlessProfile = VlessProfile(
            id = o.optString("id"),
            name = o.optString("name", "Сервер"),
            address = o.optString("address"),
            port = o.optInt("port", 443),
            uuid = o.optString("uuid"),
            security = o.optString("security", "none"),
            network = o.optString("network", "tcp"),
            flow = o.optString("flow"),
            sni = o.optString("sni"),
            fingerprint = o.optString("fingerprint", "chrome"),
            publicKey = o.optString("publicKey"),
            shortId = o.optString("shortId"),
            spiderX = o.optString("spiderX"),
            alpn = o.optString("alpn"),
            path = o.optString("path"),
            host = o.optString("host"),
            serviceName = o.optString("serviceName"),
            rawUri = o.optString("rawUri"),
            rawXrayJson = o.optString("rawXrayJson"),
            protocol = o.optString("protocol", "vless"),
            rawAwgConfig = o.optString("rawAwgConfig")
        )

        fun listToJson(list: List<VlessProfile>): String {
            val arr = JSONArray()
            list.forEach { arr.put(it.toJson()) }
            return arr.toString()
        }

        fun listFromJson(json: String?): List<VlessProfile> {
            if (json.isNullOrBlank()) return emptyList()
            return try {
                val arr = JSONArray(json)
                (0 until arr.length()).map { fromJson(arr.getJSONObject(it)) }
            } catch (_: Exception) {
                emptyList()
            }
        }
    }
}
