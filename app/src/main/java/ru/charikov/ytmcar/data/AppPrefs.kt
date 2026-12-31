package ru.charikov.ytmcar.data

import android.content.Context
import android.content.SharedPreferences
import ru.charikov.ytmcar.media.EqPreset
import ru.charikov.ytmcar.media.NavigatorAudioMode
import ru.charikov.ytmcar.vless.VlessMode
import ru.charikov.ytmcar.vless.VpnProtocol
import ru.charikov.ytmcar.vless.filterProfilesForProtocol
import ru.charikov.ytmcar.vless.VlessProfile
import ru.charikov.ytmcar.video.VideoQuality
import ru.charikov.ytmcar.video.VideoAudioLanguage
import ru.charikov.ytmcar.ytm.YtmTrack

class AppPrefs(context: Context) {
    private val sp: SharedPreferences = context.getSharedPreferences("ytm_car_prefs", Context.MODE_PRIVATE)

    var skinIndex: Int
        get() = sp.getInt("skin_index", 0)
        set(v) = sp.edit().putInt("skin_index", v).apply()

    var uiScale: Int
        get() = sp.getInt("ui_scale", 100)
        set(v) = sp.edit().putInt("ui_scale", v.coerceIn(85, 125)).apply()

    var vlessMode: VlessMode
        get() = VlessMode.fromId(sp.getString("vless_mode", VlessMode.APP_ONLY.id))
        set(v) = sp.edit().putString("vless_mode", v.id).apply()

    var vlessSubscriptionUrl: String
        get() = sp.getString("vless_sub_url", "") ?: ""
        set(v) = sp.edit().putString("vless_sub_url", v).apply()

    var vlessProfiles: List<VlessProfile>
        get() = VlessProfile.listFromJson(sp.getString("vless_profiles", null))
        set(v) = sp.edit().putString("vless_profiles", VlessProfile.listToJson(v)).apply()

    var vpnProtocol: VpnProtocol
        get() = VpnProtocol.fromId(sp.getString("vpn_protocol", VpnProtocol.VLESS.id))
        set(v) = sp.edit().putString("vpn_protocol", v.id).apply()

    var selectedProfileIndex: Int
        get() = sp.getInt("vless_selected_idx", 0)
        set(v) = sp.edit().putInt("vless_selected_idx", v).apply()

    var selectedVlessIndex: Int
        get() = sp.getInt("vless_selected_vless_idx", 0)
        set(v) = sp.edit().putInt("vless_selected_vless_idx", v).apply()

    var selectedAwgIndex: Int
        get() = sp.getInt("vless_selected_awg_idx", 0)
        set(v) = sp.edit().putInt("vless_selected_awg_idx", v).apply()

    fun profilesForProtocol(protocol: VpnProtocol = vpnProtocol): List<VlessProfile> =
        filterProfilesForProtocol(vlessProfiles, protocol)

    fun selectedIndexForProtocol(protocol: VpnProtocol = vpnProtocol): Int =
        if (protocol == VpnProtocol.AWG) selectedAwgIndex else selectedVlessIndex

    fun setSelectedIndexForProtocol(index: Int, protocol: VpnProtocol = vpnProtocol) {
        if (protocol == VpnProtocol.AWG) selectedAwgIndex = index else selectedVlessIndex = index
    }

    fun activeProfileForProtocol(protocol: VpnProtocol = vpnProtocol): VlessProfile? {
        val list = profilesForProtocol(protocol)
        if (list.isEmpty()) return null
        val idx = selectedIndexForProtocol(protocol).coerceIn(0, list.lastIndex)
        return list[idx]
    }

    var autoStartMusic: Boolean
        get() = sp.getBoolean("auto_start_music", false)
        set(v) = sp.edit().putBoolean("auto_start_music", v).apply()

    var autoradioEnabled: Boolean
        get() = sp.getBoolean("autoradio", true)
        set(v) = sp.edit().putBoolean("autoradio", v).apply()

    var ytmCookies: String
        get() = sp.getString("ytm_cookies", "") ?: ""
        set(v) = sp.edit().putString("ytm_cookies", v).apply()

    /** Set when an account is connected over a guest-era queue; «Мои треки» then opens the liked library. */
    var guestQueueAwaitingAccount: Boolean
        get() = sp.getBoolean("guest_queue_awaiting_account", false)
        set(v) = sp.edit().putBoolean("guest_queue_awaiting_account", v).apply()

    var ytmOAuthToken: String
        get() = sp.getString("ytm_oauth_token", "") ?: ""
        set(v) = sp.edit().putString("ytm_oauth_token", v).apply()

    var ytmRefreshToken: String
        get() = sp.getString("ytm_refresh_token", "") ?: ""
        set(v) = sp.edit().putString("ytm_refresh_token", v).apply()

    var ytmTokenExpiresAtMs: Long
        get() = sp.getLong("ytm_token_expires_at", 0L)
        set(v) = sp.edit().putLong("ytm_token_expires_at", v).apply()

    var ytmOAuthClientId: String
        get() = sp.getString("ytm_oauth_cid", "") ?: ""
        set(v) = sp.edit().putString("ytm_oauth_cid", v).apply()

    var ytmOAuthClientSecret: String
        get() = sp.getString("ytm_oauth_csec", "") ?: ""
        set(v) = sp.edit().putString("ytm_oauth_csec", v).apply()

    var savedQueue: List<YtmTrack>
        get() = YtmTrack.listFromJson(sp.getString("saved_queue", null))
        set(v) = sp.edit().putString("saved_queue", YtmTrack.listToJson(v)).apply()

    var lastTrackIndex: Int
        get() = sp.getInt("last_track_idx", 0)
        set(v) = sp.edit().putInt("last_track_idx", v).apply()

    var likedTracks: List<YtmTrack>
        get() = YtmTrack.listFromJson(sp.getString("liked_tracks", null))
        set(v) = sp.edit().putString("liked_tracks", YtmTrack.listToJson(v)).apply()

    var historyTracks: List<YtmTrack>
        get() = YtmTrack.listFromJson(sp.getString("history_tracks", null))
        set(v) = sp.edit().putString("history_tracks", YtmTrack.listToJson(v)).apply()

    var videoQuality: VideoQuality
        get() = VideoQuality.fromId(sp.getString("video_quality", VideoQuality.DEFAULT.id))
        set(v) = sp.edit().putString("video_quality", v.id).apply()

    // 0: not started, 1..4: resumable step, 5: completed. One atomic value.
    var setupWizardStep: Int
        get() = sp.getInt("setup_wizard_step", 0).coerceIn(0, 5)
        set(v) = sp.edit().putInt("setup_wizard_step", v.coerceIn(0, 5)).apply()

    var videoAudioLanguage: VideoAudioLanguage
        get() = VideoAudioLanguage.fromId(sp.getString("video_audio_language", null))
        set(v) = sp.edit().putString("video_audio_language", v.id).apply()

    var videoPlaybackSpeed: Float
        get() = sp.getFloat("video_playback_speed", 1.0f).coerceIn(0.5f, 2.5f)
        set(v) = sp.edit().putFloat("video_playback_speed", v.coerceIn(0.5f, 2.5f)).apply()

    var newReleasesCacheJson: String
        get() = sp.getString("new_releases_cache_json", "") ?: ""
        set(v) = sp.edit().putString("new_releases_cache_json", v).apply()

    var videoProgressJson: String
        get() = sp.getString("video_progress_json", "") ?: ""
        set(v) = sp.edit().putString("video_progress_json", v).apply()

    var vpnAutoFailover: Boolean
        get() = sp.getBoolean("vpn_auto_failover", true)
        set(v) = sp.edit().putBoolean("vpn_auto_failover", v).apply()

    var vpnWasEnabled: Boolean
        get() = sp.getBoolean("vpn_was_enabled", false)
        set(v) = sp.edit().putBoolean("vpn_was_enabled", v).apply()

    var loudnessNormalizationEnabled: Boolean
        get() = sp.getBoolean("loudness_norm_enabled", true)
        set(v) = sp.edit().putBoolean("loudness_norm_enabled", v).apply()

    var navigatorAudioMode: NavigatorAudioMode
        get() = NavigatorAudioMode.fromId(sp.getString("navigator_audio_mode", NavigatorAudioMode.IGNORE.id))
        set(v) = sp.edit().putString("navigator_audio_mode", v.id).apply()

    var eqEnabled: Boolean
        get() = sp.getBoolean("eq_enabled", false)
        set(v) = sp.edit().putBoolean("eq_enabled", v).apply()

    var eqPresetId: String
        get() = sp.getString("eq_preset_id", EqPreset.FLAT.id) ?: EqPreset.FLAT.id
        set(v) = sp.edit().putString("eq_preset_id", v).apply()

    var eqCustomBandsMb: List<Int>
        get() = EqPreset.decodeBands(sp.getString("eq_custom_bands_mb", null))
        set(v) = sp.edit().putString("eq_custom_bands_mb", EqPreset.encodeBands(v)).apply()

    fun activeEqBandsMb(): List<Int> {
        val preset = EqPreset.fromId(eqPresetId)
        return if (preset == EqPreset.CUSTOM) eqCustomBandsMb else preset.bandsMb
    }

    var sessionRestoreJson: String
        get() = sp.getString("session_restore_json", "") ?: ""
        set(v) = sp.edit().putString("session_restore_json", v).apply()

    var searchHistory: List<String>
        get() = sp.getString("search_history", "кино|synthwave|ночной драйв")
            ?.split("|")?.filter { it.isNotBlank() } ?: emptyList()
        set(v) = sp.edit().putString("search_history", v.distinct().take(8).joinToString("|")).apply()
}
