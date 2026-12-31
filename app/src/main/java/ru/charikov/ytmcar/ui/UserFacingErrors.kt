package ru.charikov.ytmcar.ui

import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

enum class ErrorContext {
    GENERAL, MUSIC, VIDEO, SEARCH, LIBRARY, STREAM, OAUTH, VPN_CONNECT, VPN_IMPORT, COOKIES
}

enum class ErrorKind {
    LOGIN_REQUIRED, SESSION_EXPIRED, ANTI_BOT, STREAM, NETWORK, RATE_LIMIT, SERVER,
    OAUTH, VPN, COOKIES, UNKNOWN
}

data class UserFacingError(
    val kind: ErrorKind,
    val message: String,
    val hint: String,
    val requiresLogin: Boolean = false
) {
    /** Single-line form for toasts and status labels. */
    val fullText: String get() = message + ". " + hint
}

/** Keeps the complete multi-client stream failure so anti-bot signals are not lost to truncation. */
class StreamResolveException(summary: String, val details: List<String>) : IllegalStateException(summary)

/** Converts technical exceptions and HTTP codes into Russian messages with an actionable next step. */
object UserFacingErrors {
    const val LOGIN_CTA = "Войти в свой аккаунт"
    const val LOGIN_HINT = "Нажмите «Войти в свой аккаунт» или откройте «Настройки» → вход через код на google.com/device"
    const val NETWORK_HINT = "Проверьте интернет или переключите VPN-сервер в «Настройках»"
    const val STREAM_HINT = "Попробуйте другой трек/ролик, переключите VPN-сервер или войдите в аккаунт"
    const val ANTI_BOT_HINT = "Войдите в свой аккаунт в «Настройках» или переключите VPN-сервер"

    private val HTTP_CODE = Regex("(?:http|status|code|response code|connect)[^0-9a-z]{0,4}(?:code[^0-9]{0,3})?([1-5][0-9]{2})(?![0-9])")

    fun from(error: Throwable?, context: ErrorContext = ErrorContext.GENERAL, loggedIn: Boolean = false): UserFacingError {
        val parts = ArrayList<String>()
        var networkType = false
        var cur = error
        var depth = 0
        while (cur != null && depth < 8) {
            parts.add(cur.javaClass.simpleName)
            cur.message?.let { parts.add(it) }
            if (cur is StreamResolveException) parts.addAll(cur.details)
            if (isNetworkType(cur)) networkType = true
            else if (cur is IOException && cur.message.isNullOrBlank()) networkType = true
            val next = cur.cause
            cur = if (next === cur) null else next
            depth++
        }
        return classify(parts.joinToString(" | "), context, loggedIn, networkType)
    }

    fun fromMessage(raw: String?, context: ErrorContext = ErrorContext.GENERAL, loggedIn: Boolean = false): UserFacingError =
        classify(raw.orEmpty(), context, loggedIn, false)

    fun fromHttp(code: Int, context: ErrorContext = ErrorContext.GENERAL, loggedIn: Boolean = false): UserFacingError =
        classify("HTTP " + code, context, loggedIn, false)

    fun loginRequired(loggedIn: Boolean = false): UserFacingError =
        if (loggedIn) UserFacingError(
            ErrorKind.SESSION_EXPIRED, "Сессия YouTube истекла",
            LOGIN_HINT + ". Если аккаунт уже подключён, нажмите «Войти заново»", true
        ) else UserFacingError(ErrorKind.LOGIN_REQUIRED, "Нужен вход в аккаунт YouTube", LOGIN_HINT, true)

    fun antiBot(loggedIn: Boolean = false): UserFacingError =
        if (loggedIn) UserFacingError(
            ErrorKind.ANTI_BOT, "YouTube не подтвердил текущую сессию",
            "Аккаунт сохранён в приложении, но YouTube требует подтверждение. Проверьте вход штатным способом YouTube", true
        ) else UserFacingError(ErrorKind.ANTI_BOT, "YouTube запросил подтверждение аккаунта (антибот)", ANTI_BOT_HINT, true)

    fun stream(): UserFacingError = UserFacingError(ErrorKind.STREAM, "Не удалось открыть поток", STREAM_HINT)

    fun network(): UserFacingError =
        UserFacingError(ErrorKind.NETWORK, "Нет стабильного соединения с YouTube", NETWORK_HINT)

    fun vpnImport(raw: String = "invalid_config"): UserFacingError = fromMessage(raw, ErrorContext.VPN_IMPORT)

    private fun isNetworkType(t: Throwable): Boolean =
        t is SocketTimeoutException || t is UnknownHostException || t is ConnectException ||
            t is SSLException || t is SocketException || t is NoRouteToHostException ||
            t is EOFException || t is InterruptedIOException ||
            t is kotlinx.coroutines.TimeoutCancellationException ||
            t.javaClass.simpleName == "StreamResetException" ||
            t.javaClass.simpleName == "ConnectionShutdownException"

    private fun has(s: String, vararg needles: String): Boolean = needles.any { s.contains(it) }

    private fun classify(raw: String, context: ErrorContext, loggedIn: Boolean, networkType: Boolean): UserFacingError {
        val s = raw.lowercase().replace('’', '\'')
        val codes = HTTP_CODE.findAll(s).mapNotNull { it.groupValues[1].toIntOrNull() }.toSet()
        val isNetwork = networkType || codes.any { it in 502..504 } || has(s,
            "sockettimeout", "timeout", "timed out", "таймаут", "unknownhost", "unable to resolve host",
            "connectexception", "failed to connect", "connection refused", "connection reset", "connection abort",
            "ssl", "handshake", "certificate", "proxy", "прокси", "connect: 5", "connect 5", "for connect",
            "network", "сеть", "сетевая", "unreachable", "broken pipe", "unexpected end of stream",
            "stream was reset", "eofexception", "socketexception", "noroutetohost", "io_network",
            "error_code_io_unspecified", "error_code_io_network", "нет доступа к youtube"
        )

        when (context) {
            ErrorContext.VPN_IMPORT -> return vpnImportError(s, codes, isNetwork)
            ErrorContext.VPN_CONNECT -> return vpnConnectError(s)
            ErrorContext.OAUTH -> return oauthError(s, codes, isNetwork)
            ErrorContext.COOKIES -> return UserFacingError(
                ErrorKind.COOKIES, "Не удалось подключить аккаунт по cookies",
                "Проверьте, что файл cookies.txt выгружен из браузера после входа в YouTube, или войдите по коду через «Получить код»"
            )
            else -> Unit
        }

        if (has(s, "login_required", "not a bot", "sign in to confirm", "confirm you're", "антибот",
                "подтвердите, что вы не", "войдите в аккаунт, чтобы подтвердить", "не бот")) return antiBot(loggedIn)

        if (401 in codes || has(s, "unauthorized", "unauthenticated", "invalid_grant", "invalid_token",
                "expired token", "token expired", "token_expired", "missing token", "no oauth", "missing oauth",
                "oauth token", "refresh_failed", "access token")) return loginRequired(loggedIn)

        if (429 in codes || has(s, "too many requests", "resource_exhausted")) return UserFacingError(
            ErrorKind.RATE_LIMIT, "YouTube временно ограничил запросы",
            "Подождите минуту и повторите или переключите VPN-сервер в «Настройках»"
        )

        if (isNetwork) {
            // A single timed-out fallback client must not hide a real stream rejection.
            val streamRejected = context == ErrorContext.STREAM && (403 in codes || 410 in codes || s.contains("unplayable"))
            if (!streamRejected) return network()
        }

        if (403 in codes || 410 in codes || has(s, "unplayable", "no playable formats", "forbidden",
                "не удалось получить аудиопоток", "не удалось получить видеопоток", "поток вернул",
                "error_code_io_bad_http_status", "error_code_decoding", "error_code_parsing", "error_code_decoder",
                "content_check_required", "age_check_required", "age_verification_required")) return stream()

        if (context == ErrorContext.STREAM) return stream()

        if (codes.any { it in 500..599 }) return UserFacingError(
            ErrorKind.SERVER, "YouTube временно недоступен",
            "Повторите попытку через минуту или переключите VPN-сервер в «Настройках»"
        )

        if (404 in codes) return UserFacingError(
            ErrorKind.UNKNOWN, "Запрошенный раздел или запись не найдены",
            "Выберите другой трек, ролик или раздел и повторите попытку"
        )

        if (s.contains("ioexception")) return network()

        val title = when (context) {
            ErrorContext.MUSIC -> "Не удалось загрузить музыку"
            ErrorContext.VIDEO -> "Не удалось загрузить видео"
            ErrorContext.SEARCH -> "Не удалось выполнить поиск"
            ErrorContext.LIBRARY -> "Не удалось загрузить медиатеку"
            else -> "Что-то пошло не так"
        }
        return UserFacingError(ErrorKind.UNKNOWN, title, "Повторите попытку. Если ошибка повторится, проверьте интернет или переключите VPN-сервер в «Настройках»")
    }

    private fun vpnImportError(s: String, codes: Set<Int>, isNetwork: Boolean): UserFacingError = when {
        has(s, "awg", "amnezia") -> UserFacingError(
            ErrorKind.VPN, "Не удалось распознать конфиг AmneziaWG",
            "Вставьте полный текст конфига с разделами [Interface] и [Peer] или выберите файл .conf"
        )
        has(s, "file_read") -> UserFacingError(
            ErrorKind.VPN, "Не удалось прочитать файл",
            "Выберите текстовый файл ещё раз или вставьте его содержимое вручную"
        )
        isNetwork || codes.isNotEmpty() || has(s, "subscription") -> UserFacingError(
            ErrorKind.VPN, "Не удалось загрузить подписку VPN",
            "Проверьте ссылку подписки и интернет, затем попробуйте снова или вставьте ссылку vless:// вручную"
        )
        else -> UserFacingError(
            ErrorKind.VPN, "Не удалось распознать конфиг VPN",
            "Вставьте полную ссылку vless://, адрес подписки https:// или текст конфига AmneziaWG"
        )
    }

    private fun vpnConnectError(s: String): UserFacingError = when {
        has(s, "permission", "разрешение") -> UserFacingError(
            ErrorKind.VPN, "Разрешение на VPN не выдано",
            "Включите VPN снова и подтвердите запрос Android или выберите режим «Только для этого приложения»"
        )
        has(s, "нативный модуль", "libxray", "libawg", "unsatisfiedlink") -> UserFacingError(
            ErrorKind.VPN, "Модуль VPN недоступен в этой сборке",
            "Установите версию приложения для архитектуры вашего устройства (arm64-v8a или armeabi-v7a)"
        )
        has(s, "reachability", "не отвечает") -> UserFacingError(
            ErrorKind.VPN, "YouTube не отвечает через выбранный VPN-сервер",
            "Выберите другой VPN-сервер в «Настройках» и проверьте, что устройство подключено к интернету"
        )
        has(s, "отменён", "cancel") -> UserFacingError(
            ErrorKind.VPN, "Запуск VPN был отменён",
            "Нажмите «Включить» в разделе VPN в «Настройках», чтобы подключиться снова"
        )
        else -> UserFacingError(
            ErrorKind.VPN, "Не удалось подключить VPN",
            "Выберите другой VPN-сервер или заново импортируйте конфиг в «Настройках». Подробности есть в журнале VPN"
        )
    }

    private fun oauthError(s: String, codes: Set<Int>, isNetwork: Boolean): UserFacingError = when {
        has(s, "access_denied", "denied") -> UserFacingError(
            ErrorKind.OAUTH, "Вход в аккаунт был отклонён",
            "Нажмите «Получить код» и подтвердите доступ на телефоне"
        )
        has(s, "expired_token", "expired", "истёк", "истек") -> UserFacingError(
            ErrorKind.OAUTH, "Срок действия кода входа истёк",
            "Нажмите «Получить код» и введите новый код на google.com/device"
        )
        isNetwork || codes.any { it in 500..599 } -> UserFacingError(
            ErrorKind.OAUTH, "Не удалось связаться с сервером входа Google",
            NETWORK_HINT + ", затем нажмите «Получить код» ещё раз"
        )
        429 in codes || has(s, "slow_down", "rate") -> UserFacingError(
            ErrorKind.OAUTH, "Слишком много попыток входа",
            "Подождите минуту и нажмите «Получить код» снова"
        )
        else -> UserFacingError(
            ErrorKind.OAUTH, "Не удалось выполнить вход в аккаунт",
            "Нажмите «Получить код» и повторите вход на google.com/device. Если не помогает, переключите VPN-сервер"
        )
    }
}
