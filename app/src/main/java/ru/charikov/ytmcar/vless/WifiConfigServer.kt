package ru.charikov.ytmcar.vless

import android.util.Log
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.CopyOnWriteArraySet

class WifiConfigServer(
    private val port: Int = 8787,
    private val onVlessReceived: (String) -> Unit,
    private val onCookiesReceived: (String) -> Unit
) {
    private val lifecycleLock = Any()

    @Volatile
    private var running = false
    private var serverSocket: ServerSocket? = null
    private var executor: ExecutorService? = null

    /** Accepted client sockets still being served; closed by [stop] so blocked reads abort. */
    private val activeSockets = CopyOnWriteArraySet<Socket>()

    @Volatile
    var sessionToken: String = generateToken()
        private set

    fun isRunning(): Boolean = running

    fun boundPort(): Int = serverSocket?.localPort ?: port

    fun start(): Boolean {
        synchronized(lifecycleLock) {
            if (running) return true
            sessionToken = generateToken()
            val ss = try {
                ServerSocket(port)
            } catch (e: Exception) {
                running = false
                serverSocket = null
                Log.w("WifiConfigServer", "Failed to bind port $port: " + e.message)
                return false
            }
            val pool = Executors.newFixedThreadPool(MAX_WORKER_THREADS)
            serverSocket = ss
            executor = pool
            running = true
            Thread({
                try {
                    while (running) {
                        val client = try { ss.accept() } catch (_: Exception) { break }
                        val accepted = synchronized(lifecycleLock) {
                            if (!running || serverSocket !== ss) {
                                false
                            } else {
                                activeSockets.add(client)
                                true
                            }
                        }
                        if (!accepted) {
                            try { client.close() } catch (_: Exception) {}
                            continue
                        }
                        try {
                            pool.execute { handleClient(client) }
                        } catch (_: Exception) {
                            activeSockets.remove(client)
                            try { client.close() } catch (_: Exception) {}
                        }
                    }
                } catch (e: Exception) {
                    Log.w("WifiConfigServer", "Server stopped: " + e.message)
                } finally {
                    synchronized(lifecycleLock) {
                        running = false
                        if (serverSocket === ss) serverSocket = null
                        try { ss.close() } catch (_: Exception) {}
                        if (executor === pool) {
                            executor = null
                            pool.shutdownNow()
                        }
                    }
                }
            }, "wifi-cfg-server").start()
            return true
        }
    }

    fun stop() {
        synchronized(lifecycleLock) {
            running = false
            // Revoke the session token: any request that slipped through can no longer validate.
            sessionToken = ""
            try { serverSocket?.close() } catch (_: Exception) {}
            serverSocket = null
            // Abort in-flight requests blocked in reads on already accepted sockets.
            for (s in activeSockets) {
                try { s.close() } catch (_: Exception) {}
            }
            activeSockets.clear()
            try { executor?.shutdownNow() } catch (_: Exception) {}
            executor = null
        }
    }

    internal fun activeSocketCount(): Int = activeSockets.size

    fun getLocalUrl(): String {
        val ip = getLocalIpAddress() ?: "192.168.43.1"
        return "http://" + ip + ":" + boundPort() + "/?t=" + sessionToken
    }

    /**
     * Delivers [payload] to [callback] only if the server is still running and [token] is still
     * the live session token. Checked under [lifecycleLock], which [stop] also holds, so a request
     * accepted before the QR dialog was dismissed can never apply settings after [stop].
     */
    private fun deliverIfSessionActive(token: String, payload: String, callback: (String) -> Unit): Boolean {
        synchronized(lifecycleLock) {
            if (!running || !isValidToken(token)) return false
            callback(payload)
            return true
        }
    }

    private fun handleClient(socket: Socket) {
        activeSockets.add(socket)
        try {
        socket.use { s ->
            try {
                if (!running) return
                s.soTimeout = SOCKET_TIMEOUT_MS
                val input = BufferedInputStream(s.getInputStream())
                val reqLine = readAsciiLine(input) ?: return
                val parts = reqLine.split(" ")
                val method = parts.getOrNull(0)?.uppercase() ?: "GET"
                val rawTarget = parts.getOrNull(1) ?: "/"
                val qIdx = rawTarget.indexOf('?')
                val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
                val query = if (qIdx >= 0) rawTarget.substring(qIdx + 1) else ""

                var contentLength = 0
                var headerCount = 0
                while (headerCount < 64) {
                    val line = readAsciiLine(input) ?: break
                    if (line.isEmpty()) break
                    headerCount++
                    if (line.startsWith("Content-Length:", ignoreCase = true)) {
                        contentLength = line.substringAfter(":").trim().toIntOrNull() ?: -1
                    }
                }

                if (method == "POST") {
                    if (contentLength <= 0 || contentLength > MAX_BODY_BYTES) {
                        sendResponse(
                            s,
                            if (contentLength > MAX_BODY_BYTES) "413 Payload Too Large" else "400 Bad Request",
                            pageHtml("Недопустимый размер запроса.", includeForms = false)
                        )
                        return
                    }
                    val bodyBytes = readExactBytes(input, contentLength)
                    if (bodyBytes == null) {
                        sendResponse(
                            s,
                            "400 Bad Request",
                            pageHtml("Неполное тело запроса (соединение прервано).", includeForms = false)
                        )
                        return
                    }
                    val body = String(bodyBytes, Charsets.UTF_8)
                    val form = parseForm(body)
                    val providedToken = form["t"]?.trim().orEmpty()
                    if (!isValidToken(providedToken)) {
                        sendResponse(
                            s,
                            "403 Forbidden",
                            pageHtml("Доступ запрещён: неверный или отсутствующий токен сессии. Отсканируйте QR-код заново.", includeForms = false)
                        )
                        return
                    }
                    val vless = form["vless"]?.trim().orEmpty()
                    val cookies = form["cookies"]?.trim().orEmpty()
                    if (path == "/vless" && vless.isNotEmpty()) {
                        if (!deliverIfSessionActive(providedToken, vless, onVlessReceived)) {
                            sendResponse(s, "403 Forbidden", pageHtml("Сессия передачи закрыта. Отсканируйте QR-код заново.", includeForms = false))
                            return
                        }
                        sendResponse(s, "200 OK", pageHtml("VPN-конфиг (VLESS / AmneziaWG) принят и передан в магнитолу!", includeForms = true))
                        return
                    }
                    if (path == "/cookies" && cookies.isNotEmpty()) {
                        if (!deliverIfSessionActive(providedToken, cookies, onCookiesReceived)) {
                            sendResponse(s, "403 Forbidden", pageHtml("Сессия передачи закрыта. Отсканируйте QR-код заново.", includeForms = false))
                            return
                        }
                        sendResponse(s, "200 OK", pageHtml("Cookies YouTube Music приняты магнитолой!", includeForms = true))
                        return
                    }
                    sendResponse(s, "200 OK", pageHtml("Пустые данные — ничего не передано.", includeForms = true))
                    return
                }

                val queryParams = parseForm(query)
                val queryToken = queryParams["t"]?.trim().orEmpty()
                if (!isValidToken(queryToken)) {
                    sendResponse(
                        s,
                        "403 Forbidden",
                        pageHtml("Доступ запрещён. Откройте страницу по QR-коду из настроек магнитолы.", includeForms = false)
                    )
                    return
                }
                sendResponse(s, "200 OK", pageHtml(null, includeForms = true))
            } catch (_: Exception) {}
        }
        } finally {
            activeSockets.remove(socket)
        }
    }

    private fun isValidToken(candidate: String): Boolean {
        val expected = sessionToken
        if (candidate.isEmpty() || expected.isEmpty()) return false
        return MessageDigest.isEqual(
            candidate.toByteArray(Charsets.UTF_8),
            expected.toByteArray(Charsets.UTF_8)
        )
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val out = ByteArrayOutputStream(128)
        var gotAny = false
        while (out.size() < MAX_HEADER_LINE_BYTES) {
            val b = input.read()
            if (b == -1) {
                return if (gotAny) out.toString(Charsets.ISO_8859_1.name()) else null
            }
            gotAny = true
            if (b == '\n'.code) break
            if (b != '\r'.code) out.write(b)
        }
        return out.toString(Charsets.ISO_8859_1.name())
    }

    private fun readExactBytes(input: BufferedInputStream, length: Int): ByteArray? {
        if (length < 0) return null
        val buf = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val n = input.read(buf, offset, length - offset)
            if (n <= 0) return null
            offset += n
        }
        return buf
    }

    private fun parseForm(body: String): Map<String, String> {
        val map = mutableMapOf<String, String>()
        if (body.isEmpty()) return map
        for (pair in body.split("&")) {
            val eq = pair.indexOf('=')
            if (eq > 0) {
                try {
                    val k = URLDecoder.decode(pair.substring(0, eq), "UTF-8")
                    val v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
                    map[k] = v
                } catch (_: Exception) {}
            }
        }
        return map
    }

    private fun sendResponse(socket: Socket, status: String, html: String) {
        val bytes = html.toByteArray(Charsets.UTF_8)
        val headers = "HTTP/1.1 " + status + "\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: " +
            bytes.size + "\r\nConnection: close\r\n\r\n"
        socket.getOutputStream().apply {
            write(headers.toByteArray(Charsets.UTF_8))
            write(bytes)
            flush()
        }
    }

    private fun pageHtml(status: String?, includeForms: Boolean): String {
        val okDiv = if (status != null) "<div class='ok'>" + status + "</div>" else ""
        val formsHtml = if (includeForms) {
            val tokenField = "<input type='hidden' name='t' value='" + sessionToken + "'>"
            "<div class='card'><b>1. Передать VLESS (ссылка, подписка или JSON)</b>" +
                "<form method='POST' action='/vless'>" + tokenField +
                "<textarea name='vless' placeholder='Вставьте vless://..., URL подписки https://... или JSON-конфиг'></textarea>" +
                "<button type='submit'>Отправить VLESS в магнитолу</button></form></div>" +
                "<div class='card'><b>2. Передать Cookies YouTube Music</b>" +
                "<form method='POST' action='/cookies'>" + tokenField +
                "<textarea name='cookies' placeholder='Вставьте содержимое cookies.txt или строку Cookie'></textarea>" +
                "<button type='submit'>Отправить Cookies в магнитолу</button></form></div>"
        } else {
            ""
        }
        return "<!DOCTYPE html><html lang='ru'><head><meta charset='utf-8'><meta name='viewport' content='width=device-width,initial-scale=1'>" +
            "<title>YouTube Music Авто · Передача настроек</title><style>" +
            "body{font-family:-apple-system,system-ui,sans-serif;background:#12161c;color:#edf2f7;margin:0;padding:18px;max-width:560px}" +
            "h1{font-size:20px;margin:0 0 12px;color:#19e3d4}" +
            ".card{background:#1c222b;border:1px solid #2d3748;border-radius:14px;padding:14px;margin-bottom:14px}" +
            "textarea{width:100%;box-sizing:border-box;min-height:90px;background:#11151b;color:#fff;border:1px solid #384456;border-radius:10px;padding:10px;font-size:14px}" +
            "button{margin-top:10px;width:100%;padding:12px;border:none;border-radius:10px;background:#19e3d4;color:#0b1215;font-weight:700;font-size:15px}" +
            ".ok{background:#123c33;border:1px solid #19e3d4;padding:12px;border-radius:10px;margin-bottom:14px}" +
            "</style></head><body><h1>YouTube Music Авто</h1>" + okDiv + formsHtml + "</body></html>"
    }

    companion object {
        private const val SOCKET_TIMEOUT_MS = 10_000
        private const val MAX_WORKER_THREADS = 4
        private const val MAX_BODY_BYTES = 256 * 1024
        private const val MAX_HEADER_LINE_BYTES = 8 * 1024

        private val secureRandom = SecureRandom()

        fun generateToken(): String {
            val bytes = ByteArray(16)
            secureRandom.nextBytes(bytes)
            val sb = StringBuilder(32)
            for (b in bytes) {
                sb.append(String.format("%02x", b.toInt() and 0xff))
            }
            return sb.toString()
        }

        fun getLocalIpAddress(): String? {
            return try {
                val ifaces = NetworkInterface.getNetworkInterfaces()
                while (ifaces.hasMoreElements()) {
                    val iface = ifaces.nextElement()
                    if (!iface.isUp || iface.isLoopback) continue
                    val addrs = iface.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            return addr.hostAddress
                        }
                    }
                }
                null
            } catch (_: Exception) {
                null
            }
        }
    }
}
