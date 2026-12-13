package io.github.viren070.aiostreams.tv.api

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class BaseItemQueryResult(
    @SerialName("Items") val items: List<BaseItemDto> = emptyList(),
    @SerialName("TotalRecordCount") val totalRecordCount: Int = 0,
)

@Serializable
data class UserItemDataDto(
    @SerialName("PlaybackPositionTicks") val playbackPositionTicks: Long = 0L,
    @SerialName("PlayedPercentage") val playedPercentage: Double? = null,
    @SerialName("Played") val played: Boolean = false,
    @SerialName("IsFavorite") val isFavorite: Boolean = false,
    @SerialName("UnplayedItemCount") val unplayedItemCount: Int? = null,
    @SerialName("LastPlayedDate") val lastPlayedDate: String? = null,
)

@Serializable
data class ItemAiostreamsExt(
    val showWatchedAt: String? = null,
    val genreRequired: Boolean = false,
)

@Serializable
data class BaseItemDto(
    @SerialName("Id") val id: String = "",
    @SerialName("Name") val name: String = "",
    @SerialName("Type") val type: String = "",
    @SerialName("CollectionType") val collectionType: String? = null,
    @SerialName("SeriesId") val seriesId: String? = null,
    @SerialName("SeriesName") val seriesName: String? = null,
    @SerialName("SeasonId") val seasonId: String? = null,
    @SerialName("ParentIndexNumber") val parentIndexNumber: Int? = null,
    @SerialName("IndexNumber") val indexNumber: Int? = null,
    @SerialName("ProductionYear") val productionYear: Int? = null,
    @SerialName("Overview") val overview: String? = null,
    @SerialName("OfficialRating") val officialRating: String? = null,
    @SerialName("CommunityRating") val communityRating: Float? = null,
    @SerialName("RunTimeTicks") val runTimeTicks: Long? = null,
    @SerialName("Genres") val genres: List<String> = emptyList(),
    @SerialName("PremiereDate") val premiereDate: String? = null,
    @SerialName("Taglines") val taglines: List<String> = emptyList(),
    @SerialName("People") val people: List<BaseItemPersonDto> = emptyList(),
    @SerialName("Chapters") val chapters: List<ChapterInfoDto> = emptyList(),
    @SerialName("PrimaryImageAspectRatio") val primaryImageAspectRatio: Double? = null,
    @SerialName("ImageTags") val imageTags: Map<String, String> = emptyMap(),
    @SerialName("BackdropImageTags") val backdropImageTags: List<String> = emptyList(),
    @SerialName("ParentBackdropItemId") val parentBackdropItemId: String? = null,
    @SerialName("ParentBackdropImageTags") val parentBackdropImageTags: List<String> = emptyList(),
    @SerialName("ParentLogoItemId") val parentLogoItemId: String? = null,
    @SerialName("ParentLogoImageTag") val parentLogoImageTag: String? = null,
    @SerialName("SeriesPrimaryImageTag") val seriesPrimaryImageTag: String? = null,
    @SerialName("ParentThumbItemId") val parentThumbItemId: String? = null,
    @SerialName("ParentThumbImageTag") val parentThumbImageTag: String? = null,
    @SerialName("UserData") val userData: UserItemDataDto? = null,
    val aiostreams: ItemAiostreamsExt? = null,
) {
    val displayTitle: String
        get() = if (type == "Episode" && !seriesName.isNullOrBlank()) seriesName else name

    val episodeSubtitle: String?
        get() {
            if (type != "Episode") return productionYear?.toString()
            val s = parentIndexNumber
            val e = indexNumber
            val code = if (s != null && e != null) {
                val sPad = if (s < 10) "0$s" else "$s"
                val ePad = if (e < 10) "0$e" else "$e"
                "S${sPad}E$ePad"
            } else {
                null
            }
            return listOfNotNull(code, name.takeIf { it.isNotBlank() }).joinToString(" · ").ifEmpty { null }
        }

    val progressFraction: Float
        get() {
            val pct = userData?.playedPercentage
            if (pct != null && pct > 0.0) {
                return (pct / 100.0).toFloat().coerceIn(0f, 1f)
            }
            val pos = userData?.playbackPositionTicks ?: 0L
            val dur = runTimeTicks ?: 0L
            if (pos <= 0L || dur <= 0L) return 0f
            return (pos.toDouble() / dur.toDouble()).toFloat().coerceIn(0f, 1f)
        }

    val remainingLabel: String?
        get() {
            val pos = userData?.playbackPositionTicks ?: 0L
            val dur = runTimeTicks ?: 0L
            if (pos <= 0L || dur <= pos) return null
            val mins = ((dur - pos) / 600_000_000L).toInt().coerceAtLeast(1)
            val h = mins / 60
            val m = mins % 60
            return if (h > 0) "${h}h ${m}m left" else "${m}m left"
        }

    val runtimeLabel: String?
        get() {
            val dur = runTimeTicks ?: return null
            val totalMin = (dur / 600_000_000L).toInt()
            if (totalMin <= 0) return null
            val h = totalMin / 60
            val m = totalMin % 60
            return if (h > 0) "${h}h ${m}m" else "${m}m"
        }
}

@Serializable
data class ClearResumeBody(
    @SerialName("PlaybackPositionTicks") val playbackPositionTicks: Long = 0L,
)
