package io.github.viren070.aiostreams.tv.api

import java.net.URLEncoder

/** Allocation-light, size-capped Jellyfin/AIOStreams artwork URL builder for 1.63 GB Fire TV Sticks. */
object ArtworkUrls {
    const val POSTER_MAX_WIDTH = 280
    const val WIDE_CARD_MAX_WIDTH = 480
    const val BACKDROP_MAX_WIDTH = 800
    const val LOGO_MAX_WIDTH = 400
    private const val QUALITY = 85

    private fun encodeSegment(raw: String): String {
        for (i in raw.indices) {
            val c = raw[i]
            val safe = (c in 'a'..'z') || (c in 'A'..'Z') || (c in '0'..'9') || c == '-' || c == '_' || c == '.'
            if (!safe) return URLEncoder.encode(raw, "UTF-8").replace("+", "%20")
        }
        return raw
    }

    private fun image(
        client: JellyfinClient,
        itemId: String?,
        type: String,
        tag: String?,
        maxWidth: Int,
    ): String? {
        if (itemId.isNullOrBlank() || tag.isNullOrBlank()) return null
        val id = encodeSegment(itemId)
        val encodedTag = encodeSegment(tag)
        val suffix = if (type == "Backdrop") "Backdrop/0" else type
        return "${client.trimmedBase}/Items/$id/Images/$suffix?tag=$encodedTag&maxWidth=$maxWidth&quality=$QUALITY"
    }

    fun poster(client: JellyfinClient, item: BaseItemDto, maxWidth: Int = POSTER_MAX_WIDTH): String? {
        if (item.type == "Episode") {
            return image(client, item.seriesId, "Primary", item.seriesPrimaryImageTag, maxWidth)
                ?: image(client, item.id, "Primary", item.imageTags["Primary"], maxWidth)
        }
        return image(client, item.id, "Primary", item.imageTags["Primary"], maxWidth)
    }

    fun landscape(client: JellyfinClient, item: BaseItemDto, maxWidth: Int = WIDE_CARD_MAX_WIDTH): String? {
        return if (item.type == "Episode") {
            image(client, item.id, "Primary", item.imageTags["Primary"], maxWidth)
                ?: image(client, item.parentThumbItemId, "Thumb", item.parentThumbImageTag, maxWidth)
                ?: backdrop(client, item, maxWidth)
                ?: poster(client, item, maxWidth)
        } else {
            image(client, item.id, "Thumb", item.imageTags["Thumb"], maxWidth)
                ?: backdrop(client, item, maxWidth)
                ?: poster(client, item, maxWidth)
        }
    }

    fun backdrop(client: JellyfinClient, item: BaseItemDto, maxWidth: Int = BACKDROP_MAX_WIDTH): String? {
        val ownTag = item.backdropImageTags.firstOrNull()
        if (!ownTag.isNullOrBlank()) {
            return image(client, item.id, "Backdrop", ownTag, maxWidth)
        }
        val parentTag = item.parentBackdropImageTags.firstOrNull()
        if (!parentTag.isNullOrBlank()) {
            return image(client, item.parentBackdropItemId ?: item.seriesId, "Backdrop", parentTag, maxWidth)
        }
        return image(client, item.id, "Thumb", item.imageTags["Thumb"], maxWidth)
            ?: image(client, item.parentThumbItemId, "Thumb", item.parentThumbImageTag, maxWidth)
    }

    fun logo(client: JellyfinClient, item: BaseItemDto, maxWidth: Int = LOGO_MAX_WIDTH): String? {
        val own = item.imageTags["Logo"]
        if (!own.isNullOrBlank()) return image(client, item.id, "Logo", own, maxWidth)
        val parentTag = item.parentLogoImageTag
        if (!parentTag.isNullOrBlank()) {
            return image(client, item.parentLogoItemId ?: item.seriesId, "Logo", parentTag, maxWidth)
        }
        return null
    }
}
