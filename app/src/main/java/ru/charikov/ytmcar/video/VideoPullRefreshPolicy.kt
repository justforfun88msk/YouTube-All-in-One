package ru.charikov.ytmcar.video

enum class VideoSubTab {
    HOME, SUBSCRIPTIONS, HISTORY, PLAYLISTS, SEARCH;

    companion object {
        fun fromSectionId(id: String): VideoSubTab = when (id) {
            "home" -> HOME
            "subs" -> SUBSCRIPTIONS
            "history" -> HISTORY
            "playlists" -> PLAYLISTS
            "search" -> SEARCH
            else -> SEARCH
        }
    }
}

/** Pull-to-refresh is allowed ONLY on Video -> Главная, with no inline player and no channel/playlist drill-down. */
object VideoPullRefreshPolicy {
    fun isEnabled(subTab: VideoSubTab, isInlinePlayerOpen: Boolean, isChannelView: Boolean): Boolean =
        subTab == VideoSubTab.HOME && !isInlinePlayerOpen && !isChannelView

    /** A refresh always starts from a clean slate: no continuation and no previously seen video ids. */
    data class RefreshReset(val continuation: String?, val seenVideoIds: Set<String>)

    fun resetForRefresh(): RefreshReset = RefreshReset(continuation = null, seenVideoIds = emptySet())
}
