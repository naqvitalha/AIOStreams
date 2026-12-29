package io.github.viren070.aiostreams.tv.data

import android.content.Context
import android.content.SharedPreferences
import io.github.viren070.aiostreams.playback.SubtitleMode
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

    /** Enabled passthrough codecs (uncheck e.g. `dts-hd` to decode to PCM instead of crashing). */
    var passthroughCodecs: Set<String>
        get() {
            val raw = prefs.getString(KEY_PASSTHROUGH_CODECS, null) ?: return ALL_PASSTHROUGH_CODECS
            if (raw.isBlank()) return emptySet()
            return raw.split(',').map { it.trim() }.filter { it in ALL_PASSTHROUGH_CODECS }.toSet()
        }
        set(value) {
            val clean = value.filter { it in ALL_PASSTHROUGH_CODECS }.joinToString(",")
            prefs.edit().putString(KEY_PASSTHROUGH_CODECS, clean).apply()
        }

    /** Accent color theme ID (`blue`, `gold`, `emerald`, `violet`, `rose`). Default: Cinema Blue. */
    var accentTheme: String
        get() = prefs.getString(KEY_ACCENT_THEME, ACCENT_BLUE)
            ?.takeIf { id -> ACCENT_THEMES.any { it.first == id } } ?: ACCENT_BLUE
        set(value) {
            if (ACCENT_THEMES.any { it.first == value }) prefs.edit().putString(KEY_ACCENT_THEME, value).apply()
        }

    /** OLED pause screensaver timeout in seconds (0 = Off, 60, 120, 300). */
    var oledScreensaverSec: Int
        get() = prefs.getInt(KEY_OLED_SCREENSAVER_SEC, 0).takeIf { it in OLED_SCREENSAVER_OPTIONS } ?: 0
        set(value) {
            if (value in OLED_SCREENSAVER_OPTIONS) prefs.edit().putInt(KEY_OLED_SCREENSAVER_SEC, value).apply()
        }

    fun accentColorInt(): Int =
        ACCENT_THEMES.firstOrNull { it.first == accentTheme }?.third ?: 0xFF4F9CF9.toInt()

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

    /** ISO-639-2 code (e.g. "eng", "hin") or "" for Auto (follow account synced pref). */
    var audioLanguage: String
        get() = prefs.getString(KEY_AUDIO_LANG, "")?.takeIf { code -> LANGUAGES.any { it.first == code } } ?: ""
        set(value) {
            if (LANGUAGES.any { it.first == value }) prefs.edit().putString(KEY_AUDIO_LANG, value).apply()
        }

    var subtitleLanguage: String
        get() = prefs.getString(KEY_SUBTITLE_LANG, "")?.takeIf { code -> LANGUAGES.any { it.first == code } } ?: ""
        set(value) {
            if (LANGUAGES.any { it.first == value }) prefs.edit().putString(KEY_SUBTITLE_LANG, value).apply()
        }

    /** `auto`, `always`, `forced`, or `off`. */
    var subtitleMode: String
        get() = prefs.getString(KEY_SUBTITLE_MODE, SUB_MODE_AUTO)?.takeIf { it in SUB_MODES } ?: SUB_MODE_AUTO
        set(value) {
            if (value in SUB_MODES) prefs.edit().putString(KEY_SUBTITLE_MODE, value).apply()
        }

    var filterTracksToPreferred: Boolean
        get() = prefs.getBoolean(KEY_FILTER_TRACKS, true)
        set(value) = prefs.edit().putBoolean(KEY_FILTER_TRACKS, value).apply()

    /** Per-show subtitle memory: Off by default for new shows, stays On until turned off. */
    fun showSubtitlesEnabled(showKey: String): Boolean =
        showKey.isNotBlank() && prefs.getBoolean("$KEY_SHOW_SUB_PREFIX$showKey", false)

    fun showSubtitleLanguage(showKey: String): String? =
        if (showKey.isBlank()) null else prefs.getString("$KEY_SHOW_SUB_LANG_PREFIX$showKey", null)?.takeIf { it.isNotBlank() }

    fun setShowSubtitles(showKey: String, enabled: Boolean, language: String? = null) {
        if (showKey.isBlank()) return
        prefs.edit().apply {
            putBoolean("$KEY_SHOW_SUB_PREFIX$showKey", enabled)
            if (enabled && !language.isNullOrBlank()) {
                putString("$KEY_SHOW_SUB_LANG_PREFIX$showKey", language)
            } else if (!enabled) {
                remove("$KEY_SHOW_SUB_LANG_PREFIX$showKey")
            }
        }.apply()
    }

    /** `off`, `on`, or `from_ep2`. */
    var autoSkipIntroMode: String
        get() {
            val raw = prefs.getString(KEY_AUTO_SKIP_INTRO_MODE, null)
            if (raw != null && raw in AUTO_SKIP_INTRO_MODES) return raw
            return if (prefs.getBoolean(KEY_AUTO_SKIP_INTRO, false)) AUTO_SKIP_INTRO_ON else AUTO_SKIP_INTRO_OFF
        }
        set(value) {
            if (value in AUTO_SKIP_INTRO_MODES) {
                prefs.edit().putString(KEY_AUTO_SKIP_INTRO_MODE, value).apply()
            }
        }

    fun effectiveAudioLanguages(syncedPrefs: Map<String, String>): List<String> {
        if (audioLanguage.isNotBlank()) return listOf(audioLanguage)
        return parseLangCsv(syncedPrefs["audioLanguages"] ?: syncedPrefs["audioLanguage"])
    }

    fun effectiveSubtitleLanguages(syncedPrefs: Map<String, String>): List<String> {
        if (subtitleLanguage.isNotBlank()) return listOf(subtitleLanguage)
        return parseLangCsv(syncedPrefs["subtitleLanguages"] ?: syncedPrefs["subtitleLanguage"])
    }

    fun effectiveSubtitleMode(syncedPrefs: Map<String, String>): SubtitleMode {
        val raw = if (subtitleMode != SUB_MODE_AUTO) subtitleMode else syncedPrefs["subtitleMode"].orEmpty()
        return when (raw.lowercase()) {
            SUB_MODE_ALWAYS -> SubtitleMode.ALWAYS
            "smart" -> SubtitleMode.SMART
            SUB_MODE_FORCED, "onlyforced" -> SubtitleMode.FORCED
            SUB_MODE_OFF, "none" -> SubtitleMode.NONE
            else -> SubtitleMode.DEFAULT
        }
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
        private const val KEY_PASSTHROUGH_CODECS = "passthrough_codecs"
        private const val KEY_ACCENT_THEME = "accent_theme"
        private const val KEY_OLED_SCREENSAVER_SEC = "oled_screensaver_sec"
        private const val KEY_DIALOGUE_BOOST = "dialogue_boost"
        private const val KEY_NIGHT_MODE = "night_mode"
        private const val KEY_SUBTITLE_SCALE = "subtitle_scale"
        private const val KEY_AUTO_PLAY_FIRST = "auto_play_first"
        private const val KEY_AUDIO_LANG = "audio_language"
        private const val KEY_SUBTITLE_LANG = "subtitle_language"
        private const val KEY_SUBTITLE_MODE = "subtitle_mode"
        private const val KEY_FILTER_TRACKS = "filter_tracks_preferred"
        private const val KEY_SHOW_SUB_PREFIX = "show_sub_on_"
        private const val KEY_SHOW_SUB_LANG_PREFIX = "show_sub_lang_"
        private const val KEY_AUTO_SKIP_INTRO = "auto_skip_intro"
        private const val KEY_AUTO_SKIP_INTRO_MODE = "auto_skip_intro_mode"

        const val AUTO_SKIP_INTRO_OFF = "off"
        const val AUTO_SKIP_INTRO_ON = "on"
        const val AUTO_SKIP_INTRO_FROM_EP2 = "from_ep2"
        val AUTO_SKIP_INTRO_MODES = listOf(AUTO_SKIP_INTRO_OFF, AUTO_SKIP_INTRO_ON, AUTO_SKIP_INTRO_FROM_EP2)

        fun shouldAutoSkipIntro(mode: String, episodeNumber: Int?): Boolean = when (mode) {
            AUTO_SKIP_INTRO_ON -> true
            AUTO_SKIP_INTRO_FROM_EP2 -> (episodeNumber ?: 0) >= 2
            else -> false
        }

        const val PASSTHROUGH_AUTO = "auto"
        const val PASSTHROUGH_ALWAYS = "always"
        const val PASSTHROUGH_OFF = "off"

        const val ACCENT_BLUE = "blue"
        const val ACCENT_GOLD = "gold"
        const val ACCENT_EMERALD = "emerald"
        const val ACCENT_VIOLET = "violet"
        const val ACCENT_ROSE = "rose"

        val PASSTHROUGH_CODEC_OPTIONS = listOf(
            "ac3" to "Dolby Digital (AC3)",
            "eac3" to "Dolby Digital Plus (E-AC3 / Atmos)",
            "dts" to "DTS",
            "dts-hd" to "DTS-HD / DTS:X",
            "truehd" to "Dolby TrueHD",
        )
        val ALL_PASSTHROUGH_CODECS: Set<String> = PASSTHROUGH_CODEC_OPTIONS.map { it.first }.toSet()

        val ACCENT_THEMES = listOf(
            Triple(ACCENT_BLUE, "Cinema Blue", 0xFF4F9CF9.toInt()),
            Triple(ACCENT_GOLD, "Amber Gold", 0xFFE5A93C.toInt()),
            Triple(ACCENT_EMERALD, "Emerald", 0xFF10B981.toInt()),
            Triple(ACCENT_VIOLET, "Violet", 0xFF8B5CF6.toInt()),
            Triple(ACCENT_ROSE, "Crimson Rose", 0xFFF43F5E.toInt()),
        )

        const val SUB_MODE_AUTO = "auto"
        const val SUB_MODE_ALWAYS = "always"
        const val SUB_MODE_FORCED = "forced"
        const val SUB_MODE_OFF = "off"

        val ENGINES = setOf(
            NativePlaybackState.ENGINE_AUTO,
            NativePlaybackState.ENGINE_EXO,
            NativePlaybackState.ENGINE_MPV,
        )
        val PASSTHROUGH_MODES = setOf(PASSTHROUGH_AUTO, PASSTHROUGH_ALWAYS, PASSTHROUGH_OFF)
        val SUB_MODES = setOf(SUB_MODE_AUTO, SUB_MODE_ALWAYS, SUB_MODE_FORCED, SUB_MODE_OFF)
        val DIALOGUE_BOOSTS = listOf(0, 3, 6, 9, 12)
        val OLED_SCREENSAVER_OPTIONS = listOf(0, 60, 120, 300)
        val SUBTITLE_SCALES = PlayerLogic.SUBTITLE_SCALES.map { it.first }
        val LANGUAGES = listOf(
            "" to "Auto (Account Default)",
            "eng" to "English",
            "hin" to "Hindi",
            "spa" to "Spanish",
            "fre" to "French",
            "ger" to "German",
            "jpn" to "Japanese",
            "kor" to "Korean",
            "ita" to "Italian",
            "por" to "Portuguese",
            "ara" to "Arabic",
            "zho" to "Chinese",
            "rus" to "Russian",
        )

        fun languageLabel(code: String): String =
            LANGUAGES.firstOrNull { it.first == code }?.second ?: code.uppercase()

        fun matchesPreferredLanguage(trackLang: String?, trackLabel: String?, preferred: List<String>): Boolean {
            if (preferred.isEmpty()) return true
            val lang = trackLang?.trim()?.lowercase().orEmpty()
            val label = trackLabel?.trim()?.lowercase().orEmpty()
            return preferred.any { pref ->
                val p = pref.trim().lowercase()
                if (p.isEmpty()) return@any true
                val aliases = LANG_ALIASES[p] ?: LANG_ALIASES.values.firstOrNull { p in it } ?: listOf(p)
                aliases.any { a ->
                    if (lang.isNotEmpty()) {
                        lang == a || lang.startsWith("$a-") || lang.startsWith("${a}_")
                    } else {
                        // Only match full language words (>=4 chars) in title when ISO code is missing.
                        a.length >= 4 && Regex("\\b${Regex.escape(a)}\\b").containsMatchIn(label)
                    }
                }
            }
        }

        private fun parseLangCsv(raw: String?): List<String> =
            raw.orEmpty().split(',', ';', ' ').map { it.trim().lowercase() }.filter { it.isNotEmpty() }

        private val LANG_ALIASES = mapOf(
            "eng" to listOf("eng", "en", "english"),
            "hin" to listOf("hin", "hi", "hindi"),
            "spa" to listOf("spa", "es", "spanish", "español"),
            "fre" to listOf("fre", "fra", "fr", "french", "français"),
            "ger" to listOf("ger", "deu", "de", "german", "deutsch"),
            "jpn" to listOf("jpn", "ja", "japanese"),
            "kor" to listOf("kor", "ko", "korean"),
            "ita" to listOf("ita", "it", "italian"),
            "por" to listOf("por", "pt", "portuguese"),
            "ara" to listOf("ara", "ar", "arabic"),
            "zho" to listOf("zho", "chi", "zh", "chinese"),
            "rus" to listOf("rus", "ru", "russian"),
        )
    }
}
