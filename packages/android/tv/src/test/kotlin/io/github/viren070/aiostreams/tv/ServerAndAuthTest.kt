package io.github.viren070.aiostreams.tv

import io.github.viren070.aiostreams.tv.api.AuthResult
import io.github.viren070.aiostreams.tv.api.JellyfinClient
import io.github.viren070.aiostreams.tv.api.PickableUser
import io.github.viren070.aiostreams.tv.api.PublicSystemInfo
import io.github.viren070.aiostreams.tv.api.ServerInfo
import io.github.viren070.aiostreams.tv.api.ServerUrlParser
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerAndAuthTest {

    @Test
    fun normalizesBareHostWebAndStremioManifestUrls() {
        assertEquals(
            listOf("http://192.168.1.50:3000/jellyfin", "http://192.168.1.50:3000"),
            ServerUrlParser.candidateBases("192.168.1.50:3000"),
        )
        assertEquals(
            listOf("https://aio.example.com/jellyfin"),
            ServerUrlParser.candidateBases("https://aio.example.com/jellyfin/web/index.html"),
        )
        assertEquals(
            listOf("https://aio.example.com/jellyfin/abc-123/secretpw"),
            ServerUrlParser.candidateBases("stremio://aio.example.com/stremio/abc-123/secretpw/manifest.json"),
        )
        assertEquals(
            listOf("https://aio.example.com/jellyfin/abc-123/secretpw"),
            ServerUrlParser.candidateBases("https://aio.example.com/stremio/abc-123/secretpw/v/2/manifest.json"),
        )
        assertEquals(
            listOf("http://[::1]:8096/jellyfin", "http://[::1]:8096"),
            ServerUrlParser.candidateBases("[::1]:8096"),
        )
    }

    @Test
    fun parsesDisplayPreferencesWithNullValuesAndCoercedDefaults() {
        val prefs = JellyfinClient.json.decodeFromString(
            io.github.viren070.aiostreams.tv.api.DisplayPreferencesDto.serializer(),
            """{"CustomPrefs":{"tvhome":null,"dashboardTheme":null,"mergeNextUp":"true"}}""",
        )
        assertEquals(null, prefs.customPrefs["tvhome"])
        assertEquals("true", prefs.customPrefs["mergeNextUp"])

        val rawInfo = JellyfinClient.json.decodeFromString(
            PublicSystemInfo.serializer(),
            """{"Id":"s1","ServerName":"Stock","aiostreams":{"pinSignIn":null,"features":null}}""",
        )
        assertEquals("Stock", rawInfo.serverName)
        assertFalse(rawInfo.aiostreams?.pinSignIn ?: true)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsBlankServerInput() {
        ServerUrlParser.candidateBases("   ")
    }

    @Test
    fun buildsMediaBrowserAuthHeaderWithAndWithoutToken() {
        val http = OkHttpClient()
        val anon = JellyfinClient(http, "https://aio.example.com/jellyfin", "dev123", "Amazon AFTKRT", "0.21.0")
        assertEquals(
            """MediaBrowser Client="AIOStreams Android TV", Device="Amazon%20AFTKRT", DeviceId="dev123", Version="0.21.0"""",
            anon.authorization,
        )
        val authed = anon.withToken("tok-999")
        assertTrue(authed.authorization.endsWith("""Token="tok-999""""))
    }

    @Test
    fun parsesAioStreamsPublicInfoAndPickableUsers() {
        val rawInfo = JellyfinClient.json.decodeFromString(
            PublicSystemInfo.serializer(),
            """{"Id":"srv1","ServerName":"My AIO","aiostreams":{"pinSignIn":true,"features":{"users":1,"clientHints":1},"version":{"tag":"v2.39.0","channel":"stable"}}}""",
        )
        val info = ServerInfo.from(rawInfo)
        assertEquals("My AIO", info.name)
        assertFalse(info.stock)
        assertTrue(info.pinSignIn)
        assertTrue(info.hasFeature("users"))
        assertTrue(info.hasFeature("clientHints"))
        assertEquals("v2.39.0", info.version)

        val auth = JellyfinClient.json.decodeFromString(
            AuthResult.serializer(),
            """{"AccessToken":"t1","ServerId":"srv1","User":{"Id":"u1","Name":"Talha","HasPassword":true}}""",
        )
        assertEquals("t1", auth.accessToken)
        assertEquals("Talha", auth.user?.name)

        val pickable = JellyfinClient.json.decodeFromString(
            PickableUser.serializer(),
            """{"user":{"Id":"u2","Name":"Kids"},"needs":"pin"}""",
        )
        assertEquals("Kids", pickable.user.name)
        assertEquals("pin", pickable.needs)
    }
}
