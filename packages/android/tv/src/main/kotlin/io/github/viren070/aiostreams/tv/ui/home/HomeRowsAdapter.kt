package io.github.viren070.aiostreams.tv.ui.home

import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import coil3.dispose
import coil3.load
import coil3.size.Scale
import io.github.viren070.aiostreams.tv.R
import io.github.viren070.aiostreams.tv.api.ArtworkUrls
import io.github.viren070.aiostreams.tv.api.BaseItemDto
import io.github.viren070.aiostreams.tv.api.JellyfinClient
import io.github.viren070.aiostreams.tv.data.HomeRow
import io.github.viren070.aiostreams.tv.data.HomeRowShape
import io.github.viren070.aiostreams.tv.databinding.ItemCatalogRowBinding
import io.github.viren070.aiostreams.tv.databinding.ItemPosterCardBinding
import io.github.viren070.aiostreams.tv.databinding.ItemWideCardBinding
import io.github.viren070.aiostreams.tv.ui.FocusMemory
import io.github.viren070.aiostreams.tv.ui.TvHorizontalLayoutManager

private const val TYPE_WIDE = 0
private const val TYPE_POSTER = 1
private const val TYPE_LOADING = 2
private const val URL_UNSET = "\u0000"
private const val LOADING_SENTINEL_ID = "__loading_more__"
private val LOADING_SENTINEL = BaseItemDto(id = LOADING_SENTINEL_ID)

class HomeRowsAdapter(
    private val client: JellyfinClient,
    private val focusMemory: FocusMemory,
    private val onRowBound: (visibleIndex: Int, row: HomeRow) -> Unit,
    private val onLoadMore: (HomeRow) -> Unit,
    private val onItemFocused: (rowId: String, item: BaseItemDto) -> Unit,
    private val onItemClicked: (item: BaseItemDto) -> Unit,
    private val onItemMenu: (rowId: String, item: BaseItemDto, anchor: View) -> Unit,
) : ListAdapter<HomeRow, HomeRowsAdapter.RowHolder>(RowDiff) {

    /** Shared across all horizontal rows so vertical scrolling reuses cards without inflation. */
    private val sharedCardPool = RecyclerView.RecycledViewPool().apply {
        setMaxRecycledViews(TYPE_WIDE, 8)
        setMaxRecycledViews(TYPE_POSTER, 16)
    }

    fun clearPool() {
        sharedCardPool.clear()
    }

    override fun getItemViewType(position: Int): Int =
        if (getItem(position).shape == HomeRowShape.WIDE) TYPE_WIDE else TYPE_POSTER

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowHolder {
        val shape = if (viewType == TYPE_WIDE) HomeRowShape.WIDE else HomeRowShape.POSTER
        val binding = ItemCatalogRowBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        val density = parent.resources.displayMetrics.density
        val rowHeightDp = if (shape == HomeRowShape.WIDE) 186 else 208
        binding.rowCards.layoutParams = binding.rowCards.layoutParams.apply {
            height = (rowHeightDp * density).toInt()
        }
        binding.rowCards.apply {
            layoutManager = TvHorizontalLayoutManager(parent.context, allowLeftEscapeAtStart = true).apply {
                initialPrefetchItemCount = 6
            }
            setRecycledViewPool(sharedCardPool)
            setHasFixedSize(true)
            itemAnimator = null
            overScrollMode = View.OVER_SCROLL_NEVER
            isNestedScrollingEnabled = false
        }
        return RowHolder(
            binding = binding,
            shape = shape,
            client = client,
            focusMemory = focusMemory,
            onLoadMore = onLoadMore,
            onItemFocused = onItemFocused,
            onItemClicked = onItemClicked,
            onItemMenu = onItemMenu,
        )
    }

    override fun onBindViewHolder(holder: RowHolder, position: Int) {
        val row = getItem(position)
        holder.bind(row)
        onRowBound(position, row)
    }

    class RowHolder(
        private val binding: ItemCatalogRowBinding,
        shape: HomeRowShape,
        client: JellyfinClient,
        private val focusMemory: FocusMemory,
        private val onLoadMore: (HomeRow) -> Unit,
        private val onItemFocused: (rowId: String, item: BaseItemDto) -> Unit,
        private val onItemClicked: (item: BaseItemDto) -> Unit,
        private val onItemMenu: (rowId: String, item: BaseItemDto, anchor: View) -> Unit,
    ) : RecyclerView.ViewHolder(binding.root) {

        private var boundRow: HomeRow? = null
        private val cardsAdapter = HomeCardsAdapter(
            shape = shape,
            client = client,
            onFocused = { pos, item ->
                val row = boundRow ?: return@HomeCardsAdapter
                focusMemory.record(row.id, pos)
                onItemFocused(row.id, item)
                if (row.canLoadMore && pos >= row.items.size - 10) {
                    onLoadMore(row)
                }
            },
            onClicked = onItemClicked,
            onMenu = { item, anchor ->
                val row = boundRow ?: return@HomeCardsAdapter
                onItemMenu(row.id, item, anchor)
            },
        )

        init {
            binding.rowCards.adapter = cardsAdapter
        }

        fun bind(row: HomeRow) {
            val prev = boundRow
            val sameRow = prev != null && prev.id == row.id
            boundRow = row
            binding.rowTitle.text = row.title
            val badge = row.label?.takeIf { !row.title.contains(it, ignoreCase = true) }
            binding.rowLabel.visibility = if (badge != null) View.VISIBLE else View.GONE
            if (badge != null) binding.rowLabel.text = badge
            val listWithLoader = if (row.loadingMore) row.items + LOADING_SENTINEL else row.items
            if (!sameRow) {
                cardsAdapter.replaceAll(listWithLoader)
                val saved = if (row.items.isNotEmpty()) focusMemory.positionFor(row.id, row.items.size) else 0
                (binding.rowCards.layoutManager as? LinearLayoutManager)
                    ?.scrollToPositionWithOffset(saved, 0)
            } else if (prev.items != row.items || prev.loadingMore != row.loadingMore) {
                cardsAdapter.updateSameRow(listWithLoader)
            }
        }
    }

    private object RowDiff : DiffUtil.ItemCallback<HomeRow>() {
        override fun areItemsTheSame(a: HomeRow, b: HomeRow): Boolean = a.id == b.id
        override fun areContentsTheSame(a: HomeRow, b: HomeRow): Boolean =
            a.title == b.title &&
                a.label == b.label &&
                a.shape == b.shape &&
                a.loading == b.loading &&
                a.loadingMore == b.loadingMore &&
                a.loadedOnce == b.loadedOnce &&
                a.totalCount == b.totalCount &&
                a.items == b.items
    }
}

private class HomeCardsAdapter(
    private val shape: HomeRowShape,
    private val client: JellyfinClient,
    private val onFocused: (position: Int, item: BaseItemDto) -> Unit,
    private val onClicked: (item: BaseItemDto) -> Unit,
    private val onMenu: (item: BaseItemDto, anchor: View) -> Unit,
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private var items: List<BaseItemDto> = emptyList()

    override fun getItemCount(): Int = items.size

    @android.annotation.SuppressLint("NotifyDataSetChanged")
    fun replaceAll(newItems: List<BaseItemDto>) {
        items = newItems
        notifyDataSetChanged()
    }

    @android.annotation.SuppressLint("NotifyDataSetChanged")
    fun updateSameRow(newItems: List<BaseItemDto>) {
        val old = items
        items = newItems
        // Fast path: appending items or toggling the trailing loading sentinel without touching visible cards.
        val commonPrefix = minOf(old.size, newItems.size)
        var prefixMatches = true
        for (i in 0 until commonPrefix) {
            if (old[i] != newItems[i]) {
                prefixMatches = false
                break
            }
        }
        when {
            prefixMatches && newItems.size > old.size -> notifyItemRangeInserted(old.size, newItems.size - old.size)
            prefixMatches && newItems.size < old.size -> notifyItemRangeRemoved(newItems.size, old.size - newItems.size)
            // Loader replaced by appended items: old ended with LOADING_SENTINEL at old.lastIndex.
            old.isNotEmpty() && old.last().id == LOADING_SENTINEL_ID && newItems.size >= old.size - 1 -> {
                val base = old.size - 1
                var baseMatches = true
                for (i in 0 until base) {
                    if (old[i] != newItems[i]) {
                        baseMatches = false
                        break
                    }
                }
                if (baseMatches) {
                    notifyItemRemoved(base)
                    if (newItems.size > base) notifyItemRangeInserted(base, newItems.size - base)
                } else {
                    notifyDataSetChanged()
                }
            }
            else -> notifyDataSetChanged()
        }
    }

    override fun getItemViewType(position: Int): Int = when {
        items[position].id == LOADING_SENTINEL_ID -> TYPE_LOADING
        shape == HomeRowShape.WIDE -> TYPE_WIDE
        else -> TYPE_POSTER
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            TYPE_LOADING -> LoadingHolder(inflater.inflate(R.layout.item_loading_card, parent, false))
            TYPE_WIDE -> WideHolder(ItemWideCardBinding.inflate(inflater, parent, false), client, onFocused, onClicked, onMenu)
            else -> PosterHolder(ItemPosterCardBinding.inflate(inflater, parent, false), client, onFocused, onClicked, onMenu)
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        if (holder is LoadingHolder) return
        val item = items[position]
        when (holder) {
            is WideHolder -> holder.bind(item)
            is PosterHolder -> holder.bind(item)
        }
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        when (holder) {
            is WideHolder -> holder.recycle()
            is PosterHolder -> holder.recycle()
        }
    }

    private class LoadingHolder(view: View) : RecyclerView.ViewHolder(view)

    private class WideHolder(
        private val binding: ItemWideCardBinding,
        private val client: JellyfinClient,
        private val onFocused: (Int, BaseItemDto) -> Unit,
        private val onClicked: (BaseItemDto) -> Unit,
        private val onMenu: (BaseItemDto, View) -> Unit,
    ) : RecyclerView.ViewHolder(binding.root) {
        private var current: BaseItemDto? = null
        private var loadedUrl: String? = URL_UNSET

        init {
            binding.wideCardRoot.outlineProvider = null
            binding.wideThumb.outlineProvider = ViewOutlineProvider.BACKGROUND
            binding.wideThumb.clipToOutline = true
            binding.wideProgressFill.pivotX = 0f

            binding.wideCardRoot.setOnFocusChangeListener { v, hasFocus ->
                val scale = if (hasFocus) 1.05f else 1.0f
                v.animate().cancel()
                v.animate().scaleX(scale).scaleY(scale).setDuration(90L).start()
                v.translationZ = if (hasFocus) 2f else 0f
                if (hasFocus) {
                    val pos = bindingAdapterPosition
                    val item = current
                    if (pos != RecyclerView.NO_POSITION && item != null) onFocused(pos, item)
                }
            }
            binding.wideCardRoot.setOnClickListener { current?.let(onClicked) }
            binding.wideCardRoot.setOnLongClickListener { v ->
                current?.let { onMenu(it, v) }
                true
            }
            binding.wideCardRoot.setOnKeyListener { v, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_MENU && event.action == KeyEvent.ACTION_UP) {
                    current?.let { onMenu(it, v) }
                    true
                } else {
                    false
                }
            }
        }

        fun bind(item: BaseItemDto) {
            current = item
            binding.wideTitle.text = item.displayTitle
            val rem = item.remainingLabel
            val sub = item.episodeSubtitle
            binding.wideSubtitle.text = when {
                sub != null && rem != null -> "$sub · $rem"
                rem != null -> rem
                else -> sub.orEmpty()
            }
            val progress = item.progressFraction
            if (progress > 0f) {
                binding.wideProgressTrack.visibility = View.VISIBLE
                binding.wideProgressFill.visibility = View.VISIBLE
                binding.wideProgressFill.scaleX = progress
            } else {
                binding.wideProgressTrack.visibility = View.GONE
                binding.wideProgressFill.visibility = View.GONE
            }

            val url = ArtworkUrls.landscape(client, item)
            if (url != loadedUrl) {
                loadedUrl = url
                if (url != null) {
                    binding.wideThumb.load(url) {
                        size(ArtworkUrls.WIDE_CARD_MAX_WIDTH, 270)
                        scale(Scale.FILL)
                    }
                } else {
                    binding.wideThumb.dispose()
                    binding.wideThumb.setImageDrawable(null)
                }
            }
            val focused = binding.wideCardRoot.hasFocus()
            binding.wideCardRoot.animate().cancel()
            binding.wideCardRoot.scaleX = if (focused) 1.05f else 1.0f
            binding.wideCardRoot.scaleY = if (focused) 1.05f else 1.0f
            binding.wideCardRoot.translationZ = if (focused) 2f else 0f
        }

        fun recycle() {
            current = null
            loadedUrl = URL_UNSET
            binding.wideCardRoot.animate().cancel()
            binding.wideCardRoot.scaleX = 1.0f
            binding.wideCardRoot.scaleY = 1.0f
            binding.wideCardRoot.translationZ = 0f
            binding.wideThumb.dispose()
            binding.wideThumb.setImageDrawable(null)
        }
    }

    private class PosterHolder(
        private val binding: ItemPosterCardBinding,
        private val client: JellyfinClient,
        private val onFocused: (Int, BaseItemDto) -> Unit,
        private val onClicked: (BaseItemDto) -> Unit,
        private val onMenu: (BaseItemDto, View) -> Unit,
    ) : RecyclerView.ViewHolder(binding.root) {
        private var current: BaseItemDto? = null
        private var loadedUrl: String? = URL_UNSET

        init {
            binding.cardRoot.outlineProvider = null
            binding.cardPoster.outlineProvider = ViewOutlineProvider.BACKGROUND
            binding.cardPoster.clipToOutline = true
            binding.cardProgressFill.pivotX = 0f

            binding.cardRoot.setOnFocusChangeListener { v, hasFocus ->
                val scale = if (hasFocus) 1.06f else 1.0f
                v.animate().cancel()
                v.animate().scaleX(scale).scaleY(scale).setDuration(90L).start()
                v.translationZ = if (hasFocus) 2f else 0f
                if (hasFocus) {
                    val pos = bindingAdapterPosition
                    val item = current
                    if (pos != RecyclerView.NO_POSITION && item != null) onFocused(pos, item)
                }
            }
            binding.cardRoot.setOnClickListener { current?.let(onClicked) }
            binding.cardRoot.setOnLongClickListener { v ->
                current?.let { onMenu(it, v) }
                true
            }
            binding.cardRoot.setOnKeyListener { v, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_MENU && event.action == KeyEvent.ACTION_UP) {
                    current?.let { onMenu(it, v) }
                    true
                } else {
                    false
                }
            }
        }

        fun bind(item: BaseItemDto) {
            current = item
            val url = ArtworkUrls.poster(client, item)
            if (url != loadedUrl) {
                loadedUrl = url
                if (url != null) {
                    binding.cardLabel.visibility = View.GONE
                    binding.cardPoster.load(url) {
                        size(ArtworkUrls.POSTER_MAX_WIDTH, 420)
                        scale(Scale.FILL)
                    }
                } else {
                    binding.cardPoster.dispose()
                    binding.cardPoster.setImageDrawable(null)
                    binding.cardLabel.text = item.displayTitle
                    binding.cardLabel.visibility = View.VISIBLE
                }
            } else if (url == null) {
                binding.cardLabel.text = item.displayTitle
                binding.cardLabel.visibility = View.VISIBLE
            }
            binding.cardWatched.visibility = if (item.userData?.played == true) View.VISIBLE else View.GONE
            val progress = item.progressFraction
            if (progress > 0f) {
                binding.cardProgressFill.visibility = View.VISIBLE
                binding.cardProgressFill.scaleX = progress
            } else {
                binding.cardProgressFill.visibility = View.GONE
            }
            val focused = binding.cardRoot.hasFocus()
            binding.cardRoot.animate().cancel()
            binding.cardRoot.scaleX = if (focused) 1.06f else 1.0f
            binding.cardRoot.scaleY = if (focused) 1.06f else 1.0f
            binding.cardRoot.translationZ = if (focused) 2f else 0f
        }

        fun recycle() {
            current = null
            loadedUrl = URL_UNSET
            binding.cardRoot.animate().cancel()
            binding.cardRoot.scaleX = 1.0f
            binding.cardRoot.scaleY = 1.0f
            binding.cardRoot.translationZ = 0f
            binding.cardPoster.dispose()
            binding.cardPoster.setImageDrawable(null)
        }
    }
}
