package io.github.viren070.aiostreams.tv.ui.settings

import android.app.AlertDialog
import android.app.Dialog
import android.graphics.Typeface
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import io.github.viren070.aiostreams.tv.BuildConfig
import io.github.viren070.aiostreams.tv.R
import io.github.viren070.aiostreams.tv.TvApp
import io.github.viren070.aiostreams.tv.api.suspendRunCatching
import io.github.viren070.aiostreams.tv.data.PlayerLogic
import io.github.viren070.aiostreams.tv.data.SessionManager
import io.github.viren070.aiostreams.tv.data.SessionPhase
import io.github.viren070.aiostreams.tv.data.StreamPrefetchCache
import io.github.viren070.aiostreams.tv.data.StreamSelection
import io.github.viren070.aiostreams.tv.data.TvSettingsStore
import io.github.viren070.aiostreams.tv.databinding.ItemSettingRowBinding
import io.github.viren070.aiostreams.tv.databinding.ViewSettingsBinding
import io.github.viren070.aiostreams.tv.player.NativePlaybackState
import io.github.viren070.aiostreams.tv.ui.TvContextMenu
import io.github.viren070.aiostreams.tv.ui.TvVerticalLayoutManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Clean native TV Settings screen: Playback, Video, Audio, Subtitles, Account, Quick Connect Approve & Cache. */
class SettingsScreenView(
    inflater: LayoutInflater,
    parent: ViewGroup,
    private val phase: SessionPhase.Ready,
    private val session: SessionManager,
    private val prefetchCache: StreamPrefetchCache,
    parentScope: CoroutineScope,
) {
    val binding = ViewSettingsBinding.inflate(inflater, parent, false)
    private val context = parent.context
    private val app = context.applicationContext as TvApp
    private val settings = app.settingsStore
    private val screenScope = CoroutineScope(SupervisorJob(parentScope.coroutineContext[Job]) + Dispatchers.Main.immediate)

    private var cacheSizeLabel = "Calculating…"
    private var activeDialog: Dialog? = null

    private val adapter = SettingsAdapter { row -> row.onClick?.invoke() }

    init {
        val srvVer = phase.info.version?.let { " · Server $it" }.orEmpty()
        binding.settingsSubtitle.text = "${phase.server.name} · ${phase.user.name}$srvVer"

        binding.settingsList.apply {
            layoutManager = TvVerticalLayoutManager(context, minFocusablePos = 1, trapRight = true)
            adapter = this@SettingsScreenView.adapter
            itemAnimator = null
            overScrollMode = View.OVER_SCROLL_NEVER
            setHasFixedSize(true)
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            isFocusable = false
        }

        rebuildRows()
        refreshCacheSize()
    }

    fun focusDefault(): Boolean {
        val firstAction = adapter.currentList.indexOfFirst { it is Row.Action }
        if (firstAction >= 0) {
            val vh = binding.settingsList.findViewHolderForAdapterPosition(firstAction)
            if (vh?.itemView?.requestFocus() == true) return true
            binding.settingsList.post {
                binding.settingsList.findViewHolderForAdapterPosition(firstAction)?.itemView?.requestFocus()
            }
            return true
        }
        return false
    }

    fun destroy() {
        activeDialog?.dismiss()
        activeDialog = null
        screenScope.cancel()
        binding.settingsList.adapter = null
    }

    private fun rebuildRows() {
        val rows = ArrayList<Row>(20)

        rows += Row.Header("Playback & Video")
        rows += Row.Action(
            id = "engine",
            title = "Player Engine",
            summary = "Auto starts with ExoPlayer and falls back to mpv if needed",
            value = engineLabel(settings.engine),
        ) { pickEngine() }
        rows += Row.Action(
            id = "auto_play",
            title = "Auto-Play First Stream",
            summary = "Skip the stream picker when tapping Play",
            value = if (settings.effectiveAutoPlayFirst(phase.syncedPrefs)) "On" else "Off",
        ) {
            settings.autoPlayFirstOverride = !settings.effectiveAutoPlayFirst(phase.syncedPrefs)
            rebuildRows()
        }
        rows += Row.Action(
            id = "auto_skip_intro",
            title = "Auto-Skip Intro",
            summary = "Automatically skip show intros when intro markers are available",
            value = autoSkipIntroLabel(settings.autoSkipIntroMode),
        ) { pickAutoSkipIntro() }
        rows += Row.Action(
            id = "frame_rate",
            title = "Match Display Frame Rate",
            summary = "Switch HDMI refresh rate to match 24p/25p/30p video",
            value = if (settings.frameRateMatch) "On" else "Off",
        ) {
            settings.frameRateMatch = !settings.frameRateMatch
            rebuildRows()
        }
        rows += Row.Action(
            id = "dolby_vision",
            title = "Dolby Vision",
            summary = "Turn off to play HDR10 fallback layer on unsupported displays",
            value = if (settings.dolbyVision) "On" else "Off",
        ) {
            settings.dolbyVision = !settings.dolbyVision
            rebuildRows()
        }
        rows += Row.Action(
            id = "tunneling",
            title = "Tunneled Playback (ExoPlayer)",
            summary = "Hardware A/V sync path for 4K TVs (disable if video stutters)",
            value = if (settings.tunneling) "On" else "Off",
        ) {
            settings.tunneling = !settings.tunneling
            rebuildRows()
        }

        rows += Row.Header("Audio & Subtitles")
        rows += Row.Action(
            id = "passthrough",
            title = "Audio Passthrough",
            summary = "Pass Dolby/DTS directly to your TV or AVR over HDMI",
            value = passthroughLabel(settings.passthroughMode),
        ) { pickPassthrough() }
        if (settings.passthroughMode != TvSettingsStore.PASSTHROUGH_OFF) {
            rows += Row.Action(
                id = "passthrough_codecs",
                title = "Passthrough Audio Formats",
                summary = "Uncheck formats your TV/AVR doesn't support (e.g. DTS-HD) to decode safely",
                value = passthroughCodecsSummary(settings.passthroughCodecs),
            ) { pickPassthroughCodecs() }
        }
        rows += Row.Action(
            id = "dialogue_boost",
            title = "Dialogue Boost",
            summary = "Raise center-channel voice clarity",
            value = if (settings.dialogueBoost == 0) "Off" else "+${settings.dialogueBoost} dB",
        ) { pickDialogueBoost() }
        rows += Row.Action(
            id = "night_mode",
            title = "Night Mode",
            summary = "Compress loud explosions for late-night viewing",
            value = if (settings.nightMode) "On" else "Off",
        ) {
            settings.nightMode = !settings.nightMode
            rebuildRows()
        }
        rows += Row.Action(
            id = "sub_size",
            title = "Default Subtitle Size",
            summary = "Applied automatically when starting playback",
            value = PlayerLogic.SUBTITLE_SCALES.firstOrNull { it.first == settings.subtitleScale }?.second ?: "Normal",
        ) { pickSubtitleSize() }
        rows += Row.Action(
            id = "audio_lang",
            title = "Preferred Audio Language",
            summary = "Auto-selected on start and used to filter the player Audio menu",
            value = TvSettingsStore.languageLabel(settings.audioLanguage),
        ) { pickAudioLanguage() }
        rows += Row.Action(
            id = "sub_lang",
            title = "Preferred Subtitle Language",
            summary = "Auto-selected on start and used to filter the player Subtitles menu",
            value = TvSettingsStore.languageLabel(settings.subtitleLanguage),
        ) { pickSubtitleLanguage() }
        rows += Row.Action(
            id = "sub_mode",
            title = "Subtitle Mode",
            summary = "Auto follows account preference; Forced shows only foreign-dialogue subs",
            value = subtitleModeLabel(settings.subtitleMode),
        ) { pickSubtitleMode() }
        rows += Row.Action(
            id = "filter_tracks",
            title = "Filter Tracks to Preferred Language",
            summary = "Show preferred languages first in player Audio & Subtitles menus",
            value = if (settings.filterTracksToPreferred) "On" else "Off",
        ) {
            settings.filterTracksToPreferred = !settings.filterTracksToPreferred
            rebuildRows()
        }

        rows += Row.Header("Appearance")
        rows += Row.Action(
            id = "accent_theme",
            title = "Accent Color Theme",
            summary = "Changes the player seek bar and accent highlights",
            value = TvSettingsStore.ACCENT_THEMES.firstOrNull { it.first == settings.accentTheme }?.second ?: "Cinema Blue",
        ) { pickAccentTheme() }
        rows += Row.Action(
            id = "oled_screensaver",
            title = "OLED Screensaver",
            summary = "Shows a true-black drifting clock when idle anywhere in the app to prevent burn-in and keep Fire TV awake",
            value = oledScreensaverLabel(settings.oledScreensaverSec),
        ) { pickOledScreensaver() }

        rows += Row.Header("Account")
        if (phase.info.hasFeature("users")) {
            rows += Row.Action(
                id = "switch_profile",
                title = "Switch Profile",
                summary = "Currently signed in as ${phase.user.name}",
                value = "Switch",
            ) { session.openProfilePicker() }
        }
        rows += Row.Action(
            id = "qc_approve",
            title = "Approve Quick Connect Code",
            summary = "Sign in another device using its 6-digit Quick Connect code",
            value = "Enter Code",
        ) { promptQuickConnectApprove() }
        rows += Row.Action(
            id = "change_server",
            title = "Change Server",
            summary = phase.server.base,
            value = "Servers",
        ) { session.showServers() }
        rows += Row.Action(
            id = "sign_out",
            title = "Sign Out",
            summary = "Sign out ${phase.user.name} from ${phase.server.name}",
            value = "Sign Out",
        ) { session.signOut() }

        rows += Row.Header("Storage & About")
        rows += Row.Action(
            id = "clear_cache",
            title = "Clear App Cache",
            summary = "Clears cached artwork, catalog pages, stream lists, and seek thumbnails",
            value = cacheSizeLabel,
        ) { clearAllCaches() }
        rows += Row.Action(
            id = "about",
            title = "AIOStreams Native",
            summary = "Pure-native Android TV client (zero WebView)",
            value = "v${BuildConfig.VERSION_NAME}",
            onClick = {},
        )

        adapter.submitList(rows)
    }

    private fun pickEngine() {
        val options = listOf(
            NativePlaybackState.ENGINE_AUTO to "Auto (ExoPlayer → mpv)",
            NativePlaybackState.ENGINE_EXO to "ExoPlayer",
            NativePlaybackState.ENGINE_MPV to "mpv",
        )
        showChoices("Player Engine", options.map { it.second }, options.indexOfFirst { it.first == settings.engine }) { idx ->
            settings.engine = options[idx].first
            rebuildRows()
        }
    }

    private fun pickPassthrough() {
        val options = listOf(
            TvSettingsStore.PASSTHROUGH_AUTO to "Auto (HDMI)",
            TvSettingsStore.PASSTHROUGH_ALWAYS to "Always",
            TvSettingsStore.PASSTHROUGH_OFF to "Off",
        )
        showChoices("Audio Passthrough", options.map { it.second }, options.indexOfFirst { it.first == settings.passthroughMode }) { idx ->
            settings.passthroughMode = options[idx].first
            rebuildRows()
        }
    }

    private fun pickPassthroughCodecs() {
        val enabled = settings.passthroughCodecs
        val options = TvSettingsStore.PASSTHROUGH_CODEC_OPTIONS
        val labels = options.map { (code, name) ->
            val mark = if (code in enabled) "☑  " else "☐  "
            mark + name
        }
        showChoices("Passthrough Formats", labels, -1) { idx ->
            val code = options[idx].first
            val next = enabled.toMutableSet()
            if (code in next) next.remove(code) else next.add(code)
            settings.passthroughCodecs = next
            rebuildRows()
            pickPassthroughCodecs()
        }
    }

    private fun passthroughCodecsSummary(codecs: Set<String>): String {
        if (codecs.isEmpty()) return "None"
        if (codecs.size == TvSettingsStore.ALL_PASSTHROUGH_CODECS.size) return "All"
        return TvSettingsStore.PASSTHROUGH_CODEC_OPTIONS
            .filter { it.first in codecs }
            .joinToString(", ") { it.first.uppercase() }
    }

    private fun pickAccentTheme() {
        val options = TvSettingsStore.ACCENT_THEMES
        showChoices("Accent Color Theme", options.map { it.second }, options.indexOfFirst { it.first == settings.accentTheme }) { idx ->
            settings.accentTheme = options[idx].first
            rebuildRows()
        }
    }

    private fun pickAutoSkipIntro() {
        val options = TvSettingsStore.AUTO_SKIP_INTRO_MODES
        val labels = options.map(::autoSkipIntroLabel)
        showChoices("Auto-Skip Intro", labels, options.indexOf(settings.autoSkipIntroMode)) { idx ->
            settings.autoSkipIntroMode = options[idx]
            rebuildRows()
        }
    }

    private fun autoSkipIntroLabel(mode: String): String = when (mode) {
        TvSettingsStore.AUTO_SKIP_INTRO_ON -> "On"
        TvSettingsStore.AUTO_SKIP_INTRO_FROM_EP2 -> "From Episode 2 onward"
        else -> "Off"
    }

    private fun pickOledScreensaver() {
        val options = TvSettingsStore.OLED_SCREENSAVER_OPTIONS
        val labels = options.map(::oledScreensaverLabel)
        showChoices("OLED Screensaver", labels, options.indexOf(settings.oledScreensaverSec)) { idx ->
            settings.oledScreensaverSec = options[idx]
            rebuildRows()
        }
    }

    private fun oledScreensaverLabel(sec: Int): String = when (sec) {
        0 -> "Off"
        60 -> "After 1 min"
        else -> "After ${sec / 60} min"
    }

    private fun pickDialogueBoost() {
        val options = TvSettingsStore.DIALOGUE_BOOSTS
        val labels = options.map { if (it == 0) "Off" else "+$it dB" }
        showChoices("Dialogue Boost", labels, options.indexOf(settings.dialogueBoost)) { idx ->
            settings.dialogueBoost = options[idx]
            rebuildRows()
        }
    }

    private fun pickSubtitleSize() {
        val options = PlayerLogic.SUBTITLE_SCALES
        showChoices("Default Subtitle Size", options.map { it.second }, options.indexOfFirst { it.first == settings.subtitleScale }) { idx ->
            settings.subtitleScale = options[idx].first
            rebuildRows()
        }
    }

    private fun pickAudioLanguage() {
        val options = TvSettingsStore.LANGUAGES
        showChoices("Preferred Audio Language", options.map { it.second }, options.indexOfFirst { it.first == settings.audioLanguage }) { idx ->
            settings.audioLanguage = options[idx].first
            rebuildRows()
        }
    }

    private fun pickSubtitleLanguage() {
        val options = TvSettingsStore.LANGUAGES
        showChoices("Preferred Subtitle Language", options.map { it.second }, options.indexOfFirst { it.first == settings.subtitleLanguage }) { idx ->
            settings.subtitleLanguage = options[idx].first
            rebuildRows()
        }
    }

    private fun pickSubtitleMode() {
        val options = listOf(
            TvSettingsStore.SUB_MODE_AUTO to "Auto (Account Default)",
            TvSettingsStore.SUB_MODE_ALWAYS to "Always",
            TvSettingsStore.SUB_MODE_FORCED to "Forced Only",
            TvSettingsStore.SUB_MODE_OFF to "Off",
        )
        showChoices("Subtitle Mode", options.map { it.second }, options.indexOfFirst { it.first == settings.subtitleMode }) { idx ->
            settings.subtitleMode = options[idx].first
            rebuildRows()
        }
    }

    private fun subtitleModeLabel(mode: String): String = when (mode) {
        TvSettingsStore.SUB_MODE_ALWAYS -> "Always"
        TvSettingsStore.SUB_MODE_FORCED -> "Forced Only"
        TvSettingsStore.SUB_MODE_OFF -> "Off"
        else -> "Auto"
    }

    private fun promptQuickConnectApprove() {
        val density = context.resources.displayMetrics.density
        val padH = (24 * density).toInt()
        val padTop = (8 * density).toInt()
        val input = EditText(context).apply {
            hint = "6-digit code"
            inputType = InputType.TYPE_CLASS_TEXT
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_DONE
            setTextColor(context.getColor(R.color.tv_text_primary))
            setHintTextColor(context.getColor(R.color.tv_text_hint))
        }
        val container = FrameLayout(context).apply {
            setPadding(padH, padTop, padH, 0)
            addView(input)
        }
        activeDialog?.dismiss()
        activeDialog = AlertDialog.Builder(context, R.style.Theme_AIOStreamsTv_Dialog)
            .setTitle("Approve Quick Connect")
            .setView(container)
            .setPositiveButton("Approve") { _, _ ->
                val code = input.text?.toString()?.trim().orEmpty()
                if (code.isBlank()) {
                    Toast.makeText(context, "Enter a 6-digit code", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                screenScope.launch {
                    val res = suspendRunCatching { phase.client.authorizeQuickConnect(code) }
                    val msg = when {
                        res.getOrNull() == true -> "Device approved!"
                        res.isSuccess -> "Invalid or expired code"
                        else -> "Failed: ${res.exceptionOrNull()?.message ?: "Request failed"}"
                    }
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .setOnDismissListener { activeDialog = null }
            .show()
    }

    private fun refreshCacheSize() {
        screenScope.launch {
            val bytes = withContext(Dispatchers.IO) {
                dirBytes(File(context.cacheDir, "images")) +
                    dirBytes(File(context.cacheDir, "api_cache")) +
                    dirBytes(File(context.cacheDir, "tv_thumbnails"))
            }
            cacheSizeLabel = if (bytes > 0L) StreamSelection.formatBytes(bytes) else "0 MB"
            rebuildRows()
        }
    }

    private fun clearAllCaches() {
        prefetchCache.clear()
        val cacheDir = context.cacheDir
        app.appScope.launch {
            app.clearImageDiskCacheBlocking()
            app.apiCache.clearAllBlocking()
            runCatching { File(cacheDir, "tv_thumbnails").deleteRecursively() }
            withContext(Dispatchers.Main) {
                if (!screenScope.isActive) return@withContext
                cacheSizeLabel = "0 MB"
                rebuildRows()
                Toast.makeText(context, "Cache cleared", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun dirBytes(dir: File): Long {
        if (!dir.exists()) return 0L
        var total = 0L
        dir.walkTopDown().forEach { if (it.isFile) total += it.length() }
        return total
    }

    private fun showChoices(title: String, labels: List<String>, currentIdx: Int, onPick: (Int) -> Unit) {
        activeDialog?.dismiss()
        activeDialog = TvContextMenu.show(
            context = context,
            title = title,
            items = labels,
            selectedIndex = currentIdx,
            anchor = binding.root.findFocus(),
            onDismiss = { activeDialog = null },
            onPick = onPick,
        )
    }

    private fun engineLabel(engine: String): String = when (engine) {
        NativePlaybackState.ENGINE_EXO -> "ExoPlayer"
        NativePlaybackState.ENGINE_MPV -> "mpv"
        else -> "Auto"
    }

    private fun passthroughLabel(mode: String): String = when (mode) {
        TvSettingsStore.PASSTHROUGH_ALWAYS -> "Always"
        TvSettingsStore.PASSTHROUGH_OFF -> "Off"
        else -> "Auto (HDMI)"
    }

    private sealed interface Row {
        val id: String
        val onClick: (() -> Unit)? get() = null

        data class Header(val title: String) : Row {
            override val id: String get() = "h:$title"
        }

        data class Action(
            override val id: String,
            val title: String,
            val summary: String,
            val value: String,
            override val onClick: (() -> Unit)?,
        ) : Row
    }

    private class SettingsAdapter(
        private val onActionClick: (Row.Action) -> Unit,
    ) : ListAdapter<Row, RecyclerView.ViewHolder>(DIFF) {

        class HeaderVH(val text: TextView) : RecyclerView.ViewHolder(text)
        inner class ActionVH(val binding: ItemSettingRowBinding) : RecyclerView.ViewHolder(binding.root) {
            init {
                binding.settingRowRoot.setOnClickListener {
                    val pos = bindingAdapterPosition
                    if (pos != RecyclerView.NO_POSITION) {
                        val item = getItem(pos) as? Row.Action ?: return@setOnClickListener
                        onActionClick(item)
                    }
                }
            }
        }

        override fun getItemViewType(position: Int): Int = when (getItem(position)) {
            is Row.Header -> TYPE_HEADER
            is Row.Action -> TYPE_ACTION
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val ctx = parent.context
            return if (viewType == TYPE_HEADER) {
                val density = ctx.resources.displayMetrics.density
                val tv = TextView(ctx).apply {
                    setTextColor(ctx.getColor(R.color.tv_text_secondary))
                    textSize = 12f
                    typeface = Typeface.DEFAULT_BOLD
                    letterSpacing = 0.08f
                    setPadding(
                        (4 * density).toInt(),
                        (18 * density).toInt(),
                        (4 * density).toInt(),
                        (6 * density).toInt(),
                    )
                    isFocusable = false
                }
                HeaderVH(tv)
            } else {
                ActionVH(ItemSettingRowBinding.inflate(LayoutInflater.from(ctx), parent, false))
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = getItem(position)) {
                is Row.Header -> (holder as HeaderVH).text.text = row.title.uppercase()
                is Row.Action -> {
                    val b = (holder as ActionVH).binding
                    b.settingTitle.text = row.title
                    b.settingSummary.text = row.summary
                    b.settingSummary.isVisible = row.summary.isNotEmpty()
                    b.settingValue.text = row.value
                    val clickable = row.onClick != null
                    b.settingRowRoot.isClickable = clickable
                    b.settingRowRoot.isFocusable = clickable
                }
            }
        }

        private companion object {
            const val TYPE_HEADER = 0
            const val TYPE_ACTION = 1
            val DIFF = object : DiffUtil.ItemCallback<Row>() {
                override fun areItemsTheSame(a: Row, b: Row) = a.id == b.id
                override fun areContentsTheSame(a: Row, b: Row): Boolean = when {
                    a is Row.Header && b is Row.Header -> a.title == b.title
                    a is Row.Action && b is Row.Action ->
                        a.title == b.title && a.summary == b.summary && a.value == b.value
                    else -> false
                }
            }
        }
    }
}
