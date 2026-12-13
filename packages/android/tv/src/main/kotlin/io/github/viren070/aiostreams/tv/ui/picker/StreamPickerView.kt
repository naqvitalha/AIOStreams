package io.github.viren070.aiostreams.tv.ui.picker

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import io.github.viren070.aiostreams.tv.api.BaseItemDto
import io.github.viren070.aiostreams.tv.api.JellyfinClient
import io.github.viren070.aiostreams.tv.api.MediaSourceDto
import io.github.viren070.aiostreams.tv.api.PlaybackInfoResponse
import io.github.viren070.aiostreams.tv.api.suspendRunCatching
import io.github.viren070.aiostreams.tv.data.CompiledQuickFilter
import io.github.viren070.aiostreams.tv.data.StreamListRow
import io.github.viren070.aiostreams.tv.data.StreamPrefetchCache
import io.github.viren070.aiostreams.tv.data.StreamSelection
import io.github.viren070.aiostreams.tv.data.VersionSearchText
import io.github.viren070.aiostreams.tv.databinding.ItemSeasonPillBinding
import io.github.viren070.aiostreams.tv.databinding.ItemStreamCardBinding
import io.github.viren070.aiostreams.tv.databinding.ItemStreamNoticeBinding
import io.github.viren070.aiostreams.tv.databinding.ViewStreamPickerBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class StreamPickerView(
    inflater: LayoutInflater,
    parent: ViewGroup,
    private val item: BaseItemDto,
    initialStartMs: Long,
    private val playingSourceId: String?,
    private val autoPickSingle: Boolean,
    private val canRefresh: Boolean,
    private val syncedQuickFiltersRaw: String?,
    private val client: JellyfinClient,
    private val userId: String,
    private val prefetchCache: StreamPrefetchCache,
    parentScope: CoroutineScope,
    private val onPickSource: (source: MediaSourceDto, allSources: List<MediaSourceDto>, playSessionId: String?, startMs: Long) -> Unit,
) {
    val binding = ViewStreamPickerBinding.inflate(inflater, parent, false)
    private val context = parent.context
    private val pickerScope = CoroutineScope(SupervisorJob(parentScope.coroutineContext[Job]) + Dispatchers.Main.immediate)

    private var selectedStartMs: Long = initialStartMs
    private val initialResumeMs: Long = initialStartMs
    private var currentInfo: PlaybackInfoResponse? = null
    private var playableSources: List<MediaSourceDto> = emptyList()
    private var precomputedRows: Map<String, StreamListRow.Playable> = emptyMap()
    private var searchTexts: Map<String, VersionSearchText> = emptyMap()
    private var compiledFilters: List<CompiledQuickFilter> = emptyList()
    private var selectedFilterName: String? = null
    private var loadJob: Job? = null
    private var initialFocusPlaced = false

    private val quickFilterAdapter = QuickFilterAdapter { name ->
        selectedFilterName = name
        renderFilteredList()
    }
    private val streamRowsAdapter = StreamRowsAdapter { source ->
        val info = currentInfo
        onPickSource(source, playableSources, info?.playSessionId, selectedStartMs)
    }

    init {
        binding.pickerTitle.text = item.displayTitle
        binding.pickerSubtitle.text = item.episodeSubtitle.orEmpty()
        binding.pickerRefresh.isVisible = canRefresh

        binding.pickerQuickFilters.layoutManager =
            LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false).apply {
                recycleChildrenOnDetach = true
            }
        binding.pickerQuickFilters.adapter = quickFilterAdapter
        binding.pickerQuickFilters.itemAnimator = null
        binding.pickerQuickFilters.setHasFixedSize(true)

        binding.pickerList.layoutManager =
            LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false).apply {
                recycleChildrenOnDetach = true
            }
        binding.pickerList.adapter = streamRowsAdapter
        binding.pickerList.itemAnimator = null
        binding.pickerList.setHasFixedSize(true)

        if (initialResumeMs > 0L && playingSourceId == null) {
            binding.pickerResumeRow.isVisible = true
            updateResumeButtons()
            binding.pickerBtnResume.setOnClickListener {
                selectedStartMs = initialResumeMs
                updateResumeButtons()
            }
            binding.pickerBtnRestart.setOnClickListener {
                selectedStartMs = 0L
                updateResumeButtons()
            }
        }

        binding.pickerRefresh.setOnClickListener { loadStreams(forceRefresh = true) }
        binding.pickerRetry.setOnClickListener { loadStreams(forceRefresh = true) }

        // Defer initial load to coroutine so onPickSource can never fire synchronously inside constructor.
        val cached = prefetchCache.peek(item.id)
        if (cached != null) {
            loadJob = pickerScope.launch {
                applyLoadedInfo(cached, fromInitialLoad = true)
            }
        } else {
            loadStreams(forceRefresh = false)
        }
    }

    fun destroy() {
        loadJob?.cancel()
        pickerScope.cancel()
        binding.pickerList.adapter = null
        binding.pickerQuickFilters.adapter = null
    }

    private fun updateResumeButtons() {
        val resumeActive = selectedStartMs > 0L
        binding.pickerBtnResume.text =
            (if (resumeActive) "● " else "") + "Resume ${formatClock(initialResumeMs)}"
        binding.pickerBtnRestart.text =
            (if (!resumeActive) "● " else "") + "From Start"
        binding.pickerBtnResume.alpha = if (resumeActive) 1f else 0.65f
        binding.pickerBtnRestart.alpha = if (!resumeActive) 1f else 0.65f
    }

    private fun loadStreams(forceRefresh: Boolean) {
        loadJob?.cancel()
        if (forceRefresh) initialFocusPlaced = false
        binding.pickerRefresh.isEnabled = false
        binding.pickerLoading.isVisible = currentInfo == null || forceRefresh
        binding.pickerEmptyBox.isVisible = false
        if (forceRefresh) {
            binding.pickerList.isVisible = false
        }
        binding.pickerSubtitle.text = "Finding streams…"

        loadJob = pickerScope.launch {
            val result = suspendRunCatching {
                if (playingSourceId != null && !forceRefresh) {
                    // Mid-playback switcher asks for the server's kept list so addons aren't re-run.
                    prefetchCache.peek(item.id)
                        ?: client.playbackInfo(userId = userId, itemId = item.id, kept = true, skipSubtitles = true)
                } else {
                    prefetchCache.getOrFetch(item.id, forceRefresh = forceRefresh)
                }
            }
            binding.pickerRefresh.isEnabled = true
            result.onSuccess { info ->
                applyLoadedInfo(info, fromInitialLoad = !forceRefresh)
            }.onFailure { e ->
                binding.pickerLoading.isVisible = false
                binding.pickerList.isVisible = false
                binding.pickerEmptyBox.isVisible = true
                binding.pickerEmptyText.text = "Could not load streams: ${e.message ?: "Network error"}"
                binding.pickerRetry.isVisible = true
                binding.pickerRetry.requestFocus()
            }
        }
    }

    private data class PreparedStreams(
        val playable: List<MediaSourceDto>,
        val rowsById: Map<String, StreamListRow.Playable>,
        val texts: Map<String, VersionSearchText>,
        val filters: List<CompiledQuickFilter>,
    )

    private suspend fun applyLoadedInfo(info: PlaybackInfoResponse, fromInitialLoad: Boolean) {
        currentInfo = info
        // Compute search text, regex quick filters, and preformatted badge strings off the main thread.
        val prepared = withContext(Dispatchers.Default) {
            val playable = StreamSelection.playableSources(info)
            val rowsById = playable.associate { it.id to StreamSelection.toPlayableRow(it, playingSourceId) }
            val texts = playable.associate { it.id to StreamSelection.versionSearchText(it) }
            val filters = StreamSelection.compileQuickFilters(syncedQuickFiltersRaw, playable, texts)
            PreparedStreams(playable, rowsById, texts, filters)
        }

        playableSources = prepared.playable
        precomputedRows = prepared.rowsById
        searchTexts = prepared.texts
        compiledFilters = prepared.filters

        if (fromInitialLoad && autoPickSingle && playingSourceId == null && prepared.playable.size == 1) {
            onPickSource(prepared.playable[0], prepared.playable, info.playSessionId, selectedStartMs)
            return
        }

        if (selectedFilterName != null && compiledFilters.none { it.spec.name == selectedFilterName }) {
            selectedFilterName = null
        }

        binding.pickerLoading.isVisible = false
        val countLabel = if (prepared.playable.size == 1) "1 stream" else "${prepared.playable.size} streams"
        val sub = item.episodeSubtitle
        binding.pickerSubtitle.text = listOfNotNull(sub, countLabel).joinToString("  ·  ")

        renderFilteredList()
    }

    private fun renderFilteredList() {
        val activeFilter = compiledFilters.firstOrNull { it.spec.name == selectedFilterName }
        if (compiledFilters.isNotEmpty() && playableSources.isNotEmpty()) {
            binding.pickerQuickFilters.isVisible = true
            val pills = ArrayList<QuickFilterPill>(compiledFilters.size + 1)
            pills += QuickFilterPill(
                name = null,
                label = "All (${playableSources.size})",
                selected = activeFilter == null,
                enabled = true,
            )
            for (f in compiledFilters) {
                pills += QuickFilterPill(
                    name = f.spec.name,
                    label = "${f.spec.name} (${f.matchCount})",
                    selected = activeFilter?.spec?.name == f.spec.name,
                    enabled = f.matchCount > 0 || activeFilter?.spec?.name == f.spec.name,
                )
            }
            quickFilterAdapter.submitList(pills)
        } else {
            binding.pickerQuickFilters.isVisible = false
        }

        val filteredSources = if (activeFilter == null) {
            playableSources
        } else {
            playableSources.filter { src ->
                val txt = searchTexts[src.id] ?: StreamSelection.versionSearchText(src)
                activeFilter.matcher(txt)
            }
        }

        val rows = StreamSelection.buildDisplayRows(
            info = currentInfo,
            shownSources = filteredSources,
            filtered = activeFilter != null,
            playingSourceId = playingSourceId,
            precomputedPlayables = precomputedRows,
        )

        if (rows.isEmpty()) {
            binding.pickerList.isVisible = false
            binding.pickerEmptyBox.isVisible = true
            binding.pickerEmptyText.text = if (playableSources.isEmpty()) {
                "No streams were found."
            } else {
                "No streams match this filter."
            }
            binding.pickerRetry.isVisible = playableSources.isEmpty()
            if (playableSources.isEmpty()) {
                binding.pickerRetry.requestFocus()
            } else if (binding.pickerQuickFilters.isVisible) {
                binding.pickerQuickFilters.requestFocus()
            }
        } else {
            binding.pickerEmptyBox.isVisible = false
            binding.pickerList.isVisible = true
            streamRowsAdapter.submitList(rows) {
                if (!initialFocusPlaced) {
                    initialFocusPlaced = true
                    focusFirstPlayable(rows)
                }
            }
        }
    }

    private fun focusFirstPlayable(rows: List<StreamListRow>) {
        val targetIndex = rows.indexOfFirst { it is StreamListRow.Playable && it.isPlaying }
            .takeIf { it >= 0 }
            ?: rows.indexOfFirst { it is StreamListRow.Playable }
        if (targetIndex < 0) {
            if (binding.pickerRefresh.isVisible) binding.pickerRefresh.requestFocus()
            return
        }
        binding.pickerList.scrollToPosition(targetIndex)
        binding.pickerList.post {
            binding.pickerList.findViewHolderForAdapterPosition(targetIndex)?.itemView?.requestFocus()
                ?: if (binding.pickerRefresh.isVisible) binding.pickerRefresh.requestFocus() else Unit
        }
    }

    private data class QuickFilterPill(
        val name: String?,
        val label: String,
        val selected: Boolean,
        val enabled: Boolean,
    )

    private class QuickFilterAdapter(
        private val onSelect: (String?) -> Unit,
    ) : ListAdapter<QuickFilterPill, QuickFilterAdapter.VH>(DIFF) {

        inner class VH(val binding: ItemSeasonPillBinding) : RecyclerView.ViewHolder(binding.root) {
            init {
                binding.seasonPill.setOnClickListener {
                    val pos = bindingAdapterPosition
                    if (pos != RecyclerView.NO_POSITION) {
                        val pill = getItem(pos)
                        if (pill.enabled) onSelect(pill.name)
                    }
                }
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            VH(ItemSeasonPillBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun onBindViewHolder(holder: VH, position: Int) {
            val pill = getItem(position)
            holder.binding.seasonPill.text = pill.label
            holder.binding.seasonPill.isSelected = pill.selected
            holder.binding.seasonPill.isEnabled = pill.enabled
            holder.binding.seasonPill.isFocusable = pill.enabled
            holder.binding.seasonPill.alpha = if (pill.enabled) 1f else 0.4f
        }

        private companion object {
            val DIFF = object : DiffUtil.ItemCallback<QuickFilterPill>() {
                override fun areItemsTheSame(a: QuickFilterPill, b: QuickFilterPill) = a.name == b.name
                override fun areContentsTheSame(a: QuickFilterPill, b: QuickFilterPill) = a == b
            }
        }
    }

    private class StreamRowsAdapter(
        private val onPick: (MediaSourceDto) -> Unit,
    ) : ListAdapter<StreamListRow, RecyclerView.ViewHolder>(DIFF) {

        inner class PlayableVH(val binding: ItemStreamCardBinding) : RecyclerView.ViewHolder(binding.root) {
            init {
                binding.root.setOnClickListener {
                    val pos = bindingAdapterPosition
                    if (pos != RecyclerView.NO_POSITION) {
                        val row = getItem(pos) as? StreamListRow.Playable ?: return@setOnClickListener
                        onPick(row.source)
                    }
                }
            }
        }

        class NoticeVH(val binding: ItemStreamNoticeBinding) : RecyclerView.ViewHolder(binding.root)

        override fun getItemViewType(position: Int): Int = when (getItem(position)) {
            is StreamListRow.Playable -> TYPE_PLAYABLE
            is StreamListRow.Notice -> TYPE_NOTICE
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inf = LayoutInflater.from(parent.context)
            return if (viewType == TYPE_PLAYABLE) {
                PlayableVH(ItemStreamCardBinding.inflate(inf, parent, false))
            } else {
                NoticeVH(ItemStreamNoticeBinding.inflate(inf, parent, false))
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = getItem(position)) {
                is StreamListRow.Playable -> {
                    val b = (holder as PlayableVH).binding
                    b.streamPlayingPill.isVisible = row.isPlaying
                    b.streamName.text = row.displayTitle
                    b.streamBadges.isVisible = row.badgesText.isNotEmpty()
                    if (row.badgesText.isNotEmpty()) b.streamBadges.text = row.badgesText
                    b.streamDescription.isVisible = row.descriptionText.isNotEmpty()
                    if (row.descriptionText.isNotEmpty()) b.streamDescription.text = row.descriptionText
                }
                is StreamListRow.Notice -> {
                    val b = (holder as NoticeVH).binding
                    b.noticeTitle.text = row.title
                    b.noticeTitle.setTextColor(if (row.isError) 0xFFFCA5A5.toInt() else 0xFFFFFFFF.toInt())
                    b.noticeDescription.isVisible = row.description.isNotEmpty()
                    if (row.description.isNotEmpty()) b.noticeDescription.text = row.description
                }
            }
        }

        private companion object {
            const val TYPE_PLAYABLE = 0
            const val TYPE_NOTICE = 1
            val DIFF = object : DiffUtil.ItemCallback<StreamListRow>() {
                override fun areItemsTheSame(a: StreamListRow, b: StreamListRow): Boolean =
                    a.stableKey == b.stableKey

                override fun areContentsTheSame(a: StreamListRow, b: StreamListRow): Boolean = when {
                    a is StreamListRow.Playable && b is StreamListRow.Playable ->
                        a.displayTitle == b.displayTitle &&
                            a.badgesText == b.badgesText &&
                            a.descriptionText == b.descriptionText &&
                            a.isPlaying == b.isPlaying
                    a is StreamListRow.Notice && b is StreamListRow.Notice -> a == b
                    else -> false
                }
            }
        }
    }

    companion object {
        fun formatClock(ms: Long): String {
            val totalSec = (ms / 1000L).coerceAtLeast(0L)
            val h = totalSec / 3600L
            val m = (totalSec % 3600L) / 60L
            val s = totalSec % 60L
            return buildString(8) {
                if (h > 0L) {
                    append(h).append(':')
                    if (m < 10L) append('0')
                }
                append(m).append(':')
                if (s < 10L) append('0')
                append(s)
            }
        }
    }
}
