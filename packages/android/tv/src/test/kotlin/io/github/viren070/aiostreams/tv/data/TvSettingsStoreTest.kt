package io.github.viren070.aiostreams.tv.data

import android.content.SharedPreferences
import io.github.viren070.aiostreams.tv.player.NativePlaybackState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TvSettingsStoreTest {

    @Test
    fun `effectiveAutoPlayFirst respects device override over synced prefs`() {
        val store = TvSettingsStore(InMemoryPrefs())

        assertNull(store.autoPlayFirstOverride)
        assertFalse(store.effectiveAutoPlayFirst(emptyMap()))
        assertTrue(store.effectiveAutoPlayFirst(mapOf("autoPlayFirst" to "1")))
        assertTrue(store.effectiveAutoPlayFirst(mapOf("autoPlayFirst" to "true")))
        assertFalse(store.effectiveAutoPlayFirst(mapOf("autoPlayFirst" to "0")))

        store.autoPlayFirstOverride = false
        assertFalse(store.effectiveAutoPlayFirst(mapOf("autoPlayFirst" to "true")))

        store.autoPlayFirstOverride = true
        assertTrue(store.effectiveAutoPlayFirst(emptyMap()))

        store.autoPlayFirstOverride = null
        assertTrue(store.effectiveAutoPlayFirst(mapOf("autoPlayFirst" to "1")))
    }

    @Test
    fun `invalid values are rejected and fall back to safe defaults`() {
        val prefs = InMemoryPrefs()
        val store = TvSettingsStore(prefs)

        store.engine = "vlc"
        assertEquals(NativePlaybackState.ENGINE_AUTO, store.engine)
        store.engine = NativePlaybackState.ENGINE_MPV
        assertEquals(NativePlaybackState.ENGINE_MPV, store.engine)

        store.passthroughMode = "invalid"
        assertEquals(TvSettingsStore.PASSTHROUGH_AUTO, store.passthroughMode)
        store.passthroughMode = TvSettingsStore.PASSTHROUGH_OFF
        assertEquals(TvSettingsStore.PASSTHROUGH_OFF, store.passthroughMode)

        store.dialogueBoost = 99
        assertEquals(0, store.dialogueBoost)
        store.dialogueBoost = 6
        assertEquals(6, store.dialogueBoost)

        store.subtitleScale = 4.0
        assertEquals(1.0, store.subtitleScale, 0.001)
        store.subtitleScale = 1.25
        assertEquals(1.25, store.subtitleScale, 0.001)

        // Preferred language matching must not false-match Ukrainian/French/Commentary for English.
        assertTrue(TvSettingsStore.matchesPreferredLanguage("eng", "English 5.1", listOf("eng")))
        assertTrue(TvSettingsStore.matchesPreferredLanguage("en-US", "English", listOf("eng")))
        assertFalse(TvSettingsStore.matchesPreferredLanguage("ukr", "Ukrainian (Enhanced)", listOf("eng")))
        assertFalse(TvSettingsStore.matchesPreferredLanguage("fre", "French 5.1", listOf("eng")))
        assertFalse(TvSettingsStore.matchesPreferredLanguage("", "Director Commentary", listOf("eng")))

        // Per-codec passthrough allows unchecking dts-hd cleanly.
        assertTrue("dts-hd" in store.passthroughCodecs)
        store.passthroughCodecs = store.passthroughCodecs - "dts-hd"
        assertFalse("dts-hd" in store.passthroughCodecs)
        assertTrue("ac3" in store.passthroughCodecs)

        // Auto-skip intro modes: Off, On, From Episode 2 onward.
        assertFalse(TvSettingsStore.shouldAutoSkipIntro(TvSettingsStore.AUTO_SKIP_INTRO_OFF, 2))
        assertTrue(TvSettingsStore.shouldAutoSkipIntro(TvSettingsStore.AUTO_SKIP_INTRO_ON, 1))
        assertTrue(TvSettingsStore.shouldAutoSkipIntro(TvSettingsStore.AUTO_SKIP_INTRO_ON, null))
        assertFalse(TvSettingsStore.shouldAutoSkipIntro(TvSettingsStore.AUTO_SKIP_INTRO_FROM_EP2, 1))
        assertFalse(TvSettingsStore.shouldAutoSkipIntro(TvSettingsStore.AUTO_SKIP_INTRO_FROM_EP2, null))
        assertTrue(TvSettingsStore.shouldAutoSkipIntro(TvSettingsStore.AUTO_SKIP_INTRO_FROM_EP2, 2))
        assertTrue(TvSettingsStore.shouldAutoSkipIntro(TvSettingsStore.AUTO_SKIP_INTRO_FROM_EP2, 10))

        // Per-show subtitle persistence: Off by default for new show, On until explicitly turned off.
        assertFalse(store.showSubtitlesEnabled("show-1"))
        store.setShowSubtitles("show-1", enabled = true, language = "eng")
        assertTrue(store.showSubtitlesEnabled("show-1"))
        assertEquals("eng", store.showSubtitleLanguage("show-1"))
        assertFalse(store.showSubtitlesEnabled("show-2"))
        store.setShowSubtitles("show-1", enabled = false)
        assertFalse(store.showSubtitlesEnabled("show-1"))
        assertEquals(null, store.showSubtitleLanguage("show-1"))
    }

    private class InMemoryPrefs : SharedPreferences {
        private val map = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = map.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = map[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = map[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = map[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = map[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = map.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private val removals = LinkedHashSet<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) pending[key] = values }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) removals += key }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) map.clear()
                removals.forEach { map.remove(it) }
                map.putAll(pending)
            }
        }
    }
}
