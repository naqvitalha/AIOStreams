package io.github.viren070.aiostreams.tv

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import io.github.viren070.aiostreams.tv.data.SessionManager
import io.github.viren070.aiostreams.tv.data.SessionPhase
import io.github.viren070.aiostreams.tv.data.SessionStore
import io.github.viren070.aiostreams.tv.data.TvWatchNext
import io.github.viren070.aiostreams.tv.databinding.ActivityTvMainBinding
import io.github.viren070.aiostreams.tv.player.NativePlayerController
import io.github.viren070.aiostreams.tv.player.PlaybackLaunchRequest
import io.github.viren070.aiostreams.tv.ui.auth.LoadingView
import io.github.viren070.aiostreams.tv.ui.auth.ProfilesView
import io.github.viren070.aiostreams.tv.ui.auth.ServersView
import io.github.viren070.aiostreams.tv.ui.auth.SignInView
import io.github.viren070.aiostreams.tv.ui.auth.UnreachableView
import io.github.viren070.aiostreams.tv.ui.browse.TvVoiceSearch
import io.github.viren070.aiostreams.tv.ui.home.TvShellView
import io.github.viren070.aiostreams.tv.ui.picker.StreamPickerView
import io.github.viren070.aiostreams.tv.ui.player.OledScreensaverOverlay
import io.github.viren070.aiostreams.tv.ui.player.PlayerOverlayView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference

class TvMainActivity : ComponentActivity() {

    private lateinit var binding: ActivityTvMainBinding
    private lateinit var uiScope: CoroutineScope
    private lateinit var session: SessionManager
    private lateinit var playerController: NativePlayerController
    private lateinit var voiceSearch: TvVoiceSearch
    private lateinit var watchNext: TvWatchNext

    private var activeScreen: Any? = null
    private var readySessionKey: String? = null
    private var lastBackPressMs = 0L
    private var pendingOpenItemId: String? = null

    private var playerOverlay: PlayerOverlayView? = null
    private var playerStreamPicker: StreamPickerView? = null
    private var playbackReturnFocus: WeakReference<View>? = null
    private var switchingEpisodeInPlayer = false
    private lateinit var oledScreensaver: OledScreensaverOverlay
    private var screensaverJob: Job? = null
    private var lastPlaybackActivelyPlaying = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityTvMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        // ui_container paints the solid background; drop windowBackground to avoid full-screen 2x overdraw.
        window.setBackgroundDrawable(null)

        uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val app = application as TvApp
        voiceSearch = TvVoiceSearch(this)
        watchNext = TvWatchNext(applicationContext)
        playerController = NativePlayerController(
            activity = this,
            videoStage = binding.videoStage,
            scope = uiScope,
        )
        oledScreensaver = OledScreensaverOverlay(this, uiScope)
        binding.root.addView(
            oledScreensaver.root,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        uiScope.launch {
            playerController.uiState.collect { st ->
                val activelyPlaying = st.active && !st.paused && st.error == null
                if (activelyPlaying != lastPlaybackActivelyPlaying) {
                    lastPlaybackActivelyPlaying = activelyPlaying
                    resetScreensaverTimer()
                }
            }
        }
        if (savedInstanceState == null) handleIncomingIntent(intent)
        session = SessionManager(
            http = app.httpClient,
            store = SessionStore(applicationContext),
            scope = uiScope,
        )

        uiScope.launch {
            session.phase.collect(::renderPhase)
        }
        session.start()

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (playerStreamPicker != null) {
                        closePlayerStreamPicker()
                        return
                    }
                    val overlay = playerOverlay
                    if (overlay != null) {
                        overlay.handleBack()
                        return
                    }
                    val phase = session.phase.value
                    when {
                        phase is SessionPhase.SignIn && phase.needPinFor != null -> {
                            session.cancelSecondStepPin()
                        }
                        phase is SessionPhase.SignIn && session.store.hasSavedServers() -> {
                            session.showServers()
                        }
                        phase is SessionPhase.ProfilePicker -> {
                            val profiles = activeScreen as? ProfilesView
                            if (profiles?.handleBack() == true) return
                            session.cancelProfilePicker()
                        }
                        phase is SessionPhase.Ready -> {
                            val shell = activeScreen as? TvShellView
                            if (shell?.handleBack() == true) {
                                lastBackPressMs = 0L
                                return
                            }
                            handleRootBackExit()
                        }
                        else -> handleRootBackExit()
                    }
                }
            },
        )
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (oledScreensaver.isShowing) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                oledScreensaver.dismiss()
                resetScreensaverTimer()
            }
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN) {
            resetScreensaverTimer()
        }
        if (playerStreamPicker == null) {
            val overlay = playerOverlay
            if (overlay != null && overlay.dispatchKey(event)) {
                return true
            }
            if (overlay == null) {
                val shell = activeScreen as? TvShellView
                if (shell != null && shell.dispatchKeyEvent(event)) {
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onStart() {
        super.onStart()
        session.onForeground()
        val ready = session.phase.value as? SessionPhase.Ready
        if (ready != null) {
            playerController.flushPendingStops(ready.client, ready.user.id)
        }
        if (!playerController.isActive) {
            (activeScreen as? TvShellView)?.onForeground()
        }
        resetScreensaverTimer()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) resetScreensaverTimer()
    }

    override fun onStop() {
        screensaverJob?.cancel()
        screensaverJob = null
        oledScreensaver.dismiss()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        playerController.onActivityStop()
        session.onBackground()
        super.onStop()
    }

    private fun resetScreensaverTimer() {
        val delaySec = (application as TvApp).settingsStore.oledScreensaverSec
        val keepAwake = delaySec > 0 || lastPlaybackActivelyPlaying
        if (keepAwake) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        screensaverJob?.cancel()
        screensaverJob = null
        if (delaySec <= 0 || lastPlaybackActivelyPlaying) {
            oledScreensaver.dismiss()
            return
        }
        if (oledScreensaver.isShowing) return
        screensaverJob = uiScope.launch {
            delay(delaySec * 1000L)
            if (!lastPlaybackActivelyPlaying && (application as TvApp).settingsStore.oledScreensaverSec > 0) {
                oledScreensaver.show(currentFocus)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onDestroy() {
        teardownPlayerOverlay()
        playerController.release()
        voiceSearch.release()
        watchNext.release()
        (activeScreen as? TvShellView)?.destroy()
        session.destroy()
        uiScope.cancel()
        super.onDestroy()
    }

    private fun handleIncomingIntent(intent: Intent?) {
        val fromUri = intent?.data?.takeIf { it.scheme == "aiostreams-tv" && it.host == "item" }
            ?.lastPathSegment?.takeIf { it.isNotBlank() }
        val itemId = (fromUri ?: intent?.getStringExtra(TvWatchNext.EXTRA_OPEN_ITEM_ID))
            ?.takeIf { it.isNotBlank() } ?: return
        if (playerController.isActive || playerOverlay != null) {
            playerController.stop(notifyStopped = true)
        }
        val shell = activeScreen as? TvShellView
        if (shell != null) {
            shell.openItemById(itemId)
        } else {
            pendingOpenItemId = itemId
        }
    }

    private fun startPlayback(request: PlaybackLaunchRequest) {
        switchingEpisodeInPlayer = false
        if (playbackReturnFocus == null) {
            playbackReturnFocus = WeakReference(currentFocus)
        }
        binding.uiContainer.visibility = View.INVISIBLE
        teardownPlayerOverlay()

        val overlay = PlayerOverlayView(
            inflater = layoutInflater,
            parent = binding.root,
            controller = playerController,
            parentScope = uiScope,
            onOpenStreamSwitcher = ::openPlayerStreamPicker,
            onPlayEpisode = { nextEp, markFinished, bingeGroup ->
                val shell = activeScreen as? TvShellView ?: return@PlayerOverlayView
                switchingEpisodeInPlayer = true
                if (markFinished) {
                    playerController.markFinishedAndStop(notifyStopped = true)
                } else {
                    playerController.stop(notifyStopped = true)
                }
                playerOverlay?.showEpisodeLoading(nextEp)
                shell.playEpisodeFromPlayer(nextEp, bingeGroup) {
                    // Fallback to Stream Picker if no playable stream was auto-picked: reveal shell UI cleanly.
                    switchingEpisodeInPlayer = false
                    teardownPlayerOverlay()
                    binding.uiContainer.visibility = View.VISIBLE
                }
            },
            onRequestClose = {
                if (switchingEpisodeInPlayer) {
                    switchingEpisodeInPlayer = false
                    val shell = activeScreen as? TvShellView
                    shell?.cancelAutoPlay()
                    shell?.onReturnedFromPlayback()
                    teardownPlayerOverlay()
                    binding.uiContainer.visibility = View.VISIBLE
                    val saved = playbackReturnFocus?.get()?.takeIf { it.isAttachedToWindow }
                    playbackReturnFocus = null
                    if (saved?.requestFocus() != true) {
                        (activeScreen as? TvShellView)?.focusAfterPlayback()
                    }
                } else {
                    playerController.stop()
                }
            },
        )
        playerOverlay = overlay
        binding.root.addView(overlay.binding.root)

        val wrapped = request.copy(
            onStopped = { itemId, positionMs, durationMs, finished ->
                request.onStopped?.invoke(itemId, positionMs, durationMs, finished)
                exitPlaybackUi(itemId, positionMs, durationMs, finished)
            },
        )
        playerController.play(wrapped)
    }

    private fun openPlayerStreamPicker() {
        val shell = activeScreen as? TvShellView ?: return
        val launch = playerController.currentLaunch ?: return
        closePlayerStreamPicker(restoreOverlay = false)
        // Hide playerOverlay while picker is open: zero overdraw & prevents D-pad focus bleed.
        playerOverlay?.binding?.root?.visibility = View.GONE
        val picker = StreamPickerView(
            inflater = layoutInflater,
            parent = binding.root,
            item = launch.item,
            initialStartMs = playerController.uiState.value.positionMs,
            playingSourceId = playerController.uiState.value.sourceId,
            autoPickSingle = false,
            canRefresh = shell.canRefreshVersions,
            syncedQuickFiltersRaw = shell.syncedQuickFiltersRaw,
            client = shell.phase.client,
            userId = shell.phase.user.id,
            prefetchCache = shell.prefetchCache,
            parentScope = uiScope,
            onPickSource = { source, allSources, playSessionId, _ ->
                closePlayerStreamPicker(restoreOverlay = true)
                playerController.switchSource(source, allSources, playSessionId)
            },
        )
        playerStreamPicker = picker
        binding.root.addView(picker.binding.root)
    }

    private fun closePlayerStreamPicker(restoreOverlay: Boolean = true) {
        val cur = playerStreamPicker ?: return
        playerStreamPicker = null
        binding.root.removeView(cur.binding.root)
        cur.destroy()
        if (restoreOverlay) {
            playerOverlay?.binding?.root?.visibility = View.VISIBLE
            playerOverlay?.onStreamPickerClosed()
        }
    }

    private fun exitPlaybackUi(itemId: String, positionMs: Long, durationMs: Long, finished: Boolean) {
        val shell = activeScreen as? TvShellView
        shell?.onPlaybackStopped(itemId, positionMs, durationMs, finished)
        if (switchingEpisodeInPlayer) {
            return
        }
        shell?.onReturnedFromPlayback()
        teardownPlayerOverlay()
        binding.uiContainer.visibility = View.VISIBLE
        val saved = playbackReturnFocus?.get()?.takeIf { it.isAttachedToWindow }
        playbackReturnFocus = null
        if (saved?.requestFocus() != true) {
            shell?.focusAfterPlayback()
        }
    }

    private fun teardownPlayerOverlay() {
        closePlayerStreamPicker(restoreOverlay = false)
        val cur = playerOverlay ?: return
        playerOverlay = null
        binding.root.removeView(cur.binding.root)
        cur.destroy()
    }

    private fun handleRootBackExit() {
        val now = SystemClock.uptimeMillis()
        if (now - lastBackPressMs <= 2000L) {
            moveTaskToBack(true)
        } else {
            lastBackPressMs = now
            Toast.makeText(
                this,
                "Press Back again to exit",
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    private fun renderPhase(phase: SessionPhase) {
        val host = binding.uiContainer
        if (phase !is SessionPhase.Ready && playerController.isActive) {
            playerController.stop()
        }
        when (phase) {
            is SessionPhase.Loading -> {
                val view = (activeScreen as? LoadingView) ?: LoadingView(layoutInflater, host).also {
                    swapContent(it, it.binding.root)
                }
                view.bind(phase)
            }
            is SessionPhase.Servers -> {
                val view = (activeScreen as? ServersView) ?: ServersView(layoutInflater, host, session).also {
                    swapContent(it, it.binding.root)
                }
                view.bind(phase)
            }
            is SessionPhase.SignIn -> {
                val view = (activeScreen as? SignInView) ?: SignInView(layoutInflater, host, session).also {
                    swapContent(it, it.binding.root)
                }
                view.bind(phase)
            }
            is SessionPhase.ProfilePicker -> {
                val view = (activeScreen as? ProfilesView) ?: ProfilesView(layoutInflater, host, session).also {
                    swapContent(it, it.binding.root)
                }
                view.bind(phase)
            }
            is SessionPhase.Unreachable -> {
                val view = (activeScreen as? UnreachableView) ?: UnreachableView(layoutInflater, host, session).also {
                    swapContent(it, it.binding.root)
                }
                view.bind(phase)
            }
            is SessionPhase.Ready -> {
                val key = "${phase.server.base}|${phase.user.id}|${phase.client.token}"
                if (activeScreen !is TvShellView || readySessionKey != key) {
                    (activeScreen as? TvShellView)?.destroy()
                    activeScreen = null
                    readySessionKey = key
                    val shell = TvShellView(
                        inflater = layoutInflater,
                        parent = host,
                        initialPhase = phase,
                        session = session,
                        voiceSearch = voiceSearch,
                        parentScope = uiScope,
                        onPublishWatchNext = { items -> watchNext.publish(phase.client, items) },
                        onStartPlayback = ::startPlayback,
                    )
                    swapContent(shell, shell.binding.root)
                    playerController.flushPendingStops(phase.client, phase.user.id)
                    pendingOpenItemId?.let { id ->
                        pendingOpenItemId = null
                        shell.openItemById(id)
                    }
                } else {
                    (activeScreen as? TvShellView)?.updatePhase(phase)
                }
            }
        }
    }

    private fun swapContent(holder: Any, view: View) {
        if (activeScreen !== holder) {
            (activeScreen as? TvShellView)?.destroy()
        }
        if (holder !is TvShellView) {
            readySessionKey = null
        }
        activeScreen = holder
        binding.uiContainer.removeAllViews()
        binding.uiContainer.addView(view)
    }
}
