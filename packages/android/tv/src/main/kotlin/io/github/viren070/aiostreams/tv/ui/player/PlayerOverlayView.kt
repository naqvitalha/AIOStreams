package io.github.viren070.aiostreams.tv.ui.player

import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import io.github.viren070.aiostreams.tv.databinding.ViewPlayerOverlayBinding
import io.github.viren070.aiostreams.tv.player.NativePlaybackState
import io.github.viren070.aiostreams.tv.player.NativePlayerController
import io.github.viren070.aiostreams.tv.ui.picker.StreamPickerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Checkpoint 4 minimal native playback overlay over video_stage.
 * Zero per-frame UI churn when hidden; Checkpoint 5 expands this into full HUD + single-thumb preview.
 */
class PlayerOverlayView(
    inflater: LayoutInflater,
    parent: ViewGroup,
    private val controller: NativePlayerController,
    parentScope: CoroutineScope,
    private val onOpenStreamSwitcher: () -> Unit,
    private val onRequestClose: () -> Unit,
) {
    val binding = ViewPlayerOverlayBinding.inflate(inflater, parent, false)
    private val overlayScope = CoroutineScope(SupervisorJob(parentScope.coroutineContext[Job]) + Dispatchers.Main.immediate)

    private var controlsVisible = true
    private var autoHideJob: Job? = null
    private var lastState = NativePlaybackState()
    private var lastRenderedPosSec = -1L
    private var lastRenderedDurSec = -1L
    private var lastRenderedTitle = ""
    private var lastRenderedSubtitle = ""
    private var lastRenderedEngine = ""

    init {
        binding.playerBtnPlayPause.setOnClickListener {
            controller.togglePause()
            showControls(requestFocus = false)
        }
        binding.playerBtnRew.setOnClickListener {
            controller.seekBy(-SEEK_STEP_MS)
            showControls(requestFocus = false)
        }
        binding.playerBtnFfw.setOnClickListener {
            controller.seekBy(SEEK_STEP_MS)
            showControls(requestFocus = false)
        }
        binding.playerBtnStreams.setOnClickListener {
            autoHideJob?.cancel()
            onOpenStreamSwitcher()
        }
        binding.playerBtnEngine.setOnClickListener {
            controller.switchEngine(otherEngine(lastState.engineName))
            showControls(requestFocus = false)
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

    /** Intercepts Fire TV remote playback keys cleanly (both DOWN and UP for handled media keys). */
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
                    controller.togglePause()
                    showControls(requestFocus = false)
                }
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                if (isDown && !hasError) {
                    controller.setPaused(false)
                    showControls(requestFocus = false)
                }
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                if (isDown && !hasError) {
                    controller.setPaused(true)
                    showControls(requestFocus = true)
                }
                return true
            }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                if (isDown && !hasError) {
                    controller.seekBy(SEEK_STEP_MS)
                    showControls(requestFocus = false)
                }
                return true
            }
            KeyEvent.KEYCODE_MEDIA_REWIND -> {
                if (isDown && !hasError) {
                    controller.seekBy(-SEEK_STEP_MS)
                    showControls(requestFocus = false)
                }
                return true
            }
            KeyEvent.KEYCODE_MEDIA_STOP -> {
                if (isDown) onRequestClose()
                return true
            }
        }

        if (hasError || !isDown) return false

        if (!controlsVisible) {
            return when (code) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    controller.togglePause()
                    showControls(requestFocus = true)
                    true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    controller.seekBy(-SEEK_STEP_MS)
                    showControls(requestFocus = true)
                    true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    controller.seekBy(SEEK_STEP_MS)
                    showControls(requestFocus = true)
                    true
                }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MENU -> {
                    showControls(requestFocus = true)
                    true
                }
                else -> false
            }
        } else {
            scheduleAutoHide()
            return false
        }
    }

    /** Back hides HUD first if playing & visible, otherwise stops playback. */
    fun handleBack(): Boolean {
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
        autoHideJob?.cancel()
        overlayScope.cancel()
    }

    private fun render(state: NativePlaybackState) {
        val prev = lastState
        lastState = state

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
            val engLabel = if (state.engineName == NativePlaybackState.ENGINE_MPV) "mpv" else "ExoPlayer"
            val altLabel = if (state.engineName == NativePlaybackState.ENGINE_MPV) "ExoPlayer" else "mpv"
            binding.playerEngineBadge.text = engLabel
            binding.playerBtnEngine.text = "Use $altLabel"
            binding.playerErrSwitchEngine.text = "Try $altLabel"
        }

        if (state.paused != prev.paused) {
            binding.playerBtnPlayPause.text = if (state.paused) "Play" else "Pause"
        }

        val hasError = state.error != null
        val hadError = prev.error != null
        if (hasError) {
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

        // Zero text/progress formatting while HUD is hidden (protects 4K playback from GC churn).
        if (controlsVisible) {
            updateClockAndProgress(state)
        }

        if (state.paused && !prev.paused) {
            showControls(requestFocus = true)
        } else if ((!state.paused && prev.paused) || (state.started && !prev.started)) {
            scheduleAutoHide()
        }
    }

    private fun updateClockAndProgress(state: NativePlaybackState) {
        val posSec = state.positionMs / 1000L
        val durSec = state.durationMs / 1000L
        if (posSec != lastRenderedPosSec || durSec != lastRenderedDurSec) {
            lastRenderedPosSec = posSec
            lastRenderedDurSec = durSec
            binding.playerTime.text = if (state.durationMs > 0L) {
                "${StreamPickerView.formatClock(state.positionMs)}  /  ${StreamPickerView.formatClock(state.durationMs)}"
            } else {
                StreamPickerView.formatClock(state.positionMs)
            }
            binding.playerProgress.progress = if (state.durationMs > 0L) {
                ((state.positionMs.coerceIn(0L, state.durationMs) * 1000L) / state.durationMs).toInt()
            } else {
                0
            }
        }
    }

    private fun showControls(requestFocus: Boolean) {
        controlsVisible = true
        binding.playerOverlayRoot.isFocusable = false
        binding.playerTopBar.isVisible = true
        binding.playerBottomBar.isVisible = lastState.error == null
        updateClockAndProgress(lastState)
        if (requestFocus && lastState.error == null) {
            binding.playerBtnPlayPause.requestFocus()
        }
        scheduleAutoHide()
    }

    private fun hideControls() {
        controlsVisible = false
        autoHideJob?.cancel()
        binding.playerTopBar.isVisible = false
        binding.playerBottomBar.isVisible = false
        binding.playerOverlayRoot.isFocusable = true
        binding.playerOverlayRoot.requestFocus()
    }

    private fun scheduleAutoHide() {
        autoHideJob?.cancel()
        if (lastState.paused || lastState.error != null || !lastState.started) return
        autoHideJob = overlayScope.launch {
            delay(AUTO_HIDE_MS)
            if (!lastState.paused && lastState.error == null && lastState.started) {
                hideControls()
            }
        }
    }

    private fun otherEngine(current: String): String =
        if (current == NativePlaybackState.ENGINE_MPV) NativePlaybackState.ENGINE_EXO else NativePlaybackState.ENGINE_MPV

    companion object {
        private const val SEEK_STEP_MS = 10_000L
        private const val AUTO_HIDE_MS = 4_000L
    }
}
