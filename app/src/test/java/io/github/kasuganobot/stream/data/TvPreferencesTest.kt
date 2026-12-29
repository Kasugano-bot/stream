package io.github.kasuganobot.stream.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import io.github.kasuganobot.stream.core.media.TV_FULL_HD_RANK
import io.github.kasuganobot.stream.core.model.AppPreferences
import io.github.kasuganobot.stream.core.model.DecodeMode
import io.github.kasuganobot.stream.core.model.Platform
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TvPreferencesTest {
    private class MemoryStore(raw: String? = null) : DataStore<Preferences> {
        override val data = MutableStateFlow(
            raw?.let { preferencesOf(AppPreferencesRepository.KEY_APP_PREFERENCES to it) } ?: emptyPreferences()
        )

        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
            transform(data.value).also { data.value = it }
    }

    @Test
    fun firstRunAndUnreadableRecordsUseDeviceDefaultsWithoutWritingThemBack() = runTest {
        for (record in listOf(null, "invalid", "{}")) {
            val store = MemoryStore(record)
            val phone = AppPreferencesRepository(store, backgroundScope, isTv = false)
            val tv = AppPreferencesRepository(store, backgroundScope, isTv = true)
            phone.awaitLoaded()
            tv.awaitLoaded()
            assertEquals(AppPreferences(), phone.preferencesFlow.value)
            val prefs = tv.preferencesFlow.value
            assertEquals(DecodeMode.HARDWARE_DEFAULT, prefs.decodeMode)
            assertEquals(2, prefs.preferredQualityRank)
            assertFalse(prefs.highRefreshRate)
            assertFalse(prefs.backgroundPlay)
            assertFalse(prefs.autoPiP)
            assertFalse(prefs.autoCheckUpdate)
            assertFalse(prefs.danmakuConfig.enabled)
            assertEquals(24, prefs.danmakuConfig.maxOnScreen)
            assertEquals(18f, prefs.danmakuConfig.fontSizeSp, 0f)
            assertEquals(record, store.data.value[AppPreferencesRepository.KEY_APP_PREFERENCES])
        }
    }

    @Test
    fun existingSmoothSettingCanBeUpgradedToFullHdAndSurvivesRestart() = runTest {
        val store = MemoryStore("""{"preferredQualityRank":3}""")
        val tv = AppPreferencesRepository(store, backgroundScope, isTv = true)
        tv.awaitLoaded()
        assertEquals(3, tv.preferencesFlow.value.preferredQualityRank)
        tv.updatePreferences { it.copy(preferredQualityRank = TV_FULL_HD_RANK) }
        val reopened = AppPreferencesRepository(store, backgroundScope, isTv = true)
        reopened.awaitLoaded()
        assertEquals(TV_FULL_HD_RANK, reopened.preferencesFlow.value.preferredQualityRank)
        assertEquals(DecodeMode.HARDWARE_DEFAULT, reopened.preferencesFlow.value.decodeMode)
        assertFalse(reopened.preferencesFlow.value.danmakuConfig.enabled)
    }

    @Test
    fun displayWorkaroundSurvivesRestartWithoutChangingDecodersOrDefaultPhoneBackups() = runTest {
        val store = MemoryStore()
        val tv = AppPreferencesRepository(store, backgroundScope, isTv = true)
        tv.awaitLoaded()
        assertFalse(tv.preferencesFlow.value.tvTextureOutput)
        tv.updatePreferences { it.copy(tvTextureOutput = true) }
        val restored = AppPreferencesRepository(store, backgroundScope, isTv = true)
        restored.awaitLoaded()
        assertTrue(restored.preferencesFlow.value.tvTextureOutput)
        assertEquals(DecodeMode.HARDWARE_DEFAULT, restored.preferencesFlow.value.decodeMode)
        val phone = AppPreferencesRepository.json.encodeToString(AppPreferences.serializer(), AppPreferences())
        assertFalse(phone.contains("tvTextureOutput"))
    }

    @Test
    fun partialSettingsMergeWithTvDefaultsAndExplicitChoicesSurviveRestart() = runTest {
        val store = MemoryStore("""{"defaultPlatform":"HUYA","danmakuConfig":{"opacity":0.5}}""")
        val tv = AppPreferencesRepository(store, backgroundScope, isTv = true)
        tv.awaitLoaded()
        val initial = tv.preferencesFlow.value
        assertEquals(Platform.HUYA, initial.defaultPlatform)
        assertFalse(initial.backgroundPlay)
        assertEquals(2, initial.preferredQualityRank)
        assertEquals(0.5f, initial.danmakuConfig.opacity, 0f)
        assertFalse(initial.danmakuConfig.enabled)
        assertEquals(24, initial.danmakuConfig.maxOnScreen)

        tv.updateDanmakuConfig { it.copy(enabled = true) }
        tv.updatePreferences { it.copy(preferredQualityRank = 0, decodeMode = DecodeMode.SOFTWARE_ONLY) }
        val reopened = AppPreferencesRepository(store, backgroundScope, isTv = true)
        reopened.awaitLoaded()
        val restored = reopened.preferencesFlow.value
        assertTrue(restored.danmakuConfig.enabled)
        assertEquals(0.5f, restored.danmakuConfig.opacity, 0f)
        assertEquals(0, restored.preferredQualityRank)
        assertEquals(DecodeMode.SOFTWARE_ONLY, restored.decodeMode)
        assertFalse(restored.autoPiP)
    }
}
