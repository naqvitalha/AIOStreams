package io.github.viren070.aiostreams.tv.ui.browse

import android.app.Dialog
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.recyclerview.widget.GridLayoutManager
import io.github.viren070.aiostreams.tv.R
import io.github.viren070.aiostreams.tv.api.BaseItemDto
import io.github.viren070.aiostreams.tv.api.BaseItemQueryResult
import io.github.viren070.aiostreams.tv.api.JellyfinClient
import io.github.viren070.aiostreams.tv.api.ServerInfo
import io.github.viren070.aiostreams.tv.api.suspendRunCatching
import io.github.viren070.aiostreams.tv.data.ApiCache
import io.github.viren070.aiostreams.tv.data.BrowseLogic
import io.github.viren070.aiostreams.tv.data.DiscoverSortOption
import io.github.viren070.aiostreams.tv.data.HomeRowLogic
import io.github.viren070.aiostreams.tv.data.MediaTypeFilter
import io.github.viren070.aiostreams.tv.data.WatchedFilter
import io.github.viren070.aiostreams.tv.databinding.ViewDiscoverBinding
import io.github.viren070.aiostreams.tv.ui.TvContextMenu
import io.github.viren070.aiostreams.tv.ui.TvGridLayoutManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Native TV Discover screen with Catalogs, Types, GenreIds (with None sentinel), Watched filter, Sort & disk caching. */
class DiscoverScreenView(
    inflater: LayoutInflater,
    parent: ViewGroup,
    private val client: JellyfinClient,
    private val info: ServerInfo,
    private val userId: String,
    private val apiCache: ApiCache,
    parentScope: CoroutineScope,
    private val onOpenItem: (BaseItemDto) -> Unit,
) {
    val binding = ViewDiscoverBinding.inflate(inflater, parent, false)
    private val context = parent.context
    private val cacheScope = "${client.base}|$userId"
    private val screenScope = CoroutineScope(SupervisorJob(parentScope.coroutineContext[Job]) + Dispatchers.Main.immediate)

    private var catalogs: List<BaseItemDto> = emptyList()
    private var selectedCatalog: BaseItemDto? = null
    private var selectedType = MediaTypeFilter.ALL
    private var genres: List<BaseItemDto> = emptyList()
    private var noneGenre: BaseItemDto? = null
    private var selectedGenre: BaseItemDto? = null
    private var selectedWatched = WatchedFilter.ALL
    private var selectedSort: DiscoverSortOption = BrowseLogic.SORT_OPTIONS.first()

    private val items = ArrayList<BaseItemDto>()
    private val seenIds = HashSet<String>()
    private var totalCount = 0
    private var loadingPage = false
    private var loadJob: Job? = null
    private var pageJob: Job? = null
    private var genresJob: Job? = null
    private var activeDialog: Dialog? = null

    private val gridAdapter = PosterGridAdapter(
        client = client,
        onClick = onOpenItem,
        onEndReached = ::loadNextPageIfNeeded,
    )

    init {
        binding.discoverGrid.apply {
            layoutManager = TvGridLayoutManager(context, GRID_SPAN).apply { recycleChildrenOnDetach = true }
            adapter = gridAdapter
            itemAnimator = null
            setHasFixedSize(true)
            setItemViewCacheSize(GRID_SPAN)
            recycledViewPool.setMaxRecycledViews(0, GRID_SPAN * 3)
            overScrollMode = View.OVER_SCROLL_NEVER
            clipChildren = false
        }

        binding.discoverBtnCatalog.setOnClickListener { openCatalogDialog() }
        binding.discoverBtnType.setOnClickListener { openTypeDialog() }
        binding.discoverBtnGenre.setOnClickListener { openGenreDialog() }
        binding.discoverBtnWatched.setOnClickListener { openWatchedDialog() }
        binding.discoverBtnSort.setOnClickListener { openSortDialog() }
        binding.discoverBtnWatched.isVisible = info.stock
        binding.discoverBtnSort.isVisible = info.stock
        if (!info.stock) {
            binding.discoverBtnGenre.nextFocusRightId = binding.discoverBtnGenre.id
        }

        updateFilterLabels()
        loadCatalogs()
    }

    fun focusDefault(): Boolean = binding.discoverBtnCatalog.requestFocus()

    fun destroy() {
        activeDialog?.dismiss()
        activeDialog = null
        loadJob?.cancel()
        pageJob?.cancel()
        genresJob?.cancel()
        screenScope.cancel()
        binding.discoverGrid.adapter = null
    }

    private fun loadCatalogs() {
        screenScope.launch {
            val cached = apiCache.read(cacheScope, "discover_views_v1", BaseItemQueryResult.serializer())
            if (cached != null && cached.items.isNotEmpty()) {
                applyCatalogs(cached.items, initialLoad = true)
            }
            val fresh = suspendRunCatching { client.userViews(userId) }.getOrNull()
            if (fresh != null && fresh.items.isNotEmpty()) {
                apiCache.write(cacheScope, "discover_views_v1", BaseItemQueryResult.serializer(), fresh)
                applyCatalogs(fresh.items, initialLoad = catalogs.isEmpty())
            } else if (catalogs.isEmpty()) {
                binding.discoverEmpty.isVisible = true
                binding.discoverEmpty.text = "No catalogs available."
            }
        }
    }

    private fun applyCatalogs(rawViews: List<BaseItemDto>, initialLoad: Boolean) {
        val allowed = rawViews.filter { v ->
            v.id.isNotBlank() && (v.collectionType == null || v.collectionType in setOf("movies", "tvshows", "boxsets", "mixed"))
        }
        catalogs = allowed
        val catalogChanged = selectedCatalog == null || allowed.none { it.id == selectedCatalog?.id }
        if (catalogChanged) {
            selectedCatalog = allowed.firstOrNull { !BrowseLogic.needsGenreSelection(it, null, info.hasFeature("genreRequired")) }
                ?: allowed.firstOrNull()
            selectedGenre = null
            genres = emptyList()
            noneGenre = null
            updateFilterLabels()
        }
        if ((initialLoad || catalogChanged) && selectedCatalog != null) {
            refreshGenresAndItems()
        }
    }

    private fun refreshGenresAndItems() {
        val cat = selectedCatalog ?: return
        genres = emptyList()
        noneGenre = null
        genresJob?.cancel()
        genresJob = screenScope.launch {
            val types = effectiveIncludeTypes(cat)
            val cacheKey = "genres_v2:${cat.id}:$types"
            val cachedGenres = apiCache.read(cacheScope, cacheKey, BaseItemQueryResult.serializer())
            if (cachedGenres != null) {
                applyGenresList(cat, cachedGenres.items)
            }
            val fresh = suspendRunCatching { client.genres(userId, cat.id, types) }.getOrNull()
            if (fresh != null) {
                apiCache.write(cacheScope, cacheKey, BaseItemQueryResult.serializer(), fresh)
                applyGenresList(cat, fresh.items)
            }
        }
        loadFirstPage()
    }

    private fun applyGenresList(cat: BaseItemDto, rawGenres: List<BaseItemDto>) {
        // AIOStreams uses a "None" genre sentinel as the default/All GenreId on genreRequired catalogs.
        val valid = rawGenres.filter { it.id.isNotBlank() && it.name.isNotBlank() }
        noneGenre = valid.firstOrNull { it.name.equals("None", ignoreCase = true) }
        genres = valid.filterNot { it.name.equals("None", ignoreCase = true) }
        if (BrowseLogic.needsGenreSelection(cat, effectiveGenreId(), info.hasFeature("genreRequired")) && genres.isNotEmpty()) {
            selectedGenre = genres.first()
            updateFilterLabels()
            loadFirstPage()
        }
    }

    private fun effectiveGenreId(): String? = selectedGenre?.id ?: noneGenre?.id

    private fun loadFirstPage() {
        val cat = selectedCatalog ?: return
        loadJob?.cancel()
        pageJob?.cancel()
        loadingPage = false
        binding.discoverLoadingMore.isVisible = false
        items.clear()
        seenIds.clear()
        totalCount = 0

        val genreId = effectiveGenreId()
        if (BrowseLogic.needsGenreSelection(cat, genreId, info.hasFeature("genreRequired"))) {
            gridAdapter.submitList(emptyList())
            binding.discoverLoading.isVisible = false
            binding.discoverEmpty.isVisible = true
            binding.discoverEmpty.text = "Select a genre to browse ${cat.name}."
            binding.discoverCount.text = ""
            return
        }

        val types = effectiveIncludeTypes(cat)
        val sortBy = if (info.stock) selectedSort.sortBy else null
        val descending = if (info.stock) selectedSort.descending else false
        val watchedParam = if (info.stock) selectedWatched.filterParam else null
        val cacheKey = "disc_v2:${cat.id}:$types:${genreId.orEmpty()}:${watchedParam.orEmpty()}:${sortBy.orEmpty()}"
        loadJob = screenScope.launch {
            binding.discoverEmpty.isVisible = false
            val cached = apiCache.read(cacheScope, cacheKey, BaseItemQueryResult.serializer())
            if (cached != null && cached.items.isNotEmpty()) {
                items.clear()
                seenIds.clear()
                items.addAll(cached.items)
                cached.items.forEach { seenIds.add(it.id) }
                totalCount = cached.totalRecordCount
                gridAdapter.submitList(items.toList())
                binding.discoverCount.text = "${cached.totalRecordCount} titles"
                binding.discoverLoading.isVisible = false
            } else {
                gridAdapter.submitList(emptyList())
                binding.discoverCount.text = ""
                binding.discoverLoading.isVisible = true
            }

            loadingPage = true
            val res = suspendRunCatching {
                client.discoverItems(
                    userId = userId,
                    parentId = cat.id,
                    includeItemTypes = types,
                    genreId = genreId,
                    watchedFilter = watchedParam,
                    sortBy = sortBy,
                    descending = descending,
                    startIndex = 0,
                    limit = PAGE_SIZE,
                )
            }
            loadingPage = false
            binding.discoverLoading.isVisible = false

            res.onSuccess { qr ->
                if (qr.items.isNotEmpty()) {
                    apiCache.write(cacheScope, cacheKey, BaseItemQueryResult.serializer(), qr)
                }
                // Preserve paginated items if the user already scrolled past page 0 on cached data.
                if (items.size <= PAGE_SIZE) {
                    items.clear()
                    seenIds.clear()
                    items.addAll(qr.items)
                    qr.items.forEach { seenIds.add(it.id) }
                    totalCount = qr.totalRecordCount
                    gridAdapter.submitList(items.toList())
                }
                binding.discoverCount.text = if (qr.totalRecordCount > 0) "${qr.totalRecordCount} titles" else ""
                binding.discoverEmpty.isVisible = items.isEmpty()
                if (items.isEmpty()) binding.discoverEmpty.text = "No titles match these filters."
            }.onFailure { err ->
                if (items.isEmpty()) {
                    binding.discoverEmpty.isVisible = true
                    binding.discoverEmpty.text = "Could not load catalog: ${err.message ?: "Network error"}"
                }
            }
        }
    }

    private fun loadNextPageIfNeeded() {
        val cat = selectedCatalog ?: return
        if (loadingPage || items.isEmpty() || items.size >= totalCount || items.size >= MAX_ITEMS) return
        loadingPage = true
        binding.discoverLoadingMore.isVisible = true
        val start = items.size
        val types = effectiveIncludeTypes(cat)
        val sortBy = if (info.stock) selectedSort.sortBy else null
        val descending = if (info.stock) selectedSort.descending else false
        val watchedParam = if (info.stock) selectedWatched.filterParam else null
        pageJob?.cancel()
        pageJob = screenScope.launch {
            val res = suspendRunCatching {
                client.discoverItems(
                    userId = userId,
                    parentId = cat.id,
                    includeItemTypes = types,
                    genreId = effectiveGenreId(),
                    watchedFilter = watchedParam,
                    sortBy = sortBy,
                    descending = descending,
                    startIndex = start,
                    limit = PAGE_SIZE,
                )
            }
            loadingPage = false
            binding.discoverLoadingMore.isVisible = false
            val qr = res.getOrNull() ?: return@launch
            val added = qr.items.filter { seenIds.add(it.id) }
            if (added.isEmpty()) {
                totalCount = items.size
            } else {
                items.addAll(added)
                totalCount = qr.totalRecordCount
                gridAdapter.submitList(items.toList())
            }
        }
    }

    private fun effectiveIncludeTypes(cat: BaseItemDto): String = when (cat.collectionType) {
        "movies" -> "Movie"
        "tvshows" -> "Series"
        "boxsets" -> "BoxSet"
        else -> if (selectedType == MediaTypeFilter.ALL) HomeRowLogic.libraryTypes(cat) else selectedType.apiParam
    }

    private fun catalogDisplayName(c: BaseItemDto): String {
        val base = c.name.ifBlank { "Catalog" }
        val kind = HomeRowLogic.libraryLabel(c)
        return if (kind != null && !base.contains(kind, ignoreCase = true)) "$base · $kind" else base
    }

    private fun updateFilterLabels() {
        val cat = selectedCatalog
        binding.discoverBtnCatalog.text = "${cat?.let(::catalogDisplayName) ?: "Catalog"} ▾"
        val mixedCatalog = cat == null || cat.collectionType == null || cat.collectionType == "mixed"
        binding.discoverBtnType.isVisible = mixedCatalog
        binding.discoverBtnType.text = "${selectedType.label} ▾"
        binding.discoverBtnGenre.text = "Genre: ${selectedGenre?.name ?: "All"} ▾"
        binding.discoverBtnWatched.text = "Watched: ${selectedWatched.label} ▾"
        binding.discoverBtnSort.text = "Sort: ${selectedSort.label} ▾"
    }

    private fun openCatalogDialog() {
        if (catalogs.isEmpty()) return
        val labels = catalogs.map { c ->
            (if (c.id == selectedCatalog?.id) "✓  " else "    ") + catalogDisplayName(c)
        }.toTypedArray()
        showChoiceDialog("Catalog", labels) { which ->
            val picked = catalogs[which]
            if (picked.id != selectedCatalog?.id) {
                selectedCatalog = picked
                selectedGenre = null
                updateFilterLabels()
                refreshGenresAndItems()
            }
        }
    }

    private fun openTypeDialog() {
        val entries = MediaTypeFilter.entries
        val labels = entries.map { t -> (if (t == selectedType) "✓  " else "    ") + t.label }.toTypedArray()
        showChoiceDialog("Type", labels) { which ->
            selectedType = entries[which]
            updateFilterLabels()
            refreshGenresAndItems()
        }
    }

    private fun openGenreDialog() {
        val reqGenre = selectedCatalog?.let {
            info.hasFeature("genreRequired") && it.aiostreams?.genreRequired == true && noneGenre == null
        } == true
        val options: List<BaseItemDto?> = if (reqGenre) genres else listOf(null) + genres
        if (options.isEmpty()) {
            Toast.makeText(context, "Genres are still loading", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = options.map { g ->
            val active = g?.id == selectedGenre?.id
            (if (active) "✓  " else "    ") + (g?.name ?: "All")
        }.toTypedArray()
        showChoiceDialog("Genre", labels) { which ->
            selectedGenre = options[which]
            updateFilterLabels()
            loadFirstPage()
        }
    }

    private fun openWatchedDialog() {
        val entries = WatchedFilter.entries
        val labels = entries.map { w -> (if (w == selectedWatched) "✓  " else "    ") + w.label }.toTypedArray()
        showChoiceDialog("Watched", labels) { which ->
            selectedWatched = entries[which]
            updateFilterLabels()
            loadFirstPage()
        }
    }

    private fun openSortDialog() {
        val options = BrowseLogic.SORT_OPTIONS
        val labels = options.map { s -> (if (s.id == selectedSort.id) "✓  " else "    ") + s.label }.toTypedArray()
        showChoiceDialog("Sort By", labels) { which ->
            selectedSort = options[which]
            updateFilterLabels()
            loadFirstPage()
        }
    }

    private fun showChoiceDialog(title: String, labels: Array<String>, onSelect: (Int) -> Unit) {
        activeDialog?.dismiss()
        val selected = labels.indexOfFirst { it.startsWith("✓") }
        val clean = labels.map { it.removePrefix("✓  ").removePrefix("    ") }
        activeDialog = TvContextMenu.show(
            context = context,
            title = title,
            items = clean,
            selectedIndex = selected,
            anchor = binding.root.findFocus(),
            onDismiss = { activeDialog = null },
            onPick = onSelect,
        )
    }

    companion object {
        private const val GRID_SPAN = 6
        private const val PAGE_SIZE = 30
        private const val MAX_ITEMS = 300
    }
}
