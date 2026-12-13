package io.github.viren070.aiostreams.tv.data

import android.content.Context
import android.content.SharedPreferences
import io.github.viren070.aiostreams.tv.api.JellyfinClient
import io.github.viren070.aiostreams.tv.api.PublicSystemInfo
import io.github.viren070.aiostreams.tv.api.SavedServer
import io.github.viren070.aiostreams.tv.api.StoredCredentials
import io.github.viren070.aiostreams.tv.api.UserDto
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import java.security.SecureRandom

class SessionStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs: SharedPreferences by lazy {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }
    private val json = JellyfinClient.json

    @Volatile private var cachedDeviceId: String? = null
    @Volatile private var cachedServers: List<SavedServer>? = null
    @Volatile private var cachedCurrentBase: String? = null
    @Volatile private var currentBaseLoaded: Boolean = false
    @Volatile private var cachedCreds: Map<String, StoredCredentials>? = null
    @Volatile private var cachedUsers: Map<String, UserDto>? = null
    @Volatile private var cachedServerInfos: Map<String, PublicSystemInfo>? = null
    @Volatile private var cachedPrefsByKey: Map<String, Map<String, String>>? = null

    fun deviceId(): String {
        cachedDeviceId?.let { return it }
        val existing = prefs.getString(KEY_DEVICE_ID, null)
        if (!existing.isNullOrBlank()) {
            cachedDeviceId = existing
            return existing
        }
        val bytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val created = bytes.joinToString("") { "%02x".format(it) }
        cachedDeviceId = created
        prefs.edit().putString(KEY_DEVICE_ID, created).apply()
        return created
    }

    fun savedServers(): List<SavedServer> {
        cachedServers?.let { return it }
        val raw = prefs.getString(KEY_SERVERS, null)
        val parsed = if (raw == null) {
            emptyList()
        } else {
            runCatching {
                json.decodeFromString(ListSerializer(SavedServer.serializer()), raw)
            }.getOrDefault(emptyList()).sortedByDescending { it.lastUsed }
        }
        cachedServers = parsed
        return parsed
    }

    fun hasSavedServers(): Boolean = savedServers().isNotEmpty()

    fun currentServerBase(): String? {
        val base = if (currentBaseLoaded) {
            cachedCurrentBase
        } else {
            prefs.getString(KEY_CURRENT_SERVER, null).also {
                cachedCurrentBase = it
                currentBaseLoaded = true
            }
        }
        return base?.takeIf { savedServers().any { s -> s.base == base } }
    }

    fun enterServer(server: SavedServer) {
        val updated = listOf(server.copy(lastUsed = System.currentTimeMillis())) +
            savedServers().filterNot { it.base == server.base }
        cachedServers = updated
        cachedCurrentBase = server.base
        currentBaseLoaded = true
        prefs.edit()
            .putString(KEY_SERVERS, json.encodeToString(ListSerializer(SavedServer.serializer()), updated))
            .putString(KEY_CURRENT_SERVER, server.base)
            .apply()
    }

    fun updateServerLabel(base: String, name: String?, logo: String?) {
        if (name.isNullOrBlank()) return
        val existing = savedServers()
        val match = existing.firstOrNull { it.base == base } ?: return
        if (match.name == name && match.logo == logo) return
        val updated = existing.map { s ->
            if (s.base == base) s.copy(name = name, logo = logo) else s
        }
        cachedServers = updated
        prefs.edit()
            .putString(KEY_SERVERS, json.encodeToString(ListSerializer(SavedServer.serializer()), updated))
            .apply()
    }

    fun leaveServer() {
        if (currentBaseLoaded && cachedCurrentBase == null) return
        if (!currentBaseLoaded && !prefs.contains(KEY_CURRENT_SERVER)) {
            currentBaseLoaded = true
            cachedCurrentBase = null
            return
        }
        cachedCurrentBase = null
        currentBaseLoaded = true
        prefs.edit().remove(KEY_CURRENT_SERVER).apply()
    }

    fun forgetServer(base: String) {
        val updated = savedServers().filterNot { it.base == base }
        cachedServers = updated
        val editor = prefs.edit()
            .putString(KEY_SERVERS, json.encodeToString(ListSerializer(SavedServer.serializer()), updated))
        if (currentServerBase() == base || prefs.getString(KEY_CURRENT_SERVER, null) == base) {
            cachedCurrentBase = null
            currentBaseLoaded = true
            editor.remove(KEY_CURRENT_SERVER)
        }
        editor.apply()
        clearCredentials(base)
    }

    fun readCredentials(base: String): StoredCredentials? = readCredMap()[base]

    fun saveCredentials(base: String, creds: StoredCredentials, cachedUser: UserDto? = null) {
        val map = readCredMap().toMutableMap()
        map[base] = creds
        cachedCreds = map
        val editor = prefs.edit()
            .putString(KEY_CREDENTIALS, json.encodeToString(credMapSerializer, map))
        if (cachedUser != null) {
            val users = readUserMap().toMutableMap()
            users[base] = cachedUser
            cachedUsers = users
            editor.putString(KEY_CACHED_USERS, json.encodeToString(userMapSerializer, users))
        }
        editor.apply()
    }

    fun readCachedUser(base: String): UserDto? = readUserMap()[base]

    fun saveServerInfo(base: String, info: PublicSystemInfo) {
        val map = readServerInfoMap().toMutableMap()
        map[base] = info
        cachedServerInfos = map
        prefs.edit().putString(KEY_CACHED_SERVER_INFO, json.encodeToString(serverInfoMapSerializer, map)).apply()
    }

    fun readCachedServerInfo(base: String): PublicSystemInfo? = readServerInfoMap()[base]

    fun saveSyncedPrefs(base: String, userId: String, syncedPrefs: Map<String, String>) {
        val key = "$base|$userId"
        val map = readSyncedPrefsMap().toMutableMap()
        if (map[key] == syncedPrefs) return
        map[key] = syncedPrefs
        cachedPrefsByKey = map
        prefs.edit().putString(KEY_CACHED_SYNCED_PREFS, json.encodeToString(syncedPrefsMapSerializer, map)).apply()
    }

    fun readSyncedPrefs(base: String, userId: String): Map<String, String> =
        readSyncedPrefsMap()["$base|$userId"].orEmpty()

    fun clearCredentials(base: String) {
        val map = readCredMap().toMutableMap()
        val users = readUserMap().toMutableMap()
        val removedCred = map.remove(base) != null
        val removedUser = users.remove(base) != null
        if (!removedCred && !removedUser) return
        cachedCreds = map
        cachedUsers = users
        prefs.edit()
            .putString(KEY_CREDENTIALS, json.encodeToString(credMapSerializer, map))
            .putString(KEY_CACHED_USERS, json.encodeToString(userMapSerializer, users))
            .apply()
    }

    /** Device-only heroMode (never synced to account), defaulting to "corner" on TV. */
    fun heroMode(): String = prefs.getString(KEY_HERO_MODE, "corner") ?: "corner"

    fun setHeroMode(mode: String) {
        prefs.edit().putString(KEY_HERO_MODE, mode).apply()
    }

    private fun readCredMap(): Map<String, StoredCredentials> {
        cachedCreds?.let { return it }
        val raw = prefs.getString(KEY_CREDENTIALS, null)
        val parsed = if (raw == null) {
            emptyMap()
        } else {
            runCatching { json.decodeFromString(credMapSerializer, raw) }.getOrDefault(emptyMap())
        }
        cachedCreds = parsed
        return parsed
    }

    private fun readUserMap(): Map<String, UserDto> {
        cachedUsers?.let { return it }
        val raw = prefs.getString(KEY_CACHED_USERS, null)
        val parsed = if (raw == null) {
            emptyMap()
        } else {
            runCatching { json.decodeFromString(userMapSerializer, raw) }.getOrDefault(emptyMap())
        }
        cachedUsers = parsed
        return parsed
    }

    private fun readServerInfoMap(): Map<String, PublicSystemInfo> {
        cachedServerInfos?.let { return it }
        val raw = prefs.getString(KEY_CACHED_SERVER_INFO, null)
        val parsed = if (raw == null) {
            emptyMap()
        } else {
            runCatching { json.decodeFromString(serverInfoMapSerializer, raw) }.getOrDefault(emptyMap())
        }
        cachedServerInfos = parsed
        return parsed
    }

    private fun readSyncedPrefsMap(): Map<String, Map<String, String>> {
        cachedPrefsByKey?.let { return it }
        val raw = prefs.getString(KEY_CACHED_SYNCED_PREFS, null)
        val parsed = if (raw == null) {
            emptyMap()
        } else {
            runCatching { json.decodeFromString(syncedPrefsMapSerializer, raw) }.getOrDefault(emptyMap())
        }
        cachedPrefsByKey = parsed
        return parsed
    }

    companion object {
        private const val PREFS_NAME = "aiostreams_tv_session"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_SERVERS = "servers"
        private const val KEY_CURRENT_SERVER = "current_server"
        private const val KEY_CREDENTIALS = "credentials"
        private const val KEY_CACHED_USERS = "cached_users"
        private const val KEY_CACHED_SERVER_INFO = "cached_server_info"
        private const val KEY_CACHED_SYNCED_PREFS = "cached_synced_prefs"
        private const val KEY_HERO_MODE = "hero_mode"

        private val credMapSerializer = MapSerializer(String.serializer(), StoredCredentials.serializer())
        private val userMapSerializer = MapSerializer(String.serializer(), UserDto.serializer())
        private val serverInfoMapSerializer = MapSerializer(String.serializer(), PublicSystemInfo.serializer())
        private val syncedPrefsMapSerializer = MapSerializer(
            String.serializer(),
            MapSerializer(String.serializer(), String.serializer()),
        )
    }
}
