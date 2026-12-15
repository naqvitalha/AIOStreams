package io.github.viren070.aiostreams.tv.ui.player

import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Typeface
import android.net.TrafficStats
import android.os.Debug
import android.os.Process
import android.os.SystemClock
import android.text.TextUtils
import android.text.format.DateFormat
import android.view.Gravity
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.isVisible
import coil3.load
import coil3.request.crossfade
import coil3.size.Scale
import io.github.viren070.aiostreams.playback.Fit
import io.github.viren070.aiostreams.tv.R
import io.github.viren070.aiostreams.tv.TvApp
import io.github.viren070.aiostreams.tv.api.ArtworkUrls
import io.github.viren070.aiostreams.tv.api.BaseItemDto
import io.github.viren070.aiostreams.tv.data.PlayerLogic
import io.github.viren070.aiostreams.tv.data.TvSettingsStore
import io.github.viren070.aiostreams.tv.databinding.ViewPlayerOverlayBinding
import io.github.viren070.aiostreams.tv.player.NativePlaybackState
import io.github.viren070.aiostreams.tv.player.NativePlayerController
import io.github.viren070.aiostreams.tv.player.NativeSeekPreview
import io.github.viren070.aiostreams.tv.ui.TvContextMenu
import io.github.viren070.aiostreams.tv.ui.picker.StreamPickerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Native TV Player HUD with fast single-thumbnail seek preview, Audio/Subtitles/Chapters/Episodes/Speed/Fit
 * pickers, Skip Intro/Credits, and Up Next binge countdown. Zero per-frame churn when hidden.
 */
class PlayerOverlayView(
    inflater: LayoutInflater,
    parent: ViewGroup,
    private val controller: NativePlayerController,
    parentScope: CoroutineScope,
    private val onOpenStreamSwitcher: () -> Unit,
    private val onPlayEpisode: (episode: BaseItemDto, markCurrentFinished: Boolean, bingeGroup: String?) -> Unit,
    private val onRequestClose: () -> Unit,
) {
    val binding = ViewPlayerOverlayBinding.inflate(inflater, parent, false)
    private val context = parent.context
    private val is24Hour = DateFormat.is24HourFormat(context)
    private val previewCardWidthPx = (244 * context.resources.displayMetrics.density).toInt()
    private val overlayScope = CoroutineScope(SupervisorJob(parentScope.coroutineContext[Job]) + Dispatchers.Main.immediate)

    private var controlsVisible = true
    private var autoHideJob: Job? = null
    private var scrubCommitJob: Job? = null
    private var thumbDebounceJob: Job? = null
    private var upNextJob: Job? = null
    private var activeDialog: Dialog? = null

    private var lastState = NativePlaybackState()
    private var lastRenderedPosSec = -1L
    private var lastRenderedDurSec = -1L
    private var lastRenderedMinute = -1L
    private var lastRenderedEndsKey = ""
    private var lastRenderedTitle = ""
    private var lastRenderedSubtitle = ""
    private var lastRenderedEngine = ""
    private var lastPreviewTimeSec = -1L
    private var lastPreviewChapter = ""
    private var openedPreviewUrl: String? = null

    // Scrubbing state
    private var scrubbing = false
    private var scrubOpenedControls = false
    private var scrubTargetMs = 0L
    private var lastScrubDir = 0
    private var scrubTapCount = 0
    private var lastScrubTapUptime = 0L

    // Quick-skip indicator & live playback stats overlay
    private var quickSkipJob: Job? = null
    private var quickSkipTotalSec = 0
    private var lastQuickSkipUptime = 0L
    private var statsVisible = false
    private var statsJob: Job? = null
    private var lastStatsRxBytes = -1L
    private var lastStatsUptimeMs = 0L
    private val statsMemInfo = Debug.MemoryInfo()

    // Up Next state
    private var upNextDismissedForId: String? = null
    private var upNextShowingForId: String? = null

    // API 26+ NativeAllocationRegistry frees unreferenced bitmaps safely without RenderThread UAF.
    private var currentPreviewBitmap: Bitmap? = null
    private val seekPreview = NativeSeekPreview(context) { bmp, _ ->
        currentPreviewBitmap = bmp
        binding.playerSeekPreviewImg.setImageBitmap(bmp)
    }

    init {
        val accentColor = (context.applicationContext as TvApp).settingsStore.accentColorInt()
        binding.playerProgress.progressTintList = ColorStateList.valueOf(accentColor)
        binding.playerProgress.setOnFocusChangeListener { _, hasFocus ->
            updateSeekThumbScale(hasFocus || scrubbing)
        }
        binding.playerProgress.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val pos = if (scrubbing) scrubTargetMs else lastState.positionMs
            updateSeekThumbPosition(pos, lastState.durationMs)
        }
        binding.playerBtnPrev.setOnClickListener {
            val prev = lastState.previousEpisode ?: return@setOnClickListener
            val binge = controller.currentLaunch?.source?.aiostreams?.bingeGroup
            cancelUpNext(dismissed = true)
            onPlayEpisode(prev, false, binge)
        }
        binding.playerBtnPlayPause.setOnClickListener {
            controller.togglePause()
            showControls(requestFocus = false)
        }
        binding.playerBtnNext.setOnClickListener {
            val next = lastState.nextEpisode ?: return@setOnClickListener
            val binge = controller.currentLaunch?.source?.aiostreams?.bingeGroup
            cancelUpNext(dismissed = true)
            onPlayEpisode(next, false, binge)
        }
        binding.playerBtnAudio.setOnClickListener { openAudioDialog() }
        binding.playerBtnSubs.setOnClickListener { openSubtitlesDialog() }
        binding.playerBtnChapters.setOnClickListener { openChaptersDialog() }
        binding.playerBtnEpisodes.setOnClickListener { openEpisodesDialog() }
        binding.playerBtnSpeedFit.setOnClickListener { openSpeedFitDialog() }
        binding.playerBtnStreams.setOnClickListener {
            autoHideJob?.cancel()
            onOpenStreamSwitcher()
        }
        // Show Episodes and Prev/Next immediately on TV episodes so the bottom bar never jumps 1s later.
        val isEpisode = controller.currentLaunch?.item?.type == "Episode"
        binding.playerBtnEpisodes.isVisible = isEpisode
        binding.playerBtnPrev.isVisible = isEpisode
        binding.playerBtnNext.isVisible = isEpisode
        binding.playerBtnPrev.isEnabled = false
        binding.playerBtnPrev.isFocusable = false
        binding.playerBtnPrev.alpha = 0.35f
        binding.playerBtnNext.isEnabled = false
        binding.playerBtnNext.isFocusable = false
        binding.playerBtnNext.alpha = 0.35f
        binding.playerUpNextThumb.outlineProvider = ViewOutlineProvider.BACKGROUND
        binding.playerUpNextThumb.clipToOutline = true
        binding.playerBtnSkip.setOnClickListener {
            controller.skipActiveSegment()
            binding.playerBtnSkip.isVisible = false
            if (!controlsVisible) focusHiddenFallback()
        }
        binding.playerBtnPlayNext.setOnClickListener {
            val next = lastState.nextEpisode ?: return@setOnClickListener
            val binge = controller.currentLaunch?.source?.aiostreams?.bingeGroup
            cancelUpNext(dismissed = true)
            onPlayEpisode(next, true, binge)
        }
        binding.playerBtnDismissNext.setOnClickListener {
            cancelUpNext(dismissed = true)
            if (!controlsVisible) focusHiddenFallback()
        }

        binding.playerErrRetry.setOnClickListener { controller.retryCurrent() }
        binding.playerErrSwitchEngine.setOnClickListener {
            controller.switchEngine(otherEngine(lastState.engineName))
        }
        binding.playerErrStreams.setOnClickListener { onOpenStreamSwitcher() }

        overlayScope.launch {
            controller.uiState.collect(::render)
        }
        showControls(requestFocus = true)
    }

    /** Intercepts Fire TV remote keys cleanly (both DOWN and UP for handled media keys). */
    fun dispatchKey(event: KeyEvent): Boolean {
        val code = event.keyCode
        val isDown = event.action == KeyEvent.ACTION_DOWN
        val hasError = lastState.error != null

        // Preserve Fire OS HDMI-relink guard: ignore virtual-keyboard PAUSE during display mode switch.
        if (code == KeyEvent.KEYCODE_MEDIA_PAUSE &&
            event.deviceId == KeyCharacterMap.VIRTUAL_KEYBOARD &&
            controller.isHdmiRelinking()
        ) {
            return true
        }

        when (code) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                if (isDown && !hasError) {
                    if (scrubbing) commitScrub() else controller.togglePause()
                    showControls(requestFocus = false)
                }
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                if (isDown && !hasError) {
                    if (scrubbing) commitScrub()
                    controller.setPaused(false)
                    showControls(requestFocus = false)
                }
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                if (isDown && !hasError) {
                    if (scrubbing) cancelScrub()
                    controller.setPaused(true)
                    showControls(requestFocus = true)
                }
                return true
            }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                if (isDown && !hasError) stepScrub(direction = +1)
                return true
            }
            KeyEvent.KEYCODE_MEDIA_REWIND -> {
                if (isDown && !hasError) stepScrub(direction = -1)
                return true
            }
            KeyEvent.KEYCODE_MEDIA_STOP -> {
                if (isDown) onRequestClose()
                return true
            }
        }

        if (hasError) return false

        // When scrubbing or when focused on the seek bar (works even while paused!), Left/Right scrubs.
        val progressFocused = controlsVisible && binding.playerProgress.hasFocus()
        if (scrubbing || progressFocused) {
            when (code) {
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (isDown) stepScrub(direction = -1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (isDown) stepScrub(direction = +1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    if (isDown) {
                        if (scrubbing) {
                            commitScrub()
                            if (lastState.paused) controller.setPaused(false)
                        } else {
                            controller.togglePause()
                        }
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (scrubbing && isDown) {
                        cancelScrub()
                        binding.playerBtnPlayPause.requestFocus()
                        return true
                    }
                }
            }
        }

        if (!isDown) return false

        if (!controlsVisible) {
            // Let D-pad navigate between "Play Next" and "Dismiss" when Up Next is focused.
            if (binding.playerUpNextBox.isVisible && binding.playerUpNextBox.hasFocus()) {
                return false
            }
            return when (code) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    if (binding.playerBtnSkip.isVisible && binding.playerBtnSkip.hasFocus()) {
                        binding.playerBtnSkip.performClick()
                    } else {
                        controller.togglePause()
                        showControls(requestFocus = true, focusSeekBar = false)
                    }
                    true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (event.repeatCount >= 1) stepScrub(direction = -1) else quickSkip(direction = -1)
                    true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (event.repeatCount >= 1) stepScrub(direction = +1) else quickSkip(direction = +1)
                    true
                }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MENU -> {
                    showControls(requestFocus = true, focusSeekBar = true)
                    true
                }
                else -> false
            }
        } else {
            if ((code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER) && lastState.paused) {
                val focused = binding.root.findFocus()
                if (focused == null || focused === binding.playerOverlayRoot || focused === binding.playerProgress) {
                    controller.setPaused(false)
                    return true
                }
            }
            scheduleAutoHide()
            return false
        }
    }

    /** Back cancels scrub -> dismisses Up Next -> hides HUD if playing & visible -> stops playback. */
    fun handleBack(): Boolean {
        if (scrubbing) {
            cancelScrub()
            return true
        }
        if (binding.playerUpNextBox.isVisible) {
            cancelUpNext(dismissed = true)
            if (!controlsVisible) focusHiddenFallback()
            return true
        }
        if (lastState.error == null && controlsVisible && !lastState.paused && lastState.started) {
            hideControls()
            return true
        }
        onRequestClose()
        return true
    }

    fun onStreamPickerClosed() {
        if (lastState.error != null) {
            binding.playerErrStreams.requestFocus()
        } else {
            showControls(requestFocus = false)
            binding.playerBtnStreams.requestFocus()
        }
    }

    fun destroy() {
        activeDialog?.dismiss()
        activeDialog = null
        quickSkipJob?.cancel()
        statsJob?.cancel()
        autoHideJob?.cancel()
        scrubCommitJob?.cancel()
        thumbDebounceJob?.cancel()
        upNextJob?.cancel()
        overlayScope.cancel()
        seekPreview.release()
        binding.playerSeekPreviewImg.setImageDrawable(null)
        currentPreviewBitmap = null
    }

    private fun render(state: NativePlaybackState) {
        val prev = lastState
        lastState = state

        // Defer native thumbnail demuxer until playback has actually started (protects initial 4K startup RAM/bandwidth).
        val isLive = controller.currentLaunch?.isLive == true
        val url = state.streamUrl
        if (isLive || state.error != null) {
            if (openedPreviewUrl != null) {
                openedPreviewUrl = null
                seekPreview.close()
                clearPreviewImage()
            }
        } else if (url != null && url != openedPreviewUrl && state.started && !state.buffering) {
            openedPreviewUrl = url
            clearPreviewImage()
            val chapterTimes = state.chapters.map { it.startMs.toLong() }.toLongArray()
            seekPreview.open(url, state.streamHeaders, state.positionMs, state.durationMs, state.buffering, chapterTimes)
        }
        if (state.buffering != prev.buffering) {
            seekPreview.setBuffering(state.buffering)
        }

        if (state.title != lastRenderedTitle) {
            lastRenderedTitle = state.title
            binding.playerTitle.text = state.title
        }
        if (state.subtitle != lastRenderedSubtitle) {
            lastRenderedSubtitle = state.subtitle
            binding.playerSubtitle.text = state.subtitle
            binding.playerSubtitle.isVisible = state.subtitle.isNotEmpty()
        }
        if (state.engineName != lastRenderedEngine) {
            lastRenderedEngine = state.engineName
            val altLabel = if (state.engineName == NativePlaybackState.ENGINE_MPV) "ExoPlayer" else "mpv"
            binding.playerErrSwitchEngine.text = "Try $altLabel"
        }

        if (state.paused != prev.paused) {
            binding.playerBtnPlayPause.setImageResource(
                if (state.paused) R.drawable.ic_player_play else R.drawable.ic_player_pause,
            )
        }
        binding.playerPauseBadge.isVisible = state.paused && state.started && !state.buffering && !scrubbing && state.error == null && !controller.isHdmiRelinking()
        if (state.speed != prev.speed || state.fit != prev.fit) {
            val speedLabel = if (state.speed == 1.0) "1×" else "${state.speed}×"
            val fitLabel = when (state.fit) {
                Fit.FIT -> "Fit"
                Fit.CROP -> "Crop"
                Fit.STRETCH -> "Stretch"
            }
            binding.playerBtnSpeedFit.contentDescription = "Speed $speedLabel, $fitLabel"
        }
        val showEpisodes = state.seasonEpisodes.size > 1 ||
            (controller.currentLaunch?.item?.type == "Episode" && state.seasonEpisodes.isEmpty())
        if (binding.playerBtnEpisodes.isVisible != showEpisodes) binding.playerBtnEpisodes.isVisible = showEpisodes
        val showEpNav = controller.currentLaunch?.item?.type == "Episode" || state.seasonEpisodes.size > 1
        if (binding.playerBtnPrev.isVisible != showEpNav) binding.playerBtnPrev.isVisible = showEpNav
        if (binding.playerBtnNext.isVisible != showEpNav) binding.playerBtnNext.isVisible = showEpNav
        val hasPrev = state.previousEpisode != null
        if (binding.playerBtnPrev.isEnabled != hasPrev) {
            binding.playerBtnPrev.isEnabled = hasPrev
            binding.playerBtnPrev.isFocusable = hasPrev
            binding.playerBtnPrev.alpha = if (hasPrev) 1f else 0.35f
        }
        val hasNext = state.nextEpisode != null
        if (binding.playerBtnNext.isEnabled != hasNext) {
            binding.playerBtnNext.isEnabled = hasNext
            binding.playerBtnNext.isFocusable = hasNext
            binding.playerBtnNext.alpha = if (hasNext) 1f else 0.35f
        }

        val hasError = state.error != null
        val hadError = prev.error != null
        if (hasError) {
            cancelScrub()
            cancelUpNext(dismissed = false)
            binding.playerBtnSkip.isVisible = false
            binding.playerErrorBox.isVisible = true
            binding.playerErrorMessage.text = state.error
            binding.playerBufferingBox.isVisible = false
            binding.playerTopBar.isVisible = true
            binding.playerBottomBar.isVisible = false
            binding.playerOverlayRoot.isFocusable = false
            autoHideJob?.cancel()
            if (!hadError) {
                binding.playerErrRetry.requestFocus()
            }
            return
        }

        if (hadError) {
            binding.playerErrorBox.isVisible = false
            showControls(requestFocus = true)
        }

        val showSpinner = state.buffering || !state.started
        if (binding.playerBufferingBox.isVisible != showSpinner) {
            binding.playerBufferingBox.isVisible = showSpinner
        }
        val notice = state.failoverMessage.orEmpty()
        if (binding.playerStatusText.isVisible != notice.isNotEmpty()) {
            binding.playerStatusText.isVisible = notice.isNotEmpty()
        }
        if (notice.isNotEmpty() && binding.playerStatusText.text != notice) {
            binding.playerStatusText.text = notice
        }

        // Subtle "Skipping intro" pill when auto-skip fires.
        if (state.autoSkipNoticeId != prev.autoSkipNoticeId && !state.autoSkipNotice.isNullOrBlank()) {
            quickSkipTotalSec = 0
            binding.playerQuickSkipPill.text = state.autoSkipNotice
            binding.playerQuickSkipPill.isVisible = true
            quickSkipJob?.cancel()
            quickSkipJob = overlayScope.launch {
                delay(1_800L)
                binding.playerQuickSkipPill.isVisible = false
            }
        }

        // Skip Intro / Recap / Credits pill (guarded text update -> zero relayout churn)
        val autoSkipIntro = TvSettingsStore.shouldAutoSkipIntro(
            (context.applicationContext as TvApp).settingsStore.autoSkipIntroMode,
            controller.currentLaunch?.item?.indexNumber,
        )
        val skip = state.activeSkip?.takeIf {
            !it.autoSkip &&
                !(autoSkipIntro && it.type.equals("Intro", ignoreCase = true)) &&
                !scrubbing &&
                !binding.playerUpNextBox.isVisible
        }
        val wasSkipVisible = binding.playerBtnSkip.isVisible
        if (binding.playerBtnSkip.isVisible != (skip != null)) {
            binding.playerBtnSkip.isVisible = skip != null
        }
        if (skip != null) {
            if (binding.playerBtnSkip.text != skip.label) {
                binding.playerBtnSkip.text = skip.label
            }
            if (!wasSkipVisible && !controlsVisible) {
                binding.playerBtnSkip.requestFocus()
            }
        }

        updateUpNext(state)

        // Zero text/progress formatting while HUD is hidden (protects 4K playback from GC churn).
        if (controlsVisible && !scrubbing) {
            updateClockAndProgress(state.positionMs, state.durationMs, state.speed)
        }

        val relinking = controller.isHdmiRelinking()
        val becameReady = (state.videoReady && !prev.videoReady) || (state.started && !prev.started)
        if (state.paused && !prev.paused && !relinking) {
            showControls(requestFocus = true)
        } else if (becameReady) {
            if ((!state.paused || relinking) && !scrubbing && activeDialog == null) {
                hideControls()
            } else {
                scheduleAutoHide()
            }
        } else if (!state.paused && prev.paused && !relinking) {
            scheduleAutoHide()
        }
    }

    // region Single-thumbnail scrubbing & quick skip

    /** Short Left/Right tap while watching: instant ±10s skip with floating +10s/+20s/-10s pill. */
    private fun quickSkip(direction: Int) {
        val stepSec = (BASE_SEEK_STEP_MS / 1000L).toInt()
        val now = SystemClock.uptimeMillis()
        if (now - lastQuickSkipUptime <= 1_100L && (quickSkipTotalSec * direction) > 0) {
            quickSkipTotalSec += direction * stepSec
        } else {
            quickSkipTotalSec = direction * stepSec
        }
        lastQuickSkipUptime = now
        val label = if (quickSkipTotalSec > 0) "+${quickSkipTotalSec}s" else "${quickSkipTotalSec}s"
        binding.playerQuickSkipPill.text = label
        binding.playerQuickSkipPill.isVisible = true
        quickSkipJob?.cancel()
        quickSkipJob = overlayScope.launch {
            delay(1_100L)
            binding.playerQuickSkipPill.isVisible = false
            quickSkipTotalSec = 0
        }
        controller.seekBy(direction * BASE_SEEK_STEP_MS)
    }

    private fun stepScrub(direction: Int) {
        val dur = lastState.durationMs
        if (dur <= 0L) {
            controller.seekBy(direction * BASE_SEEK_STEP_MS)
            return
        }
        // Lazily open seek preview if user scrubs before startup buffering fully cleared.
        val url = lastState.streamUrl
        if (url != null && openedPreviewUrl != url && controller.currentLaunch?.isLive != true) {
            openedPreviewUrl = url
            val chapterTimes = lastState.chapters.map { it.startMs.toLong() }.toLongArray()
            seekPreview.open(url, lastState.streamHeaders, lastState.positionMs, lastState.durationMs, lastState.buffering, chapterTimes)
        }

        val now = SystemClock.uptimeMillis()
        if (direction == lastScrubDir && now - lastScrubTapUptime <= 750L) {
            scrubTapCount++
        } else {
            lastScrubDir = direction
            scrubTapCount = 1
        }
        lastScrubTapUptime = now

        if (!scrubbing) {
            scrubbing = true
            scrubOpenedControls = !controlsVisible
            scrubTargetMs = lastState.positionMs
            autoHideJob?.cancel()
            controlsVisible = true
            binding.playerOverlayRoot.isFocusable = false
            binding.playerTopBar.isVisible = true
            binding.playerBottomBar.isVisible = true
            binding.playerBtnSkip.isVisible = false
            binding.playerSeekPreviewCard.isVisible = true
            binding.playerProgress.requestFocus()
        }

        val step = PlayerLogic.acceleratedSeekStepMs(scrubTapCount, BASE_SEEK_STEP_MS)
        scrubTargetMs = (scrubTargetMs + direction * step).coerceIn(0L, dur)
        updateClockAndProgress(scrubTargetMs, dur, lastState.speed)
        updatePreviewCardPosition(scrubTargetMs, dur)

        thumbDebounceJob?.cancel()
        seekPreview.request(scrubTargetMs)
        // Manual commit only: user presses OK/Enter/Play to jump, or Back to cancel.
        scrubCommitJob?.cancel()
    }

    private fun updatePreviewCardPosition(targetMs: Long, durationMs: Long) {
        val sec = targetMs / 1000L
        if (sec != lastPreviewTimeSec) {
            lastPreviewTimeSec = sec
            binding.playerSeekPreviewTime.text = StreamPickerView.formatClock(targetMs)
        }
        val chapterTitle = lastState.chapters
            .lastOrNull { it.startMs.toLong() <= targetMs }
            ?.title
            ?.trim()
            .orEmpty()
        if (chapterTitle != lastPreviewChapter) {
            lastPreviewChapter = chapterTitle
            binding.playerSeekPreviewChapter.text = chapterTitle
            binding.playerSeekPreviewChapter.isVisible = chapterTitle.isNotEmpty()
        }

        val applyShift = {
            val barWidth = binding.playerProgress.width
            val cardWidth = binding.playerSeekPreviewCard.width.takeIf { it > 0 } ?: previewCardWidthPx
            if (barWidth > 0 && durationMs > 0L) {
                val fraction = (targetMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
                val maxShift = (barWidth - cardWidth).coerceAtLeast(0).toFloat()
                binding.playerSeekPreviewCard.translationX = (fraction * barWidth - cardWidth / 2f).coerceIn(0f, maxShift)
            }
        }
        if (binding.playerProgress.width > 0) {
            applyShift()
        } else {
            binding.playerProgress.post { if (scrubbing) applyShift() }
        }
    }

    private fun commitScrub() {
        if (!scrubbing) return
        val target = scrubTargetMs
        val shouldHideAfter = scrubOpenedControls && !lastState.paused
        scrubbing = false
        scrubOpenedControls = false
        scrubTapCount = 0
        scrubCommitJob?.cancel()
        thumbDebounceJob?.cancel()
        binding.playerSeekPreviewCard.isVisible = false
        clearPreviewImage()
        controller.seekTo(target)
        if (shouldHideAfter) {
            scheduleAutoHide()
        } else {
            scheduleAutoHide()
        }
    }

    private fun cancelScrub() {
        val wasOpenedByScrub = scrubOpenedControls
        scrubbing = false
        scrubOpenedControls = false
        scrubTapCount = 0
        scrubCommitJob?.cancel()
        thumbDebounceJob?.cancel()
        binding.playerSeekPreviewCard.isVisible = false
        clearPreviewImage()
        if (wasOpenedByScrub && !lastState.paused) {
            hideControls()
        } else if (controlsVisible) {
            updateClockAndProgress(lastState.positionMs, lastState.durationMs, lastState.speed)
            scheduleAutoHide()
        }
    }

    private fun clearPreviewImage() {
        binding.playerSeekPreviewImg.setImageDrawable(null)
        currentPreviewBitmap = null
        lastPreviewTimeSec = -1L
        lastPreviewChapter = ""
    }

    // endregion

    // region Up Next

    private fun updateUpNext(state: NativePlaybackState) {
        val next = state.nextEpisode
        val synced = controller.currentLaunch?.syncedPrefs.orEmpty()
        val inWindow = next != null &&
            state.started &&
            PlayerLogic.shouldShowUpNext(state.positionMs, state.durationMs, state.segments, synced, state.skipPrompts)

        // If the user sought back out of the Up Next window, allow it to appear again later.
        if (!inWindow && next != null && upNextDismissedForId == next.id) {
            upNextDismissedForId = null
        }

        val shouldShow = inWindow && !scrubbing && upNextDismissedForId != next.id
        if (!shouldShow) {
            if (upNextShowingForId != null) cancelUpNext(dismissed = false)
            return
        }
        val targetNext = next
        if (upNextShowingForId == targetNext.id) return

        upNextShowingForId = targetNext.id
        binding.playerBtnSkip.isVisible = false
        binding.playerUpNextBox.isVisible = true
        val s = targetNext.parentIndexNumber
        val e = targetNext.indexNumber
        val epCode = when {
            s != null && e != null -> "S%02d · E%02d".format(s, e)
            e != null -> "Episode $e"
            else -> null
        }
        binding.playerUpNextEpCode.isVisible = !epCode.isNullOrBlank()
        if (!epCode.isNullOrBlank()) binding.playerUpNextEpCode.text = epCode
        binding.playerUpNextTitle.text = targetNext.name.takeIf { it.isNotBlank() }
            ?: targetNext.episodeSubtitle
            ?: targetNext.displayTitle
        val client = controller.currentLaunch?.client
        val thumbUrl = client?.let { ArtworkUrls.landscape(it, targetNext, maxWidth = 320) }
        if (thumbUrl != null) {
            binding.playerUpNextThumb.load(thumbUrl) {
                size(256, 144)
                scale(Scale.FILL)
                crossfade(120)
            }
        } else {
            binding.playerUpNextThumb.setImageDrawable(null)
        }

        val countdownSec = synced["nextCountdown"]?.toIntOrNull()?.coerceIn(5, 30) ?: 15
        upNextJob?.cancel()
        upNextJob = overlayScope.launch {
            var remaining = countdownSec
            while (remaining > 0) {
                binding.playerUpNextKicker.text = "UP NEXT  ·  Playing in ${remaining}s"
                delay(1000L)
                // Pause countdown while paused, in a dialog, or while Stream Picker is open.
                while (lastState.paused || activeDialog != null || !binding.root.isVisible) {
                    delay(300L)
                }
                remaining--
            }
            if (upNextShowingForId == targetNext.id) {
                val binge = controller.currentLaunch?.source?.aiostreams?.bingeGroup
                cancelUpNext(dismissed = true)
                onPlayEpisode(targetNext, true, binge)
            }
        }
        if (!controlsVisible) {
            binding.playerBtnPlayNext.requestFocus()
        }
    }

    private fun cancelUpNext(dismissed: Boolean) {
        if (dismissed) {
            upNextDismissedForId = upNextShowingForId ?: lastState.nextEpisode?.id
        }
        upNextShowingForId = null
        upNextJob?.cancel()
        upNextJob = null
        binding.playerUpNextBox.isVisible = false
    }

    // endregion

    // region Track / Chapter / Episode / Speed-Fit sheets

    private fun openAudioDialog(showAll: Boolean = false) {
        val allTracks = lastState.tracks.filter { it.type == "audio" }
        if (allTracks.isEmpty()) return
        val settings = (context.applicationContext as TvApp).settingsStore
        val preferred = controller.currentLaunch?.audioLanguages.orEmpty()
        val filtered = if (!showAll && settings.filterTracksToPreferred && preferred.isNotEmpty()) {
            allTracks.filter { t ->
                t.id == lastState.activeAudioId ||
                    TvSettingsStore.matchesPreferredLanguage(t.language, PlayerLogic.formatTrackLabel(t), preferred)
            }
        } else {
            allTracks
        }
        val shown = filtered.ifEmpty { allTracks }
        val hiddenCount = allTracks.size - shown.size
        val items = ArrayList<Pair<String, () -> Unit>>(shown.size + 1)
        var selectedIdx = -1
        for (t in shown) {
            if (t.id == lastState.activeAudioId) selectedIdx = items.size
            items += PlayerLogic.formatTrackLabel(t) to { controller.selectAudio(t.id) }
        }
        if (hiddenCount > 0) {
            items += "Show all languages (${allTracks.size})" to { openAudioDialog(showAll = true) }
        }
        showListDialog("Audio Track", items.map { it.first }, selectedIdx, anchor = binding.playerBtnAudio) { which ->
            items[which].second()
        }
    }

    private fun openSubtitlesDialog(showAll: Boolean = false) {
        val allEmbedded = lastState.tracks.filter { it.type == "subtitle" }
        val loadedUrls = allEmbedded.mapNotNullTo(HashSet()) { it.url }
        val allExternal = lastState.externalSubtitles.filter { it.url !in loadedUrls }
        val settings = (context.applicationContext as TvApp).settingsStore
        val preferred = controller.currentLaunch?.subtitleLanguages.orEmpty()
        val filterActive = !showAll && settings.filterTracksToPreferred && preferred.isNotEmpty()

        val embedded = if (filterActive) {
            allEmbedded.filter { t ->
                t.id == lastState.activeSubtitleId ||
                    t.forced ||
                    TvSettingsStore.matchesPreferredLanguage(t.language, PlayerLogic.formatTrackLabel(t), preferred)
            }.ifEmpty { allEmbedded }
        } else {
            allEmbedded
        }
        val external = if (filterActive) {
            allExternal.filter { ext ->
                TvSettingsStore.matchesPreferredLanguage(ext.language, ext.title, preferred)
            }
        } else {
            allExternal
        }
        val totalTracks = allEmbedded.size + allExternal.size
        val shownTracks = embedded.size + external.size
        val hiddenCount = totalTracks - shownTracks

        val items = ArrayList<Pair<String, () -> Unit>>()
        var selectedIdx = if (lastState.activeSubtitleId == null) 0 else -1
        items += "Off" to { controller.selectSubtitle(null) }
        for (t in embedded) {
            if (t.id == lastState.activeSubtitleId) selectedIdx = items.size
            items += PlayerLogic.formatTrackLabel(t) to { controller.selectSubtitle(t.id) }
        }
        for (ext in external) {
            items += "[Addon] ${ext.title}" to { controller.addExternalSubtitle(ext) }
        }
        if (hiddenCount > 0) {
            items += "Show all languages ($totalTracks)" to { openSubtitlesDialog(showAll = true) }
        }
        val curDelaySec = lastState.subtitleDelayMs / 1000.0
        items += "Timing: -0.5s (now ${"%.1f".format(curDelaySec)}s)" to {
            controller.setSubtitleDelayMs(lastState.subtitleDelayMs - 500.0)
        }
        items += "Timing: +0.5s (now ${"%.1f".format(curDelaySec)}s)" to {
            controller.setSubtitleDelayMs(lastState.subtitleDelayMs + 500.0)
        }
        if (lastState.subtitleDelayMs != 0.0) {
            items += "Timing: Reset (0.0s)" to { controller.setSubtitleDelayMs(0.0) }
        }
        for ((scale, name) in PlayerLogic.SUBTITLE_SCALES) {
            val mark = if (lastState.subtitleScale == scale) " · Active" else ""
            items += "Size: $name$mark" to { controller.setSubtitleScale(scale) }
        }
        showListDialog("Subtitles", items.map { it.first }, selectedIdx, anchor = binding.playerBtnSubs) { which ->
            items[which].second()
        }
    }

    private fun openChaptersDialog() {
        val chapters = lastState.chapters
        if (chapters.isEmpty()) {
            showListDialog("Chapters", listOf("No chapters available"), -1, anchor = binding.playerBtnChapters) {}
            return
        }
        val curMs = lastState.positionMs
        val currentIdx = chapters.indexOfLast { it.startMs <= curMs }
        val labels = chapters.mapIndexed { idx, ch ->
            val time = StreamPickerView.formatClock(ch.startMs.toLong())
            val title = ch.title?.takeIf { it.isNotBlank() } ?: "Chapter ${idx + 1}"
            "$time  ·  $title"
        }
        val thumbs = chapters.map { ch -> seekPreview.cachedChapterThumbnail(ch.startMs.toLong()) }
        showListDialog("Chapters", labels, currentIdx, thumbnails = thumbs, anchor = binding.playerBtnChapters) { which ->
            controller.seekTo(chapters[which].startMs.toLong())
        }
    }

    private fun openEpisodesDialog() {
        val eps = lastState.seasonEpisodes
        if (eps.isEmpty()) return
        val launch = controller.currentLaunch
        val currentId = launch?.item?.id
        val binge = launch?.source?.aiostreams?.bingeGroup
        val currentIdx = eps.indexOfFirst { it.id == currentId }
        val labels = eps.map { ep -> ep.episodeSubtitle ?: ep.displayTitle }
        val thumbUrls = launch?.client?.let { c -> eps.map { ep -> ArtworkUrls.landscape(c, ep, maxWidth = 240) } }
        showListDialog("Episodes", labels, currentIdx, imageUrls = thumbUrls, anchor = binding.playerBtnEpisodes) { which ->
            val picked = eps[which]
            if (picked.id != currentId) {
                cancelUpNext(dismissed = true)
                onPlayEpisode(picked, false, binge)
            }
        }
    }

    private fun openSpeedFitDialog() {
        val items = ArrayList<Pair<String, () -> Unit>>()
        var selectedIdx = -1
        for (spd in PlayerLogic.PLAYBACK_SPEEDS) {
            if (lastState.speed == spd) selectedIdx = items.size
            items += "Speed: ${spd}×" to { controller.setSpeed(spd) }
        }
        for (fit in Fit.entries) {
            val name = when (fit) {
                Fit.FIT -> "Fit (Original)"
                Fit.CROP -> "Crop (Fill Screen)"
                Fit.STRETCH -> "Stretch"
            }
            val mark = if (lastState.fit == fit) " · Active" else ""
            items += "Video: $name$mark" to { controller.setFit(fit) }
        }
        val statsMark = if (statsVisible) "On" else "Off"
        items += "Playback Stats: $statsMark" to { toggleStatsOverlay() }
        showListDialog("Options", items.map { it.first }, selectedIdx, anchor = binding.playerBtnSpeedFit) { which ->
            items[which].second()
        }
    }

    private fun toggleStatsOverlay() {
        statsVisible = !statsVisible
        binding.playerStatsBox.isVisible = statsVisible
        statsJob?.cancel()
        statsJob = null
        lastStatsRxBytes = -1L
        lastStatsUptimeMs = 0L
        if (!statsVisible) return
        statsJob = overlayScope.launch {
            while (statsVisible) {
                renderStatsRows()
                delay(1_000L)
            }
        }
    }

    private fun renderStatsRows() {
        val raw = controller.playbackStats()
        val baseRows = if (raw != null) PlayerLogic.formatPlaybackStats(raw) else emptyList()
        val rows = ArrayList<Pair<String, String>>(baseRows.size + 2)

        // Compute live app network download speed via TrafficStats (covers both ExoPlayer & mpv).
        val nowUptime = SystemClock.elapsedRealtime()
        val curRx = TrafficStats.getUidRxBytes(Process.myUid())
        val speedText = if (curRx >= 0L && lastStatsRxBytes >= 0L && nowUptime > lastStatsUptimeMs) {
            val bytesPerSec = ((curRx - lastStatsRxBytes).coerceAtLeast(0L) * 1000.0) / (nowUptime - lastStatsUptimeMs)
            val mbps = (bytesPerSec * 8.0) / 1_000_000.0
            val mbs = bytesPerSec / (1024.0 * 1024.0)
            String.format(java.util.Locale.US, "%.1f Mbps (%.1f MB/s)", mbps, mbs)
        } else {
            null
        }
        if (curRx >= 0L) {
            lastStatsRxBytes = curRx
            lastStatsUptimeMs = nowUptime
        }

        // True total resident app memory (PSS — what Android's OOM killer actually measures).
        Debug.getMemoryInfo(statsMemInfo)
        val totalPssMb = statsMemInfo.totalPss / 1024

        for ((label, value) in baseRows) {
            if (label == "Buffer") {
                rows += label to value
                if (speedText != null) rows += "Download" to speedText
            } else if (label == "Memory") {
                rows += "Memory" to if (totalPssMb > 0) "${totalPssMb} MB total ($value)" else value
            } else {
                rows += label to value
            }
        }
        if (rows.none { it.first == "Download" } && speedText != null && baseRows.isNotEmpty()) {
            rows += "Download" to speedText
        }
        val container = binding.playerStatsRows
        container.removeAllViews()
        val density = context.resources.displayMetrics.density
        val padV = (3 * density).toInt()
        val gap = (10 * density).toInt()
        val labelColor = context.getColor(R.color.tv_text_secondary)
        val valueColor = context.getColor(R.color.tv_text_primary)
        val warnColor = context.getColor(R.color.tv_error)

        if (rows.isEmpty()) {
            val tv = TextView(context).apply {
                text = "Waiting for playback stats…"
                setTextColor(labelColor)
                textSize = 12f
            }
            container.addView(tv)
            return
        }

        for ((label, value) in rows) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, padV, 0, padV)
            }
            val labelTv = TextView(context).apply {
                text = label
                setTextColor(labelColor)
                textSize = 12f
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = gap }
            }
            val isDroppedWarn = label == "Frames" && !value.contains("0 dropped")
            val valueTv = TextView(context).apply {
                text = value
                setTextColor(if (isDroppedWarn) warnColor else valueColor)
                textSize = 12f
                typeface = Typeface.MONOSPACE
                gravity = Gravity.END
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            row.addView(labelTv)
            row.addView(valueTv)
            container.addView(row)
        }
    }

    private fun showListDialog(
        title: String,
        labels: List<String>,
        selectedIdx: Int = -1,
        thumbnails: List<Bitmap?>? = null,
        imageUrls: List<String?>? = null,
        anchor: View? = null,
        onSelect: (Int) -> Unit,
    ) {
        autoHideJob?.cancel()
        activeDialog?.dismiss()
        activeDialog = TvContextMenu.show(
            context = context,
            title = title,
            items = labels,
            selectedIndex = selectedIdx,
            thumbnails = thumbnails,
            imageUrls = imageUrls,
            anchor = anchor,
            onDismiss = {
                activeDialog = null
                scheduleAutoHide()
            },
            onPick = onSelect,
        )
    }

    private fun updateSeekThumbScale(active: Boolean) {
        val scale = if (active) 1.35f else 0.8f
        binding.playerSeekThumb.animate().cancel()
        binding.playerSeekThumb.animate().scaleX(scale).scaleY(scale).setDuration(90L).start()
    }

    private fun updateSeekThumbPosition(posMs: Long, durMs: Long) {
        val barWidth = binding.playerProgress.width
        val thumbW = binding.playerSeekThumb.width
        if (barWidth <= 0 || durMs <= 0L) return
        val fraction = (posMs.toFloat() / durMs.toFloat()).coerceIn(0f, 1f)
        val maxX = (barWidth - thumbW).coerceAtLeast(0).toFloat()
        binding.playerSeekThumb.translationX = (fraction * barWidth - thumbW / 2f).coerceIn(0f, maxX)
    }

    // endregion

    private fun updateClockAndProgress(posMs: Long, durMs: Long, speed: Double) {
        val posSec = posMs / 1000L
        val durSec = durMs / 1000L
        val durChanged = durSec != lastRenderedDurSec
        if (posSec != lastRenderedPosSec || durChanged) {
            lastRenderedPosSec = posSec
            lastRenderedDurSec = durSec
            binding.playerTime.text = if (durMs > 0L) {
                "${StreamPickerView.formatClock(posMs)}  /  ${StreamPickerView.formatClock(durMs)}"
            } else {
                StreamPickerView.formatClock(posMs)
            }
            binding.playerProgress.progress = if (durMs > 0L) {
                ((posMs.coerceIn(0L, durMs) * 1000L) / durMs).toInt()
            } else {
                0
            }
            updateSeekThumbPosition(posMs, durMs)
            updateSeekThumbScale(binding.playerProgress.hasFocus() || scrubbing)
        }
        val nowMs = System.currentTimeMillis()
        val minute = nowMs / 60_000L
        val endsKey = "$minute:$durSec:$speed:${posSec / 30L}"
        if (minute != lastRenderedMinute || durChanged || endsKey != lastRenderedEndsKey) {
            lastRenderedMinute = minute
            lastRenderedEndsKey = endsKey
            binding.playerClock.text = PlayerLogic.formatCurrentClock(nowMs, is24Hour)
            val ends = PlayerLogic.formatEndsAt(nowMs, posMs, durMs, speed, is24Hour)
            binding.playerEndsAt.isVisible = ends.isNotEmpty()
            if (ends.isNotEmpty()) binding.playerEndsAt.text = ends
        }
    }

    private fun showControls(requestFocus: Boolean, focusSeekBar: Boolean = false) {
        controlsVisible = true
        binding.playerOverlayRoot.isFocusable = false
        binding.playerTopBar.isVisible = true
        binding.playerBottomBar.isVisible = lastState.error == null
        updateClockAndProgress(lastState.positionMs, lastState.durationMs, lastState.speed)
        if (requestFocus && lastState.error == null) {
            if (focusSeekBar) {
                binding.playerProgress.requestFocus()
            } else {
                binding.playerBtnPlayPause.requestFocus()
            }
        }
        scheduleAutoHide()
    }

    private fun hideControls() {
        controlsVisible = false
        autoHideJob?.cancel()
        binding.playerTopBar.isVisible = false
        binding.playerBottomBar.isVisible = false
        focusHiddenFallback()
    }

    private fun focusHiddenFallback() {
        when {
            binding.playerUpNextBox.isVisible -> {
                binding.playerOverlayRoot.isFocusable = false
                binding.playerBtnPlayNext.requestFocus()
            }
            binding.playerBtnSkip.isVisible -> {
                binding.playerOverlayRoot.isFocusable = false
                binding.playerBtnSkip.requestFocus()
            }
            else -> {
                binding.playerOverlayRoot.isFocusable = true
                binding.playerOverlayRoot.requestFocus()
            }
        }
    }

    private fun scheduleAutoHide() {
        autoHideJob?.cancel()
        if (lastState.paused || lastState.error != null || !lastState.started || scrubbing || activeDialog != null) return
        autoHideJob = overlayScope.launch {
            delay(AUTO_HIDE_MS)
            if (!lastState.paused && lastState.error == null && lastState.started && !scrubbing && activeDialog == null) {
                hideControls()
            }
        }
    }

    private fun otherEngine(current: String): String =
        if (current == NativePlaybackState.ENGINE_MPV) NativePlaybackState.ENGINE_EXO else NativePlaybackState.ENGINE_MPV

    companion object {
        private const val BASE_SEEK_STEP_MS = 10_000L
        private const val AUTO_HIDE_MS = 4_000L
        private const val THUMB_DEBOUNCE_MS = 120L
        private const val SCRUB_AUTO_COMMIT_MS = 900L
    }
}
