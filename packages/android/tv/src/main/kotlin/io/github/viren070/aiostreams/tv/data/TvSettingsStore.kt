package io.github.viren070.aiostreams.tv.data

import android.content.Context
import android.content.SharedPreferences
import io.github.viren070.aiostreams.tv.player.NativePlaybackState

/**
 * Single device-local settings store for AIOStreams Custom 2 (never syncs hardware/TV settings
 * across laptop/phone devices). Shared by SettingsScreenView, NativePlayerController, and TvShellView.
 */
class TvSettingsStore internal constructor(
    private val prefs: SharedPreferences,
) {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
    )

    var engine: String
        get() = prefs.getString(KEY_ENGINE, NativePlaybackState.ENGINE_AUTO)
            ?.takeIf { it in ENGINES } ?: NativePlaybackState.ENGINE_AUTO
        set(value) {
            if (value in ENGINES) prefs.edit().putString(KEY_ENGINE, value).apply()
        }

    var frameRateMatch: Boolean
        get() = prefs.getBoolean(KEY_FRAME_RATE, false)
        set(value) = prefs.edit().putBoolean(KEY_FRAME_RATE, value).apply()

    var dolbyVision: Boolean
        get() = prefs.getBoolean(KEY_DOLBY_VISION, true)
        set(value) = prefs.edit().putBoolean(KEY_DOLBY_VISION, value).apply()

    var tunneling: Boolean
        get() = prefs.getBoolean(KEY_TUNNELING, false)
        set(value) = prefs.edit().putBoolean(KEY_TUNNELING, value).apply()

    /** `auto` (query HDMI), `always`, or `off`. */
    var passthroughMode: String
        get() = prefs.getString(KEY_PASSTHROUGH, PASSTHROUGH_AUTO)
            ?.takeIf { it in PASSTHROUGH_MODES } ?: PASSTHROUGH_AUTO
        set(value) {
            if (value in PASSTHROUGH_MODES) prefs.edit().putString(KEY_PASSTHROUGH, value).apply()
        }

    /** 0, 3, 6, 9, or 12 dB center-channel dialogue boost. */
    var dialogueBoost: Int
        get() = prefs.getInt(KEY_DIALOGUE_BOOST, 0).takeIf { it in DIALOGUE_BOOSTS } ?: 0
        set(value) {
            if (value in DIALOGUE_BOOSTS) prefs.edit().putInt(KEY_DIALOGUE_BOOST, value).apply()
        }

    var nightMode: Boolean
        get() = prefs.getBoolean(KEY_NIGHT_MODE, false)
        set(value) = prefs.edit().putBoolean(KEY_NIGHT_MODE, value).apply()

    var subtitleScale: Double
        get() = prefs.getFloat(KEY_SUBTITLE_SCALE, 1.0f).toDouble()
            .takeIf { it in SUBTITLE_SCALES } ?: 1.0
        set(value) {
            if (value in SUBTITLE_SCALES) prefs.edit().putFloat(KEY_SUBTITLE_SCALE, value.toFloat()).apply()
        }

    /** Device override for auto-playing the first stream (null = follow account synced pref). */
    var autoPlayFirstOverride: Boolean?
        get() = if (prefs.contains(KEY_AUTO_PLAY_FIRST)) prefs.getBoolean(KEY_AUTO_PLAY_FIRST, false) else null
        set(value) {
            if (value == null) prefs.edit().remove(KEY_AUTO_PLAY_FIRST).apply()
            else prefs.edit().putBoolean(KEY_AUTO_PLAY_FIRST, value).apply()
        }

    fun effectiveAutoPlayFirst(syncedPrefs: Map<String, String>): Boolean {
        autoPlayFirstOverride?.let { return it }
        val raw = syncedPrefs["autoPlayFirst"]
        return raw == "1" || raw.equals("true", ignoreCase = true)
    }

    companion object {
        private const val PREFS_NAME = "aiostreams_tv_playback"
        private const val KEY_ENGINE = "engine"
        private const val KEY_FRAME_RATE = "frame_rate_match"
        private const val KEY_DOLBY_VISION = "dolby_vision"
        private const val KEY_TUNNELING = "tunneling"
        private const val KEY_PASSTHROUGH = "passthrough_mode"
        private const val KEY_DIALOGUE_BOOST = "dialogue_boost"
        private const val KEY_NIGHT_MODE = "night_mode"
        private const val KEY_SUBTITLE_SCALE = "subtitle_scale"
        private const val KEY_AUTO_PLAY_FIRST = "auto_play_first"

        const val PASSTHROUGH_AUTO = "auto"
        const val PASSTHROUGH_ALWAYS = "always"
        const val PASSTHROUGH_OFF = "off"

        val ENGINES = setOf(
            NativePlaybackState.ENGINE_AUTO,
            NativePlaybackState.ENGINE_EXO,
            NativePlaybackState.ENGINE_MPV,
        )
        val PASSTHROUGH_MODES = setOf(PASSTHROUGH_AUTO, PASSTHROUGH_ALWAYS, PASSTHROUGH_OFF)
        val DIALOGUE_BOOSTS = listOf(0, 3, 6, 9, 12)
        val SUBTITLE_SCALES = PlayerLogic.SUBTITLE_SCALES.map { it.first }
    }
}
