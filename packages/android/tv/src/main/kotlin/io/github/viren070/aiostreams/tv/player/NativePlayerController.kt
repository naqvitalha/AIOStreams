package io.github.viren070.aiostreams.tv.player

import android.app.Activity
import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout
import androidx.core.view.children
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import io.github.viren070.aiostreams.exoplayer.ExoEngine
import io.github.viren070.aiostreams.logs.AppLog
import io.github.viren070.aiostreams.mpv.MpvEngine
import io.github.viren070.aiostreams.natives.SubtitleTimeline
import io.github.viren070.aiostreams.playback.Change
import io.github.viren070.aiostreams.playback.Engine
import io.github.viren070.aiostreams.playback.Fit
import io.github.viren070.aiostreams.playback.LoadRequest
import io.github.viren070.aiostreams.playback.NowPlayingItem
import io.github.viren070.aiostreams.playback.Pick
import io.github.viren070.aiostreams.playback.PlayerChapter
import io.github.viren070.aiostreams.playback.PlayerSettings
import io.github.viren070.aiostreams.playback.PlayerState
import io.github.viren070.aiostreams.playback.PlayerTrack
import io.github.viren070.aiostreams.playback.SessionPlayer
import io.github.viren070.aiostreams.playback.Sound
import io.github.viren070.aiostreams.playback.SubtitleLine
import io.github.viren070.aiostreams.playback.SubtitleMode
import io.github.viren070.aiostreams.tv.TvApp
import io.github.viren070.aiostreams.tv.api.BaseItemDto
import io.github.viren070.aiostreams.tv.api.BaseItemQueryResult
import io.github.viren070.aiostreams.tv.api.JellyfinClient
import io.github.viren070.aiostreams.tv.api.MediaSegmentDto
import io.github.viren070.aiostreams.tv.api.MediaSourceDto
import io.github.viren070.aiostreams.tv.api.suspendRunCatching
import io.github.viren070.aiostreams.tv.data.PlaybackPositionSnapshot
import io.github.viren070.aiostreams.tv.data.PlaybackReporter
import io.github.viren070.aiostreams.tv.data.PlayerLogic
import io.github.viren070.aiostreams.tv.data.SkipPrompt
import io.github.viren070.aiostreams.tv.data.StreamSelection
import io.github.viren070.aiostreams.tv.data.SubtitleAutoSync
import io.github.viren070.aiostreams.tv.data.TvSettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.atomic.AtomicLong

data class PlaybackLaunchRequest(
    val item: BaseItemDto,
    val source: MediaSourceDto,
    val allSources: List<MediaSourceDto>,
    val playSessionId: String?,
    val startMs: Long,
    val client: JellyfinClient,
    val userId: String,
    val streamsItself: Boolean,
    val syncedPrefs: Map<String, String> = emptyMap(),
    val audioLanguages: List<String> = emptyList(),
    val subtitleLanguages: List<String> = emptyList(),
    val subtitleMode: SubtitleMode = SubtitleMode.DEFAULT,
    val onPrefetchNextEpisode: ((episodeId: String) -> Unit)? = null,
    val onAutoPlayNextEpisode: ((episode: BaseItemDto, bingeGroup: String?) -> Unit)? = null,
    val onStopped: ((itemId: String, positionMs: Long, durationMs: Long, finished: Boolean) -> Unit)? = null,
) {
    val isLive: Boolean get() = item.type == "TvChannel" || item.type == "Program"
}

data class ExternalSubtitleOption(
    val url: String,
    val title: String,
    val language: String?,
)

data class NativePlaybackState(
    val active: Boolean = false,
    val title: String = "",
    val subtitle: String = "",
    val engineName: String = ENGINE_EXO,
    val sourceId: String? = null,
    val streamUrl: String? = null,
    val streamHeaders: Map<String, String> = emptyMap(),
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val paused: Boolean = false,
    val buffering: Boolean = false,
    val started: Boolean = false,
    val videoReady: Boolean = false,
    val speed: Double = 1.0,
    val fit: Fit = Fit.FIT,
    val subtitleScale: Double = 1.0,
    val subtitleDelayMs: Double = 0.0,
    val error: String? = null,
    val failoverMessage: String? = null,
    val tracks: List<PlayerTrack> = emptyList(),
    val chapters: List<PlayerChapter> = emptyList(),
    val externalSubtitles: List<ExternalSubtitleOption> = emptyList(),
    val activeAudioId: String? = null,
    val activeSubtitleId: String? = null,
    val segments: List<MediaSegmentDto> = emptyList(),
    val skipPrompts: List<SkipPrompt> = emptyList(),
    val activeSkip: SkipPrompt? = null,
    val autoSkipNotice: String? = null,
    val autoSkipNoticeId: Long = 0L,
    val seasonEpisodes: List<BaseItemDto> = emptyList(),
    val previousEpisode: BaseItemDto? = null,
    val nextEpisode: BaseItemDto? = null,
) {
    companion object {
        const val ENGINE_AUTO = "auto"
        const val ENGINE_EXO = "exoplayer"
        const val ENGINE_MPV = "mpv"
    }
}

/**
 * Pure-native video playback controller (zero WebView / zero JSON bridge).
 * Lazily instantiates ExoPlayer or mpv ONLY during playback and releases them fully on stop()
 * so browsing stays ultra-light on 1.63 GB Fire TV Sticks.
 */
class NativePlayerController(
    private val activity: Activity,
    private val videoStage: FrameLayout,
    private val scope: CoroutineScope,
) {
    private val app = activity.applicationContext as TvApp
    private val appContext = app.applicationContext
    private val main = Handler(Looper.getMainLooper())

    private val _uiState = MutableStateFlow(NativePlaybackState())
    val uiState: StateFlow<NativePlaybackState> = _uiState.asStateFlow()

    val isActive: Boolean get() = _uiState.value.active
    val currentLaunch: PlaybackLaunchRequest? get() = currentRequest

    /** Monotonic generation incremented on every engine swap / load / stop to drop stale async callbacks. */
    private val loadGen = AtomicLong(0L)

    private var engineChoice: String = NativePlaybackState.ENGINE_AUTO
    private var activeEngineName: String? = null
    private var engine: Engine? = null
    private var engineState = PlayerState()
    private var currentRequest: PlaybackLaunchRequest? = null
    private var reporter: PlaybackReporter? = null
    private var resolveJob: Job? = null
    private var extrasJob: Job? = null
    private var stallJob: Job? = null
    private var subtitleSyncJob: Job? = null
    private var watchedRefTrackId: String? = null
    private val heardRefLines = ArrayList<SubtitleAutoSync.Span>()
    private val syncPendingSpans = ArrayList<SubtitleAutoSync.Span>()
    private var syncRunning = false
    private var activeSyncSession: SubtitleAutoSync.Session? = null
    private var activeSyncTargetUrl: String? = null
    private var activeSyncTargetTitle: String? = null
    private var activeSyncTargetLang: String? = null
    private var activeSyncRawText: String? = null
    private val manualSubtitleDelayKeys = HashSet<String>()
    private val retimedUrls = HashSet<String>()
    private var indexedUrl: String? = null
    private var indexedTracks: Map<String, List<SubtitleAutoSync.Span>>? = null
    private var cachedCaPem: ByteArray? = null

    private val failedSourceIds = HashSet<String>()
    private val autoSkippedStarts = HashSet<Long>()
    private var reopenedAfterStart = false
    private var finishedEof = false
    private var prefetchedNextId: String? = null
    private var lastPositionEmitSec = -1L

    private val playerWindow = TvPlayerWindow(activity)
    private val frameRates = TvFrameRateMatch(
        activity = activity,
        hold = {
            val wasPlaying = isActive && engineState.paused == false
            if (wasPlaying) setPaused(true)
            wasPlaying
        },
        resume = {
            if (isActive) setPaused(false)
        },
    )

    private var audioFocus: TvAudioFocus? = null
    private var passthrough: TvPassthrough? = null
    private var sessionPlayer: SessionPlayer? = null
    private var mediaControllerFuture: ListenableFuture<MediaController>? = null

    private val streamCacheMb: Int by lazy {
        val am = appContext.getSystemService(ActivityManager::class.java)
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)
        // On <= 2.2 GB RAM Fire Sticks, cap native stream buffer to 40 MB (vs default 96 MB) to prevent lmkd kills.
        if (memInfo.totalMem in 1L..LOW_RAM_THRESHOLD_BYTES) LOW_RAM_CACHE_MB else 0
    }

    private var playerSettings = PlayerSettings(
        hardwareDecoding = true,
        audioChannels = "auto",
        passthrough = DEFAULT_PASSTHROUGH,
        passthroughAuto = true,
        audioDelayMs = 0.0,
        cacheMb = 0,
        gpuSubtitles = true,
    )
    private var dolbyVision = true
    private var tunneling = false
    private var sound = Sound()

    fun isHdmiRelinking(): Boolean = frameRates.relinking()

    /** Live playback statistics snapshot from the active engine (ExoPlayer or mpv), or null if idle. */
    fun playbackStats(): JsonObject? = engine?.stats()

    fun flushPendingStops(client: JellyfinClient, userId: String) {
        scope.launch {
            runCatching { app.pendingStopStore.flush(client, userId) }
        }
    }

    fun play(request: PlaybackLaunchRequest) {
        // Reclaim browse artwork & API RAM before ExoPlayer/mpv allocate 4K decoder buffers.
        app.clearImageMemoryCache()

        resolveJob?.cancel()
        stopReporterOnly()
        stallJob?.cancel()
        failedSourceIds.clear()
        reopenedAfterStart = false
        finishedEof = false
        app.lastVersionStore.put(request.item.id, StreamSelection.lastVersionOf(request.source))

        val s = app.settingsStore
        engineChoice = s.engine
        frameRates.enabled = s.frameRateMatch
        dolbyVision = s.dolbyVision
        tunneling = s.tunneling
        sound = Sound(
            dialogueBoost = s.dialogueBoost,
            nightMode = s.nightMode,
            ac3Encode = false,
        )
        val passthroughList = if (s.passthroughMode == TvSettingsStore.PASSTHROUGH_OFF) {
            emptyList()
        } else {
            s.passthroughCodecs.toList()
        }
        playerSettings = playerSettings.copy(
            passthrough = passthroughList,
            passthroughAuto = s.passthroughMode == TvSettingsStore.PASSTHROUGH_AUTO,
            cacheMb = streamCacheMb,
        )

        ensureHardwareHooks()
        val initialEngine = preferredEngine()
        startSource(request, request.source, request.startMs, targetEngine = initialEngine, failoverNotice = null)
    }

    /** Switches to another stream mid-playback, keeping refreshed source list and playSessionId. */
    fun switchSource(
        source: MediaSourceDto,
        allSources: List<MediaSourceDto>? = null,
        playSessionId: String? = null,
    ) {
        val req = currentRequest ?: return
        val resumeMs = if (req.isLive) 0L else _uiState.value.positionMs.takeIf { it > 0L } ?: req.startMs
        val updated = req.copy(
            source = source,
            allSources = allSources?.takeIf { it.isNotEmpty() } ?: req.allSources,
            playSessionId = playSessionId ?: req.playSessionId,
            startMs = resumeMs,
        )
        play(updated)
    }

    fun togglePause() {
        if (!isActive) return
        setPaused(!_uiState.value.paused)
    }

    fun setPaused(paused: Boolean) {
        if (!isActive) return
        engine?.change(Change(paused = paused))
    }

    fun seekBy(deltaMs: Long) {
        if (!isActive) return
        val cur = _uiState.value
        val maxMs = cur.durationMs.takeIf { it > 0L } ?: Long.MAX_VALUE
        seekTo((cur.positionMs + deltaMs).coerceIn(0L, maxMs))
    }

    fun seekTo(positionMs: Long, snapMs: Double = 0.0) {
        if (!isActive) return
        engine?.seek(positionMs.toDouble(), snapMs)
    }

    fun selectAudio(trackId: String) {
        if (!isActive) return
        engine?.change(Change(audio = Pick(trackId)))
        reporter?.progress("AudioTrackChange")
    }

    fun selectSubtitle(trackId: String?) {
        if (!isActive) return
        val track = trackId?.let { id -> _uiState.value.tracks.find { it.type == "subtitle" && it.id == id } }
        currentShowKey()?.let { key ->
            app.settingsStore.setShowSubtitles(key, enabled = trackId != null, language = track?.language)
        }
        val resetDelay = _uiState.value.subtitleDelayMs != 0.0
        if (resetDelay) {
            _uiState.value = _uiState.value.copy(subtitleDelayMs = 0.0)
        }
        engine?.change(Change(subtitle = Pick(trackId), subtitleDelayMs = if (resetDelay) 0.0 else null))
        if (track != null && track.external && !track.url.isNullOrBlank() && track.url !in retimedUrls) {
            startSubtitleAutoSync(track.url!!, track.title, track.language)
        } else {
            stopSubtitleAutoSync(clearHistory = false)
        }
        reporter?.progress("SubtitleTrackChange")
    }

    fun addExternalSubtitle(option: ExternalSubtitleOption) {
        if (!isActive) return
        currentShowKey()?.let { key ->
            app.settingsStore.setShowSubtitles(key, enabled = true, language = option.language)
        }
        if (_uiState.value.subtitleDelayMs != 0.0) {
            engine?.change(Change(subtitleDelayMs = 0.0))
            _uiState.value = _uiState.value.copy(subtitleDelayMs = 0.0)
        }
        engine?.addSubtitle(option.url, option.title, option.language, select = true)
        startSubtitleAutoSync(option.url, option.title, option.language)
        reporter?.progress("SubtitleTrackChange")
    }

    fun setSubtitleDelayMs(delayMs: Double) {
        if (!isActive) return
        val limit = SubtitleAutoSync.SUBTITLE_DELAY_LIMIT_MS.toDouble()
        val clamped = delayMs.coerceIn(-limit, limit)
        (activeSyncTargetUrl ?: _uiState.value.activeSubtitleId)?.let { manualSubtitleDelayKeys += it }
        engine?.change(Change(subtitleDelayMs = clamped))
        _uiState.value = _uiState.value.copy(subtitleDelayMs = clamped)
    }

    fun setSpeed(speed: Double) {
        if (!isActive) return
        val clamped = speed.coerceIn(0.25, 4.0)
        engine?.change(Change(speed = clamped))
        _uiState.value = _uiState.value.copy(speed = clamped)
    }

    fun setFit(fit: Fit) {
        if (!isActive) return
        val scale = _uiState.value.subtitleScale
        engine?.setStyle(PlayerLogic.defaultStyle(fit, scale))
        _uiState.value = _uiState.value.copy(fit = fit)
    }

    fun setSubtitleScale(scale: Double) {
        if (!isActive) return
        val fit = _uiState.value.fit
        engine?.setStyle(PlayerLogic.defaultStyle(fit, scale))
        _uiState.value = _uiState.value.copy(subtitleScale = scale)
    }

    fun skipActiveSegment() {
        val skip = _uiState.value.activeSkip ?: return
        autoSkippedStarts += skip.startMs
        seekTo(skip.endMs, snapMs = SKIP_SNAP_MS)
    }

    fun markFinishedAndStop(notifyStopped: Boolean = true) {
        finishedEof = true
        reporter?.markFinished()
        stop(notifyStopped = notifyStopped)
    }

    fun retryCurrent() {
        val req = currentRequest ?: return
        val pos = if (req.isLive) 0L else _uiState.value.positionMs.takeIf { _uiState.value.started && it > 0L } ?: req.startMs
        reopenedAfterStart = false
        val eng = activeEngineName ?: preferredEngine()
        startSource(req, req.source, pos, targetEngine = eng, failoverNotice = null)
    }

    fun switchEngine(targetEngine: String) {
        val req = currentRequest ?: return
        if (targetEngine != NativePlaybackState.ENGINE_EXO && targetEngine != NativePlaybackState.ENGINE_MPV) return
        val pos = if (req.isLive) 0L else _uiState.value.positionMs.takeIf { _uiState.value.started && it > 0L } ?: req.startMs
        startSource(req, req.source, pos, targetEngine = targetEngine, failoverNotice = "Switched to ${engineLabel(targetEngine)}")
    }

    fun stop(notifyStopped: Boolean = true) {
        loadGen.incrementAndGet()
        val req = currentRequest
        val posMs = _uiState.value.positionMs
        val durMs = _uiState.value.durationMs
        val wasFinished = finishedEof

        resolveJob?.cancel()
        resolveJob = null
        extrasJob?.cancel()
        extrasJob = null
        stallJob?.cancel()
        stallJob = null
        stopSubtitleAutoSync(clearHistory = true)
        manualSubtitleDelayKeys.clear()
        retimedUrls.clear()
        prefetchedNextId = null
        autoSkippedStarts.clear()
        lastPositionEmitSec = -1L
        stopReporterOnly()
        currentRequest = null
        engineState = PlayerState()

        // Release engine & session completely on stop() so zero decoder/libmpv RAM lingers during browse.
        releaseEngineLocked()
        releaseHardwareHooks()
        frameRates.restore()
        playerWindow.keepAwake(app.settingsStore.oledScreensaverSec > 0)
        playerWindow.setImmersive(false)
        main.removeCallbacksAndMessages(null)

        _uiState.value = NativePlaybackState(active = false)
        if (notifyStopped && req != null) {
            req.onStopped?.invoke(req.item.id, posMs, durMs, wasFinished)
        }
    }

    fun onActivityStop() {
        if (isActive && !_uiState.value.paused) {
            setPaused(true)
        }
    }

    fun release() {
        stop(notifyStopped = false)
        frameRates.release()
    }

    private fun startSource(
        req: PlaybackLaunchRequest,
        source: MediaSourceDto,
        startMs: Long,
        targetEngine: String,
        failoverNotice: String?,
    ) {
        val gen = loadGen.incrementAndGet()
        val prevState = _uiState.value
        val sameItem = prevState.active && currentRequest?.item?.id == req.item.id
        resolveJob?.cancel()
        extrasJob?.cancel()
        stopReporterOnly()
        stallJob?.cancel()
        stopSubtitleAutoSync(clearHistory = true)
        manualSubtitleDelayKeys.clear()
        retimedUrls.clear()
        engineState = PlayerState()
        finishedEof = false
        prefetchedNextId = null
        if (!sameItem) autoSkippedStarts.clear()
        lastPositionEmitSec = -1L

        currentRequest = req.copy(source = source)
        val title = req.item.displayTitle
        val subtitle = req.item.episodeSubtitle.orEmpty()
        val preservedSpeed = if (sameItem) prevState.speed else 1.0
        val preservedFit = if (sameItem) prevState.fit else Fit.FIT
        val preservedSubScale = if (sameItem) prevState.subtitleScale else app.settingsStore.subtitleScale
        val preservedSubDelay = if (sameItem) prevState.subtitleDelayMs else 0.0
        _uiState.value = NativePlaybackState(
            active = true,
            title = title,
            subtitle = subtitle,
            engineName = targetEngine,
            sourceId = source.id,
            positionMs = if (req.isLive) 0L else startMs,
            durationMs = if (req.isLive) 0L else ((source.runTimeTicks ?: req.item.runTimeTicks) ?: 0L) / PlaybackReporter.TICKS_PER_MS,
            paused = false,
            buffering = true,
            started = false,
            speed = preservedSpeed,
            fit = preservedFit,
            subtitleScale = preservedSubScale,
            subtitleDelayMs = preservedSubDelay,
            error = null,
            failoverMessage = failoverNotice,
        )

        sessionPlayer?.onState(PlayerState(idle = false, paused = false, buffering = true, positionMs = startMs.toDouble()))
        sessionPlayer?.setItem(
            NowPlayingItem(
                title = title,
                subtitle = subtitle.takeIf { it.isNotEmpty() },
                artwork = null,
                previous = false,
                next = false,
                pip = false,
                background = false,
            ),
        )

        showVideo(true)
        playerWindow.setImmersive(true)
        playerWindow.keepAwake(true)
        // Free Home/Details poster bitmaps from RAM before 4K decoder & subtitle buffers allocate.
        app.clearImageMemoryCache()

        // Fast path: on AIOStreams (!streamsItself), /Videos/{id}/stream?MediaSourceId=... already
        // resolves and redirects directly without waiting for a second blocking PlaybackInfo round-trip.
        val canStartImmediately = !req.streamsItself && source.id.isNotBlank()

        if (canStartImmediately) {
            loadIntoEngine(gen, req, source, req.playSessionId, startMs, targetEngine)
            resolveJob = scope.launch {
                val resolved = suspendRunCatching {
                    req.client.playbackInfo(req.userId, req.item.id, sourceId = source.id, skipSubtitles = true)
                }.getOrNull() ?: return@launch
                if (loadGen.get() == gen && resolved.playSessionId != null) {
                    currentRequest = currentRequest?.copy(playSessionId = resolved.playSessionId)
                }
            }
        } else {
            // Server-streamed or unresolved source: call named-source PlaybackInfo first for URL/headers/session.
            resolveJob = scope.launch {
                val resolvedInfo = suspendRunCatching {
                    req.client.playbackInfo(req.userId, req.item.id, sourceId = source.id, skipSubtitles = true)
                }.getOrNull()
                if (loadGen.get() != gen) return@launch
                val resolvedSource = resolvedInfo?.mediaSources?.firstOrNull { it.id == source.id } ?: source
                val sessionId = resolvedInfo?.playSessionId ?: req.playSessionId
                currentRequest = currentRequest?.copy(source = resolvedSource, playSessionId = sessionId)
                loadIntoEngine(gen, req, resolvedSource, sessionId, startMs, targetEngine)
            }
        }
    }

    private fun loadIntoEngine(
        gen: Long,
        req: PlaybackLaunchRequest,
        source: MediaSourceDto,
        playSessionId: String?,
        startMs: Long,
        targetEngine: String,
    ) {
        if (loadGen.get() != gen) return
        ensureEngine(targetEngine, gen)

        val url = StreamSelection.directUrl(req.client, req.item.id, source, req.streamsItself)
        val headers = StreamSelection.requiredHeaders(source)
        val showKey = showKeyFor(req.item)
        val subsEnabled = app.settingsStore.showSubtitlesEnabled(showKey)
        val rememberedSubLang = if (subsEnabled) app.settingsStore.showSubtitleLanguage(showKey) else null
        val effectiveSubLangs = if (rememberedSubLang != null) {
            (listOf(rememberedSubLang) + req.subtitleLanguages).distinct()
        } else {
            req.subtitleLanguages
        }
        val load = LoadRequest(
            url = url,
            headers = headers,
            startMs = if (req.isLive) 0.0 else startMs.toDouble(),
            live = req.isLive,
            append = false,
            audioLanguages = req.audioLanguages,
            subtitleLanguages = effectiveSubLangs,
            subtitleMode = if (subsEnabled) SubtitleMode.ALWAYS else SubtitleMode.NONE,
        )

        reporter = PlaybackReporter(
            client = req.client,
            userId = req.userId,
            itemId = req.item.id,
            mediaSourceId = source.id,
            playSessionId = playSessionId,
            live = req.isLive,
            scope = scope,
            stopScope = app.appScope,
            pendingStore = app.pendingStopStore,
            positionProvider = {
                val s = _uiState.value
                PlaybackPositionSnapshot(
                    positionMs = s.positionMs.toDouble(),
                    durationMs = s.durationMs.toDouble(),
                    paused = s.paused,
                )
            },
        )

        AppLog.i(TAG, "load engine=$activeEngineName live=${req.isLive} startMs=$startMs sourceId=${source.id}")
        val s = _uiState.value
        val initialExtSubs = if (source.mediaStreams.isNotEmpty()) {
            PlayerLogic.externalSubtitles(req.client, source.mediaStreams)
                .map { (u, t, l) -> ExternalSubtitleOption(u, t, l) }
        } else {
            emptyList()
        }
        _uiState.value = s.copy(
            streamUrl = url,
            streamHeaders = headers,
            externalSubtitles = initialExtSubs,
        )
        engine?.setStyle(PlayerLogic.defaultStyle(s.fit, s.subtitleScale))
        engine?.load(load)
        // Critical: ExoEngine defaults playWhenReady=false and MpvEngine keeps prior pause state across loads.
        engine?.change(
            Change(
                paused = false,
                speed = s.speed.takeIf { it != 1.0 },
                subtitleDelayMs = s.subtitleDelayMs.takeIf { it != 0.0 },
            ),
        )
    }

    private fun loadPlaybackExtras(gen: Long) {
        val req = currentRequest ?: return
        extrasJob?.cancel()
        extrasJob = scope.launch {
            // Run all 3 background lookups concurrently so a slow endpoint never blocks the others.
            launch {
                val segs = suspendRunCatching { req.client.mediaSegments(req.item.id).items }
                    .getOrDefault(emptyList())
                if (loadGen.get() != gen || segs.isEmpty()) return@launch
                val cur = _uiState.value
                val prompts = PlayerLogic.buildSkipPrompts(segs, req.syncedPrefs)
                val active = PlayerLogic.activeSkipAt(prompts, cur.positionMs)
                _uiState.value = cur.copy(segments = segs, skipPrompts = prompts, activeSkip = active)
                engine?.setSkips(PlayerLogic.toEngineSkips(prompts))
            }

            // shortcut: only loads current season episodes (cross-season finale auto-advance deferred).
            if (req.item.type == "Episode" && !req.item.seriesId.isNullOrBlank()) {
                launch {
                    val seriesId = req.item.seriesId
                    val seasonId = req.item.seasonId
                    val cacheScope = "${req.client.base}|${req.userId}"
                    val cacheKey = if (seasonId != null) "eps:$seriesId:$seasonId" else null
                    val cached = if (cacheKey != null) {
                        app.apiCache.read(cacheScope, cacheKey, BaseItemQueryResult.serializer())?.items
                    } else {
                        null
                    }
                    val eps = cached?.takeIf { it.isNotEmpty() }
                        ?: suspendRunCatching { req.client.episodes(req.userId, seriesId, seasonId) }
                            .getOrNull()
                            ?.also { res ->
                                if (cacheKey != null && res.items.isNotEmpty()) {
                                    app.apiCache.write(cacheScope, cacheKey, BaseItemQueryResult.serializer(), res)
                                }
                            }
                            ?.items
                            .orEmpty()
                    if (loadGen.get() != gen) return@launch
                    val prevEp = PlayerLogic.previousEpisodeIn(eps, req.item)
                    val nextEp = PlayerLogic.nextEpisodeIn(eps, req.item)
                    _uiState.value = _uiState.value.copy(
                        seasonEpisodes = eps,
                        previousEpisode = prevEp,
                        nextEpisode = nextEp,
                    )
                }
            }

            if (!req.streamsItself && req.source.id.isNotBlank()) {
                launch {
                    val subInfo = suspendRunCatching {
                        req.client.playbackInfo(req.userId, req.item.id, sourceId = req.source.id, skipSubtitles = false)
                    }.getOrNull()
                    if (loadGen.get() != gen) return@launch
                    val matched = subInfo?.mediaSources?.firstOrNull { it.id == req.source.id }
                    val extSubs = matched?.let { PlayerLogic.externalSubtitles(req.client, it.mediaStreams) }.orEmpty()
                        .map { (u, t, l) -> ExternalSubtitleOption(u, t, l) }
                    if (extSubs.isNotEmpty()) {
                        _uiState.value = _uiState.value.copy(externalSubtitles = extSubs)
                    }
                }
            }
        }
    }

    private fun ensureHardwareHooks() {
        if (audioFocus == null) {
            audioFocus = TvAudioFocus(
                context = appContext,
                pause = { setPaused(true) },
                resume = { setPaused(false) },
                expectedDrop = frameRates::relinking,
            )
        }
        if (passthrough == null) {
            passthrough = TvPassthrough(appContext) { applySettingsToEngine() }
        }
        if (sessionPlayer == null) {
            val sp = SessionPlayer(::onMediaSessionCommand)
            sp.addListener(
                object : Player.Listener {
                    override fun onEvents(player: Player, events: Player.Events) {
                        val playing = sp.playWhenReady && sp.playbackState != Player.STATE_IDLE
                        val keepScreenOn = playing || app.settingsStore.oledScreensaverSec > 0
                        playerWindow.keepAwake(keepScreenOn)
                        audioFocus?.update(playing)
                    }
                },
            )
            sessionPlayer = sp
            TvPlaybackService.player = sp
            TvPlaybackService.expectedDrop = frameRates::relinking
            mediaControllerFuture = MediaController.Builder(
                appContext,
                SessionToken(appContext, ComponentName(appContext, TvPlaybackService::class.java)),
            ).buildAsync()
        }
    }

    private fun releaseHardwareHooks() {
        sessionPlayer?.onState(PlayerState(idle = true, paused = true, buffering = false, positionMs = 0.0))
        sessionPlayer?.setItem(null)
        mediaControllerFuture?.let { MediaController.releaseFuture(it) }
        mediaControllerFuture = null
        TvPlaybackService.player = null
        TvPlaybackService.expectedDrop = { false }
        sessionPlayer = null
        audioFocus?.release()
        audioFocus = null
        passthrough?.release()
        passthrough = null
    }

    private fun ensureEngine(targetName: String, gen: Long) {
        if (engine != null && activeEngineName == targetName) {
            // Re-bind listener to new generation so stale events from prior load are ignored.
            engine?.start(BoundListener(gen))
            return
        }
        releaseEngineLocked()
        val created: Engine = if (targetName == NativePlaybackState.ENGINE_MPV) {
            MpvEngine(appContext)
        } else {
            ExoEngine(appContext).also { it.setTunneling(tunneling) }
        }
        created.setDolbyVision(dolbyVision)
        created.setSound(sound)
        created.setSubtitlesShown(true)
        videoStage.addView(created.createView(activity), MATCH_PARENT, MATCH_PARENT)
        engine = created
        activeEngineName = targetName
        created.start(BoundListener(gen))
        applySettingsToEngine()
        showVideo(isActive)
    }

    /** Removes SurfaceViews BEFORE engine.release() so MpvEngine detaches EGL cleanly without blocking 2s. */
    private fun releaseEngineLocked() {
        val old = engine
        engine = null
        activeEngineName = null
        showVideo(false)
        videoStage.removeAllViews()
        old?.release()
    }

    private fun applySettingsToEngine() {
        val e = engine ?: return
        val effective = if (playerSettings.passthroughAuto && !e.checksOutput) {
            playerSettings.copy(passthrough = passthrough?.supported(playerSettings.passthrough).orEmpty())
        } else {
            playerSettings
        }
        e.setSettings(effective)
    }

    /** Explicit SurfaceView visibility toggle so HDR/last frames never bleed onto browse UI. */
    private fun showVideo(shown: Boolean) {
        val vis = if (shown) View.VISIBLE else View.GONE
        videoStage.visibility = vis
        surfaces(videoStage).forEach { it.visibility = vis }
    }

    private fun surfaces(view: View): Sequence<SurfaceView> = when (view) {
        is SurfaceView -> sequenceOf(view)
        is ViewGroup -> view.children.flatMap(::surfaces)
        else -> emptySequence()
    }

    private fun onMediaSessionCommand(message: JsonObject) {
        val key = message["key"]?.jsonObject ?: return
        when (key["action"]?.jsonPrimitive?.contentOrNull) {
            "play" -> setPaused(false)
            "pause" -> setPaused(true)
            "stop" -> stop()
            "seek" -> key["position"]?.jsonPrimitive?.doubleOrNull?.let { seekTo(it.toLong()) }
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    /** Listener bound to a specific [gen] so late callbacks from superseded engines/loads are dropped. */
    private inner class BoundListener(private val gen: Long) : Engine.Listener {

        override fun onState(state: PlayerState) = runOnMain {
            if (loadGen.get() != gen || !isActive) return@runOnMain
            val prevPaused = engineState.paused
            engineState = engineState.then(state)
            sessionPlayer?.onState(state)

            val cur = _uiState.value
            val nextPaused = engineState.paused ?: cur.paused
            val nextBuffering = engineState.buffering ?: cur.buffering
            val nextPos = engineState.positionMs?.toLong()?.coerceAtLeast(0L) ?: cur.positionMs
            val nextDur = engineState.durationMs?.toLong()?.takeIf { it > 0L } ?: cur.durationMs
            val nextAudio = if (state.audio != null) state.audio?.id else cur.activeAudioId
            val nextSub = if (state.subtitle != null) state.subtitle?.id else cur.activeSubtitleId

            val nonPositionChanged =
                nextPaused != cur.paused ||
                    nextBuffering != cur.buffering ||
                    nextDur != cur.durationMs ||
                    nextAudio != cur.activeAudioId ||
                    nextSub != cur.activeSubtitleId

            val posSec = nextPos / 1000L
            val posChangedEnough = posSec != lastPositionEmitSec

            if (nonPositionChanged || posChangedEnough) {
                lastPositionEmitSec = posSec
                val updatedPrompts = cur.skipPrompts
                val activeSkip = PlayerLogic.activeSkipAt(updatedPrompts, nextPos)
                val skipIsEndingOutro = activeSkip?.type.equals("Outro", ignoreCase = true) && cur.nextEpisode != null
                val autoSkipIntro = TvSettingsStore.shouldAutoSkipIntro(
                    app.settingsStore.autoSkipIntroMode,
                    currentRequest?.item?.indexNumber,
                )
                val shouldAutoSkip = activeSkip != null &&
                    (activeSkip.autoSkip || (autoSkipIntro && activeSkip.type.equals("Intro", ignoreCase = true)))
                var nextAutoSkipNotice = cur.autoSkipNotice
                var nextAutoSkipNoticeId = cur.autoSkipNoticeId
                if (cur.started && activeSkip != null && shouldAutoSkip && !skipIsEndingOutro && activeSkip.startMs !in autoSkippedStarts) {
                    autoSkippedStarts += activeSkip.startMs
                    seekTo(activeSkip.endMs, snapMs = SKIP_SNAP_MS)
                    nextAutoSkipNotice = when (activeSkip.type.lowercase()) {
                        "intro" -> "Skipping intro"
                        "recap" -> "Skipping recap"
                        "outro" -> "Skipping credits"
                        else -> "Skipping ${activeSkip.type.lowercase()}"
                    }
                    nextAutoSkipNoticeId = cur.autoSkipNoticeId + 1L
                }
                // Smart next-episode stream prefetch: warm streams 2 min before end or at Credits start.
                val nextEp = cur.nextEpisode
                if (nextEp != null && prefetchedNextId != nextEp.id && nextDur > 0L) {
                    val creditsStart = cur.segments.firstOrNull { it.type.equals("Outro", ignoreCase = true) }?.startMs
                        ?: updatedPrompts.firstOrNull { it.type.equals("Outro", ignoreCase = true) }?.startMs
                    val nearEnd = (nextDur - nextPos) <= NEXT_EP_PREFETCH_LEAD_MS ||
                        (creditsStart != null && nextPos >= creditsStart - 30_000L)
                    if (nearEnd) {
                        prefetchedNextId = nextEp.id
                        currentRequest?.onPrefetchNextEpisode?.invoke(nextEp.id)
                    }
                }
                _uiState.value = cur.copy(
                    positionMs = nextPos,
                    durationMs = nextDur,
                    paused = nextPaused,
                    buffering = nextBuffering,
                    activeAudioId = nextAudio,
                    activeSubtitleId = nextSub,
                    skipPrompts = updatedPrompts,
                    activeSkip = activeSkip,
                    autoSkipNotice = nextAutoSkipNotice,
                    autoSkipNoticeId = nextAutoSkipNoticeId,
                    error = if (!nextBuffering && cur.started) null else cur.error,
                    failoverMessage = if (cur.started && !nextBuffering) null else cur.failoverMessage,
                )
            }

            if (prevPaused != null && state.paused != null && prevPaused != state.paused) {
                reporter?.progress(if (state.paused == true) "Pause" else "Unpause")
            }

            // Only arm stall timer once stream has started; never reset an already-running stall timer on polls.
            if (cur.started && nextBuffering && !nextPaused && _uiState.value.error == null) {
                ensureStallWatch(gen)
            } else if (stallJob != null) {
                stallJob?.cancel()
                stallJob = null
            }
        }

        override fun onTracks(tracks: List<PlayerTrack>) = runOnMain {
            if (loadGen.get() != gen || !isActive) return@runOnMain
            _uiState.value = _uiState.value.copy(tracks = tracks)
        }

        override fun onChapters(chapters: List<PlayerChapter>) = runOnMain {
            if (loadGen.get() != gen || !isActive) return@runOnMain
            _uiState.value = _uiState.value.copy(chapters = chapters)
        }

        override fun onEvent(name: String) = runOnMain {
            if (loadGen.get() != gen || !isActive) return@runOnMain
            sessionPlayer?.onEvent(name)
            when (name) {
                "loaded", "restart" -> {
                    stallJob?.cancel()
                    stallJob = null
                    val wasStarted = _uiState.value.started
                    _uiState.value = _uiState.value.copy(
                        started = true,
                        videoReady = true,
                        buffering = false,
                        error = null,
                        failoverMessage = null,
                    )
                    // Start Jellyfin session reporting & background extras only once the stream actually loads.
                    if (!wasStarted) {
                        reporter?.start()
                        loadPlaybackExtras(gen)
                    }
                }
            }
        }

        override fun onVideo(width: Int?, height: Int?, frameRate: Double?) = runOnMain {
            if (loadGen.get() != gen || !isActive) return@runOnMain
            if (!_uiState.value.videoReady) {
                _uiState.value = _uiState.value.copy(videoReady = true)
            }
            if (frameRate != null && frameRate > 0.0) {
                frameRates.match(frameRate)
            }
            if (width != null && height != null) {
                sessionPlayer?.onVideoSize(width, height)
            }
        }

        override fun onSubtitleLines(track: String, lines: List<SubtitleLine>) = runOnMain {
            if (loadGen.get() != gen || !isActive || track != watchedRefTrackId || lines.isEmpty()) return@runOnMain
            val spans = lines.map { SubtitleAutoSync.Span(it.startMs, it.endMs) }
            heardRefLines.addAll(spans)
            feedSubtitleSync(spans, gen)
        }

        override fun onUnplayable(error: String) = runOnMain {
            if (loadGen.get() != gen || !isActive) return@runOnMain
            AppLog.w(TAG, "engine unplayable ($activeEngineName): $error")
            if (engineChoice == NativePlaybackState.ENGINE_AUTO && activeEngineName == NativePlaybackState.ENGINE_EXO) {
                val req = currentRequest ?: return@runOnMain
                val pos = if (req.isLive) 0L else _uiState.value.positionMs.takeIf { _uiState.value.started && it > 0L } ?: req.startMs
                AppLog.i(TAG, "falling back ExoPlayer -> mpv at ${pos}ms")
                startSource(req, req.source, pos, targetEngine = NativePlaybackState.ENGINE_MPV, failoverNotice = "Switched to mpv for compatibility")
                return@runOnMain
            }
            handleStreamFailure(error)
        }

        override fun onEnded(reason: String, error: String?, cause: String?) = runOnMain {
            if (loadGen.get() != gen || !isActive) return@runOnMain
            stallJob?.cancel()
            stallJob = null
            when (reason) {
                "eof" -> {
                    val cur = _uiState.value
                    val req = currentRequest
                    val earlyEof = req != null && !req.isLive &&
                        cur.durationMs > 0L && (cur.durationMs - cur.positionMs) > EARLY_EOF_THRESHOLD_MS
                    if (earlyEof) {
                        AppLog.w(TAG, "early EOF at ${cur.positionMs}/${cur.durationMs}ms; failing over")
                        handleStreamFailure("The stream ended unexpectedly")
                    } else {
                        val nextEp = cur.nextEpisode
                        val bingeGroup = req?.source?.aiostreams?.bingeGroup
                        val autoPlayNext = req?.onAutoPlayNextEpisode
                        finishedEof = true
                        reporter?.markFinished()
                        stop()
                        if (nextEp != null && autoPlayNext != null) {
                            autoPlayNext(nextEp, bingeGroup)
                        }
                    }
                }
                "error" -> {
                    val detail = listOfNotNull(error, cause).joinToString(" — ").ifBlank { "Playback failed" }
                    handleStreamFailure(detail)
                }
            }
        }
    }

    private fun ensureStallWatch(gen: Long) {
        if (stallJob?.isActive == true) return
        stallJob = scope.launch {
            delay(STALL_TIMEOUT_MS)
            if (loadGen.get() != gen) return@launch
            val s = _uiState.value
            if (s.active && s.started && s.buffering && !s.paused && s.error == null) {
                AppLog.w(TAG, "stream stalled for ${STALL_TIMEOUT_MS}ms; failing over")
                handleStreamFailure("The stream stalled while buffering")
            }
        }
    }

    private fun handleStreamFailure(errorMessage: String) {
        val req = currentRequest ?: return
        val curState = _uiState.value
        val resumePos = if (req.isLive) 0L else curState.positionMs.takeIf { curState.started && it > 0L } ?: req.startMs

        // If the stream already played and dropped mid-way, reopen it once before switching streams.
        if (curState.started && !reopenedAfterStart) {
            reopenedAfterStart = true
            AppLog.i(TAG, "failover: reopening stream once at ${resumePos}ms")
            startSource(
                req,
                req.source,
                resumePos,
                targetEngine = activeEngineName ?: preferredEngine(),
                failoverNotice = "Reconnecting stream…",
            )
            return
        }

        failedSourceIds += req.source.id
        val next = StreamSelection.nextFailoverVersion(req.allSources, req.source, failedSourceIds)
        if (next != null) {
            reopenedAfterStart = false
            app.lastVersionStore.put(req.item.id, StreamSelection.lastVersionOf(next))
            AppLog.i(TAG, "failover: trying next version ${next.id}")
            startSource(
                req.copy(source = next),
                next,
                resumePos,
                // Reset to preferred engine (ExoPlayer in auto mode) for each new stream.
                targetEngine = preferredEngine(),
                failoverNotice = "Trying next stream…",
            )
            return
        }

        AppLog.w(TAG, "playback failed with no remaining failover sources: $errorMessage")
        _uiState.value = curState.copy(
            buffering = false,
            error = errorMessage,
            failoverMessage = null,
        )
    }

    private fun stopSubtitleAutoSync(clearHistory: Boolean) {
        subtitleSyncJob?.cancel()
        subtitleSyncJob = null
        activeSyncSession = null
        activeSyncTargetUrl = null
        activeSyncTargetTitle = null
        activeSyncTargetLang = null
        activeSyncRawText = null
        syncPendingSpans.clear()
        syncRunning = false
        if (clearHistory) {
            watchedRefTrackId = null
            heardRefLines.clear()
            indexedUrl = null
            indexedTracks = null
            engine?.watchSubtitleLines(null)
        }
    }

    private fun showKeyFor(item: BaseItemDto): String =
        item.seriesId?.takeIf { it.isNotBlank() } ?: item.id

    private fun currentShowKey(): String? =
        currentRequest?.item?.let(::showKeyFor)

    private fun startSubtitleAutoSync(url: String, title: String?, language: String?, initialBody: String? = null) {
        stopSubtitleAutoSync(clearHistory = false)
        val gen = loadGen.get()
        val streamUrl = _uiState.value.streamUrl
        val streamHeaders = _uiState.value.streamHeaders
        activeSyncTargetUrl = url
        activeSyncTargetTitle = title
        activeSyncTargetLang = language
        subtitleSyncJob = scope.launch {
            val body = initialBody ?: withContext(Dispatchers.IO) {
                runCatching {
                    if (url.startsWith("file://")) {
                        Uri.parse(url).path?.let { File(it).readText() }
                    } else {
                        app.httpClient.newCall(Request.Builder().url(url).build()).execute().use { res ->
                            if (res.isSuccessful) res.body.string() else null
                        }
                    }
                }.getOrNull()
            } ?: return@launch
            if (loadGen.get() != gen || activeSyncTargetUrl != url) return@launch
            val spans = withContext(Dispatchers.Default) { SubtitleAutoSync.parseSubtitleSpans(body) }
            if (loadGen.get() != gen || activeSyncTargetUrl != url || spans.isEmpty()) return@launch

            // Read the video file's full MKV subtitle index once per stream (works for both PGS and text tracks).
            if (!streamUrl.isNullOrBlank() && indexedUrl != streamUrl) {
                val ownSubs = _uiState.value.tracks.filter { it.type == "subtitle" && !it.external }
                val parsed = withContext(Dispatchers.IO) {
                    runCatching {
                        val roots = cachedCaPem ?: MpvEngine.trustedRoots(appContext).toByteArray().also { cachedCaPem = it }
                        val flatHeaders = streamHeaders.flatMap { listOf(it.key, it.value) }.toTypedArray()
                        SubtitleAutoSync.parseIndexLines(SubtitleTimeline.read(streamUrl, flatHeaders, roots))
                    }.onFailure { AppLog.w(TAG, "couldn't read subtitle index", it) }.getOrNull()
                }
                if (loadGen.get() != gen || activeSyncTargetUrl != url) return@launch
                indexedUrl = streamUrl
                indexedTracks = if (parsed != null && parsed.size == ownSubs.size) {
                    ownSubs.mapIndexed { idx, track -> track.id to parsed[idx] }.toMap()
                } else {
                    null
                }
                AppLog.i(TAG, "subtitle index ready: ${indexedTracks?.size ?: 0} tracks")
            }

            val ref = SubtitleAutoSync.referenceTrack(_uiState.value.tracks, language, indexedTracks) ?: run {
                AppLog.i(TAG, "auto-sync: no embedded reference subtitle track")
                return@launch
            }
            activeSyncRawText = body
            activeSyncSession = SubtitleAutoSync.Session(spans) { _uiState.value.positionMs.toDouble() }

            val indexedLines = indexedTracks?.get(ref.id)
            if (!indexedLines.isNullOrEmpty()) {
                AppLog.i(TAG, "auto-sync: aligning against indexed track ${ref.id} (${indexedLines.size} lines)")
                feedSubtitleSync(indexedLines, gen)
                return@launch
            }
            if (SubtitleAutoSync.isPictureCodec(ref.codec)) {
                AppLog.i(TAG, "auto-sync: reference track ${ref.id} is picture-only without index")
                return@launch
            }
            if (watchedRefTrackId != ref.id) {
                watchedRefTrackId = ref.id
                heardRefLines.clear()
                engine?.watchSubtitleLines(ref.id)
            }
            if (heardRefLines.isNotEmpty()) {
                feedSubtitleSync(heardRefLines.toList(), gen)
            }
        }
    }

    private fun feedSubtitleSync(spans: List<SubtitleAutoSync.Span>, gen: Long) {
        if (spans.isEmpty()) return
        val session = activeSyncSession ?: return
        if (session.done) return
        syncPendingSpans.addAll(spans)
        if (syncRunning) return
        syncRunning = true
        scope.launch {
            try {
                while (syncPendingSpans.isNotEmpty()) {
                    val curSession = activeSyncSession ?: break
                    if (curSession.done || loadGen.get() != gen) break
                    val batch = syncPendingSpans.toList()
                    syncPendingSpans.clear()
                    val result = withContext(Dispatchers.Default) { curSession.add(batch) }
                    if (loadGen.get() != gen || curSession !== activeSyncSession) break
                    val targetUrl = activeSyncTargetUrl ?: break
                    when (result) {
                        is SubtitleAutoSync.SyncResult.Delay -> {
                            activeSyncRawText = null
                            if (targetUrl !in manualSubtitleDelayKeys) {
                                val limit = SubtitleAutoSync.SUBTITLE_DELAY_LIMIT_MS.toDouble()
                                val ms = result.delayMs.toDouble().coerceIn(-limit, limit)
                                AppLog.i(TAG, "auto-synced subtitle delay=${ms.toLong()}ms")
                                engine?.change(Change(subtitleDelayMs = ms))
                                _uiState.value = _uiState.value.copy(subtitleDelayMs = ms)
                            }
                        }
                        is SubtitleAutoSync.SyncResult.Ratio -> {
                            val raw = activeSyncRawText ?: break
                            val retimed = withContext(Dispatchers.Default) {
                                SubtitleAutoSync.retimeSubtitle(raw, result.ratio)
                            }
                            if (loadGen.get() != gen || activeSyncTargetUrl != targetUrl) break
                            val ext = SubtitleAutoSync.subtitleExtension(retimed)
                            val file = withContext(Dispatchers.IO) {
                                val dir = File(appContext.cacheDir, "retimed-subs").apply { mkdirs() }
                                File(dir, "sub-$gen-${System.currentTimeMillis()}.$ext").apply { writeText(retimed) }
                            }
                            if (loadGen.get() != gen || activeSyncTargetUrl != targetUrl) break
                            val fileUrl = Uri.fromFile(file).toString()
                            retimedUrls += fileUrl
                            val existingId = _uiState.value.tracks.find { it.external && it.url == targetUrl }?.id?.toIntOrNull()
                            val subTitle = activeSyncTargetTitle
                            val subLang = activeSyncTargetLang
                            AppLog.i(TAG, "retimed subtitle ratio=${result.ratio} -> $fileUrl")
                            engine?.addSubtitle(fileUrl, subTitle, subLang, replace = existingId, select = true)
                            if (targetUrl !in manualSubtitleDelayKeys && _uiState.value.subtitleDelayMs != 0.0) {
                                engine?.change(Change(subtitleDelayMs = 0.0))
                                _uiState.value = _uiState.value.copy(subtitleDelayMs = 0.0)
                            }
                            // Run one more sync pass on the retimed file to align any remaining constant offset.
                            startSubtitleAutoSync(fileUrl, subTitle, subLang, initialBody = retimed)
                            break
                        }
                        SubtitleAutoSync.SyncResult.Unmatched -> {
                            activeSyncRawText = null
                            AppLog.i(TAG, "auto-sync: external subtitle did not match embedded reference")
                        }
                        null -> Unit
                    }
                }
            } finally {
                syncRunning = false
            }
        }
    }

    private fun preferredEngine(): String =
        if (engineChoice == NativePlaybackState.ENGINE_MPV) NativePlaybackState.ENGINE_MPV else NativePlaybackState.ENGINE_EXO

    private fun stopReporterOnly() {
        reporter?.stop()
        reporter = null
    }

    private fun engineLabel(name: String): String =
        if (name == NativePlaybackState.ENGINE_MPV) "mpv" else "ExoPlayer"

    companion object {
        private const val TAG = "tv-player"
        private const val STALL_TIMEOUT_MS = 15_000L
        private const val EARLY_EOF_THRESHOLD_MS = 30_000L
        private const val NEXT_EP_PREFETCH_LEAD_MS = 120_000L
        private const val SKIP_SNAP_MS = 1000.0
        private const val LOW_RAM_THRESHOLD_BYTES = 2_300_000_000L
        private const val LOW_RAM_CACHE_MB = 16
        private val DEFAULT_PASSTHROUGH = listOf("ac3", "eac3", "dts", "dts-hd", "truehd")
    }
}
