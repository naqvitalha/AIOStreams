package io.github.viren070.aiostreams.tv.api

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class SavedServer(
    val base: String,
    val name: String,
    val logo: String? = null,
    val lastUsed: Long = 0L,
)

@Serializable
data class StoredCredentials(
    val serverId: String = "",
    val token: String,
    val userId: String,
)

@Serializable
data class PublicSystemInfo(
    @SerialName("Id") val id: String? = null,
    @SerialName("ServerName") val serverName: String? = null,
    val aiostreams: AiostreamsServerExt? = null,
)

@Serializable
data class AiostreamsServerExt(
    val logo: String? = null,
    val configureUrl: String? = null,
    val pinSignIn: Boolean = false,
    val personal: Boolean = false,
    val features: Map<String, Int> = emptyMap(),
    val version: ServerBuildVersion? = null,
)

@Serializable
data class ServerBuildVersion(
    val tag: String? = null,
    val channel: String? = null,
    val commit: String? = null,
)

data class ServerInfo(
    val name: String?,
    val logo: String?,
    val configureUrl: String?,
    val pinSignIn: Boolean,
    val personal: Boolean,
    val features: Map<String, Int>,
    val stock: Boolean,
    val version: String?,
) {
    fun hasFeature(name: String): Boolean = (features[name] ?: 0) > 0

    companion object {
        fun from(raw: PublicSystemInfo): ServerInfo {
            val ext = raw.aiostreams
            val v = ext?.version
            val tag = v?.tag?.takeIf { it.isNotBlank() && it != "unknown" }
            val commit = v?.commit?.takeIf { it.isNotBlank() && it != "unknown" }
            val version = when (v?.channel) {
                "nightly", "dev" -> if (commit != null) "${v.channel} $commit" else v.channel
                else -> tag
            }
            return ServerInfo(
                name = raw.serverName,
                logo = ext?.logo,
                configureUrl = ext?.configureUrl,
                pinSignIn = ext?.pinSignIn ?: false,
                personal = ext?.personal ?: false,
                features = ext?.features ?: emptyMap(),
                stock = ext == null,
                version = version,
            )
        }
    }
}

@Serializable
data class UserConfigurationDto(
    @SerialName("AudioLanguagePreference") val audioLanguagePreference: String? = null,
    @SerialName("AudioLanguages") val audioLanguages: List<String> = emptyList(),
    @SerialName("SubtitleLanguagePreference") val subtitleLanguagePreference: String? = null,
    @SerialName("SubtitleLanguages") val subtitleLanguages: List<String> = emptyList(),
    @SerialName("SubtitleMode") val subtitleMode: String? = null,
)

@Serializable
data class UserDto(
    @SerialName("Id") val id: String = "",
    @SerialName("Name") val name: String = "",
    @SerialName("PrimaryImageTag") val primaryImageTag: String? = null,
    @SerialName("HasPassword") val hasPassword: Boolean = false,
    @SerialName("Configuration") val configuration: UserConfigurationDto? = null,
    val aiostreams: AiostreamsUserExt? = null,
)

@Serializable
data class AiostreamsUserExt(
    val profile: String? = null,
    val owner: Boolean = false,
    val everyone: String? = null,
)

@Serializable
data class AuthRequest(
    @SerialName("Username") val username: String,
    @SerialName("Pw") val pw: String,
)

@Serializable
data class AuthResult(
    @SerialName("User") val user: UserDto? = null,
    @SerialName("AccessToken") val accessToken: String? = null,
    @SerialName("ServerId") val serverId: String? = null,
)

@Serializable
data class QuickConnectResult(
    @SerialName("Secret") val secret: String = "",
    @SerialName("Code") val code: String = "",
    @SerialName("Authenticated") val authenticated: Boolean = false,
)

@Serializable
data class QuickConnectAuthRequest(
    @SerialName("Secret") val secret: String,
)

@Serializable
data class PickableUser(
    val user: UserDto,
    val avatar: String? = null,
    /** "pin" | "password" | "password-pin" | null */
    val needs: String? = null,
)

@Serializable
data class SwitchTokenRequest(
    @SerialName("UserId") val userId: String,
    @SerialName("Pw") val pw: String? = null,
)

@Serializable
data class DisplayPreferencesDto(
    @SerialName("CustomPrefs") val customPrefs: Map<String, String?> = emptyMap(),
)
