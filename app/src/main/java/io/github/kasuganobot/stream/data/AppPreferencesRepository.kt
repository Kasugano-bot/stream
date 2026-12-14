package io.github.kasuganobot.stream.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import io.github.kasuganobot.stream.core.model.AppPreferences
import io.github.kasuganobot.stream.core.model.DanmakuConfig
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.platform.PlatformAuthStore
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

private val Context.appPreferencesDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "pure_stream_preferences"
)

class AppPreferencesRepository(
    private val dataStore: DataStore<Preferences>,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    preloadInitial: Boolean = false
) : PlatformAuthStore {

    constructor(context: Context) : this(
        dataStore = (context.applicationContext ?: context).appPreferencesDataStore,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        preloadInitial = true
    )

    private val _preferencesFlow = MutableStateFlow(AppPreferences())
    val preferencesFlow: StateFlow<AppPreferences> = _preferencesFlow.asStateFlow()

    private val _cookiesFlow = MutableStateFlow<Map<Platform, String>>(emptyMap())
    override val cookiesFlow: StateFlow<Map<Platform, String>> = _cookiesFlow.asStateFlow()

    private val initialLoadComplete = CompletableDeferred<Unit>()

    init {
        if (preloadInitial) {
            runCatching {
                runBlocking(Dispatchers.IO) {
                    withTimeoutOrNull(PRELOAD_TIMEOUT_MS) {
                        dataStore.data
                            .catch { e ->
                                if (e is IOException) emit(emptyPreferences()) else throw e
                            }
                            .first()
                    }
                }
            }.getOrNull()?.let { snapshot ->
                _preferencesFlow.value = decodePreferences(snapshot)
                _cookiesFlow.value = decodeCookies(snapshot)
                initialLoadComplete.complete(Unit)
            }
        }

        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            dataStore.data
                .catch { e ->
                    if (e is IOException) emit(emptyPreferences()) else throw e
                }
                .collect { prefs ->
                    _preferencesFlow.value = decodePreferences(prefs)
                    _cookiesFlow.value = decodeCookies(prefs)
                    initialLoadComplete.complete(Unit)
                }
        }
    }

    suspend fun awaitLoaded() {
        initialLoadComplete.await()
    }

    suspend fun updatePreferences(transform: (AppPreferences) -> AppPreferences) {
        var updated = _preferencesFlow.value
        dataStore.edit { prefs ->
            val current = decodePreferences(prefs)
            val next = transform(current)
            prefs[KEY_APP_PREFERENCES] = json.encodeToString(AppPreferences.serializer(), next)
            updated = next
        }
        _preferencesFlow.value = updated
    }

    suspend fun updateDanmakuConfig(transform: (DanmakuConfig) -> DanmakuConfig) {
        updatePreferences { current ->
            current.copy(danmakuConfig = transform(current.danmakuConfig))
        }
    }

    suspend fun replacePreferences(newPreferences: AppPreferences) {
        updatePreferences { newPreferences }
    }

    override fun getCookie(platform: Platform): String {
        return _cookiesFlow.value[platform].orEmpty()
    }

    override suspend fun setCookie(platform: Platform, cookie: String) {
        val cleaned = cookie.trim()
        var updatedCookies = _cookiesFlow.value
        dataStore.edit { prefs ->
            val current = decodeCookies(prefs).toMutableMap()
            if (cleaned.isEmpty()) {
                current.remove(platform)
            } else {
                current[platform] = cleaned
            }
            prefs[KEY_PLATFORM_COOKIES] = encodeCookies(current)
            updatedCookies = current.toMap()
        }
        _cookiesFlow.value = updatedCookies
    }

    override suspend fun clearCookie(platform: Platform) {
        var updatedCookies = _cookiesFlow.value
        dataStore.edit { prefs ->
            val current = decodeCookies(prefs).toMutableMap()
            current.remove(platform)
            prefs[KEY_PLATFORM_COOKIES] = encodeCookies(current)
            updatedCookies = current.toMap()
        }
        _cookiesFlow.value = updatedCookies
    }

    private fun decodePreferences(prefs: Preferences): AppPreferences {
        val raw = prefs[KEY_APP_PREFERENCES] ?: return AppPreferences()
        return runCatching {
            json.decodeFromString(AppPreferences.serializer(), raw)
        }.getOrElse { AppPreferences() }
    }

    private fun decodeCookies(prefs: Preferences): Map<Platform, String> {
        val raw = prefs[KEY_PLATFORM_COOKIES] ?: return emptyMap()
        val rawMap = runCatching {
            json.decodeFromString(cookieMapSerializer, raw)
        }.getOrElse { return emptyMap() }

        return buildMap {
            for ((platformId, cookieValue) in rawMap) {
                val platform = Platform.fromId(platformId)
                    ?: Platform.entries.firstOrNull { it.name.equals(platformId, ignoreCase = true) }
                val trimmed = cookieValue.trim()
                if (platform != null && trimmed.isNotEmpty()) {
                    put(platform, trimmed)
                }
            }
        }
    }

    private fun encodeCookies(cookies: Map<Platform, String>): String {
        val serializable = cookies
            .filterValues { it.isNotBlank() }
            .mapKeys { (platform, _) -> platform.id }
        return json.encodeToString(cookieMapSerializer, serializable)
    }

    companion object {
        private const val PRELOAD_TIMEOUT_MS = 500L

        private val KEY_APP_PREFERENCES = stringPreferencesKey("app_preferences_json")
        private val KEY_PLATFORM_COOKIES = stringPreferencesKey("platform_cookies_json")

        private val cookieMapSerializer = MapSerializer(String.serializer(), String.serializer())

        internal val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            coerceInputValues = true
        }
    }
}
