package io.github.viren070.aiostreams.tv.ui.details

import android.app.Dialog
import android.content.Context
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil3.dispose
import coil3.load
import coil3.request.crossfade
import coil3.size.Scale
import io.github.viren070.aiostreams.tv.api.ArtworkUrls
import io.github.viren070.aiostreams.tv.api.BaseItemDto
import io.github.viren070.aiostreams.tv.api.BaseItemQueryResult
import io.github.viren070.aiostreams.tv.api.JellyfinClient
import io.github.viren070.aiostreams.tv.api.UserItemDataDto
import io.github.viren070.aiostreams.tv.api.suspendRunCatching
import io.github.viren070.aiostreams.tv.data.ApiCache
import io.github.viren070.aiostreams.tv.data.DetailsLogic
import io.github.viren070.aiostreams.tv.data.StreamPrefetchCache
import io.github.viren070.aiostreams.tv.data.StreamSelection
import io.github.viren070.aiostreams.tv.databinding.ViewItemDetailsBinding
import io.github.viren070.aiostreams.tv.ui.TvContextMenu
import io.github.viren070.aiostreams.tv.ui.TvHorizontalLayoutManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

class ItemDetailsView(
    inflater: LayoutInflater,
    parent: ViewGroup,
    initialItem: BaseItemDto,
    private val client: JellyfinClient,
    private val userId: String,
    private val prefetchCache: StreamPrefetchCache,
    private val apiCache: ApiCache? = null,
    parentScope: CoroutineScope,
    private val onPlayItem: (item: BaseItemDto, startMs: Long, forcePicker: Boolean) -> Unit,
    private val onOpenItem: (item: BaseItemDto) -> Unit,
    private val onWatchStateChanged: (itemId: String, played: Boolean?, isFavorite: Boolean?) -> Unit,
) {
    val binding = ViewItemDetailsBinding.inflate(inflater, parent, false)
    private val context: Context = parent.context
    private val cacheScope = "${client.base}|$userId"
    private val screenScope = CoroutineScope(SupervisorJob(parentScope.coroutineContext[Job]) + Dispatchers.Main.immediate)

    private val isOpenedFromEpisode = initialItem.type == "Episode" && !initialItem.seriesId.isNullOrBlank()
    private val pageItemId: String = if (isOpenedFromEpisode) initialItem.seriesId!! else initialItem.id
    private val targetEpisode: BaseItemDto? = if (isOpenedFromEpisode) initialItem else null

    private var pageItem: BaseItemDto = if (isOpenedFromEpisode) {
        BaseItemDto(
            id = pageItemId,
            name = initialItem.seriesName ?: initialItem.name,
            type = "Series",
            parentBackdropItemId = initialItem.parentBackdropItemId ?: initialItem.seriesId,
            parentBackdropImageTags = initialItem.parentBackdropImageTags,
            parentLogoItemId = initialItem.parentLogoItemId ?: initialItem.seriesId,
            parentLogoImageTag = initialItem.parentLogoImageTag,
        )
    } else {
        initialItem
    }

    /** The concrete playable target for the primary Play button (the movie/channel, or next-up/selected episode). */
    private var primaryPlayable: BaseItemDto? = when {
        targetEpisode != null -> targetEpisode
        pageItem.type in setOf("Movie", "TvChannel", "Program") -> pageItem
        else -> null
    }

    private var seasons: List<BaseItemDto> = emptyList()
    private var selectedSeasonId: String? = targetEpisode?.seasonId
    private var episodesJob: Job? = null
    private var episodePrefetchJob: Job? = null
    private var primaryPrefetchJob: Job? = null
    private var refreshJob: Job? = null
    private var lastRefreshUptimeMs = 0L
    private var prefetchedPrimaryId: String? = null
    private var watchedBusy = false
    private var favBusy = false
    private var activeDialog: Dialog? = null
    private var lastBackdropUrl: String? = null
    private var lastLogoUrl: String? = null
    private val initialFocusRunnable = Runnable { focusDefault() }

    private val seasonsAdapter = SeasonPillsAdapter { season -> selectSeason(season) }
    private val episodesAdapter = EpisodeCardsAdapter(
        client = client,
        onFocused = ::onEpisodeFocused,
        onClick = { ep ->
            val resumeMs = (ep.userData?.playbackPositionTicks ?: 0L) / 10_000L
            onPlayItem(ep, resumeMs, false)
        },
        onLongClick = { ep, anchor -> showEpisodeMenu(ep, anchor) },
    )
    private val castAdapter = CastAdapter()
    private val collectionAdapter = RelatedPostersAdapter(client, onOpenItem)
    private val similarAdapter = RelatedPostersAdapter(client, onOpenItem)

    init {
        setupLists()
        setupButtons()
        // Reserve the Seasons & Episodes section immediately for Series so Cast/Similar never pop in above it.
        if (pageItem.type == "Series") {
            binding.seasonsSection.visibility = View.VISIBLE
        }
        renderHeader(pageItem)
        renderActionStates()
        renderPrimaryPlayButton()

        // Smart prefetch immediately when opening a Movie or an Episode from Continue Watching.
        primaryPlayable?.let(::triggerPrimaryPrefetch)

        loadDetails()
        binding.detailsRoot.post(initialFocusRunnable)
    }

    fun focusDefault(): Boolean {
        if (binding.btnPlay.visibility == View.VISIBLE && binding.btnPlay.requestFocus()) return true
        if (binding.btnFavourite.visibility == View.VISIBLE && binding.btnFavourite.requestFocus()) return true
        if (binding.collectionSection.visibility == View.VISIBLE) {
            val first = binding.collectionList.findViewHolderForAdapterPosition(0)?.itemView
            if (first?.requestFocus() == true) return true
        }
        return binding.detailsRoot.requestFocus()
    }

    fun applyPlaybackStopped(itemId: String, positionMs: Long, durationMs: Long, finished: Boolean) {
        val ticks = if (finished) 0L else positionMs.coerceAtLeast(0L) * 10_000L
        val pct = if (finished) null else if (durationMs > 0L) (positionMs * 100.0) / durationMs else null
        fun patched(item: BaseItemDto): BaseItemDto {
            val cur = item.userData ?: UserItemDataDto()
            return item.copy(
                userData = cur.copy(
                    playbackPositionTicks = ticks,
                    playedPercentage = pct,
                    played = cur.played || finished,
                ),
            )
        }
        if (pageItem.id == itemId) {
            pageItem = patched(pageItem)
            renderActionStates()
            apiCache?.write(cacheScope, "item:$pageItemId", BaseItemDto.serializer(), pageItem)
        }
        if (primaryPlayable?.id == itemId) {
            primaryPlayable = patched(primaryPlayable!!)
            renderPrimaryPlayButton()
            if (pageItem.type == "Series") {
                apiCache?.write(cacheScope, "nextup:$pageItemId", BaseItemDto.serializer(), primaryPlayable!!)
            }
        }
        val currentEpisodes = episodesAdapter.currentList
        if (currentEpisodes.any { it.id == itemId }) {
            val updated = currentEpisodes.map { if (it.id == itemId) patched(it) else it }
            episodesAdapter.submitList(updated)
            val sid = selectedSeasonId
            if (sid != null) {
                apiCache?.write(
                    cacheScope,
                    "eps:$pageItemId:$sid",
                    BaseItemQueryResult.serializer(),
                    BaseItemQueryResult(items = updated, totalRecordCount = updated.size),
                )
            }
        }
    }

    /** Re-fetches fresh details, Next Up, and current season episodes after returning from playback. */
    fun refreshAfterPlayback() {
        refreshJob?.cancel()
        lastRefreshUptimeMs = SystemClock.elapsedRealtime()
        refreshJob = screenScope.launch {
            // Wait briefly so the async /Sessions/Playing/Stopped POST lands on the server first.
            delay(450L)
            refreshFromServer()
        }
    }

    /** Silently refreshes Details if >= 5 min since last refresh (e.g. waking from sleep on Details). */
    fun refreshIfStale() {
        val now = SystemClock.elapsedRealtime()
        if (lastRefreshUptimeMs == 0L || now - lastRefreshUptimeMs < DETAILS_REFRESH_TTL_MS) return
        if (refreshJob?.isActive == true) return
        lastRefreshUptimeMs = now
        refreshJob = screenScope.launch {
            refreshFromServer()
        }
    }

    private suspend fun refreshFromServer() {
        val full = suspendRunCatching { client.itemDetails(userId, pageItemId) }.getOrNull()
        if (full != null) {
            apiCache?.write(cacheScope, "item:$pageItemId", BaseItemDto.serializer(), full)
            applyFullItem(full)
        }
        when (pageItem.type) {
            "Series" -> refreshSeriesFromServer()
            "BoxSet" -> loadCollectionItems()
            else -> Unit
        }
    }

    private suspend fun refreshSeriesFromServer() = coroutineScope {
        val seasonIdAtStart = selectedSeasonId
        val nextUpDeferred = async {
            suspendRunCatching { client.nextUpForSeries(userId, pageItemId) }.getOrNull()
        }
        val seasonsDeferred = async {
            suspendRunCatching { client.seasons(userId, pageItemId) }.getOrNull()
        }
        val episodesDeferred = seasonIdAtStart?.let { sid ->
            async {
                suspendRunCatching { client.episodes(userId, pageItemId, sid) }.getOrNull()
            }
        }

        val nextUp = nextUpDeferred.await()
        if (nextUp != null) {
            apiCache?.write(cacheScope, "nextup:$pageItemId", BaseItemDto.serializer(), nextUp)
            primaryPlayable = nextUp
            renderPrimaryPlayButton()
            triggerPrimaryPrefetch(nextUp)
        }

        val seasonsRes = seasonsDeferred.await()
        val loadedSeasons = seasonsRes?.items.orEmpty()
        if (seasonsRes != null && loadedSeasons.isNotEmpty()) {
            apiCache?.write(cacheScope, "seasons:$pageItemId", BaseItemQueryResult.serializer(), seasonsRes)
            seasons = loadedSeasons
            binding.seasonsSection.visibility = View.VISIBLE
            seasonsAdapter.submitList(loadedSeasons)
        }

        val freshEps = episodesDeferred?.await()
        if (freshEps != null && seasonIdAtStart != null && seasonIdAtStart == selectedSeasonId) {
            if (freshEps.items.isNotEmpty()) {
                apiCache?.write(cacheScope, "eps:$pageItemId:$seasonIdAtStart", BaseItemQueryResult.serializer(), freshEps)
            }
            applyEpisodes(freshEps.items, scrollToTarget = false)
        } else if (selectedSeasonId == null && seasons.isNotEmpty()) {
            val chosen = seasons.firstOrNull { it.id == nextUp?.seasonId }
                ?: DetailsLogic.openingSeason(seasons)
                ?: seasons.first()
            selectSeason(chosen)
        }
    }

    fun destroy() {
        activeDialog?.dismiss()
        activeDialog = null
        binding.detailsRoot.removeCallbacks(initialFocusRunnable)
        screenScope.cancel()
        binding.seasonsList.adapter = null
        binding.episodesList.adapter = null
        binding.castList.adapter = null
        binding.collectionList.adapter = null
        binding.similarList.adapter = null
        binding.detailsBackdrop.dispose()
        binding.detailsBackdrop.setImageDrawable(null)
        binding.detailsLogo.dispose()
        binding.detailsLogo.setImageDrawable(null)
    }

    private fun setupLists() {
        binding.seasonsList.apply {
            layoutManager = TvHorizontalLayoutManager(context)
            adapter = seasonsAdapter
            itemAnimator = null
            setHasFixedSize(true)
            isNestedScrollingEnabled = false
        }
        binding.episodesList.apply {
            layoutManager = TvHorizontalLayoutManager(context).apply {
                initialPrefetchItemCount = 6
                recycleChildrenOnDetach = true
            }
            adapter = episodesAdapter
            itemAnimator = null
            setHasFixedSize(true)
            isNestedScrollingEnabled = false
        }
        binding.castList.apply {
            layoutManager = TvHorizontalLayoutManager(context)
            adapter = castAdapter
            itemAnimator = null
            setHasFixedSize(true)
            isNestedScrollingEnabled = false
        }
        binding.collectionList.apply {
            layoutManager = TvHorizontalLayoutManager(context).apply {
                initialPrefetchItemCount = 6
                recycleChildrenOnDetach = true
            }
            adapter = collectionAdapter
            itemAnimator = null
            setHasFixedSize(true)
            isNestedScrollingEnabled = false
        }
        binding.similarList.apply {
            layoutManager = TvHorizontalLayoutManager(context).apply {
                initialPrefetchItemCount = 6
                recycleChildrenOnDetach = true
            }
            adapter = similarAdapter
            itemAnimator = null
            setHasFixedSize(true)
            isNestedScrollingEnabled = false
        }
        listOf(
            binding.seasonsList,
            binding.episodesList,
            binding.castList,
            binding.collectionList,
            binding.similarList,
        ).forEach { rv ->
            rv.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            rv.isFocusable = false
        }
    }

    private fun setupButtons() {
        // When returning Up from Cast/Similar to the action bar, scroll all the way to y = 0 so
        // the non-focusable title, backdrop, and description header come back into view.
        val scrollToTopOnFocus = View.OnFocusChangeListener { _, hasFocus ->
            if (hasFocus && binding.detailsScroll.scrollY > 0) {
                binding.detailsScroll.smoothScrollTo(0, 0)
            }
        }
        listOf(
            binding.btnPlay,
            binding.btnRestart,
            binding.btnStreams,
            binding.btnWatched,
            binding.btnFavourite,
        ).forEach { it.onFocusChangeListener = scrollToTopOnFocus }

        binding.btnPlay.setOnClickListener {
            val target = primaryPlayable
            if (target == null) {
                Toast.makeText(context, "Loading playable episode…", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val resumeMs = (target.userData?.playbackPositionTicks ?: 0L) / 10_000L
            onPlayItem(target, resumeMs, false)
        }
        binding.btnPlay.setOnLongClickListener {
            val target = primaryPlayable ?: return@setOnLongClickListener false
            val resumeMs = (target.userData?.playbackPositionTicks ?: 0L) / 10_000L
            onPlayItem(target, resumeMs, true)
            true
        }
        binding.btnRestart.setOnClickListener {
            val target = primaryPlayable ?: return@setOnClickListener
            onPlayItem(target, 0L, false)
        }
        binding.btnStreams.setOnClickListener {
            val target = primaryPlayable
            if (target == null) {
                Toast.makeText(context, "Loading playable episode…", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val resumeMs = (target.userData?.playbackPositionTicks ?: 0L) / 10_000L
            onPlayItem(target, resumeMs, true)
        }
        binding.btnWatched.setOnClickListener {
            if (watchedBusy) return@setOnClickListener
            watchedBusy = true
            val nextPlayed = pageItem.userData?.played != true
            screenScope.launch {
                try {
                    val ok = suspendRunCatching { client.setPlayed(userId, pageItem.id, nextPlayed) }.isSuccess
                    if (!ok) {
                        Toast.makeText(context, "Action failed", Toast.LENGTH_SHORT).show()
                        return@launch
                    }
                    val updatedUserData = (pageItem.userData ?: UserItemDataDto()).copy(
                        played = nextPlayed,
                        playbackPositionTicks = if (nextPlayed) 0L else (pageItem.userData?.playbackPositionTicks ?: 0L),
                        playedPercentage = if (nextPlayed) null else pageItem.userData?.playedPercentage,
                    )
                    pageItem = pageItem.copy(userData = updatedUserData)
                    apiCache?.write(cacheScope, "item:$pageItemId", BaseItemDto.serializer(), pageItem)
                    if (pageItem.type == "Movie") {
                        primaryPlayable = pageItem
                        renderPrimaryPlayButton()
                    }
                    renderActionStates()
                    onWatchStateChanged(pageItem.id, nextPlayed, null)
                } finally {
                    watchedBusy = false
                }
            }
        }
        binding.btnFavourite.setOnClickListener {
            if (favBusy) return@setOnClickListener
            favBusy = true
            val nextFav = pageItem.userData?.isFavorite != true
            screenScope.launch {
                try {
                    val ok = suspendRunCatching { client.setFavorite(userId, pageItem.id, nextFav) }.isSuccess
                    if (!ok) {
                        Toast.makeText(context, "Action failed", Toast.LENGTH_SHORT).show()
                        return@launch
                    }
                    pageItem = pageItem.copy(
                        userData = (pageItem.userData ?: UserItemDataDto()).copy(isFavorite = nextFav),
                    )
                    apiCache?.write(cacheScope, "item:$pageItemId", BaseItemDto.serializer(), pageItem)
                    renderActionStates()
                    onWatchStateChanged(pageItem.id, null, nextFav)
                } finally {
                    favBusy = false
                }
            }
        }
    }

    private fun loadDetails() {
        screenScope.launch {
            // Phase 1: Instant load from disk cache on repeat visits.
            val cachedItem = apiCache?.read(cacheScope, "item:$pageItemId", BaseItemDto.serializer())
            if (cachedItem != null) {
                applyFullItem(cachedItem)
            }
            if (pageItem.type != "BoxSet") {
                val cachedSimilar = apiCache?.read(cacheScope, "similar:$pageItemId", BaseItemQueryResult.serializer())?.items.orEmpty()
                if (cachedSimilar.isNotEmpty()) {
                    binding.similarSection.visibility = View.VISIBLE
                    similarAdapter.submitList(cachedSimilar)
                }
            }

            // Launch series/collection data immediately (reads cached NextUp/Seasons/Episodes on frame 1
            // instead of waiting for client.itemDetails to finish its network round-trip first).
            val earlyType = pageItem.type
            val sectionJob = when (earlyType) {
                "Series" -> screenScope.launch { loadSeriesData() }
                "BoxSet" -> screenScope.launch { loadCollectionItems() }
                else -> null
            }

            // Phase 2: Refresh full item + sections from network in background.
            lastRefreshUptimeMs = SystemClock.elapsedRealtime()
            val full = suspendRunCatching { client.itemDetails(userId, pageItemId) }.getOrNull()
            if (full != null) {
                apiCache?.write(cacheScope, "item:$pageItemId", BaseItemDto.serializer(), full)
                applyFullItem(full)
            }

            if (sectionJob == null) {
                when (pageItem.type) {
                    "Series" -> loadSeriesData()
                    "BoxSet" -> loadCollectionItems()
                    else -> Unit
                }
            }

            if (pageItem.type != "BoxSet") {
                val similarRes = suspendRunCatching { client.similarItems(userId, pageItemId) }.getOrNull()
                if (similarRes != null && similarRes.items.isNotEmpty()) {
                    apiCache?.write(cacheScope, "similar:$pageItemId", BaseItemQueryResult.serializer(), similarRes)
                    binding.similarSection.visibility = View.VISIBLE
                    similarAdapter.submitList(similarRes.items)
                }
            }
        }
    }

    private fun applyFullItem(full: BaseItemDto) {
        pageItem = full
        if (full.type in setOf("Movie", "TvChannel", "Program")) {
            primaryPlayable = full
            if (prefetchedPrimaryId != full.id) {
                triggerPrimaryPrefetch(full)
            }
        }
        renderHeader(full)
        renderActionStates()
        renderPrimaryPlayButton()
        renderCast(full)
    }

    private suspend fun loadSeriesData() = coroutineScope {
        // Phase 1: Instant NextUp & seasons from disk cache if available.
        val cachedNextUp = if (targetEpisode == null) {
            apiCache?.read(cacheScope, "nextup:$pageItemId", BaseItemDto.serializer())
        } else {
            null
        }
        if (cachedNextUp != null && primaryPlayable == null) {
            primaryPlayable = cachedNextUp
            renderPrimaryPlayButton()
            triggerPrimaryPrefetch(cachedNextUp)
        }
        val cachedSeasons = apiCache?.read(cacheScope, "seasons:$pageItemId", BaseItemQueryResult.serializer())?.items.orEmpty()
        if (cachedSeasons.isNotEmpty()) {
            seasons = cachedSeasons
            binding.seasonsSection.visibility = View.VISIBLE
            seasonsAdapter.submitList(cachedSeasons)
            val initialSeason = cachedSeasons.firstOrNull { it.id == selectedSeasonId }
                ?: cachedNextUp?.seasonId?.let { sid -> cachedSeasons.firstOrNull { it.id == sid } }
                ?: targetEpisode?.parentIndexNumber?.let { idx -> cachedSeasons.firstOrNull { it.indexNumber == idx } }
                ?: DetailsLogic.openingSeason(cachedSeasons)
                ?: cachedSeasons.first()
            selectSeason(initialSeason)
        }

        // Phase 2: Revalidate seasons & NextUp from network in parallel.
        val seasonsDeferred = async {
            suspendRunCatching { client.seasons(userId, pageItemId) }.getOrNull()
        }
        val nextUpDeferred = async {
            if (targetEpisode != null) targetEpisode
            else suspendRunCatching { client.nextUpForSeries(userId, pageItemId) }.getOrNull()
        }

        val nextUp = nextUpDeferred.await()
        if (nextUp != null) {
            apiCache?.write(cacheScope, "nextup:$pageItemId", BaseItemDto.serializer(), nextUp)
            primaryPlayable = nextUp
            renderPrimaryPlayButton()
            // Smart prefetch streams for the Next Up episode the moment the show page opens!
            triggerPrimaryPrefetch(nextUp)
        }

        val seasonsRes = seasonsDeferred.await()
        val loadedSeasons = seasonsRes?.items.orEmpty()
        if (seasonsRes != null && loadedSeasons.isNotEmpty()) {
            apiCache?.write(cacheScope, "seasons:$pageItemId", BaseItemQueryResult.serializer(), seasonsRes)
        }
        val effectiveSeasons = if (loadedSeasons.isNotEmpty()) loadedSeasons else cachedSeasons
        seasons = effectiveSeasons
        if (effectiveSeasons.isEmpty()) return@coroutineScope

        binding.seasonsSection.visibility = View.VISIBLE
        seasonsAdapter.submitList(effectiveSeasons)

        val chosen = effectiveSeasons.firstOrNull { it.id == selectedSeasonId }
            ?: effectiveSeasons.firstOrNull { it.id == nextUp?.seasonId }
            ?: targetEpisode?.parentIndexNumber?.let { idx -> effectiveSeasons.firstOrNull { it.indexNumber == idx } }
            ?: DetailsLogic.openingSeason(effectiveSeasons)
            ?: effectiveSeasons.first()
        if (chosen.id != selectedSeasonId || episodesAdapter.currentList.isEmpty()) {
            selectSeason(chosen)
        }
    }

    private fun selectSeason(season: BaseItemDto) {
        selectedSeasonId = season.id
        seasonsAdapter.setSelectedSeason(season.id)
        episodesJob?.cancel()
        episodesJob = screenScope.launch {
            val epCacheKey = "eps:$pageItemId:${season.id}"
            val cachedEps = apiCache?.read(cacheScope, epCacheKey, BaseItemQueryResult.serializer())?.items.orEmpty()
            if (cachedEps.isNotEmpty()) {
                applyEpisodes(cachedEps, scrollToTarget = true)
            }

            val freshRes = suspendRunCatching { client.episodes(userId, pageItemId, season.id) }.getOrNull()
            if (freshRes != null) {
                if (freshRes.items.isNotEmpty()) {
                    apiCache?.write(cacheScope, epCacheKey, BaseItemQueryResult.serializer(), freshRes)
                }
                applyEpisodes(freshRes.items, scrollToTarget = cachedEps.isEmpty())
            }
        }
    }

    private fun applyEpisodes(eps: List<BaseItemDto>, scrollToTarget: Boolean) {
        episodesAdapter.submitList(eps) {
            if (scrollToTarget) {
                val scrollTarget = targetEpisode?.id ?: primaryPlayable?.id
                val targetIdx = if (scrollTarget != null) eps.indexOfFirst { it.id == scrollTarget } else -1
                (binding.episodesList.layoutManager as? LinearLayoutManager)
                    ?.scrollToPositionWithOffset(targetIdx.coerceAtLeast(0), 0)
            }
        }
        // If NextUp didn't return an episode (e.g. brand-new show), default Play to E01 and prefetch it!
        if (primaryPlayable == null && eps.isNotEmpty()) {
            primaryPlayable = eps.first()
            renderPrimaryPlayButton()
            triggerPrimaryPrefetch(eps.first())
        }
    }

    private fun onEpisodeFocused(@Suppress("UNUSED_PARAMETER") ep: BaseItemDto) {
        // Hover prefetching on episode cards is intentionally disabled; only primary Play/Next Up prefetches.
        episodePrefetchJob?.cancel()
    }

    private fun showEpisodeMenu(ep: BaseItemDto, anchor: View) {
        val currentList = episodesAdapter.currentList
        val idx = currentList.indexOfFirst { it.id == ep.id }
        val played = ep.userData?.played == true
        val resumeMs = (ep.userData?.playbackPositionTicks ?: 0L) / 10_000L
        val unwatchedUpToHere = if (idx >= 0) {
            currentList.subList(0, idx + 1).filter { it.userData?.played != true }
        } else {
            emptyList()
        }

        val actions = ArrayList<Pair<String, () -> Unit>>()
        actions += (if (resumeMs > 0L) "Resume" else "Play") to { onPlayItem(ep, resumeMs, false) }
        actions += "Choose Stream" to { onPlayItem(ep, resumeMs, true) }
        actions += (if (played) "Mark Unwatched" else "Mark Watched") to {
            markEpisodesWatched(listOf(ep), watched = !played, message = if (played) "Marked unwatched" else "Marked watched")
        }
        actions += "Mark Watched Up To Here" to {
            markWatchedUpTo(ep, unwatchedUpToHere)
        }
        if (resumeMs > 0L) {
            actions += "Clear Progress" to {
                screenScope.launch {
                    val ok = suspendRunCatching { client.clearResume(userId, ep.id) }.isSuccess
                    if (!ok) {
                        Toast.makeText(context, "Action failed", Toast.LENGTH_SHORT).show()
                        return@launch
                    }
                    patchEpisodesLocally(setOf(ep.id)) { ud -> ud.copy(playbackPositionTicks = 0L, playedPercentage = null) }
                    onWatchStateChanged(ep.id, null, null)
                    Toast.makeText(context, "Progress cleared", Toast.LENGTH_SHORT).show()
                }
            }
        }

        val num = ep.indexNumber?.let { if (it < 10) "E0$it" else "E$it" }
        val title = listOfNotNull(num, ep.name.takeIf { it.isNotBlank() }).joinToString(" · ").ifBlank { ep.displayTitle }
        activeDialog?.dismiss()
        activeDialog = TvContextMenu.show(
            context = context,
            title = title,
            items = actions.map { it.first },
            anchor = anchor,
            onDismiss = { activeDialog = null },
            onPick = { which -> actions[which].second() },
        )
    }

    private fun markWatchedUpTo(ep: BaseItemDto, currentSeasonUnwatched: List<BaseItemDto>) {
        if (watchedBusy) return
        watchedBusy = true
        screenScope.launch {
            try {
                // Prefer native AIOStreams single-call PlayedUpTo (marks prior seasons too); fall back to per-episode.
                val nativeOk = suspendRunCatching { client.setPlayedUpTo(ep.id) }.isSuccess
                val succeeded = HashSet<String>()
                if (nativeOk) {
                    val list = episodesAdapter.currentList
                    val idx = list.indexOfFirst { it.id == ep.id }
                    if (idx >= 0) {
                        for (i in 0..idx) succeeded += list[i].id
                    } else {
                        succeeded += ep.id
                    }
                    // Evict cached prior seasons so switching to earlier seasons shows fresh watched badges.
                    for (s in seasons) {
                        if (s.id != selectedSeasonId) apiCache?.remove(cacheScope, "eps:$pageItemId:${s.id}")
                    }
                } else {
                    for (target in currentSeasonUnwatched) {
                        if (suspendRunCatching { client.setPlayed(userId, target.id, true) }.isSuccess) {
                            succeeded += target.id
                        }
                    }
                }
                if (succeeded.isEmpty() && !nativeOk) {
                    Toast.makeText(context, "Action failed", Toast.LENGTH_SHORT).show()
                    return@launch
                }
                if (succeeded.isNotEmpty()) {
                    patchEpisodesLocally(succeeded) { ud ->
                        ud.copy(played = true, playbackPositionTicks = 0L, playedPercentage = null)
                    }
                }
                val nextUnwatched = episodesAdapter.currentList.firstOrNull { it.userData?.played != true }
                if (nextUnwatched != null) {
                    primaryPlayable = nextUnwatched
                    renderPrimaryPlayButton()
                    apiCache?.write(cacheScope, "nextup:$pageItemId", BaseItemDto.serializer(), nextUnwatched)
                }
                onWatchStateChanged(ep.id, true, null)
                Toast.makeText(context, "Marked watched up to here", Toast.LENGTH_SHORT).show()
            } finally {
                watchedBusy = false
            }
        }
    }

    private fun markEpisodesWatched(targets: List<BaseItemDto>, watched: Boolean, message: String) {
        if (targets.isEmpty() || watchedBusy) return
        watchedBusy = true
        screenScope.launch {
            try {
                val succeeded = HashSet<String>(targets.size)
                for (target in targets) {
                    if (suspendRunCatching { client.setPlayed(userId, target.id, watched) }.isSuccess) {
                        succeeded += target.id
                    }
                }
                if (succeeded.isEmpty()) {
                    Toast.makeText(context, "Action failed", Toast.LENGTH_SHORT).show()
                    return@launch
                }
                patchEpisodesLocally(succeeded) { ud ->
                    ud.copy(
                        played = watched,
                        playbackPositionTicks = if (watched) 0L else ud.playbackPositionTicks,
                        playedPercentage = if (watched) null else ud.playedPercentage,
                    )
                }
                val nextUnwatched = episodesAdapter.currentList.firstOrNull { it.userData?.played != true }
                if (nextUnwatched != null) {
                    primaryPlayable = nextUnwatched
                    renderPrimaryPlayButton()
                    apiCache?.write(cacheScope, "nextup:$pageItemId", BaseItemDto.serializer(), nextUnwatched)
                }
                for (id in succeeded) {
                    onWatchStateChanged(id, watched, null)
                }
                Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            } finally {
                watchedBusy = false
            }
        }
    }

    private fun patchEpisodesLocally(ids: Set<String>, patch: (UserItemDataDto) -> UserItemDataDto) {
        val updated = episodesAdapter.currentList.map { ep ->
            if (ep.id in ids) ep.copy(userData = patch(ep.userData ?: UserItemDataDto())) else ep
        }
        episodesAdapter.submitList(updated)
        val sid = selectedSeasonId
        if (sid != null && updated.isNotEmpty()) {
            screenScope.launch {
                apiCache?.write(
                    cacheScope,
                    "eps:$pageItemId:$sid",
                    BaseItemQueryResult.serializer(),
                    BaseItemQueryResult(items = updated, totalRecordCount = updated.size),
                )
            }
        }
    }

    private suspend fun loadCollectionItems() {
        val cacheKey = "boxset:$pageItemId"
        val cached = apiCache?.read(cacheScope, cacheKey, BaseItemQueryResult.serializer())?.items.orEmpty()
        if (cached.isNotEmpty()) {
            binding.collectionSection.visibility = View.VISIBLE
            collectionAdapter.submitList(cached)
        }
        val res = suspendRunCatching {
            client.catalogItems(
                userId = userId,
                parentId = pageItemId,
                includeItemTypes = null,
                limit = 60,
                recursive = false,
            )
        }.getOrNull()
        val items = res?.items.orEmpty()
        if (res != null && items.isNotEmpty()) {
            apiCache?.write(cacheScope, cacheKey, BaseItemQueryResult.serializer(), res)
            binding.collectionSection.visibility = View.VISIBLE
            collectionAdapter.submitList(items) {
                if (binding.btnPlay.visibility != View.VISIBLE && binding.btnFavourite.visibility != View.VISIBLE) {
                    binding.collectionList.post {
                        binding.collectionList.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                    }
                }
            }
        }
    }

    private fun triggerPrimaryPrefetch(target: BaseItemDto) {
        if (!StreamPrefetchCache.PREFETCH_ENABLED) return
        prefetchedPrimaryId = target.id
        binding.detailsPrefetchStatus.text = ""
        if (prefetchCache.peek(target.id) != null) return
        // Silently warm StreamPrefetchCache in background; clicking Play awaits this same in-flight call.
        primaryPrefetchJob?.cancel()
        primaryPrefetchJob = screenScope.launch {
            suspendRunCatching { prefetchCache.getOrFetch(target.id) }
        }
    }

    private fun showPrefetchReady(@Suppress("UNUSED_PARAMETER") count: Int) {
        binding.detailsPrefetchStatus.text = ""
    }

    private fun renderHeader(item: BaseItemDto) {
        binding.detailsTitle.text = item.displayTitle
        val tagline = item.taglines.firstOrNull()?.takeIf { it.isNotBlank() }
        binding.detailsTagline.text = tagline.orEmpty()
        binding.detailsTagline.visibility = if (tagline != null) View.VISIBLE else View.GONE

        val metaParts = buildList {
            item.productionYear?.let { add(it.toString()) }
            item.officialRating?.takeIf { it.isNotBlank() }?.let(::add)
            item.communityRating?.takeIf { it > 0f }?.let { r ->
                val tenths = (r * 10f).roundToInt()
                add("★ ${tenths / 10}.${tenths % 10}")
            }
            item.runtimeLabel?.let(::add)
            if (item.genres.isNotEmpty()) add(item.genres.take(3).joinToString(", "))
        }
        binding.detailsMeta.text = metaParts.joinToString("  ·  ")
        binding.detailsOverview.text = item.overview.orEmpty()

        val logoUrl = ArtworkUrls.logo(client, item)
        if (logoUrl != lastLogoUrl) {
            lastLogoUrl = logoUrl
            if (logoUrl != null) {
                binding.detailsTitle.visibility = View.GONE
                binding.detailsLogo.visibility = View.VISIBLE
                binding.detailsLogo.load(logoUrl) {
                    size(ArtworkUrls.LOGO_MAX_WIDTH, 130)
                    scale(Scale.FIT)
                    crossfade(120)
                    listener(
                        onError = { _, _ ->
                            if (lastLogoUrl == logoUrl) {
                                binding.detailsLogo.visibility = View.GONE
                                binding.detailsTitle.visibility = View.VISIBLE
                            }
                        },
                    )
                }
            } else {
                binding.detailsLogo.dispose()
                binding.detailsLogo.setImageDrawable(null)
                binding.detailsLogo.visibility = View.GONE
                binding.detailsTitle.visibility = View.VISIBLE
            }
        }

        val backdropUrl = ArtworkUrls.backdrop(client, item)
        if (backdropUrl != lastBackdropUrl) {
            lastBackdropUrl = backdropUrl
            if (backdropUrl != null) {
                binding.detailsBackdrop.load(backdropUrl) {
                    size(ArtworkUrls.BACKDROP_MAX_WIDTH, 450)
                    scale(Scale.FILL)
                    crossfade(160)
                }
            } else {
                binding.detailsBackdrop.dispose()
                binding.detailsBackdrop.setImageDrawable(null)
            }
        }
    }

    private fun renderPrimaryPlayButton() {
        val isBoxSet = pageItem.type == "BoxSet"
        binding.btnPlay.visibility = if (isBoxSet) View.GONE else View.VISIBLE
        binding.btnStreams.visibility = if (isBoxSet) View.GONE else View.VISIBLE
        if (isBoxSet) {
            binding.btnRestart.visibility = View.GONE
            return
        }
        val target = primaryPlayable
        val hasResume = (target?.userData?.playbackPositionTicks ?: 0L) > 0L
        val epCode = target?.takeIf { it.type == "Episode" }?.let { ep ->
            val s = ep.parentIndexNumber
            val e = ep.indexNumber
            if (s != null && e != null) "S${if (s < 10) "0$s" else "$s"}E${if (e < 10) "0$e" else "$e"}" else null
        }
        binding.btnPlay.text = when {
            pageItem.type == "Series" && target == null -> "▶  Loading…"
            hasResume && epCode != null -> "▶  Resume $epCode"
            hasResume -> "▶  Resume"
            epCode != null -> "▶  Play $epCode"
            else -> "▶  Play"
        }
        if (!hasResume && binding.btnRestart.hasFocus()) {
            binding.btnPlay.requestFocus()
        }
        binding.btnRestart.visibility = if (hasResume) View.VISIBLE else View.GONE
    }

    private fun renderActionStates() {
        val isBoxSet = pageItem.type == "BoxSet"
        val isFav = pageItem.userData?.isFavorite == true
        binding.btnWatched.visibility = if (isBoxSet) View.GONE else View.VISIBLE
        binding.btnWatched.text = if (pageItem.userData?.played == true) "✓ Watched" else "Mark Watched"
        val showFav = isFav || pageItem.type == "Movie" || pageItem.type == "Series" || pageItem.type == "TvChannel"
        binding.btnFavourite.visibility = if (showFav) View.VISIBLE else View.GONE
        binding.btnFavourite.text = if (isFav) "Favourited" else "Favourite"
        binding.btnFavourite.isSelected = isFav
        // Always clamp Right on whichever action button is rightmost so focus never jumps to Cast.
        binding.btnWatched.nextFocusRightId = if (showFav) binding.btnFavourite.id else binding.btnWatched.id
    }

    private fun renderCast(item: BaseItemDto) {
        val people = item.people.filter { it.name.isNotBlank() }.take(16)
        if (people.isNotEmpty()) {
            binding.castSection.visibility = View.VISIBLE
            castAdapter.submitList(people)
        }
    }

    private companion object {
        const val DETAILS_REFRESH_TTL_MS = 5 * 60_000L
    }
}
