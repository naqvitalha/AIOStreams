package io.github.viren070.aiostreams.tv.ui.browse

import android.content.Context
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import io.github.viren070.aiostreams.tv.TvApp
import io.github.viren070.aiostreams.tv.api.BaseItemDto
import io.github.viren070.aiostreams.tv.api.JellyfinClient
import io.github.viren070.aiostreams.tv.api.suspendRunCatching
import io.github.viren070.aiostreams.tv.data.MediaTypeFilter
import io.github.viren070.aiostreams.tv.databinding.ItemSeasonPillBinding
import io.github.viren070.aiostreams.tv.databinding.ViewSearchBinding
import io.github.viren070.aiostreams.tv.ui.TvGridLayoutManager
import io.github.viren070.aiostreams.tv.ui.TvHorizontalLayoutManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Voice-first native TV Search screen with recent queries, type filter, and 6-column poster grid. */
class SearchScreenView(
    inflater: LayoutInflater,
    parent: ViewGroup,
    private val client: JellyfinClient,
    private val userId: String,
    private val voiceSearch: TvVoiceSearch,
    parentScope: CoroutineScope,
    private val onOpenItem: (BaseItemDto) -> Unit,
) {
    val binding = ViewSearchBinding.inflate(inflater, parent, false)
    private val context = parent.context
    private val recentStore = (context.applicationContext as TvApp).recentSearchesStore
    private val screenScope = CoroutineScope(SupervisorJob(parentScope.coroutineContext[Job]) + Dispatchers.Main.immediate)

    private var selectedType = MediaTypeFilter.ALL
    private var searchJob: Job? = null
    private var suppressWatcher = false
    private var lastQueryKey: String? = null
    private var lastCompletedKey: String? = null
    private var focusResultsOnFinish = false

    private val resultsAdapter = PosterGridAdapter(client, onClick = { item ->
        val q = binding.searchInput.text?.toString()?.trim().orEmpty()
        if (q.length >= 2) renderRecent(recentStore.add(q))
        onOpenItem(item)
    })
    private val recentAdapter = RecentAdapter { q ->
        setQueryProgrammatically(q)
        runSearch(q, immediate = true)
    }

    init {
        binding.searchResultsGrid.apply {
            layoutManager = TvGridLayoutManager(context, GRID_SPAN).apply { recycleChildrenOnDetach = true }
            adapter = resultsAdapter
            itemAnimator = null
            setHasFixedSize(true)
            setItemViewCacheSize(GRID_SPAN)
            recycledViewPool.setMaxRecycledViews(0, GRID_SPAN * 3)
            overScrollMode = View.OVER_SCROLL_NEVER
            clipChildren = false
        }
        binding.searchRecentList.apply {
            layoutManager = TvHorizontalLayoutManager(context, allowLeftEscapeAtStart = true)
            adapter = recentAdapter
            itemAnimator = null
            setHasFixedSize(true)
        }

        binding.searchBtnVoice.isVisible = voiceSearch.isAvailable
        binding.searchBtnVoice.setOnClickListener { startVoice() }
        binding.searchBtnClear.setOnClickListener {
            binding.searchInput.setText("")
            binding.searchInput.requestFocus()
        }
        binding.searchClearRecent.setOnClickListener {
            renderRecent(recentStore.clear())
            focusDefault()
        }

        binding.searchTypeAll.setOnClickListener { selectType(MediaTypeFilter.ALL) }
        binding.searchTypeMovies.setOnClickListener { selectType(MediaTypeFilter.MOVIES) }
        binding.searchTypeShows.setOnClickListener { selectType(MediaTypeFilter.SHOWS) }
        updateTypeButtons()

        binding.searchInput.setOnEditorActionListener { v, actionId, _ ->
            val submit = actionId == EditorInfo.IME_ACTION_SEARCH ||
                actionId == EditorInfo.IME_ACTION_DONE ||
                actionId == EditorInfo.IME_ACTION_NEXT ||
                actionId == EditorInfo.IME_ACTION_GO
            if (submit) {
                // Close Fire TV's full-screen keyboard immediately instead of waiting on network.
                val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.hideSoftInputFromWindow(v.windowToken, 0)
                val q = binding.searchInput.text?.toString()?.trim().orEmpty()
                if (q.length >= 2) {
                    renderRecent(recentStore.add(q))
                    val key = "$q|${selectedType.apiParam}"
                    if (lastCompletedKey == key && resultsAdapter.currentList.isNotEmpty()) {
                        focusFirstResult()
                    } else if (lastQueryKey == key && searchJob?.isActive == true) {
                        focusResultsOnFinish = true
                        binding.searchTypeAll.requestFocus()
                    } else {
                        binding.searchTypeAll.requestFocus()
                        runSearch(q, immediate = true)
                    }
                } else {
                    binding.searchTypeAll.requestFocus()
                }
                true
            } else {
                false
            }
        }
        binding.searchInput.addTextChangedListener(
            object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    if (suppressWatcher) return
                    val q = s?.toString()?.trim().orEmpty()
                    binding.searchBtnClear.isVisible = q.isNotEmpty()
                    if (q.length < 2) {
                        searchJob?.cancel()
                        binding.searchLoading.isVisible = false
                        binding.searchStatus.text = ""
                        if (q.isEmpty()) {
                            resultsAdapter.submitList(emptyList())
                            binding.searchEmpty.isVisible = true
                            binding.searchEmpty.text = "Speak or type to search movies and shows."
                            renderRecent(recentStore.list())
                        }
                    } else {
                        binding.searchRecentSection.isVisible = false
                        runSearch(q, immediate = false)
                    }
                }
            },
        )

        renderRecent(recentStore.list())
    }

    fun focusDefault(): Boolean =
        if (binding.searchBtnVoice.isVisible) binding.searchBtnVoice.requestFocus()
        else binding.searchInput.requestFocus()

    fun destroy() {
        voiceSearch.cancel()
        searchJob?.cancel()
        screenScope.cancel()
        binding.searchResultsGrid.adapter = null
        binding.searchRecentList.adapter = null
    }

    fun handleBack(): Boolean {
        if (voiceSearch.isListening) {
            voiceSearch.cancel()
            binding.searchStatus.text = ""
            return true
        }
        return false
    }

    private fun setQueryProgrammatically(text: String) {
        if (binding.searchRecentSection.hasFocus()) {
            binding.searchInput.requestFocus()
        }
        suppressWatcher = true
        binding.searchInput.setText(text)
        binding.searchInput.setSelection(text.length)
        binding.searchBtnClear.isVisible = text.isNotEmpty()
        binding.searchRecentSection.isVisible = false
        updateTypeFocusTargets()
        suppressWatcher = false
    }

    private fun updateTypeFocusTargets() {
        val recentVisible = binding.searchRecentSection.isVisible
        val downTarget = if (recentVisible) binding.searchRecentList.id else binding.searchResultsGrid.id
        binding.searchTypeAll.nextFocusDownId = downTarget
        binding.searchTypeMovies.nextFocusDownId = downTarget
        binding.searchTypeShows.nextFocusDownId = downTarget
        binding.searchTypeShows.nextFocusRightId = if (recentVisible) binding.searchClearRecent.id else binding.searchTypeShows.id
    }

    private fun startVoice() {
        if (voiceSearch.isListening) {
            voiceSearch.cancel()
            binding.searchStatus.text = ""
            return
        }
        binding.searchStatus.text = "Listening…"
        voiceSearch.start(
            object : TvVoiceSearch.Callback {
                override fun onVoiceListening(partialText: String?) {
                    binding.searchStatus.text = if (partialText != null) "Hearing: \"$partialText\"" else "Listening…"
                }

                override fun onVoiceResult(text: String) {
                    binding.searchStatus.text = ""
                    setQueryProgrammatically(text)
                    renderRecent(recentStore.add(text))
                    runSearch(text, immediate = true)
                }

                override fun onVoiceEnded(errorMessage: String?) {
                    binding.searchStatus.text = errorMessage.orEmpty()
                }
            },
        )
    }

    private fun selectType(type: MediaTypeFilter) {
        if (selectedType == type) return
        selectedType = type
        updateTypeButtons()
        val q = binding.searchInput.text?.toString()?.trim().orEmpty()
        if (q.length >= 2) runSearch(q, immediate = true)
    }

    private fun updateTypeButtons() {
        binding.searchTypeAll.isSelected = selectedType == MediaTypeFilter.ALL
        binding.searchTypeMovies.isSelected = selectedType == MediaTypeFilter.MOVIES
        binding.searchTypeShows.isSelected = selectedType == MediaTypeFilter.SHOWS
    }

    private fun focusFirstResult() {
        binding.searchResultsGrid.post {
            binding.searchResultsGrid.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                ?: binding.searchTypeAll.requestFocus()
        }
    }

    private fun runSearch(query: String, immediate: Boolean) {
        val key = "$query|${selectedType.apiParam}"
        lastQueryKey = key
        focusResultsOnFinish = immediate
        searchJob?.cancel()
        searchJob = screenScope.launch {
            if (!immediate) delay(350L)
            binding.searchLoading.isVisible = true
            binding.searchEmpty.isVisible = false
            binding.searchStatus.text = "Searching \"$query\"…"
            val res = suspendRunCatching {
                client.searchItems(userId, query, includeItemTypes = selectedType.apiParam)
            }
            binding.searchLoading.isVisible = false
            res.onSuccess { qr ->
                lastCompletedKey = key
                val shouldFocus = focusResultsOnFinish
                focusResultsOnFinish = false
                resultsAdapter.submitList(qr.items) {
                    if (shouldFocus && qr.items.isNotEmpty()) {
                        focusFirstResult()
                    }
                }
                if (qr.items.isEmpty()) {
                    binding.searchStatus.text = ""
                    binding.searchEmpty.isVisible = true
                    binding.searchEmpty.text = "No results for \"$query\"."
                    if (shouldFocus) focusDefault()
                } else {
                    binding.searchStatus.text = "${qr.items.size} results"
                    binding.searchEmpty.isVisible = false
                }
            }.onFailure { err ->
                focusResultsOnFinish = false
                binding.searchStatus.text = ""
                binding.searchEmpty.isVisible = true
                binding.searchEmpty.text = "Search failed: ${err.message ?: "Network error"}"
                if (immediate) focusDefault()
            }
        }
    }

    private fun renderRecent(items: List<String>) {
        val show = items.isNotEmpty() && binding.searchInput.text.isNullOrBlank()
        binding.searchRecentSection.isVisible = show
        updateTypeFocusTargets()
        recentAdapter.submitList(items)
    }

    private class RecentAdapter(
        private val onPick: (String) -> Unit,
    ) : ListAdapter<String, RecentAdapter.VH>(DIFF) {

        inner class VH(val binding: ItemSeasonPillBinding) : RecyclerView.ViewHolder(binding.root) {
            init {
                binding.seasonPill.setOnClickListener {
                    val pos = bindingAdapterPosition
                    if (pos != RecyclerView.NO_POSITION) onPick(getItem(pos))
                }
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            VH(ItemSeasonPillBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun onBindViewHolder(holder: VH, position: Int) {
            holder.binding.seasonPill.text = getItem(position)
        }

        private companion object {
            val DIFF = object : DiffUtil.ItemCallback<String>() {
                override fun areItemsTheSame(a: String, b: String) = a == b
                override fun areContentsTheSame(a: String, b: String) = a == b
            }
        }
    }

    companion object {
        private const val GRID_SPAN = 6
    }
}
