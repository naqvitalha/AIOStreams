package io.github.viren070.aiostreams.tv.data

import android.content.Context
import android.content.SharedPreferences
import io.github.viren070.aiostreams.tv.api.JellyfinClient
import io.github.viren070.aiostreams.tv.api.MediaSourceDto
import io.github.viren070.aiostreams.tv.api.PlaybackInfoResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.net.URLEncoder
import java.util.Locale

@Serializable
data class LastVersion(
    val id: String,
    val release: String? = null,
    val service: String? = null,
)

@Serializable
data class QuickFilterSpec(
    val name: String,
    val query: String,
    val fields: List<String> = emptyList(),
)

data class CompiledQuickFilter(
    val spec: QuickFilterSpec,
    val matchCount: Int,
    val matcher: (VersionSearchText) -> Boolean,
)

data class VersionSearchText(
    val all: String,
    val lower: String,
    val lines: List<String>,
    val fields: Map<String, List<String>>,
) {
    private val subsetCache = HashMap<String, Triple<String, String, List<String>>>()

    fun textFor(selectedFields: List<String>): Triple<String, String, List<String>> {
        if (selectedFields.isEmpty()) return Triple(all, lower, lines)
        val key = selectedFields.joinToString(",")
        return subsetCache.getOrPut(key) {
            val pickedLines = selectedFields.flatMap { fields[it].orEmpty() }
                .flatMap { it.split('\n', '\r') }
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            val joined = pickedLines.joinToString(" ")
            Triple(joined, joined.lowercase(Locale.US), pickedLines)
        }
    }
}

sealed interface StreamListRow {
    val stableKey: String

    data class Playable(
        val source: MediaSourceDto,
        val displayTitle: String,
        val badgesText: String,
        val descriptionText: String,
        val isPlaying: Boolean,
    ) : StreamListRow {
        override val stableKey: String get() = "p:${source.id}"
    }

    data class Notice(
        val noticeKey: String,
        val title: String,
        val description: String,
        val isError: Boolean,
    ) : StreamListRow {
        override val stableKey: String get() = noticeKey
    }
}

object StreamSelection {

    private val HTTP_SCHEME = Regex("^https?://", RegexOption.IGNORE_CASE)
    private val SLASHED_REGEX = Regex("^/(.+)/([a-zA-Z]*)$", RegexOption.DOT_MATCHES_ALL)
    private val INLINE_FLAGS = Regex("^\\(\\?([a-zA-Z]+)\\)")

    val DEFAULT_TV_FILTERS: List<QuickFilterSpec> = listOf(
        QuickFilterSpec("4K", "/2160p|4k|uhd/i"),
        QuickFilterSpec("1080p", "/1080p/i"),
        QuickFilterSpec("Cached", "/cached|⚡|instant/i", listOf("cached", "name", "description")),
        QuickFilterSpec("HDR / DV", "/dolby\\s*vision|\\bdv\\b|hdr10|hdr/i"),
    )

    fun isNotice(source: MediaSourceDto): Boolean =
        source.type.equals("Placeholder", ignoreCase = true)

    fun playableSources(info: PlaybackInfoResponse?): List<MediaSourceDto> =
        info?.mediaSources.orEmpty().filter { !isNotice(it) && it.id.isNotBlank() }

    fun lastVersionOf(source: MediaSourceDto): LastVersion =
        LastVersion(
            id = source.id,
            release = source.aiostreams?.release,
            service = source.aiostreams?.service,
        )

    fun findVersion(sources: List<MediaSourceDto>, last: LastVersion?): MediaSourceDto? {
        if (last == null) return null
        if (last.id.isNotBlank()) {
            sources.firstOrNull { it.id == last.id }?.let { return it }
        }
        val rel = last.release?.takeIf { it.isNotBlank() } ?: return null
        return sources.firstOrNull {
            it.aiostreams?.release == rel && it.aiostreams.service == last.service
        }
    }

    /** Returns the next playable source after [current] that is not in [failedIds]. */
    fun nextFailoverVersion(
        versions: List<MediaSourceDto>,
        current: MediaSourceDto,
        failedIds: Set<String>,
    ): MediaSourceDto? {
        val idx = versions.indexOfFirst { it.id == current.id }
        val tail = if (idx >= 0) versions.drop(idx + 1) else versions
        return tail.firstOrNull { it.id != current.id && it.id !in failedIds }
    }

    /**
     * Resolves the stream URL matching packages/web/src/lib/playback/stream.ts:
     * direct HTTP(S) Path when the server does not stream itself, else /Videos/{id}/stream.
     */
    fun directUrl(
        client: JellyfinClient,
        itemId: String,
        source: MediaSourceDto,
        streamsItself: Boolean,
    ): String {
        val path = source.path
        if (!path.isNullOrBlank() && HTTP_SCHEME.containsMatchIn(path) && !streamsItself) {
            return path
        }
        val encodedId = URLEncoder.encode(itemId, "UTF-8").replace("+", "%20")
        return client.url(
            path = "/Videos/$encodedId/stream",
            query = mapOf(
                "static" to "true",
                "MediaSourceId" to source.id,
                "ApiKey" to client.token,
            ),
        )
    }

    fun requiredHeaders(source: MediaSourceDto): Map<String, String> =
        source.requiredHttpHeaders.filter { (k, v) ->
            k.isNotBlank() && v.all { it in ' '..'~' } && !v.endsWith('\\')
        }

    fun shouldAutoPlay(
        autoPlayFirst: Boolean,
        startMs: Long,
        remembered: LastVersion?,
        forcePicker: Boolean,
    ): Boolean {
        if (forcePicker) return false
        return autoPlayFirst || (startMs > 0L && remembered != null)
    }

    /**
     * Builds display rows with precomputed text strings (zero per-bind allocations in RecyclerView).
     * When unfiltered, interleaves addon notices in O(N) using aiostreams.index or server list order.
     */
    fun buildDisplayRows(
        info: PlaybackInfoResponse?,
        shownSources: List<MediaSourceDto>,
        filtered: Boolean,
        playingSourceId: String?,
        precomputedPlayables: Map<String, StreamListRow.Playable>? = null,
    ): List<StreamListRow> {
        fun playableRow(src: MediaSourceDto): StreamListRow.Playable {
            val cached = precomputedPlayables?.get(src.id)
            if (cached != null && cached.isPlaying == (playingSourceId != null && src.id == playingSourceId)) {
                return cached
            }
            return toPlayableRow(src, playingSourceId)
        }

        if (filtered || info == null) {
            return shownSources.map(::playableRow)
        }
        val allSources = info.mediaSources
        if (allSources.none(::isNotice)) {
            return shownSources.map(::playableRow)
        }

        val hasExplicitIndexes = allSources.any { it.aiostreams?.index != null }
        if (!hasExplicitIndexes) {
            val shownIds = shownSources.mapTo(HashSet(shownSources.size)) { it.id }
            val out = ArrayList<StreamListRow>(allSources.size)
            allSources.forEachIndexed { idx, src ->
                if (isNotice(src)) {
                    out += toNoticeRow(src, idx)
                } else if (src.id in shownIds) {
                    out += playableRow(src)
                }
            }
            return out
        }

        // Indexed interleave in O(N + M): walk notices against ordered playable indexes.
        val notices = allSources.mapIndexedNotNull { idx, s -> if (isNotice(s)) idx to s else null }
        val beforeAll = ArrayList<StreamListRow.Notice>()
        val afterSource = HashMap<String, MutableList<StreamListRow.Notice>>()
        val indexedPlayables = shownSources.mapNotNull { s -> s.aiostreams?.index?.let { it to s } }
        for ((origIdx, notice) in notices) {
            val at = notice.aiostreams?.index ?: Int.MAX_VALUE
            val anchor = indexedPlayables.lastOrNull { (pIdx, _) -> pIdx < at }?.second
            val row = toNoticeRow(notice, origIdx)
            if (anchor == null) {
                beforeAll += row
            } else {
                afterSource.getOrPut(anchor.id) { ArrayList() } += row
            }
        }
        val rows = ArrayList<StreamListRow>(shownSources.size + notices.size)
        rows.addAll(beforeAll)
        for (src in shownSources) {
            rows += playableRow(src)
            afterSource[src.id]?.let { rows.addAll(it) }
        }
        return rows
    }

    fun toPlayableRow(src: MediaSourceDto, playingSourceId: String?): StreamListRow.Playable {
        val title = src.aiostreams?.name?.takeIf { it.isNotBlank() }
            ?: src.name?.takeIf { it.isNotBlank() }
            ?: "Stream"
        val badgesText = buildBadges(src).joinToString("  ·  ")
        val desc = src.aiostreams?.description?.trim().orEmpty()
        return StreamListRow.Playable(
            source = src,
            displayTitle = title,
            badgesText = badgesText,
            descriptionText = desc,
            isPlaying = playingSourceId != null && src.id == playingSourceId,
        )
    }

    private fun toNoticeRow(notice: MediaSourceDto, origIdx: Int): StreamListRow.Notice {
        val rawName = notice.name.orEmpty()
        val lines = rawName.split('\n')
        val ext = notice.aiostreams
        val title = (ext?.name ?: lines.firstOrNull().orEmpty()).trim().ifEmpty { "Notice" }
        val desc = (ext?.description ?: lines.drop(1).joinToString("\n")).trim()
        val isError = ext?.type.equals("error", ignoreCase = true)
        val key = "n:${notice.id.ifBlank { origIdx.toString() }}:$origIdx"
        return StreamListRow.Notice(key, title, desc, isError)
    }

    fun buildBadges(source: MediaSourceDto): List<String> {
        val ext = source.aiostreams
        val out = ArrayList<String>(7)
        val seen = HashSet<String>(8)
        fun addUnique(label: String?) {
            val trimmed = label?.trim()?.takeIf { it.isNotEmpty() } ?: return
            if (seen.add(trimmed.lowercase(Locale.US))) out += trimmed
        }
        addUnique(ext?.resolution)
        addUnique(ext?.quality)
        if (ext?.cached == true) addUnique("Cached")
        ext?.visualTags?.take(2)?.forEach(::addUnique)
        ext?.audioTags?.take(2)?.forEach(::addUnique)
        val bytes = ext?.size ?: source.size
        if (bytes != null && bytes > 0L) addUnique(formatBytes(bytes))
        addUnique(ext?.addon)
        return out
    }

    fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return ""
        val gb = bytes / (1024.0 * 1024.0 * 1024.0)
        if (gb >= 1.0) return String.format(Locale.US, "%.1f GB", gb)
        val mb = bytes / (1024.0 * 1024.0)
        return String.format(Locale.US, "%.0f MB", mb)
    }

    fun versionSearchText(source: MediaSourceDto): VersionSearchText {
        val a = source.aiostreams
        val fields = LinkedHashMap<String, List<String>>()
        fun putOne(key: String, value: String?) {
            if (!value.isNullOrBlank()) fields[key] = listOf(value)
        }
        fun putList(key: String, values: List<String>?) {
            if (!values.isNullOrEmpty()) fields[key] = values
        }
        putOne("name", a?.name?.takeIf { it.isNotBlank() } ?: source.name)
        putOne("description", a?.description)
        putOne("filename", a?.filename)
        putOne("folderName", a?.folderName)
        putOne("resolution", a?.resolution)
        putOne("quality", a?.quality)
        putOne("encode", a?.encode)
        putList("visualTags", a?.visualTags)
        putList("audioTags", a?.audioTags)
        putList("audioChannels", a?.audioChannels)
        putList("languages", a?.languages)
        putList("editions", a?.editions)
        putOne("releaseGroup", a?.releaseGroup)
        putOne("indexer", a?.indexer)
        putOne("addon", a?.addon)
        putOne("service", a?.service)
        putList("seMatched", a?.seMatched)
        putList("rseMatched", a?.rseMatched)
        putList("regexMatched", a?.regexMatched)
        putList("rankedRegexMatched", a?.rankedRegexMatched)
        if (a?.seadex != null) {
            fields["seadex"] = listOf(if (a.seadex == "best") "SeaDex Best" else "SeaDex")
        }
        if (a?.cached == true) {
            fields["cached"] = listOf("cached")
        }

        val lines = fields.values.flatten()
            .flatMap { it.split('\n', '\r') }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val all = lines.joinToString(" ")
        return VersionSearchText(
            all = all,
            lower = all.lowercase(Locale.US),
            lines = lines,
            fields = fields,
        )
    }

    /** Parses synced `versionFilters` preference (supports bare array or `{ links, filters }`). */
    fun parseSyncedQuickFilters(raw: String?): List<QuickFilterSpec> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val root = JellyfinClient.json.parseToJsonElement(raw)
            val arr: JsonArray? = when (root) {
                is JsonArray -> root
                is JsonObject -> (root["filters"] as? JsonArray) ?: (root["quickFilters"] as? JsonArray)
                else -> null
            }
            arr.orEmpty().mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val name = (obj["name"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                val query = (obj["query"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                if (name.isEmpty() || query.isEmpty()) return@mapNotNull null
                val fields = (obj["fields"] as? JsonArray)?.mapNotNull {
                    (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { f -> f.isNotEmpty() }
                }.orEmpty()
                QuickFilterSpec(name = name, query = query, fields = fields)
            }
        }.getOrDefault(emptyList())
    }

    fun compileQuery(query: String, fields: List<String> = emptyList()): ((VersionSearchText) -> Boolean)? {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return { true }
        val slashed = SLASHED_REGEX.matchEntire(trimmed)
        if (slashed != null) {
            val regex = compileRegex(slashed.groupValues[1], slashed.groupValues[2]) ?: return null
            val perLine = regex.pattern.contains('^') || regex.pattern.contains('$')
            return { text ->
                val (all, _, lines) = text.textFor(fields)
                regex.containsMatchIn(all) || (perLine && lines.any { regex.containsMatchIn(it) })
            }
        }
        val words = trimmed.lowercase(Locale.US).split(Regex("\\s+")).filter { it.isNotEmpty() }
        return { text ->
            val (_, lower, _) = text.textFor(fields)
            words.all { lower.contains(it) }
        }
    }

    fun compileQuickFilters(
        syncedRaw: String?,
        sources: List<MediaSourceDto>,
        texts: Map<String, VersionSearchText>,
    ): List<CompiledQuickFilter> {
        val custom = parseSyncedQuickFilters(syncedRaw)
        val specs = if (custom.isNotEmpty()) custom else DEFAULT_TV_FILTERS
        val compiled = specs.mapNotNull { spec ->
            val matcher = compileQuery(spec.query, spec.fields) ?: return@mapNotNull null
            val count = sources.count { src ->
                val txt = texts[src.id] ?: versionSearchText(src)
                matcher(txt)
            }
            CompiledQuickFilter(spec, count, matcher)
        }
        // Only display fallback auto-filters if at least one filter narrows the list.
        return if (custom.isEmpty() && compiled.none { it.matchCount in 1 until sources.size }) {
            emptyList()
        } else {
            compiled
        }
    }

    private fun compileRegex(source: String, extraFlags: String): Regex? {
        var rest = source
        var flags = extraFlags.lowercase(Locale.US)
        while (true) {
            val m = INLINE_FLAGS.find(rest) ?: break
            flags += m.groupValues[1].lowercase(Locale.US)
            rest = rest.substring(m.range.last + 1)
        }
        if (rest.isEmpty()) return null
        val opts = LinkedHashSet<RegexOption>()
        // Matches packages/web/src/lib/versions.ts toRegExp(): always case-insensitive.
        opts += RegexOption.IGNORE_CASE
        if ('m' in flags) opts += RegexOption.MULTILINE
        if ('s' in flags) opts += RegexOption.DOT_MATCHES_ALL
        return runCatching { Regex(rest, opts) }.getOrNull()
    }
}

/**
 * Single shared, in-memory cached store for the last played version per itemId.
 * Kept bounded at MAX_ENTRIES (LRU); JSON encoding and disk persistence run on ioScope.
 */
class LastVersionStore(
    context: Context,
    private val ioScope: CoroutineScope,
) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val mapSerializer = MapSerializer(String.serializer(), LastVersion.serializer())
    private val lock = Any()
    private var loaded = false
    private val entries = LinkedHashMap<String, LastVersion>()

    init {
        ioScope.launch { ensureLoaded() }
    }

    fun get(itemId: String): LastVersion? = synchronized(lock) {
        ensureLoadedLocked()
        entries[itemId]
    }

    fun put(itemId: String, version: LastVersion) {
        if (itemId.isBlank()) return
        val snapshot = synchronized(lock) {
            ensureLoadedLocked()
            entries.remove(itemId)
            entries[itemId] = version
            while (entries.size > MAX_ENTRIES) {
                val oldest = entries.entries.firstOrNull()?.key ?: break
                entries.remove(oldest)
            }
            LinkedHashMap(entries)
        }
        ioScope.launch {
            val encoded = JellyfinClient.json.encodeToString(mapSerializer, snapshot)
            prefs.edit().putString(KEY_VERSIONS, encoded).apply()
        }
    }

    private fun ensureLoaded() = synchronized(lock) { ensureLoadedLocked() }

    private fun ensureLoadedLocked() {
        if (loaded) return
        loaded = true
        val raw = prefs.getString(KEY_VERSIONS, null) ?: return
        val decoded = runCatching {
            JellyfinClient.json.decodeFromString(mapSerializer, raw)
        }.getOrDefault(emptyMap())
        entries.putAll(decoded)
    }

    companion object {
        private const val PREFS_NAME = "aiostreams_tv_last_versions"
        private const val KEY_VERSIONS = "versions_v1"
        private const val MAX_ENTRIES = 200
    }
}
