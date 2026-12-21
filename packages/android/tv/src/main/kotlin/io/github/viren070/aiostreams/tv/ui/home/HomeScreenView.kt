package io.github.viren070.aiostreams.tv.ui.home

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
import io.github.viren070.aiostreams.logs.AppLog
import io.github.viren070.aiostreams.tv.R
import io.github.viren070.aiostreams.tv.api.ArtworkUrls
import io.github.viren070.aiostreams.tv.api.BaseItemDto
import io.github.viren070.aiostreams.tv.api.UserItemDataDto
import io.github.viren070.aiostreams.tv.api.suspendRunCatching
import io.github.viren070.aiostreams.tv.data.HomeRepository
import io.github.viren070.aiostreams.tv.data.HomeRow
import io.github.viren070.aiostreams.tv.data.HomeRowShape
import io.github.viren070.aiostreams.tv.databinding.ViewHomeBinding
import io.github.viren070.aiostreams.tv.ui.FocusMemory
import io.github.viren070.aiostreams.tv.ui.TvContextMenu
import io.github.viren070.aiostreams.tv.ui.TvHorizontalLayoutManager
import io.github.viren070.aiostreams.tv.ui.TvVerticalLayoutManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

class HomeScreenView(
    inflater: LayoutInflater,
    parent: ViewGroup,
    private val repo: HomeRepository,
    parentScope: CoroutineScope,
    private val isRailFocused: () -> Boolean,
    private val onOpenItem: (BaseItemDto) -> Unit,
    private val onContinueUpdated: (List<BaseItemDto>) -> Unit = {},
) {
    val binding = ViewHomeBinding.inflate(inflater, parent, false)
    private val context: Context = parent.context
    private val screenScope = CoroutineScope(SupervisorJob(parentScope.coroutineContext[Job]) + Dispatchers.Main.immediate)
    private val focusMemory = FocusMemory()
    private val rows = ArrayList<HomeRow>()
    private val loadingRowIds = HashSet<String>()

    private var heroImageJob: Job? = null
    private var heroDetailJob: Job? = null
    private var refreshJob: Job? = null
    private var lastRefreshUptimeMs = 0L
    private var activeDialog: Dialog? = null
    private var lastHeroId: String? = null
    private var lastBackdropUrl: String? = null
    private var lastLogoUrl: String? = null
    private var focusedInitial = false

    private val adapter = HomeRowsAdapter(
        client = repo.client,
        focusMemory = focusMemory,
        onRowBound = ::onVisibleRowBound,
        onLoadMore = ::loadMoreForRow,
        onItemFocused = { _, item -> onCardFocused(item) },
        onItemClicked = { item -> onOpenItem(item) },
        onItemMenu = ::showItemMenu,
    )

    init {
        binding.rowsList.apply {
            layoutManager = TvVerticalLayoutManager(context)
            this.adapter = this@HomeScreenView.adapter
            itemAnimator = null
            overScrollMode = View.OVER_SCROLL_NEVER
            setHasFixedSize(true)
        }
        loadHome()
    }

    private var savedVerticalPos = RecyclerView.NO_POSITION
    private var savedVerticalTop = 0
    private val savedRowOffsets = HashMap<Int, Pair<Int, Int>>()

    fun setSuppressScrollOnFocus(suppress: Boolean) {
        (binding.rowsList.layoutManager as? TvVerticalLayoutManager)?.suppressScrollOnFocus = suppress
        for (i in 0 until binding.rowsList.childCount) {
            val rowView = binding.rowsList.getChildAt(i) ?: continue
            val rowCards = rowView.findViewById<RecyclerView>(R.id.row_cards) ?: continue
            (rowCards.layoutManager as? TvHorizontalLayoutManager)?.suppressScrollOnFocus = suppress
        }
    }

    fun saveScrollPosition() {
        val lm = binding.rowsList.layoutManager as? LinearLayoutManager ?: return
        val firstPos = lm.findFirstVisibleItemPosition()
        if (firstPos != RecyclerView.NO_POSITION) {
            savedVerticalPos = firstPos
            savedVerticalTop = lm.findViewByPosition(firstPos)?.top?.minus(binding.rowsList.paddingTop) ?: 0
        }
        savedRowOffsets.clear()
        for (i in 0 until binding.rowsList.childCount) {
            val rowView = binding.rowsList.getChildAt(i) ?: continue
            val rowAdapterPos = binding.rowsList.getChildAdapterPosition(rowView)
            if (rowAdapterPos == RecyclerView.NO_POSITION) continue
            val rowCards = rowView.findViewById<RecyclerView>(R.id.row_cards) ?: continue
            val hlm = rowCards.layoutManager as? LinearLayoutManager ?: continue
            val firstCard = hlm.findFirstVisibleItemPosition()
            if (firstCard != RecyclerView.NO_POSITION) {
                val left = hlm.findViewByPosition(firstCard)?.left?.minus(rowCards.paddingLeft) ?: 0
                savedRowOffsets[rowAdapterPos] = firstCard to left
            }
        }
    }

    fun restoreScrollPosition() {
        val pos = savedVerticalPos
        if (pos != RecyclerView.NO_POSITION) {
            binding.rowsList.stopScroll()
            (binding.rowsList.layoutManager as? LinearLayoutManager)
                ?.scrollToPositionWithOffset(pos, savedVerticalTop)
        }
        for (i in 0 until binding.rowsList.childCount) {
            val rowView = binding.rowsList.getChildAt(i) ?: continue
            val rowAdapterPos = binding.rowsList.getChildAdapterPosition(rowView)
            val saved = savedRowOffsets[rowAdapterPos] ?: continue
            val rowCards = rowView.findViewById<RecyclerView>(R.id.row_cards) ?: continue
            rowCards.stopScroll()
            (rowCards.layoutManager as? LinearLayoutManager)
                ?.scrollToPositionWithOffset(saved.first, saved.second)
        }
    }

    /** Moves focus cleanly onto the first visible card in Home rows (used when leaving the TV rail). */
    fun focusCurrentContent(): Boolean {
        val lm = binding.rowsList.layoutManager as? LinearLayoutManager ?: return false
        val firstVisible = lm.findFirstCompletelyVisibleItemPosition()
            .takeIf { it != RecyclerView.NO_POSITION }
            ?: lm.findFirstVisibleItemPosition()
        if (firstVisible != RecyclerView.NO_POSITION) {
            val rowHolder = binding.rowsList.findViewHolderForAdapterPosition(firstVisible)
            val rowCards = rowHolder?.itemView?.findViewById<RecyclerView>(R.id.row_cards)
            val cardLm = rowCards?.layoutManager as? LinearLayoutManager
            val firstCard = cardLm?.findFirstCompletelyVisibleItemPosition()
                ?.takeIf { it != RecyclerView.NO_POSITION }
                ?: cardLm?.findFirstVisibleItemPosition()?.takeIf { it != RecyclerView.NO_POSITION }
                ?: 0
            if (rowCards?.findViewHolderForAdapterPosition(firstCard)?.itemView?.requestFocus() == true) {
                return true
            }
        }
        return if (adapter.itemCount > 0) binding.rowsList.requestFocus() else false
    }

    fun applyWatchStateChange(itemId: String, played: Boolean?, isFavorite: Boolean?) {
        repo.invalidateDetails(itemId)
        for (i in rows.indices) {
            val row = rows[i]
            if (row.items.any { it.id == itemId }) {
                val updated = row.items.map { entry ->
                    if (entry.id == itemId) {
                        val cur = entry.userData ?: UserItemDataDto()
                        entry.copy(
                            userData = cur.copy(
                                played = played ?: cur.played,
                                isFavorite = isFavorite ?: cur.isFavorite,
                                playbackPositionTicks = if (played == true) 0L else cur.playbackPositionTicks,
                                playedPercentage = if (played == true) null else cur.playedPercentage,
                            ),
                        )
                    } else {
                        entry
                    }
                }
                rows[i] = row.copy(items = updated)
            }
        }
        publishRows()
        refreshContinue()
    }

    fun applyPlaybackStopped(itemId: String, positionMs: Long, durationMs: Long, finished: Boolean) {
        repo.invalidateDetails(itemId)
        val ticks = if (finished) 0L else positionMs.coerceAtLeast(0L) * 10_000L
        val pct = if (finished) null else if (durationMs > 0L) (positionMs * 100.0) / durationMs else null
        for (i in rows.indices) {
            val row = rows[i]
            if (row.items.any { it.id == itemId }) {
                val updated = row.items.map { entry ->
                    if (entry.id == itemId) {
                        val cur = entry.userData ?: UserItemDataDto()
                        entry.copy(
                            userData = cur.copy(
                                played = cur.played || finished,
                                playbackPositionTicks = ticks,
                                playedPercentage = pct,
                            ),
                        )
                    } else {
                        entry
                    }
                }
                rows[i] = row.copy(items = updated)
            }
        }
        publishRows()
        // Wait briefly so the async /Sessions/Playing/Stopped POST lands before refetching Continue Watching.
        screenScope.launch {
            delay(450L)
            refreshContinue()
        }
    }

    fun refreshContinue() {
        screenScope.launch {
            val refreshed = repo.refreshContinueRows() ?: return@launch
            val (continueItems, nextUpItems) = refreshed
            replaceOrInsertDynamicRow("resume", "Continue Watching", continueItems, index = 0)
            if (!repo.mergeNextUp) {
                val nextIdx = if (rows.firstOrNull()?.id == "resume") 1 else 0
                replaceOrInsertDynamicRow("next-up", "Next Up", nextUpItems, index = nextIdx)
            }
            publishRows()
        }
    }

    /** Silently refreshes Home rows (Continue Watching, Upcoming, catalogs) if >= 5 min since last refresh. */
    fun refreshIfStale() {
        val now = SystemClock.elapsedRealtime()
        if (lastRefreshUptimeMs == 0L || now - lastRefreshUptimeMs < HOME_REFRESH_TTL_MS) return
        if (refreshJob?.isActive == true) return
        lastRefreshUptimeMs = now
        refreshJob = screenScope.launch {
            val fresh = repo.loadInitialRows()
            if (fresh.isEmpty()) return@launch
            mergeFreshRows(fresh)
            drainCatalogQueue()
        }
    }

    private fun mergeFreshRows(fresh: List<HomeRow>) {
        val existingById = rows.associateBy { it.id }
        val merged = fresh.map { row ->
            val prev = existingById[row.id]
            if (row.parentId != null && prev != null && prev.items.isNotEmpty()) {
                row.copy(items = prev.items, totalCount = prev.totalCount, loading = false, loadedOnce = false)
            } else {
                row
            }
        }
        rows.clear()
        rows.addAll(merged)
        publishRows()
    }

    fun destroy() {
        activeDialog?.dismiss()
        activeDialog = null
        screenScope.cancel()
        binding.rowsList.adapter = null
        adapter.clearPool()
        binding.heroBackdrop.dispose()
        binding.heroBackdrop.setImageDrawable(null)
        binding.heroLogo.dispose()
        binding.heroLogo.setImageDrawable(null)
    }

    private fun loadHome() {
        binding.homeLoading.visibility = View.GONE
        binding.homeEmpty.visibility = View.GONE
        screenScope.launch {
            // Phase 1: Instant load from disk cache (first 4 visible catalogs only so frame 1 paints in <40ms).
            val cached = repo.loadCachedInitialRows(eagerCatalogLimit = 4)
            if (cached.isNotEmpty()) {
                rows.clear()
                rows.addAll(cached)
                publishRows()
                rows.firstOrNull { it.items.isNotEmpty() }?.items?.firstOrNull()?.let { first ->
                    lastHeroId = first.id
                    renderHeroText(first)
                    renderHeroMedia(first)
                }
            } else {
                binding.homeLoading.visibility = View.VISIBLE
            }

            // Phase 2: Revalidate from network in background and smoothly patch any diffs.
            lastRefreshUptimeMs = SystemClock.elapsedRealtime()
            val fresh = repo.loadInitialRows()
            binding.homeLoading.visibility = View.GONE
            if (fresh.isEmpty() && rows.isEmpty()) {
                binding.homeEmpty.visibility = View.VISIBLE
                return@launch
            }
            if (fresh.isNotEmpty()) {
                mergeFreshRows(fresh)
            }
            drainCatalogQueue()
            if (lastHeroId == null) {
                rows.firstOrNull { it.items.isNotEmpty() }?.items?.firstOrNull()?.let { first ->
                    lastHeroId = first.id
                    renderHeroText(first)
                    renderHeroMedia(first)
                }
            }
        }
    }

    private fun onVisibleRowBound(visibleIndex: Int, row: HomeRow) {
        if (row.parentId != null && !row.loadedOnce) {
            ensureRowLoaded(row)
        }
        if (visibleIndex >= adapter.itemCount - 2) {
            drainCatalogQueue()
        }
    }

    /** Keeps up to 4 catalog fetches running concurrently until all Home rows are loaded. */
    private fun drainCatalogQueue() {
        for (row in rows) {
            if (loadingRowIds.size >= MAX_CONCURRENT_CATALOGS) break
            if (row.parentId != null && !row.loadedOnce && row.id !in loadingRowIds) {
                ensureRowLoaded(row)
            }
        }
    }

    private fun ensureRowLoaded(row: HomeRow) {
        if (row.parentId == null || row.loadedOnce || row.id in loadingRowIds) return
        loadingRowIds.add(row.id)
        screenScope.launch {
            try {
                val (items, total) = repo.loadCatalogPage(row, startIndex = 0, limit = 20)
                val idx = rows.indexOfFirst { it.id == row.id }
                if (idx >= 0) {
                    if (items.isEmpty()) {
                        rows.removeAt(idx)
                    } else {
                        rows[idx] = rows[idx].copy(
                            items = items,
                            totalCount = total,
                            loading = false,
                            loadedOnce = true,
                        )
                    }
                    publishRows()
                    if (lastHeroId == null) {
                        rows.firstOrNull { it.items.isNotEmpty() }?.items?.firstOrNull()?.let { first ->
                            lastHeroId = first.id
                            renderHeroText(first)
                            renderHeroMedia(first)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.w("HomeScreen", "catalog '${row.title}' failed: ${e.message}")
                val retried = runCatching {
                    delay(1_500L)
                    repo.loadCatalogPage(row, startIndex = 0, limit = 20)
                }.getOrNull()
                val idx = rows.indexOfFirst { it.id == row.id }
                if (idx >= 0) {
                    if (retried != null && retried.first.isNotEmpty()) {
                        rows[idx] = rows[idx].copy(
                            items = retried.first,
                            totalCount = retried.second,
                            loading = false,
                            loadedOnce = true,
                        )
                    } else if (rows[idx].items.isEmpty()) {
                        rows.removeAt(idx)
                    } else {
                        // Offline: keep cached items visible instead of wiping the row.
                        rows[idx] = rows[idx].copy(loading = false, loadedOnce = true)
                    }
                    publishRows()
                }
            } finally {
                loadingRowIds.remove(row.id)
                drainCatalogQueue()
            }
        }
    }

    private fun loadMoreForRow(row: HomeRow) {
        if (!row.canLoadMore || row.id in loadingRowIds) return
        loadingRowIds.add(row.id)
        val start = row.items.size
        val idx = rows.indexOfFirst { it.id == row.id }
        if (idx >= 0) {
            rows[idx] = rows[idx].copy(loadingMore = true)
            publishRows()
        }
        screenScope.launch {
            try {
                val (more, total) = repo.loadCatalogPage(row, startIndex = start, limit = 20)
                val curIdx = rows.indexOfFirst { it.id == row.id }
                if (curIdx >= 0) {
                    val existingIds = rows[curIdx].items.mapTo(HashSet()) { it.id }
                    val added = more.filter { it.id !in existingIds }
                    val merged = if (added.isEmpty()) rows[curIdx].items else rows[curIdx].items + added
                    // Guard against servers repeating seen IDs while reporting a larger TotalRecordCount.
                    val effectiveTotal = if (added.isEmpty()) merged.size else total
                    rows[curIdx] = rows[curIdx].copy(
                        items = merged,
                        totalCount = effectiveTotal,
                        loadingMore = false,
                    )
                    publishRows()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                val curIdx = rows.indexOfFirst { it.id == row.id }
                if (curIdx >= 0) rows[curIdx] = rows[curIdx].copy(loadingMore = false)
            } finally {
                loadingRowIds.remove(row.id)
            }
        }
    }

    private fun publishRows() {
        val visible = rows.filter { it.items.isNotEmpty() }
        if (rows.isNotEmpty()) {
            val watchNextItems = visible.filter { it.id == "resume" || it.id == "next-up" }.flatMap { it.items }
            onContinueUpdated(watchNextItems)
        }
        val anyPending = rows.any { !it.loadedOnce }
        binding.homeEmpty.visibility = if (visible.isEmpty() && !anyPending) View.VISIBLE else View.GONE
        adapter.submitList(visible) {
            if (visible.isNotEmpty() && !isRailFocused() && activeDialog == null) {
                if (!focusedInitial) {
                    binding.rowsList.post {
                        if (focusedInitial || isRailFocused() || activeDialog != null) return@post
                        val firstRow = binding.rowsList.findViewHolderForAdapterPosition(0) ?: return@post
                        val firstCards = firstRow.itemView.findViewById<RecyclerView>(R.id.row_cards) ?: return@post
                        firstCards.post {
                            if (focusedInitial || isRailFocused() || activeDialog != null) return@post
                            if (firstCards.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus() == true) {
                                focusedInitial = true
                            }
                        }
                    }
                } else if (binding.homeRoot.findFocus() == null) {
                    focusCurrentContent()
                }
            }
        }
    }

    private fun onCardFocused(item: BaseItemDto) {
        if (lastHeroId == item.id) return
        lastHeroId = item.id
        // Update text immediately (zero layout pass); debounce backdrop/logo + full detail fetch during fast D-pad flying.
        renderHeroText(item)

        heroImageJob?.cancel()
        heroImageJob = screenScope.launch {
            delay(120L)
            if (lastHeroId == item.id) renderHeroMedia(item)
        }

        heroDetailJob?.cancel()
        heroDetailJob = screenScope.launch {
            delay(220L)
            val full = repo.getItemDetails(item.id) ?: return@launch
            if (lastHeroId == item.id) {
                renderHeroText(full)
                renderHeroMedia(full)
            }
        }
    }

    private fun renderHeroText(item: BaseItemDto) {
        binding.heroTitle.text = item.displayTitle
        val metaParts = buildList {
            if (item.type == "Episode") {
                item.episodeSubtitle?.let(::add)
            } else {
                item.productionYear?.let { add(it.toString()) }
            }
            item.communityRating?.takeIf { it > 0f }?.let { r ->
                val tenths = (r * 10f).roundToInt()
                add("★ ${tenths / 10}.${tenths % 10}")
            }
            item.runtimeLabel?.let(::add)
            if (item.genres.isNotEmpty()) add(item.genres.take(3).joinToString(", "))
        }
        binding.heroMeta.text = metaParts.joinToString("  ·  ")
        binding.heroOverview.text = item.overview.orEmpty()
    }

    private fun renderHeroMedia(item: BaseItemDto) {
        val logoUrl = ArtworkUrls.logo(repo.client, item)
        if (logoUrl != lastLogoUrl) {
            lastLogoUrl = logoUrl
            if (logoUrl != null) {
                binding.heroTitle.visibility = View.INVISIBLE
                binding.heroLogo.visibility = View.VISIBLE
                binding.heroLogo.load(logoUrl) {
                    size(ArtworkUrls.LOGO_MAX_WIDTH, 110)
                    scale(Scale.FIT)
                    crossfade(120)
                    listener(
                        onError = { _, _ ->
                            if (lastLogoUrl == logoUrl) {
                                binding.heroLogo.visibility = View.INVISIBLE
                                binding.heroTitle.visibility = View.VISIBLE
                            }
                        },
                    )
                }
            } else {
                binding.heroLogo.dispose()
                binding.heroLogo.setImageDrawable(null)
                binding.heroLogo.visibility = View.INVISIBLE
                binding.heroTitle.visibility = View.VISIBLE
            }
        }

        val backdropUrl = ArtworkUrls.backdrop(repo.client, item)
        if (backdropUrl != lastBackdropUrl) {
            lastBackdropUrl = backdropUrl
            if (backdropUrl != null) {
                binding.heroBackdrop.load(backdropUrl) {
                    size(ArtworkUrls.BACKDROP_MAX_WIDTH, 450)
                    scale(Scale.FILL)
                    crossfade(160)
                }
            } else {
                binding.heroBackdrop.dispose()
                binding.heroBackdrop.setImageDrawable(null)
            }
        }
    }

    private fun showItemMenu(rowId: String, item: BaseItemDto, anchor: View) {
        val played = item.userData?.played == true
        val fav = item.userData?.isFavorite == true
        val hasResume = (item.userData?.playbackPositionTicks ?: 0L) > 0L
        val canMarkWatched = item.type != "BoxSet"
        val canToggleFav = fav || item.type == "Movie" || item.type == "Series" || item.type == "TvChannel"
        val isNextUpItem = item.id in repo.nextUpIds && (rowId == "resume" || rowId == "next-up")
        val dropSeriesId = item.seriesId?.takeIf { isNextUpItem && repo.info.hasFeature("dropped") }

        val actions = ArrayList<Pair<String, () -> Unit>>()
        actions += "Open Details" to { onOpenItem(item) }
        if (canMarkWatched) {
            actions += (if (played) "Mark Unwatched" else "Mark Watched") to {
                mutateWatchState(
                    item = item,
                    successMsg = if (played) "Marked unwatched" else "Marked watched",
                    localPatch = { ud ->
                        ud.copy(
                            played = !played,
                            playbackPositionTicks = if (!played) 0L else ud.playbackPositionTicks,
                            playedPercentage = if (!played) null else ud.playedPercentage,
                        )
                    },
                ) { repo.client.setPlayed(repo.userId, item.id, !played) }
            }
        }
        if (canToggleFav) {
            actions += (if (fav) "Remove Favourite" else "Add Favourite") to {
                mutateWatchState(
                    item = item,
                    successMsg = if (fav) "Removed favourite" else "Added favourite",
                    localPatch = { ud -> ud.copy(isFavorite = !fav) },
                ) { repo.client.setFavorite(repo.userId, item.id, !fav) }
            }
        }
        if (hasResume) {
            actions += "Remove from Continue Watching" to {
                mutateWatchState(
                    item = item,
                    successMsg = "Removed from Continue Watching",
                    localPatch = { ud -> ud.copy(playbackPositionTicks = 0L, playedPercentage = null) },
                ) { repo.client.clearResume(repo.userId, item.id) }
            }
        }
        if (dropSeriesId != null) {
            actions += "Drop Show" to {
                mutateWatchState(
                    item = item,
                    successMsg = "Dropped show",
                    localPatch = null,
                ) { repo.client.setDropped(repo.userId, dropSeriesId, true) }
            }
        }

        val labels = actions.map { it.first }
        activeDialog?.dismiss()
        activeDialog = TvContextMenu.show(
            context = context,
            title = item.displayTitle,
            items = labels,
            anchor = anchor,
            onDismiss = { activeDialog = null },
            onPick = { which -> actions[which].second() },
        )
    }

    private fun mutateWatchState(
        item: BaseItemDto,
        successMsg: String,
        localPatch: ((UserItemDataDto) -> UserItemDataDto)?,
        call: suspend () -> Unit,
    ) {
        screenScope.launch {
            val ok = suspendRunCatching { call() }.isSuccess
            if (!ok) {
                Toast.makeText(context, "Action failed", Toast.LENGTH_SHORT).show()
                return@launch
            }
            repo.invalidateDetails(item.id)
            Toast.makeText(context, successMsg, Toast.LENGTH_SHORT).show()

            // Patch matching items across all loaded catalog rows so badges and context menus stay fresh.
            if (localPatch != null) {
                for (i in rows.indices) {
                    val row = rows[i]
                    if (row.items.any { it.id == item.id }) {
                        val updatedItems = row.items.map { entry ->
                            if (entry.id == item.id) {
                                entry.copy(userData = localPatch(entry.userData ?: UserItemDataDto()))
                            } else {
                                entry
                            }
                        }
                        rows[i] = row.copy(items = updatedItems)
                    }
                }
            }

            // Refresh Continue Watching / Next Up from server; keep existing rows intact on transient error.
            val refreshed = repo.refreshContinueRows()
            if (refreshed != null) {
                val (continueItems, nextUpItems) = refreshed
                replaceOrInsertDynamicRow("resume", "Continue Watching", continueItems, index = 0)
                if (!repo.mergeNextUp) {
                    val nextIdx = if (rows.firstOrNull()?.id == "resume") 1 else 0
                    replaceOrInsertDynamicRow("next-up", "Next Up", nextUpItems, index = nextIdx)
                }
            }
            publishRows()
        }
    }

    private fun replaceOrInsertDynamicRow(id: String, title: String, items: List<BaseItemDto>, index: Int) {
        val existing = rows.indexOfFirst { it.id == id }
        if (items.isEmpty()) {
            if (existing >= 0) rows.removeAt(existing)
        } else {
            val row = HomeRow(
                id = id,
                title = title,
                shape = HomeRowShape.WIDE,
                items = items,
                totalCount = items.size,
                loadedOnce = true,
            )
            if (existing >= 0) rows[existing] = row else rows.add(index.coerceAtMost(rows.size), row)
        }
    }

    private companion object {
        const val MAX_CONCURRENT_CATALOGS = 4
        const val HOME_REFRESH_TTL_MS = 5 * 60_000L
    }
}
