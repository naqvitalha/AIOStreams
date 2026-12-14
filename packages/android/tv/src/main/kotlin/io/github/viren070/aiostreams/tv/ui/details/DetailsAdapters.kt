package io.github.viren070.aiostreams.tv.ui.details

import android.view.KeyEvent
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
import io.github.viren070.aiostreams.tv.api.BaseItemPersonDto
import io.github.viren070.aiostreams.tv.api.JellyfinClient
import io.github.viren070.aiostreams.tv.databinding.ItemCastCardBinding
import io.github.viren070.aiostreams.tv.databinding.ItemEpisodeCardBinding
import io.github.viren070.aiostreams.tv.databinding.ItemPosterCardBinding
import io.github.viren070.aiostreams.tv.databinding.ItemSeasonPillBinding

private const val URL_UNSET = "\u0000"

class SeasonPillsAdapter(
    private val onSelect: (BaseItemDto) -> Unit,
) : ListAdapter<BaseItemDto, SeasonPillsAdapter.Holder>(ItemDiff) {

    private var selectedId: String? = null

    fun setSelectedSeason(seasonId: String?) {
        val prev = selectedId
        if (prev == seasonId) return
        selectedId = seasonId
        val prevIdx = currentList.indexOfFirst { it.id == prev }
        val nextIdx = currentList.indexOfFirst { it.id == seasonId }
        if (prevIdx >= 0) notifyItemChanged(prevIdx)
        if (nextIdx >= 0) notifyItemChanged(nextIdx)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemSeasonPillBinding.inflate(LayoutInflater.from(parent.context), parent, false), onSelect)

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = getItem(position)
        holder.bind(item, item.id == selectedId)
    }

    class Holder(
        private val binding: ItemSeasonPillBinding,
        private val onSelect: (BaseItemDto) -> Unit,
    ) : RecyclerView.ViewHolder(binding.root) {
        private var current: BaseItemDto? = null

        init {
            binding.seasonPill.setOnClickListener { current?.let(onSelect) }
        }

        fun bind(season: BaseItemDto, selected: Boolean) {
            current = season
            binding.seasonPill.text = season.name.ifBlank { "Season ${season.indexNumber ?: 1}" }
            binding.seasonPill.isSelected = selected
        }
    }
}

class EpisodeCardsAdapter(
    private val client: JellyfinClient,
    private val onFocused: (BaseItemDto) -> Unit,
    private val onClick: (BaseItemDto) -> Unit,
    private val onLongClick: (BaseItemDto, View) -> Unit = { ep, _ -> onClick(ep) },
) : ListAdapter<BaseItemDto, EpisodeCardsAdapter.Holder>(ItemDiff) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(
            ItemEpisodeCardBinding.inflate(LayoutInflater.from(parent.context), parent, false),
            client,
            onFocused,
            onClick,
            onLongClick,
        )

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(getItem(position))
    }

    override fun onViewRecycled(holder: Holder) {
        holder.recycle()
    }

    class Holder(
        private val binding: ItemEpisodeCardBinding,
        private val client: JellyfinClient,
        private val onFocused: (BaseItemDto) -> Unit,
        private val onClick: (BaseItemDto) -> Unit,
        private val onLongClick: (BaseItemDto, View) -> Unit,
    ) : RecyclerView.ViewHolder(binding.root) {
        private var current: BaseItemDto? = null
        private var loadedUrl: String? = URL_UNSET

        init {
            binding.episodeRoot.outlineProvider = null
            binding.episodeThumb.outlineProvider = ViewOutlineProvider.BACKGROUND
            binding.episodeThumb.clipToOutline = true
            binding.episodeProgressFill.pivotX = 0f

            binding.episodeRoot.setOnFocusChangeListener { v, hasFocus ->
                val scale = if (hasFocus) 1.04f else 1.0f
                v.animate().cancel()
                v.animate().scaleX(scale).scaleY(scale).setDuration(90L).start()
                v.translationZ = if (hasFocus) 2f else 0f
                if (hasFocus) current?.let(onFocused)
            }
            binding.episodeRoot.setOnClickListener { current?.let(onClick) }
            binding.episodeRoot.setOnLongClickListener { v ->
                val ep = current ?: return@setOnLongClickListener false
                onLongClick(ep, v)
                true
            }
            binding.episodeRoot.setOnKeyListener { v, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_MENU && event.action == KeyEvent.ACTION_UP) {
                    val ep = current ?: return@setOnKeyListener false
                    onLongClick(ep, v)
                    true
                } else {
                    false
                }
            }
        }

        fun bind(ep: BaseItemDto) {
            current = ep
            val num = ep.indexNumber?.let { if (it < 10) "E0$it" else "E$it" }
            binding.episodeTitle.text = listOfNotNull(num, ep.name.takeIf { it.isNotBlank() }).joinToString(" · ")
            binding.episodeMeta.text = listOfNotNull(ep.runtimeLabel, ep.remainingLabel).joinToString(" · ")
            binding.episodeOverview.text = ep.overview.orEmpty()
            binding.episodeWatched.visibility = if (ep.userData?.played == true) View.VISIBLE else View.GONE

            val progress = ep.progressFraction
            if (progress > 0f) {
                binding.episodeProgressFill.visibility = View.VISIBLE
                binding.episodeProgressFill.scaleX = progress
            } else {
                binding.episodeProgressFill.visibility = View.GONE
            }

            val url = ArtworkUrls.landscape(client, ep)
            if (url != loadedUrl) {
                loadedUrl = url
                if (url != null) {
                    binding.episodeThumb.load(url) {
                        size(ArtworkUrls.WIDE_CARD_MAX_WIDTH, 270)
                        scale(Scale.FILL)
                    }
                } else {
                    binding.episodeThumb.dispose()
                    binding.episodeThumb.setImageDrawable(null)
                }
            }
            val focused = binding.episodeRoot.hasFocus()
            binding.episodeRoot.animate().cancel()
            binding.episodeRoot.scaleX = if (focused) 1.04f else 1.0f
            binding.episodeRoot.scaleY = if (focused) 1.04f else 1.0f
            binding.episodeRoot.translationZ = if (focused) 2f else 0f
        }

        fun recycle() {
            current = null
            loadedUrl = URL_UNSET
            binding.episodeRoot.animate().cancel()
            binding.episodeRoot.scaleX = 1.0f
            binding.episodeRoot.scaleY = 1.0f
            binding.episodeRoot.translationZ = 0f
            binding.episodeThumb.dispose()
            binding.episodeThumb.setImageDrawable(null)
        }
    }
}

class CastAdapter : ListAdapter<BaseItemPersonDto, CastAdapter.Holder>(PersonDiff) {
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemCastCardBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(getItem(position))
    }

    class Holder(private val binding: ItemCastCardBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(person: BaseItemPersonDto) {
            binding.castName.text = person.name
            binding.castRole.text = person.role?.takeIf { it.isNotBlank() } ?: person.type.orEmpty()
        }
    }

    private object PersonDiff : DiffUtil.ItemCallback<BaseItemPersonDto>() {
        override fun areItemsTheSame(a: BaseItemPersonDto, b: BaseItemPersonDto): Boolean =
            a.id == b.id && a.name == b.name && a.role == b.role

        override fun areContentsTheSame(a: BaseItemPersonDto, b: BaseItemPersonDto): Boolean = a == b
    }
}

class RelatedPostersAdapter(
    private val client: JellyfinClient,
    private val onClick: (BaseItemDto) -> Unit,
) : ListAdapter<BaseItemDto, RelatedPostersAdapter.Holder>(ItemDiff) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemPosterCardBinding.inflate(LayoutInflater.from(parent.context), parent, false), client, onClick)

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(getItem(position))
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
            binding.cardProgressFill.visibility = View.GONE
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

private object ItemDiff : DiffUtil.ItemCallback<BaseItemDto>() {
    override fun areItemsTheSame(a: BaseItemDto, b: BaseItemDto): Boolean = a.id == b.id
    override fun areContentsTheSame(a: BaseItemDto, b: BaseItemDto): Boolean = a == b
}
