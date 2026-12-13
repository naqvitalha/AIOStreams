package io.github.viren070.aiostreams.tv.ui.details

import android.content.Context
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
import io.github.viren070.aiostreams.tv.api.JellyfinClient
import io.github.viren070.aiostreams.tv.api.UserItemDataDto
import io.github.viren070.aiostreams.tv.api.suspendRunCatching
import io.github.viren070.aiostreams.tv.data.DetailsLogic
import io.github.viren070.aiostreams.tv.data.StreamPrefetchCache
import io.github.viren070.aiostreams.tv.databinding.ViewItemDetailsBinding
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
    parentScope: CoroutineScope,
    private val onPlayItem: (item: BaseItemDto, startMs: Long) -> Unit,
    private val onOpenItem: (item: BaseItemDto) -> Unit,
    private val onWatchStateChanged: (itemId: String, played: Boolean?, isFavorite: Boolean?) -> Unit,
) {
    val binding = ViewItemDetailsBinding.inflate(inflater, parent, false)
    private val context: Context = parent.context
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

    /** The concrete playable target for the primary Play button (the movie, or next-up/selected episode). */
    private var primaryPlayable: BaseItemDto? = when {
        targetEpisode != null -> targetEpisode
        pageItem.type == "Movie" -> pageItem
        else -> null
    }

    private var seasons: List<BaseItemDto> = emptyList()
    private var selectedSeasonId: String? = targetEpisode?.seasonId
    private var episodesJob: Job? = null
    private var episodePrefetchJob: Job? = null
    private var primaryPrefetchJob: Job? = null
    private var prefetchedPrimaryId: String? = null
    private var watchedBusy = false
    private var favBusy = false
    private var lastBackdropUrl: String? = null
    private var lastLogoUrl: String? = null
    private val initialFocusRunnable = Runnable { focusDefault() }

    private val seasonsAdapter = SeasonPillsAdapter { season -> selectSeason(season) }
    private val episodesAdapter = EpisodeCardsAdapter(
        client = client,
        onFocused = ::onEpisodeFocused,
        onClick = { ep ->
            val resumeMs = (ep.userData?.playbackPositionTicks ?: 0L) / 10_000L
            onPlayItem(ep, resumeMs)
        },
    )
    private val castAdapter = CastAdapter()
    private val collectionAdapter = RelatedPostersAdapter(client, onOpenItem)
    private val similarAdapter = RelatedPostersAdapter(client, onOpenItem)

    init {
        setupLists()
        setupButtons()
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

    fun destroy() {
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
            layoutManager = LinearLayoutManager(context, RecyclerView.HORIZONTAL, false)
            adapter = seasonsAdapter
            itemAnimator = null
            setHasFixedSize(true)
            isNestedScrollingEnabled = false
        }
        binding.episodesList.apply {
            layoutManager = LinearLayoutManager(context, RecyclerView.HORIZONTAL, false).apply {
                initialPrefetchItemCount = 4
                recycleChildrenOnDetach = true
            }
            adapter = episodesAdapter
            itemAnimator = null
            setHasFixedSize(true)
            isNestedScrollingEnabled = false
        }
        binding.castList.apply {
            layoutManager = LinearLayoutManager(context, RecyclerView.HORIZONTAL, false)
            adapter = castAdapter
            itemAnimator = null
            setHasFixedSize(true)
            isNestedScrollingEnabled = false
        }
        binding.collectionList.apply {
            layoutManager = LinearLayoutManager(context, RecyclerView.HORIZONTAL, false).apply {
                recycleChildrenOnDetach = true
            }
            adapter = collectionAdapter
            itemAnimator = null
            setHasFixedSize(true)
            isNestedScrollingEnabled = false
        }
        binding.similarList.apply {
            layoutManager = LinearLayoutManager(context, RecyclerView.HORIZONTAL, false).apply {
                recycleChildrenOnDetach = true
            }
            adapter = similarAdapter
            itemAnimator = null
            setHasFixedSize(true)
            isNestedScrollingEnabled = false
        }
    }

    private fun setupButtons() {
        binding.btnPlay.setOnClickListener {
            val target = primaryPlayable
            if (target == null) {
                Toast.makeText(context, "Loading playable episode…", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val resumeMs = (target.userData?.playbackPositionTicks ?: 0L) / 10_000L
            onPlayItem(target, resumeMs)
        }
        binding.btnRestart.setOnClickListener {
            val target = primaryPlayable ?: return@setOnClickListener
            onPlayItem(target, 0L)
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
            val full = suspendRunCatching { client.itemDetails(userId, pageItemId) }.getOrNull()
            if (full != null) {
                pageItem = full
                if (full.type == "Movie") {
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

            when (pageItem.type) {
                "Series" -> loadSeriesData()
                "BoxSet" -> loadCollectionItems()
                else -> Unit
            }

            if (pageItem.type != "BoxSet") {
                val similar = suspendRunCatching { client.similarItems(userId, pageItemId).items }
                    .getOrDefault(emptyList())
                if (similar.isNotEmpty()) {
                    binding.similarSection.visibility = View.VISIBLE
                    similarAdapter.submitList(similar)
                }
            }
        }
    }

    private suspend fun loadSeriesData() = coroutineScope {
        val seasonsDeferred = async {
            suspendRunCatching { client.seasons(userId, pageItemId).items }.getOrDefault(emptyList())
        }
        val nextUpDeferred = async {
            if (targetEpisode != null) targetEpisode
            else suspendRunCatching { client.nextUpForSeries(userId, pageItemId) }.getOrNull()
        }

        val nextUp = nextUpDeferred.await()
        if (nextUp != null) {
            primaryPlayable = nextUp
            renderPrimaryPlayButton()
            // Smart prefetch streams for the Next Up episode the moment the show page opens!
            triggerPrimaryPrefetch(nextUp)
        }

        val loadedSeasons = seasonsDeferred.await()
        seasons = loadedSeasons
        if (loadedSeasons.isEmpty()) return@coroutineScope

        binding.seasonsSection.visibility = View.VISIBLE
        seasonsAdapter.submitList(loadedSeasons)

        val chosen = loadedSeasons.firstOrNull { it.id == selectedSeasonId }
            ?: loadedSeasons.firstOrNull { it.id == nextUp?.seasonId }
            ?: targetEpisode?.parentIndexNumber?.let { idx -> loadedSeasons.firstOrNull { it.indexNumber == idx } }
            ?: DetailsLogic.openingSeason(loadedSeasons)
            ?: loadedSeasons.first()
        selectSeason(chosen)
    }

    private fun selectSeason(season: BaseItemDto) {
        selectedSeasonId = season.id
        seasonsAdapter.setSelectedSeason(season.id)
        episodesJob?.cancel()
        episodesJob = screenScope.launch {
            val eps = suspendRunCatching { client.episodes(userId, pageItemId, season.id).items }
                .getOrDefault(emptyList())
            episodesAdapter.submitList(eps) {
                val scrollTarget = targetEpisode?.id ?: primaryPlayable?.id
                val targetIdx = if (scrollTarget != null) eps.indexOfFirst { it.id == scrollTarget } else -1
                (binding.episodesList.layoutManager as? LinearLayoutManager)
                    ?.scrollToPositionWithOffset(targetIdx.coerceAtLeast(0), 0)
            }
            // If NextUp didn't return an episode (e.g. brand-new show), default Play to E01 and prefetch it!
            if (primaryPlayable == null && eps.isNotEmpty()) {
                primaryPlayable = eps.first()
                renderPrimaryPlayButton()
                triggerPrimaryPrefetch(eps.first())
            }
        }
    }

    private fun onEpisodeFocused(ep: BaseItemDto) {
        // Smart prefetch focused episode streams after 600ms dwell so fast D-pad scrolling never starves artwork.
        episodePrefetchJob?.cancel()
        episodePrefetchJob = screenScope.launch {
            delay(600L)
            prefetchCache.prefetch(ep.id)
        }
    }

    private suspend fun loadCollectionItems() {
        val items = suspendRunCatching {
            client.catalogItems(
                userId = userId,
                parentId = pageItemId,
                includeItemTypes = null,
                limit = 60,
                recursive = false,
            ).items
        }.getOrDefault(emptyList())
        if (items.isNotEmpty()) {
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
        prefetchedPrimaryId = target.id
        val existing = prefetchCache.peek(target.id)
        if (existing != null) {
            showPrefetchReady(existing.mediaSources.size)
            return
        }
        binding.detailsPrefetchStatus.text = "Preloading streams…"
        // Observe on screenScope so destroying Details releases this View immediately while shellScope finishes warming cache.
        primaryPrefetchJob?.cancel()
        primaryPrefetchJob = screenScope.launch {
            val res = suspendRunCatching { prefetchCache.getOrFetch(target.id) }.getOrNull()
            if (primaryPlayable?.id == target.id) {
                showPrefetchReady(res?.mediaSources?.size ?: 0)
            }
        }
    }

    private fun showPrefetchReady(count: Int) {
        binding.detailsPrefetchStatus.text = if (count > 0) "$count streams ready" else ""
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
            hasResume && epCode != null -> "▶  Resume $epCode"
            hasResume -> "▶  Resume"
            epCode != null -> "▶  Play $epCode"
            else -> "▶  Play"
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
        binding.btnFavourite.text = if (isFav) "♥ Favourited" else "♡ Favourite"
    }

    private fun renderCast(item: BaseItemDto) {
        val people = item.people.filter { it.name.isNotBlank() }.take(16)
        if (people.isNotEmpty()) {
            binding.castSection.visibility = View.VISIBLE
            castAdapter.submitList(people)
        }
    }
}
