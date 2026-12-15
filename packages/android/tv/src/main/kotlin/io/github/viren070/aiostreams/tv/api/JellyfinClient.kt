package io.github.viren070.aiostreams.tv.api

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class ApiException(val status: Int, message: String) : Exception(message)

class ConnectionException(cause: Throwable? = null) : Exception("Can't reach the server", cause)

/** Like runCatching, but always rethrows coroutine CancellationException. */
inline fun <R> suspendRunCatching(block: () -> R): Result<R> =
    try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Result.failure(e)
    }

object ServerUrlParser {
    private val schemeRegex = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://")
    private val stremioPrefix = Regex("^stremio://", RegexOption.IGNORE_CASE)
    private val trailingSlash = Regex("/+$")
    private val webSuffix = Regex("/web(/index\\.html)?$", RegexOption.IGNORE_CASE)
    private val stremioManifest = Regex(
        "/stremio(/[^/]+/[^/]+)(?:/v/[^/]+)?/manifest\\.json$",
        RegexOption.IGNORE_CASE,
    )

    /** Normalizes a bare host, Jellyfin base, /web URL, or stremio:// manifest URL into candidate API bases. */
    fun candidateBases(input: String): List<String> {
        val trimmed = input.trim().replace(stremioPrefix, "https://")
        if (trimmed.isEmpty()) throw IllegalArgumentException("Enter a server address.")
        val withScheme = if (schemeRegex.containsMatchIn(trimmed)) trimmed else "http://$trimmed"
        val parsed = withScheme.toHttpUrlOrNull()
            ?: throw IllegalArgumentException("That is not a valid address.")
        if (parsed.scheme != "http" && parsed.scheme != "https") {
            throw IllegalArgumentException("The address must start with http:// or https://.")
        }
        val hostFormatted = if (':' in parsed.host) "[${parsed.host}]" else parsed.host
        val origin = buildString {
            append(parsed.scheme)
            append("://")
            append(hostFormatted)
            val defaultPort = (parsed.scheme == "http" && parsed.port == 80) ||
                (parsed.scheme == "https" && parsed.port == 443)
            if (!defaultPort) {
                append(':')
                append(parsed.port)
            }
        }
        val path = parsed.encodedPath
            .replace(trailingSlash, "")
            .replace(webSuffix, "")
            .replace(stremioManifest, "/jellyfin$1")
        return if (path.isNotEmpty()) {
            listOf("$origin$path")
        } else {
            listOf("$origin/jellyfin", origin)
        }
    }

    fun stripInfoPath(finalUrl: String, fallbackBase: String): String {
        val infoPath = "/System/Info/Public"
        val clean = finalUrl.substringBefore('?')
        return if (clean.endsWith(infoPath)) {
            clean.removeSuffix(infoPath)
        } else {
            fallbackBase
        }
    }
}

class JellyfinClient(
    private val http: OkHttpClient,
    val base: String,
    val deviceId: String,
    val deviceName: String,
    val clientVersion: String,
    val token: String? = null,
    private val onUnauthorized: (() -> Unit)? = null,
) {
    val authorization: String = run {
        val encodedDevice = URLEncoder.encode(deviceName, "UTF-8").replace("+", "%20")
        buildString {
            append("MediaBrowser Client=\"").append(CLIENT_NAME)
            append("\", Device=\"").append(encodedDevice)
            append("\", DeviceId=\"").append(deviceId)
            append("\", Version=\"").append(clientVersion).append('"')
            if (!token.isNullOrEmpty()) {
                append(", Token=\"").append(token).append('"')
            }
        }
    }

    val trimmedBase: String = base.trimEnd('/')

    private val asciiDeviceHeader: String = asciiHeader(deviceName)

    fun withToken(newToken: String?): JellyfinClient =
        JellyfinClient(http, base, deviceId, deviceName, clientVersion, newToken, onUnauthorized)

    fun url(path: String, query: Map<String, String?> = emptyMap()): String {
        val builder = (base.trimEnd('/') + path).toHttpUrlOrNull()?.newBuilder()
            ?: throw IllegalArgumentException("Invalid URL: $base$path")
        for ((k, v) in query) {
            if (!v.isNullOrEmpty()) builder.addQueryParameter(k, v)
        }
        return builder.build().toString()
    }

    suspend fun publicInfo(): PublicSystemInfo =
        request("GET", "/System/Info/Public", deserializer = PublicSystemInfo.serializer())

    suspend fun me(): UserDto =
        request("GET", "/Users/Me", deserializer = UserDto.serializer())

    suspend fun publicUsers(): List<UserDto> =
        request("GET", "/Users/Public", deserializer = ListSerializer(UserDto.serializer()))

    suspend fun authenticateByName(username: String, password: String): AuthResult =
        request(
            method = "POST",
            path = "/Users/AuthenticateByName",
            jsonBody = json.encodeToString(AuthRequest.serializer(), AuthRequest(username = username, pw = password)),
            deserializer = AuthResult.serializer(),
        )

    suspend fun quickConnectEnabled(): Boolean =
        suspendRunCatching {
            val raw = requestRaw("GET", "/QuickConnect/Enabled")
            raw.trim().equals("true", ignoreCase = true)
        }.getOrDefault(false)

    suspend fun quickConnectInitiate(): QuickConnectResult =
        request("POST", "/QuickConnect/Initiate", deserializer = QuickConnectResult.serializer())

    suspend fun quickConnectCheck(secret: String): QuickConnectResult =
        request(
            method = "GET",
            path = "/QuickConnect/Connect",
            query = mapOf("secret" to secret),
            deserializer = QuickConnectResult.serializer(),
        )

    suspend fun authenticateQuickConnect(secret: String): AuthResult =
        request(
            method = "POST",
            path = "/Users/AuthenticateWithQuickConnect",
            jsonBody = json.encodeToString(QuickConnectAuthRequest.serializer(), QuickConnectAuthRequest(secret)),
            deserializer = AuthResult.serializer(),
        )

    suspend fun pickableUsers(): List<PickableUser> =
        request("GET", "/AIOStreams/Users", deserializer = ListSerializer(PickableUser.serializer()))

    suspend fun switchProfile(userId: String, password: String?): AuthResult =
        request(
            method = "POST",
            path = "/AIOStreams/Token",
            jsonBody = json.encodeToString(SwitchTokenRequest.serializer(), SwitchTokenRequest(userId = userId, pw = password)),
            deserializer = AuthResult.serializer(),
        )

    suspend fun logout() {
        suspendRunCatching { requestRaw("POST", "/Sessions/Logout") }
    }

    suspend fun displayPreferences(userId: String): Map<String, String> {
        val dto = request(
            method = "GET",
            path = "/DisplayPreferences/aiostreams-web",
            query = mapOf("client" to "aiostreams-web", "userId" to userId),
            deserializer = DisplayPreferencesDto.serializer(),
        )
        return buildMap {
            for ((k, v) in dto.customPrefs) {
                if (v != null) put(k, v)
            }
        }
    }

    suspend fun userViews(userId: String): BaseItemQueryResult =
        request(
            method = "GET",
            path = "/UserViews",
            query = mapOf("userId" to userId),
            deserializer = BaseItemQueryResult.serializer(),
        )

    suspend fun resumeItems(userId: String, limit: Int = 24): BaseItemQueryResult =
        request(
            method = "GET",
            path = "/UserItems/Resume",
            query = mapOf(
                "userId" to userId,
                "Limit" to limit.toString(),
                "MediaTypes" to "Video",
            ),
            deserializer = BaseItemQueryResult.serializer(),
        )

    suspend fun nextUpItems(userId: String, limit: Int = 24): BaseItemQueryResult =
        request(
            method = "GET",
            path = "/Shows/NextUp",
            query = mapOf(
                "userId" to userId,
                "Limit" to limit.toString(),
                "EnableResumable" to "false",
            ),
            deserializer = BaseItemQueryResult.serializer(),
        )

    suspend fun upcomingItems(userId: String, limit: Int = 24): BaseItemQueryResult =
        request(
            method = "GET",
            path = "/Shows/Upcoming",
            query = mapOf(
                "userId" to userId,
                "Limit" to limit.toString(),
            ),
            deserializer = BaseItemQueryResult.serializer(),
        )

    suspend fun catalogItems(
        userId: String,
        parentId: String,
        includeItemTypes: String?,
        startIndex: Int = 0,
        limit: Int = 20,
        recursive: Boolean = true,
        sortBy: String? = null,
        descending: Boolean = false,
    ): BaseItemQueryResult =
        request(
            method = "GET",
            path = "/Items",
            query = buildMap {
                put("userId", userId)
                put("ParentId", parentId)
                put("StartIndex", startIndex.toString())
                put("Limit", limit.toString())
                if (!includeItemTypes.isNullOrBlank()) put("IncludeItemTypes", includeItemTypes)
                if (recursive) put("Recursive", "true")
                put("EnableTotalRecordCount", "true")
                if (!sortBy.isNullOrBlank()) {
                    put("SortBy", sortBy)
                    put("SortOrder", if (descending) "Descending" else "Ascending")
                }
            },
            deserializer = BaseItemQueryResult.serializer(),
        )

    /** Uses /Items?Ids=... (NOT /Items/{id}) so AIOStreams skips running stream addons on browse/details. */
    suspend fun itemDetails(userId: String, itemId: String): BaseItemDto? =
        request(
            method = "GET",
            path = "/Items",
            query = mapOf(
                "userId" to userId,
                "Ids" to itemId,
                "Fields" to "AirTime,Chapters,ExternalUrls,Genres,Overview,People,PrimaryImageAspectRatio,ProductionLocations,ProviderIds,RemoteTrailers,Studios,Taglines",
            ),
            deserializer = BaseItemQueryResult.serializer(),
        ).items.firstOrNull()

    suspend fun setPlayed(userId: String, itemId: String, played: Boolean) {
        requestRaw(
            method = if (played) "POST" else "DELETE",
            path = "/UserPlayedItems/${encodePathSegment(itemId)}",
            query = mapOf("userId" to userId),
        )
    }

    /** Native AIOStreams server endpoint: marks this episode and all prior episodes/seasons watched in one call. */
    suspend fun setPlayedUpTo(episodeId: String) {
        requestRaw(
            method = "POST",
            path = "/AIOStreams/PlayedUpTo/${encodePathSegment(episodeId)}",
        )
    }

    suspend fun setFavorite(userId: String, itemId: String, favorite: Boolean) {
        requestRaw(
            method = if (favorite) "POST" else "DELETE",
            path = "/UserFavoriteItems/${encodePathSegment(itemId)}",
            query = mapOf("userId" to userId),
        )
    }

    suspend fun clearResume(userId: String, itemId: String) {
        requestRaw(
            method = "POST",
            path = "/UserItems/${encodePathSegment(itemId)}/UserData",
            query = mapOf("userId" to userId),
            jsonBody = json.encodeToString(ClearResumeBody.serializer(), ClearResumeBody(0L)),
        )
    }

    suspend fun setDropped(userId: String, seriesId: String, dropped: Boolean) {
        requestRaw(
            method = "POST",
            path = "/UserItems/${encodePathSegment(seriesId)}/Rating",
            query = mapOf("userId" to userId, "Likes" to (!dropped).toString()),
        )
    }

    suspend fun seasons(userId: String, seriesId: String): BaseItemQueryResult =
        request(
            method = "GET",
            path = "/Shows/${encodePathSegment(seriesId)}/Seasons",
            query = mapOf("userId" to userId),
            deserializer = BaseItemQueryResult.serializer(),
        )

    suspend fun episodes(userId: String, seriesId: String, seasonId: String? = null): BaseItemQueryResult =
        request(
            method = "GET",
            path = "/Shows/${encodePathSegment(seriesId)}/Episodes",
            query = mapOf(
                "userId" to userId,
                "SeasonId" to seasonId,
                "Fields" to "Overview,PrimaryImageAspectRatio",
            ),
            deserializer = BaseItemQueryResult.serializer(),
        )

    suspend fun nextUpForSeries(userId: String, seriesId: String): BaseItemDto? =
        request(
            method = "GET",
            path = "/Shows/NextUp",
            query = mapOf(
                "userId" to userId,
                "SeriesId" to seriesId,
                "Limit" to "1",
            ),
            deserializer = BaseItemQueryResult.serializer(),
        ).items.firstOrNull()

    suspend fun similarItems(userId: String, itemId: String, limit: Int = 20): BaseItemQueryResult =
        request(
            method = "GET",
            path = "/Items/${encodePathSegment(itemId)}/Similar",
            query = mapOf(
                "userId" to userId,
                "Limit" to limit.toString(),
            ),
            deserializer = BaseItemQueryResult.serializer(),
        )

    suspend fun playbackInfo(
        userId: String,
        itemId: String,
        sourceId: String? = null,
        refresh: Boolean = false,
        kept: Boolean = false,
        skipSubtitles: Boolean = true,
        full: Boolean = false,
    ): PlaybackInfoResponse {
        val body = PlaybackInfoRequest(
            userId = userId,
            mediaSourceId = sourceId,
            fresh = if (sourceId == null && !kept) true else null,
            refresh = if (refresh) true else null,
            skipSubtitles = if (skipSubtitles) true else null,
            allVersions = true,
            enableRequiredHttpHeaders = true,
        )
        val query = buildMap {
            put("userId", userId)
            if (sourceId == null && !full) {
                put("MediaSourceFields", LISTED_SOURCE_FIELDS)
            }
        }
        return request(
            method = "POST",
            path = "/Items/${encodePathSegment(itemId)}/PlaybackInfo",
            query = query,
            jsonBody = json.encodeToString(PlaybackInfoRequest.serializer(), body),
            deserializer = PlaybackInfoResponse.serializer(),
        ).normalized()
    }

    suspend fun reportPlaybackStart(body: PlaybackReportBody) {
        requestRaw(
            method = "POST",
            path = "/Sessions/Playing",
            jsonBody = json.encodeToString(PlaybackReportBody.serializer(), body),
        )
    }

    suspend fun reportPlaybackProgress(body: PlaybackReportBody) {
        requestRaw(
            method = "POST",
            path = "/Sessions/Playing/Progress",
            jsonBody = json.encodeToString(PlaybackReportBody.serializer(), body),
        )
    }

    suspend fun reportPlaybackStopped(body: PlaybackReportBody) {
        requestRaw(
            method = "POST",
            path = "/Sessions/Playing/Stopped",
            jsonBody = json.encodeToString(PlaybackReportBody.serializer(), body),
        )
    }

    suspend fun postUserData(userId: String, itemId: String, body: UserDataUpdateBody) {
        requestRaw(
            method = "POST",
            path = "/UserItems/${encodePathSegment(itemId)}/UserData",
            query = mapOf("userId" to userId),
            jsonBody = json.encodeToString(UserDataUpdateBody.serializer(), body),
        )
    }

    suspend fun authorizeQuickConnect(code: String): Boolean {
        val raw = requestRaw(
            method = "POST",
            path = "/QuickConnect/Authorize",
            query = mapOf("code" to code.trim()),
        )
        return raw.trim().equals("true", ignoreCase = true)
    }

    suspend fun mediaSegments(itemId: String): MediaSegmentQueryResult =
        request(
            method = "GET",
            path = "/MediaSegments/${encodePathSegment(itemId)}",
            deserializer = MediaSegmentQueryResult.serializer(),
        )

    suspend fun searchItems(
        userId: String,
        query: String,
        includeItemTypes: String = "Movie,Series",
        limit: Int = 36,
    ): BaseItemQueryResult =
        request(
            method = "GET",
            path = "/Items",
            query = mapOf(
                "userId" to userId,
                "SearchTerm" to query,
                "IncludeItemTypes" to includeItemTypes,
                "Recursive" to "true",
                "Limit" to limit.toString(),
                "EnableTotalRecordCount" to "true",
            ),
            deserializer = BaseItemQueryResult.serializer(),
        )

    suspend fun genres(
        userId: String,
        parentId: String? = null,
        includeItemTypes: String? = null,
    ): BaseItemQueryResult =
        request(
            method = "GET",
            path = "/Genres",
            query = buildMap {
                put("userId", userId)
                if (!parentId.isNullOrBlank()) put("ParentId", parentId)
                if (!includeItemTypes.isNullOrBlank()) put("IncludeItemTypes", includeItemTypes)
                put("SortBy", "SortName")
                put("SortOrder", "Ascending")
            },
            deserializer = BaseItemQueryResult.serializer(),
        )

    suspend fun discoverItems(
        userId: String,
        parentId: String?,
        includeItemTypes: String?,
        genreId: String? = null,
        watchedFilter: String? = null,
        sortBy: String? = null,
        descending: Boolean = false,
        startIndex: Int = 0,
        limit: Int = 30,
    ): BaseItemQueryResult =
        request(
            method = "GET",
            path = "/Items",
            query = buildMap {
                put("userId", userId)
                if (!parentId.isNullOrBlank()) put("ParentId", parentId)
                if (!includeItemTypes.isNullOrBlank()) put("IncludeItemTypes", includeItemTypes)
                if (!genreId.isNullOrBlank()) put("GenreIds", genreId)
                if (!watchedFilter.isNullOrBlank()) put("Filters", watchedFilter)
                put("Recursive", "true")
                put("StartIndex", startIndex.toString())
                put("Limit", limit.toString())
                put("EnableTotalRecordCount", "true")
                if (!sortBy.isNullOrBlank()) {
                    put("SortBy", sortBy)
                    put("SortOrder", if (descending) "Descending" else "Ascending")
                }
            },
            deserializer = BaseItemQueryResult.serializer(),
        )

    suspend fun favoriteItems(
        userId: String,
        includeItemTypes: String = "Movie,Series",
        startIndex: Int = 0,
        limit: Int = 48,
    ): BaseItemQueryResult =
        request(
            method = "GET",
            path = "/Items",
            query = mapOf(
                "userId" to userId,
                "Filters" to "IsFavorite",
                "IncludeItemTypes" to includeItemTypes,
                "Recursive" to "true",
                "SortBy" to "DateCreated,SortName",
                "SortOrder" to "Descending",
                "StartIndex" to startIndex.toString(),
                "Limit" to limit.toString(),
                "EnableTotalRecordCount" to "true",
            ),
            deserializer = BaseItemQueryResult.serializer(),
        )

    private suspend fun <Res> request(
        method: String,
        path: String,
        query: Map<String, String?> = emptyMap(),
        jsonBody: String? = null,
        deserializer: DeserializationStrategy<Res>,
    ): Res {
        val response = executeCall(method, path, query, jsonBody)
        // Read response body AND decode JSON on Dispatchers.IO so large catalogs never stall the UI thread.
        return withContext(Dispatchers.IO) {
            val text = readCheckedBody(response)
            try {
                json.decodeFromString(deserializer, text)
            } catch (e: Exception) {
                throw ApiException(500, "Invalid server response: ${e.message}")
            }
        }
    }

    private suspend fun requestRaw(
        method: String,
        path: String,
        query: Map<String, String?> = emptyMap(),
        jsonBody: String? = null,
    ): String {
        val response = executeCall(method, path, query, jsonBody)
        return withContext(Dispatchers.IO) { readCheckedBody(response) }
    }

    private suspend fun executeCall(
        method: String,
        path: String,
        query: Map<String, String?>,
        jsonBody: String?,
    ): Response {
        val requestBuilder = Request.Builder()
            .url(url(path, query))
            .header("Authorization", authorization)
        if (hintedBases.contains(base)) {
            requestBuilder
                .header("X-AIOStreams-Client", CLIENT_NAME)
                .header("X-AIOStreams-Device", asciiDeviceHeader)
                .header("X-AIOStreams-Platform", "android")
        }
        val reqBody = when {
            jsonBody != null -> jsonBody.toRequestBody(JSON_MEDIA)
            method == "POST" -> EMPTY_BODY
            else -> null
        }
        requestBuilder.method(method, reqBody)
        return http.newCall(requestBuilder.build()).awaitResponse()
    }

    private fun readCheckedBody(response: Response): String =
        response.use { res ->
            val payload = try {
                res.body.string()
            } catch (e: IOException) {
                throw ConnectionException(e)
            }
            if (res.code in GATEWAY_DOWN) {
                throw ConnectionException()
            }
            if (!res.isSuccessful) {
                if (res.code == 401 && !token.isNullOrEmpty()) {
                    onUnauthorized?.invoke()
                }
                val msg = extractErrorMessage(payload) ?: "Request failed (${res.code})"
                throw ApiException(res.code, msg)
            }
            payload
        }

    private fun encodePathSegment(segment: String): String =
        URLEncoder.encode(segment, "UTF-8").replace("+", "%20")

    companion object {
        const val CLIENT_NAME = "AIOStreams Android TV"
        const val PIN_REQUIRED = "PIN required"
        private const val LISTED_SOURCE_FIELDS = "Id,Type,Name,Path,Size,RunTimeTicks,RequiredHttpHeaders,aiostreams"

        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private val EMPTY_BODY = ByteArray(0).toRequestBody(null)
        private val GATEWAY_DOWN = setOf(502, 504, 520, 521, 522, 523, 524, 530)
        private val hintedBases: MutableSet<String> = ConcurrentHashMap.newKeySet()

        val json: Json = Json {
            ignoreUnknownKeys = true
            isLenient = true
            explicitNulls = false
            encodeDefaults = true
            coerceInputValues = true
        }

        fun allowHints(base: String, allowed: Boolean) {
            if (allowed) hintedBases.add(base) else hintedBases.remove(base)
        }

        fun hintsAllowed(base: String): Boolean = hintedBases.contains(base)

        suspend fun findServer(
            http: OkHttpClient,
            input: String,
        ): SavedServer {
            val candidates = ServerUrlParser.candidateBases(input)
            for (candidate in candidates) {
                currentCoroutineContext().ensureActive()
                val probeUrl = "$candidate/System/Info/Public"
                val req = Request.Builder().url(probeUrl).get().build()
                val found = try {
                    val response = http.newCall(req).awaitResponse()
                    withContext(Dispatchers.IO) {
                        response.use { res ->
                            if (!res.isSuccessful) return@use null
                            val body = res.body.string()
                            val info = runCatching {
                                json.decodeFromString(PublicSystemInfo.serializer(), body)
                            }.getOrNull() ?: return@use null
                            if (info.id.isNullOrBlank()) return@use null
                            val finalBase = ServerUrlParser.stripInfoPath(res.request.url.toString(), candidate)
                            val host = finalBase.toHttpUrlOrNull()?.host ?: finalBase
                            SavedServer(
                                base = finalBase,
                                name = info.serverName?.takeIf { it.isNotBlank() } ?: host,
                                logo = info.aiostreams?.logo,
                                lastUsed = System.currentTimeMillis(),
                            )
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                if (found != null) return found
            }
            throw IllegalArgumentException("No server answered at that address.")
        }

        private suspend fun Call.awaitResponse(): Response =
            suspendCancellableCoroutine { cont ->
                cont.invokeOnCancellation { cancel() }
                enqueue(
                    object : Callback {
                        override fun onFailure(call: Call, e: IOException) {
                            if (cont.isActive) cont.resumeWithException(ConnectionException(e))
                        }

                        override fun onResponse(call: Call, response: Response) {
                            if (cont.isActive) {
                                cont.resume(response)
                            } else {
                                response.close()
                            }
                        }
                    },
                )
            }

        private fun asciiHeader(value: String): String =
            buildString(value.length) {
                for (ch in value) {
                    if (ch.code in 0x20..0x7E) append(ch)
                    else append(URLEncoder.encode(ch.toString(), "UTF-8"))
                }
            }

        private fun extractErrorMessage(payload: String): String? {
            val trimmed = payload.trim()
            if (trimmed.isEmpty()) return null
            if (!trimmed.startsWith("{")) return trimmed.take(200)
            return runCatching {
                val obj = json.parseToJsonElement(trimmed)
                val map = obj as? kotlinx.serialization.json.JsonObject ?: return@runCatching null
                val raw = map["message"] ?: map["Message"] ?: map["error"] ?: map["detail"]
                (raw as? kotlinx.serialization.json.JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
            }.getOrNull()
        }
    }
}
