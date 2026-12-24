package io.github.viren070.aiostreams.tv.ui.home

import android.app.Activity
import android.content.ContextWrapper
import android.os.Process
import android.view.FocusFinder
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import io.github.viren070.aiostreams.playback.SubtitleMode
import io.github.viren070.aiostreams.tv.R
import io.github.viren070.aiostreams.tv.TvApp
import io.github.viren070.aiostreams.tv.api.BaseItemDto
import io.github.viren070.aiostreams.tv.api.MediaSourceDto
import io.github.viren070.aiostreams.tv.api.suspendRunCatching
import io.github.viren070.aiostreams.tv.data.HomeRepository
import io.github.viren070.aiostreams.tv.data.SessionManager
import io.github.viren070.aiostreams.tv.data.SessionPhase
import io.github.viren070.aiostreams.tv.data.StreamPrefetchCache
import io.github.viren070.aiostreams.tv.data.StreamSelection
import io.github.viren070.aiostreams.tv.databinding.ViewTvShellBinding
import io.github.viren070.aiostreams.tv.player.PlaybackLaunchRequest
import io.github.viren070.aiostreams.tv.ui.browse.DiscoverScreenView
import io.github.viren070.aiostreams.tv.ui.browse.FavouritesScreenView
import io.github.viren070.aiostreams.tv.ui.browse.SearchScreenView
import io.github.viren070.aiostreams.tv.ui.browse.TvVoiceSearch
import io.github.viren070.aiostreams.tv.ui.details.ItemDetailsView
import io.github.viren070.aiostreams.tv.ui.picker.StreamPickerView
import io.github.viren070.aiostreams.tv.ui.settings.SettingsScreenView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference

class TvShellView(
    private val inflater: LayoutInflater,
    parent: ViewGroup,
    initialPhase: SessionPhase.Ready,
    private val session: SessionManager,
    private val voiceSearch: TvVoiceSearch,
    parentScope: CoroutineScope,
    private val onPublishWatchNext: (List<BaseItemDto>) -> Unit,
    private val onStartPlayback: (PlaybackLaunchRequest) -> Unit,
) {
    var phase: SessionPhase.Ready = initialPhase
        private set

    fun updatePhase(fresh: SessionPhase.Ready) {
        phase = fresh
    }
    val binding = ViewTvShellBinding.inflate(inflater, parent, false)
    private val context = parent.context
    private val app = context.applicationContext as TvApp
    private val shellScope = CoroutineScope(SupervisorJob(parentScope.coroutineContext[Job]) + Dispatchers.Main.immediate)
    private val collapsedWidthPx = (60 * context.resources.displayMetrics.density).toInt()
    private val expandedWidthPx = (196 * context.resources.displayMetrics.density).toInt()
    private var railExpanded = false

    val prefetchCache = StreamPrefetchCache(
        client = phase.client,
        userId = phase.user.id,
        scope = shellScope,
    )
    val syncedQuickFiltersRaw: String? get() = phase.syncedPrefs["versionFilters"]
    val canRefreshVersions: Boolean get() = phase.info.hasFeature("refreshVersions") || !phase.info.stock

    private enum class NavTab { HOME, SEARCH, DISCOVER, FAVOURITES, SETTINGS }

    private val homeScreen: HomeScreenView
    private var activeTab: NavTab = NavTab.HOME
    private var secondaryScreen: Any? = null
    private var secondaryRootView: View? = null

    /** Lightweight DTO backstack: keeps at most ONE live ItemDetailsView mounted to protect 1.63 GB RAM. */
    private val detailsHistory = ArrayList<BaseItemDto>()
    private var activeDetails: ItemDetailsView? = null
    private var homeReturnFocus: WeakReference<View>? = null

    private var activePicker: StreamPickerView? = null
    private var pickerReturnFocus: WeakReference<View>? = null
    private var railReturnFocus: WeakReference<View>? = null
    private var autoPlayJob: Job? = null
    private var openItemJob: Job? = null

    private val navEntries: List<Pair<TextView, String>>
    private val syncRailFocusRunnable = Runnable {
        setRailExpanded(binding.navRail.hasFocus())
    }

    init {
        val rawMerge = phase.syncedPrefs["mergeNextUp"]
        val mergeNextUp = rawMerge != "0" && !rawMerge.equals("false", ignoreCase = true)
        val repo = HomeRepository(
            client = phase.client,
            info = phase.info,
            userId = phase.user.id,
            mergeNextUp = mergeNextUp,
            apiCache = app.apiCache,
        )
        homeScreen = HomeScreenView(
            inflater = inflater,
            parent = binding.shellContent,
            repo = repo,
            parentScope = shellScope,
            isRailFocused = { binding.navRail.hasFocus() || activeDetails != null || activePicker != null || activeTab != NavTab.HOME },
            onOpenItem = ::openDetails,
            onContinueUpdated = onPublishWatchNext,
        )
        binding.shellContent.addView(homeScreen.binding.root)

        navEntries = listOf(
            binding.navHome to "Home",
            binding.navSearch to "Search",
            binding.navDiscover to "Discover",
            binding.navFavourites to "Favourites",
            binding.navProfile to phase.user.name,
            binding.navSettings to "Settings",
            binding.navExit to "Exit",
        )
        binding.navHome.isSelected = true
        binding.navRail.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        updateRailLabels(expanded = false)

        val focusListener = View.OnFocusChangeListener { _, _ ->
            binding.navRail.removeCallbacks(syncRailFocusRunnable)
            binding.navRail.post(syncRailFocusRunnable)
        }
        val dpadRightToContent = View.OnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN) {
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        focusActiveTabContent()
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT -> true // Stay inside rail; never escape left.
                    else -> false
                }
            } else {
                false
            }
        }
        for ((view, _) in navEntries) {
            view.onFocusChangeListener = focusListener
            view.setOnKeyListener(dpadRightToContent)
        }

        binding.navHome.setOnClickListener { switchTab(NavTab.HOME) }
        binding.navSearch.setOnClickListener { switchTab(NavTab.SEARCH) }
        binding.navDiscover.setOnClickListener { switchTab(NavTab.DISCOVER) }
        binding.navFavourites.setOnClickListener { switchTab(NavTab.FAVOURITES) }
        binding.navProfile.setOnClickListener {
            if (phase.info.hasFeature("users")) {
                session.openProfilePicker()
            } else {
                switchTab(NavTab.SETTINGS)
            }
        }
        binding.navSettings.setOnClickListener { switchTab(NavTab.SETTINGS) }
        binding.navExit.setOnClickListener { killApp() }
    }

    private fun killApp() {
        var ctx = context
        while (ctx is ContextWrapper && ctx !is Activity) {
            ctx = ctx.baseContext
        }
        (ctx as? Activity)?.finishAndRemoveTask()
        Process.killProcess(Process.myPid())
    }

    /**
     * Explicit left-edge entry into the collapsed side menu. Because navRail blocks descendant
     * focus while collapsed, Up/Down/Right and progressive loading can never accidentally open it.
     */
    fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN || event.keyCode != KeyEvent.KEYCODE_DPAD_LEFT) {
            return false
        }
        if (binding.navRail.hasFocus() || activeDetails != null || activePicker != null) {
            return false
        }
        val focused = binding.shellContent.findFocus() ?: return false
        if (focused.id == R.id.fav_type_all) {
            openRail()
            return true
        }
        if (focused is EditText && focused.selectionStart > 0) {
            return false
        }
        val parentRv = focused.parent as? RecyclerView
        if (parentRv != null) {
            val pos = parentRv.getChildAdapterPosition(focused)
            if (pos != RecyclerView.NO_POSITION) {
                when (val lm = parentRv.layoutManager) {
                    is GridLayoutManager -> {
                        if (pos % lm.spanCount > 0) return false
                        // Holding Left stops at column 0; releasing and tapping Left opens the side menu.
                        if (event.repeatCount == 0) openRail()
                        return true
                    }
                    is LinearLayoutManager -> if (lm.orientation == RecyclerView.HORIZONTAL) {
                        if (pos > 0) return false
                        // Holding Left stops at item 0; releasing and tapping Left opens the side menu.
                        if (event.repeatCount == 0) openRail()
                        return true
                    }
                }
            }
        }
        val nextLeft = FocusFinder.getInstance().findNextFocus(binding.shellContent, focused, View.FOCUS_LEFT)
        if (nextLeft == null || nextLeft === focused) {
            if (event.repeatCount == 0) openRail()
            return true
        }
        return false
    }

    fun openRail(): Boolean {
        val currentContentFocus = binding.shellContent.findFocus()
        if (currentContentFocus != null) {
            railReturnFocus = WeakReference(currentContentFocus)
        }
        binding.navRail.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        setRailExpanded(true)
        return activeNavView().requestFocus()
    }

    /** Back cancels auto-play fetch -> closes Stream Picker -> pops Details -> jumps focus to TV rail. */
    fun handleBack(): Boolean {
        autoPlayJob?.cancel()
        autoPlayJob = null
        if (activePicker != null) {
            closePicker()
            return true
        }
        if (activeDetails != null) {
            popTopDetails()
            return true
        }
        if ((secondaryScreen as? SearchScreenView)?.handleBack() == true) {
            return true
        }
        if (!binding.navRail.hasFocus()) {
            openRail()
            return true
        }
        if (activeTab != NavTab.HOME) {
            switchTab(NavTab.HOME)
            return true
        }
        return false
    }

    fun openItemById(itemId: String) {
        if (itemId.isBlank()) return
        openItemJob?.cancel()
        openItemJob = shellScope.launch {
            val item = suspendRunCatching { phase.client.itemDetails(phase.user.id, itemId) }.getOrNull()
            if (item != null) {
                openDetails(item)
            }
        }
    }

    fun onForeground() {
        if (activePicker != null) return
        if (activeDetails != null) {
            activeDetails?.refreshIfStale()
            return
        }
        if (activeTab == NavTab.HOME) {
            homeScreen.refreshIfStale()
        }
    }

    fun onPlaybackStopped(itemId: String, positionMs: Long, durationMs: Long, finished: Boolean) {
        activeDetails?.applyPlaybackStopped(itemId, positionMs, durationMs, finished)
        homeScreen.applyPlaybackStopped(itemId, positionMs, durationMs, finished)
    }

    fun onReturnedFromPlayback() {
        activeDetails?.refreshAfterPlayback()
    }

    fun focusAfterPlayback() {
        val saved = pickerReturnFocus?.get()?.takeIf { it.isAttachedToWindow }
        pickerReturnFocus = null
        if (saved?.requestFocus() == true) return
        activeDetails?.focusDefault() ?: focusActiveTabContent()
    }

    fun destroy() {
        autoPlayJob?.cancel()
        openItemJob?.cancel()
        binding.navRail.removeCallbacks(syncRailFocusRunnable)
        closePicker(restoreFocus = false)
        detachActiveDetails()
        destroySecondaryTab()
        detailsHistory.clear()
        homeReturnFocus = null
        prefetchCache.clear()
        homeScreen.destroy()
        shellScope.cancel()
    }

    private fun handlePlayRequest(item: BaseItemDto, startMs: Long, forcePicker: Boolean) {
        autoPlayJob?.cancel()
        val autoPlayFirst = app.settingsStore.effectiveAutoPlayFirst(phase.syncedPrefs)
        val isLive = item.type == "TvChannel" || item.type == "Program"
        val remembered = app.lastVersionStore.get(item.id)
        val straightPlay = isLive || StreamSelection.shouldAutoPlay(autoPlayFirst, startMs, remembered, forcePicker)

        // Fast path: check prefetched cache first (0 ms) for both straight-play AND single-stream titles.
        val cached = prefetchCache.peek(item.id)
        if (cached != null) {
            val sources = StreamSelection.playableSources(cached)
            if (straightPlay) {
                val chosen = StreamSelection.findVersion(sources, remembered) ?: sources.firstOrNull()
                if (chosen != null) {
                    launchPlayback(item, chosen, sources, cached.playSessionId, startMs)
                    return
                }
            } else if (!forcePicker && sources.size == 1) {
                launchPlayback(item, sources[0], sources, cached.playSessionId, startMs)
                return
            }
        }

        if (!straightPlay) {
            openStreamPicker(item, startMs, autoPickSingle = !forcePicker)
            return
        }

        Toast.makeText(context, "Finding stream…", Toast.LENGTH_SHORT).show()
        autoPlayJob = shellScope.launch {
            val info = suspendRunCatching { prefetchCache.getOrFetch(item.id, forceRefresh = false) }.getOrNull()
            val sources = StreamSelection.playableSources(info)
            val chosen = StreamSelection.findVersion(sources, remembered) ?: sources.firstOrNull()
            if (chosen != null) {
                launchPlayback(item, chosen, sources, info?.playSessionId, startMs)
            } else {
                openStreamPicker(item, startMs, autoPickSingle = false)
            }
        }
    }

    private fun openStreamPicker(item: BaseItemDto, startMs: Long, autoPickSingle: Boolean) {
        closePicker(restoreFocus = false)
        pickerReturnFocus = WeakReference(binding.shellRoot.findFocus())
        setBackgroundFocusBlocked(true)
        val picker = StreamPickerView(
            inflater = inflater,
            parent = binding.shellRoot,
            item = item,
            initialStartMs = startMs,
            playingSourceId = null,
            autoPickSingle = autoPickSingle,
            canRefresh = canRefreshVersions,
            syncedQuickFiltersRaw = syncedQuickFiltersRaw,
            client = phase.client,
            userId = phase.user.id,
            prefetchCache = prefetchCache,
            parentScope = shellScope,
            onPickSource = { source, allSources, playSessionId, chosenStartMs ->
                // Preserve pickerReturnFocus so exiting playback lands cleanly back on Details/Home.
                val returnTarget = pickerReturnFocus
                closePicker(restoreFocus = false)
                pickerReturnFocus = returnTarget
                launchPlayback(item, source, allSources, playSessionId, chosenStartMs)
            },
        )
        activePicker = picker
        binding.shellRoot.addView(picker.binding.root)
    }

    private fun closePicker(restoreFocus: Boolean = true) {
        val cur = activePicker ?: return
        activePicker = null
        binding.shellRoot.removeView(cur.binding.root)
        cur.destroy()
        setBackgroundFocusBlocked(false)
        val saved = pickerReturnFocus?.get()?.takeIf { it.isAttachedToWindow }
        pickerReturnFocus = null
        if (restoreFocus && saved?.requestFocus() != true) {
            activeDetails?.focusDefault() ?: focusActiveTabContent()
        }
    }

    /** Prevents TV D-pad focus from escaping behind the modal StreamPickerView scrim while loading/empty. */
    private fun setBackgroundFocusBlocked(blocked: Boolean) {
        val contentMode = if (blocked || railExpanded) ViewGroup.FOCUS_BLOCK_DESCENDANTS else ViewGroup.FOCUS_AFTER_DESCENDANTS
        val railMode = if (blocked || !railExpanded) ViewGroup.FOCUS_BLOCK_DESCENDANTS else ViewGroup.FOCUS_AFTER_DESCENDANTS
        val detailsMode = if (blocked) ViewGroup.FOCUS_BLOCK_DESCENDANTS else ViewGroup.FOCUS_AFTER_DESCENDANTS
        binding.shellContent.descendantFocusability = contentMode
        binding.navRail.descendantFocusability = railMode
        activeDetails?.binding?.root?.descendantFocusability = detailsMode
    }

    private fun launchPlayback(
        item: BaseItemDto,
        source: MediaSourceDto,
        allSources: List<MediaSourceDto>,
        playSessionId: String?,
        startMs: Long,
    ) {
        val cfg = phase.user.configuration
        val cfgAudio = (cfg?.audioLanguages.orEmpty() +
            cfg?.audioLanguagePreference?.split(',')?.map { it.trim() }.orEmpty())
            .filter { it.isNotEmpty() }
            .distinct()
        val cfgSub = (cfg?.subtitleLanguages.orEmpty() +
            cfg?.subtitleLanguagePreference?.split(',')?.map { it.trim() }.orEmpty())
            .filter { it.isNotEmpty() }
            .distinct()
        val s = app.settingsStore
        val audioLangs = s.audioLanguage.takeIf { it.isNotBlank() }?.let(::listOf)
            ?: cfgAudio.ifEmpty { s.effectiveAudioLanguages(phase.syncedPrefs) }
        val subLangs = s.subtitleLanguage.takeIf { it.isNotBlank() }?.let(::listOf)
            ?: cfgSub.ifEmpty { s.effectiveSubtitleLanguages(phase.syncedPrefs) }
        val subMode = if (s.subtitleMode != io.github.viren070.aiostreams.tv.data.TvSettingsStore.SUB_MODE_AUTO) {
            s.effectiveSubtitleMode(phase.syncedPrefs)
        } else {
            when (cfg?.subtitleMode?.lowercase()) {
                "always" -> SubtitleMode.ALWAYS
                "smart" -> SubtitleMode.SMART
                "onlyforced", "forced" -> SubtitleMode.FORCED
                "none" -> SubtitleMode.NONE
                else -> SubtitleMode.DEFAULT
            }
        }
        onStartPlayback(
            PlaybackLaunchRequest(
                item = item,
                source = source,
                allSources = allSources,
                playSessionId = playSessionId,
                startMs = startMs,
                client = phase.client,
                userId = phase.user.id,
                streamsItself = phase.info.stock,
                syncedPrefs = phase.syncedPrefs,
                audioLanguages = audioLangs,
                subtitleLanguages = subLangs,
                subtitleMode = subMode,
                onPrefetchNextEpisode = { nextEpId -> prefetchCache.prefetch(nextEpId) },
                onAutoPlayNextEpisode = { nextEp, binge -> playEpisodeFromPlayer(nextEp, binge) },
            ),
        )
    }

    fun cancelAutoPlay() {
        autoPlayJob?.cancel()
        autoPlayJob = null
    }

    /** Plays next/selected episode directly from player, preferring matching bingeGroup before falling back to first. */
    fun playEpisodeFromPlayer(
        episode: BaseItemDto,
        bingeGroup: String?,
        onFallbackToPicker: (() -> Unit)? = null,
    ) {
        autoPlayJob?.cancel()
        val cached = prefetchCache.peek(episode.id)
        if (cached != null) {
            val sources = StreamSelection.playableSources(cached)
            val chosen = pickBingeSource(sources, bingeGroup)
            if (chosen != null) {
                launchPlayback(episode, chosen, sources, cached.playSessionId, startMs = 0L)
                return
            }
        }
        autoPlayJob = shellScope.launch {
            val info = suspendRunCatching { prefetchCache.getOrFetch(episode.id, forceRefresh = false) }.getOrNull()
            val sources = StreamSelection.playableSources(info)
            val chosen = pickBingeSource(sources, bingeGroup)
            if (chosen != null) {
                launchPlayback(episode, chosen, sources, info?.playSessionId, startMs = 0L)
            } else {
                onFallbackToPicker?.invoke()
                openStreamPicker(episode, startMs = 0L, autoPickSingle = false)
            }
        }
    }

    private fun pickBingeSource(sources: List<MediaSourceDto>, bingeGroup: String?): MediaSourceDto? {
        if (sources.isEmpty()) return null
        if (!bingeGroup.isNullOrBlank()) {
            sources.firstOrNull { it.aiostreams?.bingeGroup == bingeGroup }?.let { return it }
        }
        return sources.firstOrNull()
    }

    private fun openDetails(item: BaseItemDto) {
        autoPlayJob?.cancel()
        autoPlayJob = null
        closePicker(restoreFocus = false)
        if (activeDetails == null) {
            homeReturnFocus = WeakReference(binding.shellRoot.findFocus())
            homeScreen.saveScrollPosition()
            // INVISIBLE skips GPU draw and focus while preserving RecyclerView scroll offsets pixel-for-pixel.
            binding.shellContent.visibility = View.INVISIBLE
            binding.navRail.visibility = View.INVISIBLE
            binding.railScrim.visibility = View.INVISIBLE
        } else {
            detachActiveDetails()
        }
        if (detailsHistory.size >= MAX_DETAILS_HISTORY) {
            detailsHistory.removeAt(0)
        }
        detailsHistory.add(item)
        mountDetails(item)
    }

    private fun mountDetails(item: BaseItemDto) {
        val details = ItemDetailsView(
            inflater = inflater,
            parent = binding.shellRoot,
            initialItem = item,
            client = phase.client,
            userId = phase.user.id,
            prefetchCache = prefetchCache,
            apiCache = app.apiCache,
            parentScope = shellScope,
            onPlayItem = ::handlePlayRequest,
            onOpenItem = ::openDetails,
            onWatchStateChanged = { itemId, played, isFav ->
                homeScreen.applyWatchStateChange(itemId, played, isFav)
                if (isFav != null) (secondaryScreen as? FavouritesScreenView)?.refresh()
            },
        )
        activeDetails = details
        binding.shellRoot.addView(details.binding.root)
    }

    private fun detachActiveDetails() {
        val cur = activeDetails ?: return
        activeDetails = null
        binding.shellRoot.removeView(cur.binding.root)
        cur.destroy()
    }

    private fun popTopDetails() {
        autoPlayJob?.cancel()
        autoPlayJob = null
        detachActiveDetails()
        if (detailsHistory.isNotEmpty()) {
            detailsHistory.removeAt(detailsHistory.lastIndex)
        }
        val previous = detailsHistory.lastOrNull()
        if (previous != null) {
            mountDetails(previous)
        } else {
            homeScreen.setSuppressScrollOnFocus(true)
            binding.shellContent.visibility = View.VISIBLE
            binding.navRail.visibility = View.VISIBLE
            homeScreen.restoreScrollPosition()
            val saved = homeReturnFocus?.get()?.takeIf { it.isAttachedToWindow }
            homeReturnFocus = null
            if (saved?.requestFocus() != true) {
                focusActiveTabContent()
            }
            binding.shellContent.post {
                homeScreen.restoreScrollPosition()
                homeScreen.setSuppressScrollOnFocus(false)
            }
            if (activeTab == NavTab.HOME) homeScreen.refreshIfStale()
        }
    }

    private fun closeAllDetails() {
        detachActiveDetails()
        detailsHistory.clear()
        homeReturnFocus = null
        binding.shellContent.visibility = View.VISIBLE
        binding.navRail.visibility = View.VISIBLE
    }

    private fun switchTab(tab: NavTab) {
        closePicker(restoreFocus = false)
        closeAllDetails()
        if (activeTab == tab && (tab == NavTab.HOME || secondaryScreen != null)) {
            focusActiveTabContent()
            if (tab == NavTab.HOME) homeScreen.refreshIfStale()
            return
        }
        railReturnFocus = null
        activeTab = tab
        binding.navHome.isSelected = tab == NavTab.HOME
        binding.navSearch.isSelected = tab == NavTab.SEARCH
        binding.navDiscover.isSelected = tab == NavTab.DISCOVER
        binding.navFavourites.isSelected = tab == NavTab.FAVOURITES
        binding.navSettings.isSelected = tab == NavTab.SETTINGS

        destroySecondaryTab()
        if (tab == NavTab.HOME) {
            homeScreen.binding.root.visibility = View.VISIBLE
            homeScreen.focusCurrentContent()
            homeScreen.refreshIfStale()
            return
        }
        homeScreen.binding.root.visibility = View.GONE
        val (holder, rootView) = when (tab) {
            NavTab.SEARCH -> {
                val s = SearchScreenView(
                    inflater = inflater,
                    parent = binding.shellContent,
                    client = phase.client,
                    userId = phase.user.id,
                    voiceSearch = voiceSearch,
                    parentScope = shellScope,
                    onOpenItem = ::openDetails,
                )
                s to s.binding.root
            }
            NavTab.DISCOVER -> {
                val d = DiscoverScreenView(
                    inflater = inflater,
                    parent = binding.shellContent,
                    client = phase.client,
                    info = phase.info,
                    userId = phase.user.id,
                    apiCache = app.apiCache,
                    parentScope = shellScope,
                    onOpenItem = ::openDetails,
                )
                d to d.binding.root
            }
            NavTab.FAVOURITES -> {
                val f = FavouritesScreenView(
                    inflater = inflater,
                    parent = binding.shellContent,
                    client = phase.client,
                    userId = phase.user.id,
                    apiCache = app.apiCache,
                    parentScope = shellScope,
                    onOpenItem = ::openDetails,
                )
                f to f.binding.root
            }
            NavTab.SETTINGS -> {
                val st = SettingsScreenView(
                    inflater = inflater,
                    parent = binding.shellContent,
                    phase = phase,
                    session = session,
                    prefetchCache = prefetchCache,
                    parentScope = shellScope,
                )
                st to st.binding.root
            }
            NavTab.HOME -> return
        }
        secondaryScreen = holder
        secondaryRootView = rootView
        binding.shellContent.addView(rootView)
        rootView.post { focusActiveTabContent() }
    }

    private fun destroySecondaryTab() {
        secondaryRootView?.let { binding.shellContent.removeView(it) }
        secondaryRootView = null
        when (val cur = secondaryScreen) {
            is SearchScreenView -> cur.destroy()
            is DiscoverScreenView -> cur.destroy()
            is FavouritesScreenView -> cur.destroy()
            is SettingsScreenView -> cur.destroy()
        }
        secondaryScreen = null
    }

    private fun activeNavView(): TextView = when (activeTab) {
        NavTab.HOME -> binding.navHome
        NavTab.SEARCH -> binding.navSearch
        NavTab.DISCOVER -> binding.navDiscover
        NavTab.FAVOURITES -> binding.navFavourites
        NavTab.SETTINGS -> binding.navSettings
    }

    private fun focusActiveTabContent(): Boolean {
        setRailExpanded(false)
        val saved = railReturnFocus?.get()?.takeIf { it.isAttachedToWindow && it.isShown }
        railReturnFocus = null
        if (saved != null && saved.requestFocus()) return true
        return when (val cur = secondaryScreen) {
            is SearchScreenView -> cur.focusDefault()
            is DiscoverScreenView -> cur.focusDefault()
            is FavouritesScreenView -> cur.focusDefault()
            is SettingsScreenView -> cur.focusDefault()
            else -> homeScreen.focusCurrentContent()
        }
    }

    private fun setRailExpanded(expanded: Boolean) {
        if (!expanded) {
            binding.navRail.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            binding.shellContent.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        } else {
            binding.navRail.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            binding.shellContent.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        }
        if (railExpanded == expanded) return
        railExpanded = expanded
        val lp = binding.navRail.layoutParams
        lp.width = if (expanded) expandedWidthPx else collapsedWidthPx
        binding.navRail.layoutParams = lp
        binding.railScrim.visibility = if (expanded) View.VISIBLE else View.INVISIBLE
        binding.railBrand.visibility = if (expanded) View.VISIBLE else View.GONE
        binding.railBrandRow.gravity = if (expanded) Gravity.CENTER_VERTICAL or Gravity.START else Gravity.CENTER
        val brandPad = if (expanded) (8 * context.resources.displayMetrics.density).toInt() else 0
        binding.railBrandRow.setPadding(brandPad, 0, 0, 0)
        updateRailLabels(expanded)
    }

    private fun updateRailLabels(expanded: Boolean) {
        for ((view, label) in navEntries) {
            view.text = if (expanded) label else ""
        }
    }

    companion object {
        private const val MAX_DETAILS_HISTORY = 10
    }
}
