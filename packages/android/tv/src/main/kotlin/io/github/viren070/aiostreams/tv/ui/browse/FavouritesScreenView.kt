package io.github.viren070.aiostreams.tv.ui.browse

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.recyclerview.widget.GridLayoutManager
import io.github.viren070.aiostreams.tv.api.BaseItemDto
import io.github.viren070.aiostreams.tv.api.BaseItemQueryResult
import io.github.viren070.aiostreams.tv.api.JellyfinClient
import io.github.viren070.aiostreams.tv.api.suspendRunCatching
import io.github.viren070.aiostreams.tv.data.ApiCache
import io.github.viren070.aiostreams.tv.data.BrowseLogic
import io.github.viren070.aiostreams.tv.data.MediaTypeFilter
import io.github.viren070.aiostreams.tv.databinding.ViewFavouritesBinding
import io.github.viren070.aiostreams.tv.ui.TvGridLayoutManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Native TV Favourites screen with type filter, pagination, Random Pick, and load-from-cache-then-update. */
class FavouritesScreenView(
    inflater: LayoutInflater,
    parent: ViewGroup,
    private val client: JellyfinClient,
    private val userId: String,
    private val apiCache: ApiCache,
    parentScope: CoroutineScope,
    private val onOpenItem: (BaseItemDto) -> Unit,
) {
    val binding = ViewFavouritesBinding.inflate(inflater, parent, false)
    private val context = parent.context
    private val cacheScope = "${client.base}|$userId"
    private val screenScope = CoroutineScope(SupervisorJob(parentScope.coroutineContext[Job]) + Dispatchers.Main.immediate)

    private var selectedType = MediaTypeFilter.ALL
    private val currentItems = ArrayList<BaseItemDto>()
    private val seenIds = HashSet<String>()
    private var totalCount = 0
    private var loadingPage = false
    private var loadJob: Job? = null
    private var pageJob: Job? = null

    private val gridAdapter = PosterGridAdapter(
        client = client,
        onClick = onOpenItem,
        onEndReached = ::loadNextPageIfNeeded,
    )

    init {
        binding.favGrid.apply {
            layoutManager = TvGridLayoutManager(context, GRID_SPAN).apply { recycleChildrenOnDetach = true }
            adapter = gridAdapter
            itemAnimator = null
            setHasFixedSize(true)
            setItemViewCacheSize(GRID_SPAN)
            recycledViewPool.setMaxRecycledViews(0, GRID_SPAN * 3)
            overScrollMode = View.OVER_SCROLL_NEVER
            clipChildren = false
        }
        binding.favTypeAll.setOnClickListener { selectType(MediaTypeFilter.ALL) }
        binding.favTypeMovies.setOnClickListener { selectType(MediaTypeFilter.MOVIES) }
        binding.favTypeShows.setOnClickListener { selectType(MediaTypeFilter.SHOWS) }
        binding.favBtnRandom.setOnClickListener {
            val pick = BrowseLogic.pickRandom(currentItems)
            if (pick != null) {
                onOpenItem(pick)
            } else {
                Toast.makeText(context, "No favourites to pick from yet", Toast.LENGTH_SHORT).show()
            }
        }
        updateTypeButtons()
        loadFavourites()
    }

    fun focusDefault(): Boolean {
        val first = binding.favGrid.findViewHolderForAdapterPosition(0)?.itemView
        return first?.requestFocus() == true ||
            (binding.favBtnRandom.isEnabled && binding.favBtnRandom.requestFocus()) ||
            binding.favTypeAll.requestFocus()
    }

    fun refresh() = loadFavourites()

    fun destroy() {
        loadJob?.cancel()
        pageJob?.cancel()
        screenScope.cancel()
        binding.favGrid.adapter = null
    }

    private fun selectType(type: MediaTypeFilter) {
        if (selectedType == type) return
        selectedType = type
        updateTypeButtons()
        loadFavourites()
    }

    private fun updateTypeButtons() {
        binding.favTypeAll.isSelected = selectedType == MediaTypeFilter.ALL
        binding.favTypeMovies.isSelected = selectedType == MediaTypeFilter.MOVIES
        binding.favTypeShows.isSelected = selectedType == MediaTypeFilter.SHOWS
    }

    private fun loadFavourites() {
        loadJob?.cancel()
        pageJob?.cancel()
        loadingPage = false
        val cacheKey = "favs:${selectedType.name}"
        loadJob = screenScope.launch {
            val cached = apiCache.read(cacheScope, cacheKey, BaseItemQueryResult.serializer())
            if (cached != null) {
                replaceItems(cached.items, cached.totalRecordCount)
            } else {
                currentItems.clear()
                seenIds.clear()
                totalCount = 0
                gridAdapter.submitList(emptyList())
                binding.favCount.text = ""
                binding.favBtnRandom.isEnabled = false
                binding.favBtnRandom.alpha = 0.45f
                binding.favLoading.isVisible = true
                binding.favEmpty.isVisible = false
            }

            loadingPage = true
            val res = suspendRunCatching {
                client.favoriteItems(userId, includeItemTypes = selectedType.apiParam, startIndex = 0, limit = PAGE_SIZE)
            }
            loadingPage = false
            binding.favLoading.isVisible = false
            res.onSuccess { qr ->
                apiCache.write(cacheScope, cacheKey, BaseItemQueryResult.serializer(), qr)
                replaceItems(qr.items, qr.totalRecordCount)
            }.onFailure {
                if (currentItems.isEmpty()) {
                    binding.favEmpty.isVisible = true
                }
            }
        }
    }

    private fun loadNextPageIfNeeded() {
        if (loadingPage || currentItems.isEmpty() || currentItems.size >= totalCount || currentItems.size >= MAX_ITEMS) return
        loadingPage = true
        val start = currentItems.size
        pageJob?.cancel()
        pageJob = screenScope.launch {
            val res = suspendRunCatching {
                client.favoriteItems(userId, includeItemTypes = selectedType.apiParam, startIndex = start, limit = PAGE_SIZE)
            }
            loadingPage = false
            val qr = res.getOrNull() ?: return@launch
            val added = qr.items.filter { seenIds.add(it.id) }
            if (added.isEmpty()) {
                totalCount = currentItems.size
            } else {
                currentItems.addAll(added)
                totalCount = qr.totalRecordCount
                gridAdapter.submitList(currentItems.toList())
            }
        }
    }

    private fun replaceItems(list: List<BaseItemDto>, total: Int) {
        currentItems.clear()
        seenIds.clear()
        currentItems.addAll(list)
        list.forEach { seenIds.add(it.id) }
        totalCount = total.coerceAtLeast(list.size)
        gridAdapter.submitList(currentItems.toList())
        binding.favCount.text = if (totalCount > 0) "$totalCount titles" else ""
        binding.favEmpty.isVisible = list.isEmpty()
        binding.favBtnRandom.isEnabled = list.isNotEmpty()
        binding.favBtnRandom.alpha = if (list.isNotEmpty()) 1f else 0.45f
    }

    companion object {
        private const val GRID_SPAN = 6
        private const val PAGE_SIZE = 48
        private const val MAX_ITEMS = 300
    }
}
