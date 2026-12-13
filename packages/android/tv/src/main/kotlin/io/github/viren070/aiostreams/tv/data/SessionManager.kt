package io.github.viren070.aiostreams.tv.data

import android.os.Build
import io.github.viren070.aiostreams.logs.AppLog
import io.github.viren070.aiostreams.tv.BuildConfig
import io.github.viren070.aiostreams.tv.api.ApiException
import io.github.viren070.aiostreams.tv.api.AuthResult
import io.github.viren070.aiostreams.tv.api.ConnectionException
import io.github.viren070.aiostreams.tv.api.JellyfinClient
import io.github.viren070.aiostreams.tv.api.PickableUser
import io.github.viren070.aiostreams.tv.api.SavedServer
import io.github.viren070.aiostreams.tv.api.ServerInfo
import io.github.viren070.aiostreams.tv.api.StoredCredentials
import io.github.viren070.aiostreams.tv.api.UserDto
import io.github.viren070.aiostreams.tv.api.suspendRunCatching
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

enum class ServerProbeState { CHECKING, SIGNED_IN, SIGNED_OUT, UNREACHABLE }

data class ServerRowStatus(
    val server: SavedServer,
    val state: ServerProbeState = ServerProbeState.CHECKING,
    val signedInUser: String? = null,
)

sealed interface SessionPhase {
    data class Loading(val message: String = "Connecting…") : SessionPhase

    data class Servers(
        val rows: List<ServerRowStatus>,
        val busy: Boolean = false,
        val error: String? = null,
    ) : SessionPhase

    data class SignIn(
        val server: SavedServer,
        val info: ServerInfo,
        val publicUsers: List<UserDto>,
        val quickConnectEnabled: Boolean,
        val quickConnectCode: String? = null,
        val quickConnectExpired: Boolean = false,
        val busy: Boolean = false,
        val needPinFor: Pair<String, String>? = null, // original (username, password) when server asks "PIN required"
        val error: String? = null,
    ) : SessionPhase

    data class ProfilePicker(
        val server: SavedServer,
        val info: ServerInfo,
        val client: JellyfinClient,
        val currentUser: UserDto?,
        val previousPrefs: Map<String, String> = emptyMap(),
        val users: List<PickableUser>,
        val busy: Boolean = false,
        val error: String? = null,
    ) : SessionPhase

    data class Unreachable(
        val server: SavedServer,
        val reason: String,
    ) : SessionPhase

    data class Ready(
        val server: SavedServer,
        val info: ServerInfo,
        val client: JellyfinClient,
        val user: UserDto,
        val syncedPrefs: Map<String, String>,
    ) : SessionPhase
}

class SessionManager(
    private val http: OkHttpClient,
    val store: SessionStore,
    private val scope: CoroutineScope,
) {
    private val deviceName: String =
        listOfNotNull(Build.MANUFACTURER?.takeIf { it.isNotBlank() }, Build.MODEL?.takeIf { it.isNotBlank() })
            .distinct()
            .joinToString(" ")
            .ifBlank { "Fire TV" }

    @Volatile private var deviceId: String = ""
    private var foreground = true

    private val _phase = MutableStateFlow<SessionPhase>(SessionPhase.Loading())
    val phase: StateFlow<SessionPhase> = _phase.asStateFlow()

    private var activeJob: Job? = null
    private var probeJob: Job? = null
    private var quickConnectJob: Job? = null

    fun start() {
        cancelAllJobs()
        _phase.value = SessionPhase.Loading()
        activeJob = scope.launch {
            val boot = withContext(Dispatchers.IO) {
                deviceId = store.deviceId()
                val currentBase = store.currentServerBase()
                val target = store.savedServers().firstOrNull { it.base == currentBase } ?: return@withContext null
                val stored = store.readCredentials(target.base)
                val cachedUser = store.readCachedUser(target.base)
                val cachedRawInfo = store.readCachedServerInfo(target.base)
                val cachedPrefs = if (cachedUser != null) store.readSyncedPrefs(target.base, cachedUser.id) else emptyMap()
                BootSnapshot(target, stored, cachedUser, cachedRawInfo, cachedPrefs)
            }
            if (boot == null) {
                showServers()
                return@launch
            }
            // Instant cold start: render cached session immediately, then validate & refresh in background.
            if (boot.stored != null && boot.cachedUser != null && boot.cachedRawInfo != null) {
                val cachedInfo = ServerInfo.from(boot.cachedRawInfo)
                JellyfinClient.allowHints(boot.server.base, cachedInfo.hasFeature("clientHints"))
                val client = newClient(boot.server.base, boot.stored.token)
                _phase.value = SessionPhase.Ready(
                    server = boot.server,
                    info = cachedInfo,
                    client = client,
                    user = boot.cachedUser,
                    syncedPrefs = boot.cachedPrefs,
                )
                refreshCachedSession(boot.server, boot.stored, client)
            } else {
                connectToServer(boot.server)
            }
        }
    }

    private data class BootSnapshot(
        val server: SavedServer,
        val stored: StoredCredentials?,
        val cachedUser: UserDto?,
        val cachedRawInfo: io.github.viren070.aiostreams.tv.api.PublicSystemInfo?,
        val cachedPrefs: Map<String, String>,
    )

    private fun refreshCachedSession(
        server: SavedServer,
        stored: StoredCredentials,
        client: JellyfinClient,
    ) {
        activeJob = scope.launch {
            try {
                val (rawInfo, meResult) = coroutineScope {
                    val infoDef = async { suspendRunCatching { client.publicInfo() }.getOrNull() }
                    val meDef = async { suspendRunCatching { client.me() } }
                    infoDef.await() to meDef.await()
                }
                val err = meResult.exceptionOrNull()
                if (err is ApiException && err.status == 401) {
                    store.clearCredentials(server.base)
                    val info = rawInfo?.let(ServerInfo::from)
                        ?: (_phase.value as? SessionPhase.Ready)?.info
                    if (info == null) {
                        connectToServer(server)
                    } else {
                        openSignIn(server, info, client.withToken(null))
                    }
                    return@launch
                }
                val me = meResult.getOrNull() ?: return@launch
                val freshInfo = if (rawInfo != null) {
                    store.saveServerInfo(server.base, rawInfo)
                    ServerInfo.from(rawInfo)
                } else {
                    (_phase.value as? SessionPhase.Ready)?.info ?: return@launch
                }
                JellyfinClient.allowHints(server.base, freshInfo.hasFeature("clientHints"))
                val updatedServer = server.copy(
                    name = freshInfo.name?.takeIf { it.isNotBlank() } ?: server.name,
                    logo = freshInfo.logo ?: server.logo,
                )
                store.updateServerLabel(server.base, updatedServer.name, updatedServer.logo)
                store.saveCredentials(server.base, stored, cachedUser = me)
                enterReady(updatedServer, freshInfo, client, me)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Keep cached Ready session usable when offline / transient error.
            }
        }
    }

    fun onForeground() {
        foreground = true
        val cur = _phase.value
        if (cur is SessionPhase.SignIn && cur.quickConnectEnabled && quickConnectJob?.isActive != true && !cur.quickConnectExpired) {
            startQuickConnect()
        }
    }

    fun onBackground() {
        foreground = false
        quickConnectJob?.cancel()
        quickConnectJob = null
    }

    fun showServers(error: String? = null) {
        cancelAllJobs()
        store.leaveServer()
        val servers = store.savedServers()
        val initial = servers.map { ServerRowStatus(it, ServerProbeState.CHECKING) }
        _phase.value = SessionPhase.Servers(rows = initial, error = error)
        if (servers.isEmpty()) return

        probeJob = scope.launch {
            servers.forEachIndexed { idx, srv ->
                launch {
                    val status = probeServer(srv)
                    val cur = _phase.value as? SessionPhase.Servers ?: return@launch
                    val next = cur.rows.toMutableList()
                    if (idx < next.size && next[idx].server.base == srv.base) {
                        next[idx] = status
                        _phase.value = cur.copy(rows = next)
                    }
                }
            }
        }
    }

    fun addServer(input: String) {
        val cur = _phase.value as? SessionPhase.Servers ?: return
        if (cur.busy) return
        _phase.value = cur.copy(busy = true, error = null)
        activeJob?.cancel()
        activeJob = scope.launch {
            try {
                val found = JellyfinClient.findServer(http, input)
                probeJob?.cancel()
                store.enterServer(found)
                connectToServer(found)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val now = _phase.value as? SessionPhase.Servers ?: return@launch
                _phase.value = now.copy(busy = false, error = e.message ?: "Could not connect to server.")
            }
        }
    }

    fun selectServer(server: SavedServer) {
        store.enterServer(server)
        connectToServer(server)
    }

    fun removeServer(server: SavedServer) {
        store.forgetServer(server.base)
        showServers()
    }

    fun retryCurrentServer() {
        val cur = _phase.value
        val srv = when (cur) {
            is SessionPhase.Unreachable -> cur.server
            else -> store.savedServers().firstOrNull { it.base == store.currentServerBase() }
        }
        if (srv != null) connectToServer(srv) else showServers()
    }

    /** Central 401 handler for browse/playback requests in later checkpoints. */
    fun handleUnauthorized() {
        val cur = _phase.value as? SessionPhase.Ready ?: return
        cancelAllJobs()
        store.clearCredentials(cur.server.base)
        activeJob = scope.launch {
            openSignIn(cur.server, cur.info, cur.client.withToken(null))
        }
    }

    fun connectToServer(server: SavedServer) {
        cancelAllJobs()
        _phase.value = SessionPhase.Loading("Connecting to ${server.name}…")
        activeJob = scope.launch {
            if (deviceId.isEmpty()) {
                deviceId = withContext(Dispatchers.IO) { store.deviceId() }
            }
            val stored = store.readCredentials(server.base)
            val client = newClient(server.base, stored?.token)
            try {
                val (rawInfo, meUser) = coroutineScope {
                    val infoDeferred = async { client.publicInfo() }
                    val meDeferred = if (stored != null) async { suspendRunCatching { client.me() } } else null
                    val raw = infoDeferred.await()
                    val meResult = meDeferred?.await()
                    raw to meResult
                }
                val info = ServerInfo.from(rawInfo)
                store.saveServerInfo(server.base, rawInfo)
                JellyfinClient.allowHints(server.base, info.hasFeature("clientHints"))
                val updatedServer = server.copy(
                    name = info.name?.takeIf { it.isNotBlank() } ?: server.name,
                    logo = info.logo ?: server.logo,
                )
                store.updateServerLabel(server.base, updatedServer.name, updatedServer.logo)

                if (stored != null && meUser != null) {
                    val me = meUser.getOrNull()
                    if (me != null) {
                        store.saveCredentials(server.base, stored, cachedUser = me)
                        enterReady(updatedServer, info, client, me)
                        return@launch
                    }
                    val err = meUser.exceptionOrNull()
                    if (err is ApiException && err.status == 401) {
                        // Only HTTP 401 invalidates stored credentials.
                        store.clearCredentials(server.base)
                    } else if (err != null) {
                        _phase.value = SessionPhase.Unreachable(
                            server = updatedServer,
                            reason = err.message ?: "Can't reach the server",
                        )
                        return@launch
                    }
                }
                openSignIn(updatedServer, info, client.withToken(null))
            } catch (e: CancellationException) {
                throw e
            } catch (e: ConnectionException) {
                _phase.value = SessionPhase.Unreachable(server, e.message ?: "Can't reach the server")
            } catch (e: Exception) {
                _phase.value = SessionPhase.Unreachable(server, e.message ?: "Could not reach server")
            }
        }
    }

    private suspend fun openSignIn(server: SavedServer, info: ServerInfo, client: JellyfinClient) {
        val (publicUsers, qcEnabled) = coroutineScope {
            val users = async { suspendRunCatching { client.publicUsers() }.getOrDefault(emptyList()) }
            val qc = async { client.quickConnectEnabled() }
            users.await() to qc.await()
        }
        _phase.value = SessionPhase.SignIn(
            server = server,
            info = info,
            publicUsers = publicUsers,
            quickConnectEnabled = qcEnabled,
        )
        if (qcEnabled && foreground) {
            startQuickConnect()
        }
    }

    fun startQuickConnect() {
        val cur = _phase.value as? SessionPhase.SignIn ?: return
        quickConnectJob?.cancel()
        updateSignIn { it.copy(quickConnectCode = null, quickConnectExpired = false) }
        val client = newClient(cur.server.base, null)
        quickConnectJob = scope.launch {
            try {
                val initiated = client.quickConnectInitiate()
                if (initiated.code.isBlank() || initiated.secret.isBlank()) return@launch
                updateSignIn { it.copy(quickConnectCode = initiated.code, quickConnectExpired = false) }
                val startedAt = System.currentTimeMillis()
                while (System.currentTimeMillis() - startedAt < QUICK_CONNECT_MAX_MS) {
                    delay(3000L)
                    val checked = try {
                        client.quickConnectCheck(initiated.secret)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: ApiException) {
                        if (e.status in 400..499) {
                            updateSignIn { it.copy(quickConnectExpired = true) }
                            return@launch
                        }
                        continue
                    } catch (_: Exception) {
                        continue
                    }
                    if (checked.authenticated) {
                        val now = _phase.value as? SessionPhase.SignIn ?: return@launch
                        if (now.busy) return@launch
                        activeJob?.cancel()
                        updateSignIn { it.copy(busy = true, error = null) }
                        val auth = client.authenticateQuickConnect(initiated.secret)
                        finishAuth(now.server, now.info, auth, offerProfilePicker = true)
                        return@launch
                    }
                }
                updateSignIn { it.copy(quickConnectExpired = true) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.w(TAG, "Quick Connect error: ${e.message}")
                updateSignIn { it.copy(busy = false, error = friendlySignInError(e)) }
            }
        }
    }

    fun signInWithPassword(username: String, password: String) {
        val cur = _phase.value as? SessionPhase.SignIn ?: return
        if (cur.busy) return
        val effectiveUser = username.trim()
        if (effectiveUser.isEmpty() && !cur.info.personal) {
            updateSignIn { it.copy(error = "Enter a username or UUID.") }
            return
        }
        updateSignIn { it.copy(busy = true, error = null) }
        val client = newClient(cur.server.base, null)
        activeJob?.cancel()
        activeJob = scope.launch {
            try {
                val auth = client.authenticateByName(effectiveUser, password)
                val namedSpecificProfile = '/' in effectiveUser
                finishAuth(cur.server, cur.info, auth, offerProfilePicker = !namedSpecificProfile)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                if (e.message == JellyfinClient.PIN_REQUIRED) {
                    updateSignIn {
                        it.copy(
                            busy = false,
                            needPinFor = effectiveUser to password,
                            error = null,
                        )
                    }
                } else {
                    updateSignIn { it.copy(busy = false, error = friendlySignInError(e)) }
                }
            } catch (e: Exception) {
                updateSignIn { it.copy(busy = false, error = friendlySignInError(e)) }
            }
        }
    }

    fun submitSecondStepPin(pin: String) {
        val cur = _phase.value as? SessionPhase.SignIn ?: return
        if (cur.busy) return
        val (user, pw) = cur.needPinFor ?: return
        val cleanPin = pin.trim()
        if (cleanPin.length < 4) {
            updateSignIn { it.copy(error = "Enter your PIN.") }
            return
        }
        updateSignIn { it.copy(busy = true, error = null) }
        val client = newClient(cur.server.base, null)
        activeJob?.cancel()
        activeJob = scope.launch {
            try {
                val auth = client.authenticateByName(user, "$pw/$cleanPin")
                finishAuth(cur.server, cur.info, auth, offerProfilePicker = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                // Server replies "PIN required" on wrong PIN too; keep original (user, pw) intact.
                val msg = if (e.message == JellyfinClient.PIN_REQUIRED) {
                    "That did not match. Try again."
                } else {
                    friendlySignInError(e)
                }
                updateSignIn { it.copy(busy = false, error = msg) }
            } catch (e: Exception) {
                updateSignIn { it.copy(busy = false, error = friendlySignInError(e)) }
            }
        }
    }

    fun cancelSecondStepPin() {
        updateSignIn { it.copy(needPinFor = null, error = null) }
    }

    fun openProfilePicker() {
        val cur = _phase.value as? SessionPhase.Ready ?: return
        if (!cur.info.hasFeature("users")) return
        activeJob?.cancel()
        activeJob = scope.launch {
            try {
                val users = cur.client.pickableUsers()
                if (users.isEmpty()) return@launch
                _phase.value = SessionPhase.ProfilePicker(
                    server = cur.server,
                    info = cur.info,
                    client = cur.client,
                    currentUser = cur.user,
                    previousPrefs = cur.syncedPrefs,
                    users = users,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.w(TAG, "Could not list profiles: ${e.message}")
            }
        }
    }

    fun cancelProfilePicker() {
        val cur = _phase.value as? SessionPhase.ProfilePicker ?: return
        activeJob?.cancel()
        val prevUser = cur.currentUser
        if (prevUser != null) {
            _phase.value = SessionPhase.Ready(
                server = cur.server,
                info = cur.info,
                client = cur.client,
                user = prevUser,
                syncedPrefs = cur.previousPrefs,
            )
        } else {
            showServers()
        }
    }

    fun switchProfile(target: PickableUser, secret: String? = null) {
        val cur = _phase.value as? SessionPhase.ProfilePicker ?: return
        if (cur.busy) return
        _phase.value = cur.copy(busy = true, error = null)
        activeJob?.cancel()
        activeJob = scope.launch {
            try {
                val auth = cur.client.switchProfile(target.user.id, secret)
                finishAuth(cur.server, cur.info, auth, offerProfilePicker = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val now = _phase.value as? SessionPhase.ProfilePicker ?: return@launch
                _phase.value = now.copy(busy = false, error = friendlySignInError(e))
            }
        }
    }

    fun signOut() {
        val cur = _phase.value as? SessionPhase.Ready ?: return
        cancelAllJobs()
        _phase.value = SessionPhase.Loading("Signing out…")
        activeJob = scope.launch {
            try {
                cur.client.logout()
            } finally {
                store.clearCredentials(cur.server.base)
            }
            openSignIn(cur.server, cur.info, cur.client.withToken(null))
        }
    }

    fun destroy() {
        cancelAllJobs()
    }

    private suspend fun finishAuth(
        server: SavedServer,
        info: ServerInfo,
        auth: AuthResult,
        offerProfilePicker: Boolean,
    ) {
        val token = auth.accessToken?.takeIf { it.isNotBlank() }
            ?: throw ApiException(500, "Server returned no access token.")
        val user = auth.user ?: throw ApiException(500, "Server returned no user.")
        val myJob = currentCoroutineContext()[Job]
        if (quickConnectJob != null && quickConnectJob != myJob) {
            quickConnectJob?.cancel()
            quickConnectJob = null
        }
        store.saveCredentials(
            base = server.base,
            creds = StoredCredentials(
                serverId = auth.serverId.orEmpty(),
                token = token,
                userId = user.id,
            ),
            cachedUser = user,
        )
        val authedClient = newClient(server.base, token)
        // Re-fetch public info with token so per-config branding & feature flags apply.
        val rawFreshInfo = suspendRunCatching { authedClient.publicInfo() }.getOrNull()
        if (rawFreshInfo != null) store.saveServerInfo(server.base, rawFreshInfo)
        val freshInfo = rawFreshInfo?.let(ServerInfo::from) ?: info
        JellyfinClient.allowHints(server.base, freshInfo.hasFeature("clientHints"))
        val updatedServer = server.copy(
            name = freshInfo.name?.takeIf { it.isNotBlank() } ?: server.name,
            logo = freshInfo.logo ?: server.logo,
        )
        store.updateServerLabel(server.base, updatedServer.name, updatedServer.logo)

        if (offerProfilePicker && freshInfo.hasFeature("users")) {
            val pickable = suspendRunCatching { authedClient.pickableUsers() }.getOrDefault(emptyList())
            if (pickable.size > 1) {
                _phase.value = SessionPhase.ProfilePicker(
                    server = updatedServer,
                    info = freshInfo,
                    client = authedClient,
                    currentUser = null,
                    users = pickable,
                )
                return
            }
        }
        enterReady(updatedServer, freshInfo, authedClient, user)
    }

    private suspend fun enterReady(
        server: SavedServer,
        info: ServerInfo,
        client: JellyfinClient,
        user: UserDto,
    ) {
        val everyoneId = user.aiostreams?.everyone
        val (basePrefs, userPrefs) = coroutineScope {
            val shared = if (!everyoneId.isNullOrBlank() && everyoneId != user.id) {
                async { suspendRunCatching { client.displayPreferences(everyoneId) }.getOrDefault(emptyMap()) }
            } else {
                null
            }
            val own = async { suspendRunCatching { client.displayPreferences(user.id) }.getOrDefault(emptyMap()) }
            (shared?.await() ?: emptyMap()) to own.await()
        }
        val mergedPrefs = basePrefs + userPrefs
        store.saveSyncedPrefs(server.base, user.id, mergedPrefs)
        _phase.value = SessionPhase.Ready(
            server = server,
            info = info,
            client = client,
            user = user,
            syncedPrefs = mergedPrefs,
        )
    }

    private suspend fun probeServer(server: SavedServer): ServerRowStatus {
        val stored = store.readCredentials(server.base)
        val client = newClient(server.base, stored?.token)
        return try {
            val rawInfo = client.publicInfo()
            val info = ServerInfo.from(rawInfo)
            val updated = server.copy(
                name = info.name?.takeIf { it.isNotBlank() } ?: server.name,
                logo = info.logo ?: server.logo,
            )
            store.updateServerLabel(server.base, updated.name, updated.logo)
            if (stored == null) {
                ServerRowStatus(updated, ServerProbeState.SIGNED_OUT)
            } else {
                val meRes = suspendRunCatching { client.me() }
                val me = meRes.getOrNull()
                if (me != null) {
                    ServerRowStatus(updated, ServerProbeState.SIGNED_IN, me.name)
                } else {
                    val err = meRes.exceptionOrNull()
                    if (err is ApiException && err.status == 401) {
                        ServerRowStatus(updated, ServerProbeState.SIGNED_OUT)
                    } else {
                        ServerRowStatus(updated, ServerProbeState.UNREACHABLE)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            ServerRowStatus(server, ServerProbeState.UNREACHABLE)
        }
    }

    private fun newClient(base: String, token: String?): JellyfinClient =
        JellyfinClient(
            http = http,
            base = base,
            deviceId = deviceId.ifEmpty { store.deviceId().also { deviceId = it } },
            deviceName = deviceName,
            clientVersion = BuildConfig.VERSION_NAME,
            token = token,
            onUnauthorized = { scope.launch { handleUnauthorized() } },
        )

    private inline fun updateSignIn(transform: (SessionPhase.SignIn) -> SessionPhase.SignIn) {
        val cur = _phase.value as? SessionPhase.SignIn ?: return
        _phase.value = transform(cur)
    }

    private fun cancelAllJobs() {
        activeJob?.cancel()
        activeJob = null
        probeJob?.cancel()
        probeJob = null
        quickConnectJob?.cancel()
        quickConnectJob = null
    }

    private fun friendlySignInError(err: Throwable): String = when {
        err is ApiException && err.status == 401 -> "That did not match. Try again."
        err is ApiException && err.status == 429 -> "Too many tries. Wait a moment, then try again."
        err is ConnectionException -> "Can't reach the server."
        else -> err.message ?: "Sign in failed."
    }

    companion object {
        private const val TAG = "session"
        private const val QUICK_CONNECT_MAX_MS = 10 * 60_000L
    }
}
