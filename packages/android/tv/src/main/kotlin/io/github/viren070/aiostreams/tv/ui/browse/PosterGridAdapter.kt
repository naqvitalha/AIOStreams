package io.github.viren070.aiostreams.tv.ui.browse

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import coil3.dispose
import coil3.load
import coil3.size.Scale
import io.github.viren070.aiostreams.tv.api.ArtworkUrls
import io.github.viren070.aiostreams.tv.api.BaseItemDto
import io.github.viren070.aiostreams.tv.api.JellyfinClient
import io.github.viren070.aiostreams.tv.databinding.ItemPosterCardBinding

/**
 * Reusable 6-column poster grid adapter shared by Search, Discover, and Favourites.
 * Reuses item_poster_card.xml with RGB_565 Coil posters, outline clipping, and pagination trigger.
 */
class PosterGridAdapter(
    private val client: JellyfinClient,
    private val onClick: (BaseItemDto) -> Unit,
    private val onEndReached: (() -> Unit)? = null,
) : ListAdapter<BaseItemDto, PosterGridAdapter.Holder>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemPosterCardBinding.inflate(LayoutInflater.from(parent.context), parent, false), client, onClick)

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(getItem(position))
        if (onEndReached != null && position >= itemCount - 15) {
            holder.itemView.post { onEndReached.invoke() }
        }
    }

    override fun onViewRecycled(holder: Holder) {
        holder.recycle()
    }

    class Holder(
        private val binding: ItemPosterCardBinding,
        private val client: JellyfinClient,
        private val onClick: (BaseItemDto) -> Unit,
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
            }
            binding.cardRoot.setOnClickListener { current?.let(onClick) }
        }

        fun bind(item: BaseItemDto) {
            current = item
            binding.cardRoot.animate().cancel()
            val focused = binding.cardRoot.hasFocus()
            val scale = if (focused) 1.06f else 1.0f
            binding.cardRoot.scaleX = scale
            binding.cardRoot.scaleY = scale
            binding.cardRoot.translationZ = if (focused) 2f else 0f
            binding.cardWatched.visibility = if (item.userData?.played == true) View.VISIBLE else View.GONE
            val progress = item.progressFraction
            if (progress > 0f) {
                binding.cardProgressFill.visibility = View.VISIBLE
                binding.cardProgressFill.scaleX = progress
            } else {
                binding.cardProgressFill.visibility = View.GONE
            }

            val url = ArtworkUrls.poster(client, item, ArtworkUrls.POSTER_MAX_WIDTH)
            if (url != loadedUrl) {
                loadedUrl = url
                if (url != null) {
                    binding.cardLabel.visibility = View.GONE
                    binding.cardPoster.load(url) {
                        size(ArtworkUrls.POSTER_MAX_WIDTH, 420)
                        scale(Scale.FILL)
                        listener(
                            onError = { _, _ ->
                                if (loadedUrl == url) {
                                    binding.cardLabel.text = item.displayTitle
                                    binding.cardLabel.visibility = View.VISIBLE
                                }
                            },
                        )
                    }
                } else {
                    binding.cardPoster.dispose()
                    binding.cardPoster.setImageDrawable(null)
                    binding.cardLabel.text = item.displayTitle
                    binding.cardLabel.visibility = View.VISIBLE
                }
            }
        }

        fun recycle() {
            current = null
            loadedUrl = URL_UNSET
            binding.cardPoster.dispose()
            binding.cardPoster.setImageDrawable(null)
            binding.cardRoot.animate().cancel()
            binding.cardRoot.scaleX = 1f
            binding.cardRoot.scaleY = 1f
            binding.cardRoot.translationZ = 0f
        }
    }

    private companion object {
        const val URL_UNSET = "__unset__"
        val DIFF = object : DiffUtil.ItemCallback<BaseItemDto>() {
            override fun areItemsTheSame(a: BaseItemDto, b: BaseItemDto) = a.id == b.id
            override fun areContentsTheSame(a: BaseItemDto, b: BaseItemDto) = a == b
        }
    }
}
