package io.github.viren070.aiostreams.tv.ui

import android.content.res.ColorStateList
import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import io.github.viren070.aiostreams.tv.databinding.ItemCatalogRowBinding
import io.github.viren070.aiostreams.tv.databinding.ItemPosterCardBinding

data class PosterCardModel(
    val id: String,
    val title: String,
    val meta: String,
    val overview: String,
    val accentColor: Int,
)

data class CatalogRowModel(
    val id: String,
    val title: String,
    val items: List<PosterCardModel>,
)

class CatalogRowsAdapter(
    private val focusMemory: FocusMemory,
    private val onCardFocused: (rowId: String, card: PosterCardModel) -> Unit,
    private val onCardClicked: (card: PosterCardModel) -> Unit,
) : ListAdapter<CatalogRowModel, CatalogRowsAdapter.RowHolder>(RowDiff) {

    /** Shared across all horizontal rows so vertical scrolling reuses cards without inflation. */
    private val sharedCardPool = RecyclerView.RecycledViewPool().apply {
        setMaxRecycledViews(0, 28)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowHolder {
        val binding = ItemCatalogRowBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        binding.rowCards.apply {
            layoutManager = LinearLayoutManager(parent.context, RecyclerView.HORIZONTAL, false).apply {
                initialPrefetchItemCount = 6
            }
            setRecycledViewPool(sharedCardPool)
            setHasFixedSize(true)
            itemAnimator = null
            overScrollMode = View.OVER_SCROLL_NEVER
            isNestedScrollingEnabled = false
        }
        return RowHolder(binding, focusMemory, onCardFocused, onCardClicked)
    }

    override fun onBindViewHolder(holder: RowHolder, position: Int) {
        holder.bind(getItem(position))
    }

    class RowHolder(
        private val binding: ItemCatalogRowBinding,
        private val focusMemory: FocusMemory,
        private val onCardFocused: (rowId: String, card: PosterCardModel) -> Unit,
        private val onCardClicked: (card: PosterCardModel) -> Unit,
    ) : RecyclerView.ViewHolder(binding.root) {

        private var currentRowId: String = ""
        private var currentItems: List<PosterCardModel> = emptyList()
        private val cardsAdapter = PosterCardsAdapter(
            onFocused = { pos, card ->
                focusMemory.record(currentRowId, pos)
                onCardFocused(currentRowId, card)
            },
            onClicked = onCardClicked,
        )

        init {
            binding.rowCards.adapter = cardsAdapter
        }

        fun bind(row: CatalogRowModel) {
            val sameRow = currentRowId == row.id
            currentRowId = row.id
            binding.rowTitle.text = row.title
            if (!sameRow || currentItems != row.items) {
                currentItems = row.items
                cardsAdapter.submitList(row.items)
            }
            if (!sameRow) {
                val saved = focusMemory.positionFor(row.id, row.items.size)
                (binding.rowCards.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(saved, 0)
            }
        }
    }

    private object RowDiff : DiffUtil.ItemCallback<CatalogRowModel>() {
        override fun areItemsTheSame(oldItem: CatalogRowModel, newItem: CatalogRowModel): Boolean =
            oldItem.id == newItem.id

        override fun areContentsTheSame(oldItem: CatalogRowModel, newItem: CatalogRowModel): Boolean =
            oldItem == newItem
    }
}

private class PosterCardsAdapter(
    private val onFocused: (position: Int, card: PosterCardModel) -> Unit,
    private val onClicked: (card: PosterCardModel) -> Unit,
) : ListAdapter<PosterCardModel, PosterCardsAdapter.CardHolder>(CardDiff) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CardHolder {
        val binding = ItemPosterCardBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return CardHolder(binding, onFocused, onClicked)
    }

    override fun onBindViewHolder(holder: CardHolder, position: Int) {
        holder.bind(getItem(position))
    }

    override fun onViewRecycled(holder: CardHolder) {
        holder.resetForRecycle()
    }

    class CardHolder(
        private val binding: ItemPosterCardBinding,
        private val onFocused: (position: Int, card: PosterCardModel) -> Unit,
        private val onClicked: (card: PosterCardModel) -> Unit,
    ) : RecyclerView.ViewHolder(binding.root) {

        private var boundCard: PosterCardModel? = null

        init {
            // Keep Z-ordering on focus without triggering GPU shadow tessellation.
            binding.cardRoot.outlineProvider = null
            // Clip real Coil bitmaps to the 8dp rounded background shape without software transformations.
            binding.cardPoster.outlineProvider = ViewOutlineProvider.BACKGROUND
            binding.cardPoster.clipToOutline = true

            binding.cardRoot.setOnFocusChangeListener { v, hasFocus ->
                val scale = if (hasFocus) 1.06f else 1.0f
                v.animate().cancel()
                v.animate().scaleX(scale).scaleY(scale).setDuration(90L).start()
                v.translationZ = if (hasFocus) 2f else 0f
                if (hasFocus) {
                    val pos = bindingAdapterPosition
                    val card = boundCard
                    if (pos != RecyclerView.NO_POSITION && card != null) {
                        onFocused(pos, card)
                    }
                }
            }
            binding.cardRoot.setOnClickListener {
                boundCard?.let(onClicked)
            }
        }

        fun bind(card: PosterCardModel) {
            boundCard = card
            binding.cardLabel.text = card.title
            binding.cardPoster.backgroundTintList = ColorStateList.valueOf(card.accentColor)
            val hasFocus = binding.cardRoot.hasFocus()
            binding.cardRoot.animate().cancel()
            binding.cardRoot.scaleX = if (hasFocus) 1.06f else 1.0f
            binding.cardRoot.scaleY = if (hasFocus) 1.06f else 1.0f
            binding.cardRoot.translationZ = if (hasFocus) 2f else 0f
        }

        fun resetForRecycle() {
            binding.cardRoot.animate().cancel()
            binding.cardRoot.scaleX = 1.0f
            binding.cardRoot.scaleY = 1.0f
            binding.cardRoot.translationZ = 0f
            binding.cardPoster.setImageDrawable(null)
        }
    }

    private object CardDiff : DiffUtil.ItemCallback<PosterCardModel>() {
        override fun areItemsTheSame(oldItem: PosterCardModel, newItem: PosterCardModel): Boolean =
            oldItem.id == newItem.id

        override fun areContentsTheSame(oldItem: PosterCardModel, newItem: PosterCardModel): Boolean =
            oldItem == newItem
    }
}

object SampleCatalogs {
    private val palette = intArrayOf(
        Color.rgb(42, 61, 102),
        Color.rgb(92, 52, 74),
        Color.rgb(44, 88, 78),
        Color.rgb(104, 72, 42),
        Color.rgb(66, 56, 104),
        Color.rgb(48, 78, 98),
    )

    fun build(): List<CatalogRowModel> {
        val titles = listOf(
            "Continue Watching",
            "Trending Movies",
            "Popular Series",
            "Top Rated Sci-Fi",
            "Recently Added",
        )
        return titles.mapIndexed { rowIdx, rowTitle ->
            val items = List(20) { cardIdx ->
                val color = palette[(rowIdx * 3 + cardIdx) % palette.size]
                val tenths = 72 + (cardIdx % 25)
                val rating = "${tenths / 10}.${tenths % 10}"
                PosterCardModel(
                    id = "row-$rowIdx-card-$cardIdx",
                    title = "$rowTitle #${cardIdx + 1}",
                    meta = "${2020 + (cardIdx % 7)}  ·  ★ $rating  ·  4K HDR",
                    overview = "Native Android Views benchmark card in $rowTitle. Scroll quickly across rows with your Fire TV remote to verify 60fps focus movement and low memory usage.",
                    accentColor = color,
                )
            }
            CatalogRowModel(id = "row-$rowIdx", title = rowTitle, items = items)
        }
    }
}
