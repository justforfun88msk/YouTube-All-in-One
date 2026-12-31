package ru.charikov.ytmcar.ui

import ru.charikov.ytmcar.player.MusicOnlyFilter
import ru.charikov.ytmcar.player.MusicSourceMode
import ru.charikov.ytmcar.player.NewReleasesContentFilter
import ru.charikov.ytmcar.ytm.YtmTrack

data class AuthCtaRoute(val tab: String, val focusLoginBlock: Boolean, val offerRelogin: Boolean)

/** Pure rules for guest mode (no YouTube account) and the «Войти в свой аккаунт» routing. */
object GuestMode {
    const val MY_TRACKS_MESSAGE = "Раздел «Мои треки» доступен после входа в аккаунт YouTube"
    const val GUEST_PLAYER_HINT = "Гостевой режим: включите «Новинки» или «Волну» либо найдите музыку в «Поиске»."
    const val LIBRARY_NEW_RELEASES = "Новинки"

    val PUBLIC_WAVE_SEED_QUERIES = listOf(
        "The Weeknd Blinding Lights",
        "Dua Lipa Levitating",
        "Coldplay Viva La Vida",
        "Imagine Dragons Believer"
    )

    fun isLoggedIn(oauthToken: String?, cookies: String?): Boolean =
        !oauthToken.isNullOrBlank() || !cookies.isNullOrBlank()

    fun showPlayerLoginButton(oauthToken: String?, cookies: String?): Boolean = !isLoggedIn(oauthToken, cookies)

    fun loginRoute(hasOAuth: Boolean): AuthCtaRoute = AuthCtaRoute("settings", focusLoginBlock = true, offerRelogin = hasOAuth)

    fun initialLibraryTab(loggedIn: Boolean): String = if (loggedIn) "Понравившиеся" else LIBRARY_NEW_RELEASES

    fun libraryTabNeedsLogin(tab: String, loggedIn: Boolean): Boolean = !loggedIn && tab != LIBRARY_NEW_RELEASES

    fun libraryLoginMessage(tab: String): String = "Раздел «" + tab + "» доступен после входа в аккаунт YouTube"

    /** Video account sections use the TV OAuth API, so cookies alone are not enough. */
    fun videoSectionNeedsLogin(section: String, oauthToken: String?): Boolean =
        oauthToken.isNullOrBlank() && section in VIDEO_ACCOUNT_SECTIONS

    fun videoLoginMessage(section: String): String {
        val name = when (section) {
            "history" -> "«Историю»"
            "subs" -> "«Подписки»"
            "playlists" -> "«Плейлисты»"
            else -> "этот раздел"
        }
        return "Чтобы видеть " + name + ", войдите в аккаунт YouTube"
    }

    fun useGuestVideoHome(oauthToken: String?): Boolean = oauthToken.isNullOrBlank()

    /** In guest mode «Мои треки» is highlighted only while its sign-in card is shown. */
    fun myTracksHighlighted(mode: MusicSourceMode, loggedIn: Boolean, guestCardShown: Boolean): Boolean =
        if (loggedIn) mode == MusicSourceMode.LIBRARY else guestCardShown

    fun pickWaveSeed(candidates: List<YtmTrack>): YtmTrack? =
        candidates.firstOrNull { it.videoId.isNotBlank() && MusicOnlyFilter.isMusicTrack(it) && NewReleasesContentFilter.isAllowed(it) }

    private val VIDEO_ACCOUNT_SECTIONS = setOf("subs", "history", "playlists")
}
