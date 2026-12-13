package io.github.viren070.aiostreams.tv.api

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class BaseItemPersonDto(
    @SerialName("Id") val id: String = "",
    @SerialName("Name") val name: String = "",
    @SerialName("Role") val role: String? = null,
    @SerialName("Type") val type: String? = null,
    @SerialName("PrimaryImageTag") val primaryImageTag: String? = null,
)

@Serializable
data class ChapterInfoDto(
    @SerialName("StartPositionTicks") val startPositionTicks: Long = 0L,
    @SerialName("Name") val name: String? = null,
)

@Serializable
data class MediaStreamDto(
    @SerialName("Index") val index: Int = -1,
    @SerialName("Type") val type: String = "",
    @SerialName("Codec") val codec: String? = null,
    @SerialName("Language") val language: String? = null,
    @SerialName("DisplayTitle") val displayTitle: String? = null,
    @SerialName("Title") val title: String? = null,
    @SerialName("IsExternal") val isExternal: Boolean = false,
    @SerialName("IsDefault") val isDefault: Boolean = false,
    @SerialName("IsForced") val isForced: Boolean = false,
    @SerialName("IsHearingImpaired") val isHearingImpaired: Boolean = false,
    @SerialName("DeliveryMethod") val deliveryMethod: String? = null,
    @SerialName("DeliveryUrl") val deliveryUrl: String? = null,
    @SerialName("Channels") val channels: Int? = null,
)

@Serializable
data class SourceAiostreamsExt(
    val id: String? = null,
    val name: String? = null,
    val description: String? = null,
    val filename: String? = null,
    val folderName: String? = null,
    val resolution: String? = null,
    val quality: String? = null,
    val encode: String? = null,
    val size: Long? = null,
    val bingeGroup: String? = null,
    val release: String? = null,
    val service: String? = null,
    val addon: String? = null,
    val indexer: String? = null,
    val releaseGroup: String? = null,
    val cached: Boolean? = null,
    val visualTags: List<String> = emptyList(),
    val audioTags: List<String> = emptyList(),
    val audioChannels: List<String> = emptyList(),
    val languages: List<String> = emptyList(),
    val editions: List<String> = emptyList(),
    val seMatched: List<String> = emptyList(),
    val rseMatched: List<String> = emptyList(),
    val regexMatched: List<String> = emptyList(),
    val rankedRegexMatched: List<String> = emptyList(),
    val seadex: String? = null,
    val proxied: Boolean? = null,
    val type: String? = null,
    val index: Int? = null,
    val externalUrl: String? = null,
    val ytId: String? = null,
)

@Serializable
data class MediaSourceDto(
    @SerialName("Id") val id: String = "",
    @SerialName("Type") val type: String? = null,
    @SerialName("Name") val name: String? = null,
    @SerialName("Path") val path: String? = null,
    @SerialName("RunTimeTicks") val runTimeTicks: Long? = null,
    @SerialName("Size") val size: Long? = null,
    @SerialName("SupportsDirectPlay") val supportsDirectPlay: Boolean = true,
    @SerialName("SupportsDirectStream") val supportsDirectStream: Boolean = true,
    @SerialName("SupportsTranscoding") val supportsTranscoding: Boolean = false,
    @SerialName("DefaultAudioStreamIndex") val defaultAudioStreamIndex: Int? = null,
    @SerialName("RequiredHttpHeaders") val requiredHttpHeaders: Map<String, String> = emptyMap(),
    @SerialName("MediaStreams") val mediaStreams: List<MediaStreamDto> = emptyList(),
    val aiostreams: SourceAiostreamsExt? = null,
) {
    /** Remaps source ID to aiostreams.id when present (Jellyfin reuses itemId on the first source). */
    fun withOwnId(): MediaSourceDto {
        val own = aiostreams?.id?.takeIf { it.isNotBlank() } ?: return this
        return if (own == id) this else copy(id = own)
    }
}

@Serializable
data class PlaybackInfoResponse(
    @SerialName("MediaSources") val mediaSources: List<MediaSourceDto> = emptyList(),
    @SerialName("PlaySessionId") val playSessionId: String? = null,
) {
    fun normalized(): PlaybackInfoResponse =
        copy(mediaSources = mediaSources.map { it.withOwnId() })
}

@Serializable
data class DeviceProfileDto(
    @SerialName("Name") val name: String = "AIOStreams Android TV",
    @SerialName("MaxStreamingBitrate") val maxStreamingBitrate: Long = 140_000_000L,
    @SerialName("DirectPlayProfiles") val directPlayProfiles: List<DirectPlayProfileDto> = listOf(
        DirectPlayProfileDto(type = "Video"),
        DirectPlayProfileDto(type = "Audio"),
    ),
)

@Serializable
data class DirectPlayProfileDto(
    @SerialName("Type") val type: String,
)

@Serializable
data class PlaybackInfoRequest(
    @SerialName("UserId") val userId: String,
    @SerialName("DeviceProfile") val deviceProfile: DeviceProfileDto = DeviceProfileDto(),
    @SerialName("MediaSourceId") val mediaSourceId: String? = null,
    @SerialName("Fresh") val fresh: Boolean? = null,
    @SerialName("Refresh") val refresh: Boolean? = null,
    @SerialName("SkipSubtitles") val skipSubtitles: Boolean? = null,
    @SerialName("AllVersions") val allVersions: Boolean = true,
    @SerialName("EnableRequiredHttpHeaders") val enableRequiredHttpHeaders: Boolean = true,
)

@Serializable
data class PlaybackReportBody(
    @SerialName("ItemId") val itemId: String,
    @SerialName("MediaSourceId") val mediaSourceId: String,
    @SerialName("PlaySessionId") val playSessionId: String? = null,
    @SerialName("PositionTicks") val positionTicks: Long,
    @SerialName("RunTimeTicks") val runTimeTicks: Long? = null,
    @SerialName("IsPaused") val isPaused: Boolean,
    @SerialName("AudioStreamIndex") val audioStreamIndex: Int? = null,
    @SerialName("SubtitleStreamIndex") val subtitleStreamIndex: Int? = null,
    @SerialName("CanSeek") val canSeek: Boolean = true,
    @SerialName("PlayMethod") val playMethod: String = "DirectPlay",
    @SerialName("EventName") val eventName: String? = null,
)

@Serializable
data class UserDataUpdateBody(
    @SerialName("PlaybackPositionTicks") val playbackPositionTicks: Long,
    @SerialName("RunTimeTicks") val runTimeTicks: Long? = null,
    @SerialName("LastPlayedDate") val lastPlayedDate: String? = null,
)

@Serializable
data class MediaSegmentDto(
    @SerialName("Id") val id: String = "",
    @SerialName("Type") val type: String = "",
    @SerialName("StartTicks") val startTicks: Long = 0L,
    @SerialName("EndTicks") val endTicks: Long = 0L,
) {
    val startMs: Long get() = startTicks / 10_000L
    val endMs: Long get() = endTicks / 10_000L
}

@Serializable
data class MediaSegmentQueryResult(
    @SerialName("Items") val items: List<MediaSegmentDto> = emptyList(),
)
