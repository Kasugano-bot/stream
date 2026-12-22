package io.github.kasuganobot.stream.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import io.github.kasuganobot.stream.core.model.AppPreferences
import io.github.kasuganobot.stream.core.model.DanmakuConfig
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlatformAuthHealth
import io.github.kasuganobot.stream.core.model.PlatformAuthStatus
import io.github.kasuganobot.stream.core.platform.PlatformAuthAnomaly
import io.github.kasuganobot.stream.core.platform.PlatformAuthStore
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

@Serializable
internal data class PendingBackupRestore(
    val txId: String,
    val previousPreferences: AppPreferences
)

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

    private val stateLock = Any()
    private val writeMutex = Mutex()
    private val verifyingOverlay = LinkedHashMap<Platform, PlatformAuthHealth>()

    @Volatile
    private var committedPendingTxId: String? = null

    @Volatile
    internal var pendingRestoreReconciler: (suspend () -> Unit)? = null

    private val _preferencesFlow = MutableStateFlow(AppPreferences())
    val preferencesFlow: StateFlow<AppPreferences> = _preferencesFlow.asStateFlow()

    private val _cookiesFlow = MutableStateFlow<Map<Platform, String>>(emptyMap())
    override val cookiesFlow: StateFlow<Map<Platform, String>> = _cookiesFlow.asStateFlow()

    private val _authHealthFlow = MutableStateFlow<Map<Platform, PlatformAuthHealth>>(
        buildCompleteAuthHealthMap(
            cookies = emptyMap(),
            durableHealth = emptyMap(),
            verifying = emptyMap()
        )
    )
    override val authHealthFlow: StateFlow<Map<Platform, PlatformAuthHealth>> = _authHealthFlow.asStateFlow()

    private val _authAnomalyEvents = MutableSharedFlow<PlatformAuthAnomaly>(
        replay = 0,
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    override val authAnomalyEvents: Flow<PlatformAuthAnomaly> = _authAnomalyEvents.asSharedFlow()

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
                applyPreferencesSnapshot(snapshot)
                initialLoadComplete.complete(Unit)
            }
        }

        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            dataStore.data
                .catch { e ->
                    if (e is IOException) emit(emptyPreferences()) else throw e
                }
                .collect { prefs ->
                    if (!initialLoadComplete.isCompleted) {
                        writeMutex.withLock {
                            if (!initialLoadComplete.isCompleted) {
                                applyPreferencesSnapshot(prefs)
                                initialLoadComplete.complete(Unit)
                            }
                        }
                    } else if (!writeMutex.isLocked) {
                        writeMutex.withLock {
                            val latest = withTimeoutOrNull(50L) {
                                dataStore.data
                                    .catch { e ->
                                        if (e is IOException) emit(emptyPreferences()) else throw e
                                    }
                                    .first()
                            } ?: prefs
                            applyPreferencesSnapshot(latest)
                        }
                    }
                }
        }
    }

    private fun applyPreferencesSnapshot(prefs: Preferences) {
        val decodedPreferences = decodeEffectivePreferences(prefs)
        val decodedCookies = decodeCookies(prefs)
        val decodedHealth = decodeAuthHealth(prefs)
        synchronized(stateLock) {
            verifyingOverlay.keys.removeAll { platform -> decodedCookies[platform].isNullOrBlank() }
            _preferencesFlow.value = decodedPreferences
            _cookiesFlow.value = decodedCookies
            _authHealthFlow.value = buildCompleteAuthHealthMap(
                cookies = decodedCookies,
                durableHealth = decodedHealth,
                verifying = verifyingOverlay
            )
        }
    }

    private fun updateCachedCookieAndHealthState(
        cookies: Map<Platform, String>,
        durableHealth: Map<Platform, PlatformAuthHealth>
    ) {
        synchronized(stateLock) {
            verifyingOverlay.keys.removeAll { platform -> cookies[platform].isNullOrBlank() }
            _cookiesFlow.value = cookies
            _authHealthFlow.value = buildCompleteAuthHealthMap(
                cookies = cookies,
                durableHealth = durableHealth,
                verifying = verifyingOverlay
            )
        }
    }

    suspend fun awaitLoaded() {
        initialLoadComplete.await()
    }

    /**
     * Executes a DataStore write inside [NonCancellable] while [writeMutex] is held so cancelling a
     * caller coroutine can never release [writeMutex] while DataStore's internal actor still has
     * the submitted write in flight.
     */
    private suspend fun editDataStoreAtomic(
        transform: suspend (MutablePreferences) -> Unit
    ): Preferences {
        currentCoroutineContext().ensureActive()
        return withContext(NonCancellable) {
            dataStore.edit(transform)
        }
    }

    /**
     * Fences behind any queued DataStore actor update (without writing to disk when unchanged)
     * before returning the settled [Preferences] snapshot.
     */
    private suspend fun readSettledSnapshot(): Preferences {
        val fenced = try {
            dataStore.edit { }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
        return fenced ?: dataStore.data.first()
    }

    /**
     * Ensures any persisted two-phase backup restore journal is deterministically reconciled
     * BEFORE executing any normal mutation on `pure_stream_preferences`.
     *
     * Lock ordering invariant: never hold `writeMutex` while invoking `pendingRestoreReconciler`
     * (which acquires `BackupManager.restoreMutex -> prefsRepo.writeMutex -> libraryRepo.writeMutex`).
     */
    private suspend fun <T> withReconciledWriteLock(block: suspend () -> T): T {
        var lastReconciledTxId: String? = null
        while (true) {
            currentCoroutineContext().ensureActive()
            var hasResult = false
            var result: Any? = null
            var pendingTxId: String? = null
            writeMutex.withLock {
                val currentSnapshot = dataStore.data.first()
                val pending = decodePendingBackupRestore(currentSnapshot)
                if (pending == null) {
                    result = block()
                    hasResult = true
                } else {
                    pendingTxId = pending.txId
                }
            }
            if (hasResult) {
                @Suppress("UNCHECKED_CAST")
                return result as T
            }
            val txId = pendingTxId
            if (txId != null && txId == lastReconciledTxId) {
                throw IllegalStateException(
                    "Pending backup restore ($txId) remained unresolved after reconciliation"
                )
            }
            val reconciler = pendingRestoreReconciler
                ?: throw IllegalStateException(
                    "Pending backup restore must be reconciled before mutating preferences"
                )
            reconciler.invoke()
            lastReconciledTxId = txId
        }
    }

    /**
     * Waits for any pending two-phase backup restore reconciliation barrier and fences behind any
     * queued DataStore actor update before returning the authoritative persisted [AppPreferences].
     */
    internal suspend fun readReconciledPreferences(): AppPreferences {
        return withReconciledWriteLock {
            val snapshot = readSettledSnapshot()
            val effective = decodeEffectivePreferences(snapshot)
            _preferencesFlow.value = effective
            currentCoroutineContext().ensureActive()
            effective
        }
    }

    /**
     * Atomically updates preferences behind the reconciliation barrier and returns the exact
     * committed [AppPreferences] snapshot.
     */
    internal suspend fun updatePreferencesReturning(
        transform: (AppPreferences) -> AppPreferences
    ): AppPreferences {
        return withReconciledWriteLock {
            val snapshot = editDataStoreAtomic { prefs ->
                val current = decodeEffectivePreferences(prefs)
                val next = transform(current)
                prefs[KEY_APP_PREFERENCES] = json.encodeToString(AppPreferences.serializer(), next)
            }
            val effective = decodeEffectivePreferences(snapshot)
            _preferencesFlow.value = effective
            currentCoroutineContext().ensureActive()
            effective
        }
    }

    suspend fun updatePreferences(transform: (AppPreferences) -> AppPreferences) {
        updatePreferencesReturning(transform)
    }

    internal inner class RestoreTransaction {
        suspend fun readCurrentSnapshot(): Preferences = dataStore.data.first()

        fun decodeRawPreferences(prefs: Preferences): AppPreferences = decodePreferences(prefs)

        fun decodePendingRestore(prefs: Preferences): PendingBackupRestore? =
            decodePendingBackupRestore(prefs)

        suspend fun applySingleStoreRestore(nextPreferences: AppPreferences) {
            val snapshot = editDataStoreAtomic { prefs ->
                prefs[KEY_APP_PREFERENCES] = json.encodeToString(
                    AppPreferences.serializer(),
                    nextPreferences
                )
            }
            committedPendingTxId = null
            _preferencesFlow.value = decodeEffectivePreferences(snapshot)
            currentCoroutineContext().ensureActive()
        }

        suspend fun prepareTwoPhaseRestore(
            txId: String,
            previousPreferences: AppPreferences,
            nextPreferences: AppPreferences
        ) {
            val pending = PendingBackupRestore(
                txId = txId,
                previousPreferences = previousPreferences
            )
            editDataStoreAtomic { prefs ->
                prefs[KEY_APP_PREFERENCES] = json.encodeToString(
                    AppPreferences.serializer(),
                    nextPreferences
                )
                prefs[KEY_PENDING_BACKUP_RESTORE] = json.encodeToString(
                    PendingBackupRestore.serializer(),
                    pending
                )
            }
            // Do not publish nextPreferences to _preferencesFlow until Phase 2 commits.
        }

        fun publishCommittedRestore(txId: String, committedPreferences: AppPreferences) {
            committedPendingTxId = txId
            _preferencesFlow.value = committedPreferences
        }

        suspend fun clearPendingJournal(txId: String) {
            val snapshot = withContext(NonCancellable) {
                dataStore.edit { prefs ->
                    val pending = decodePendingBackupRestore(prefs)
                    if (pending != null && pending.txId == txId) {
                        prefs.remove(KEY_PENDING_BACKUP_RESTORE)
                    }
                }
            }
            if (committedPendingTxId == txId) {
                committedPendingTxId = null
            }
            _preferencesFlow.value = decodeEffectivePreferences(snapshot)
        }

        suspend fun rollbackPreparedRestore(txId: String, previousPreferences: AppPreferences) {
            val snapshot = withContext(NonCancellable) {
                dataStore.edit { prefs ->
                    val pending = decodePendingBackupRestore(prefs)
                    if (pending == null || pending.txId == txId) {
                        prefs[KEY_APP_PREFERENCES] = json.encodeToString(
                            AppPreferences.serializer(),
                            previousPreferences
                        )
                        prefs.remove(KEY_PENDING_BACKUP_RESTORE)
                    }
                }
            }
            if (committedPendingTxId == txId) {
                committedPendingTxId = null
            }
            _preferencesFlow.value = decodeEffectivePreferences(snapshot)
        }
    }

    internal suspend fun <T> withRestoreLock(block: suspend (RestoreTransaction) -> T): T {
        return writeMutex.withLock {
            block(RestoreTransaction())
        }
    }

    internal suspend fun <T> withLockedSnapshot(block: suspend (AppPreferences) -> T): T {
        return writeMutex.withLock {
            val snapshot = readSettledSnapshot()
            block(decodeEffectivePreferences(snapshot))
        }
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
        if (!platform.supportsAccountLogin) return ""
        return _cookiesFlow.value[platform].orEmpty()
    }

    override fun getAuthHealth(platform: Platform): PlatformAuthHealth {
        if (!platform.supportsAccountLogin) {
            return PlatformAuthHealth(
                platform = platform,
                status = PlatformAuthStatus.NOT_LOGGED_IN
            )
        }
        _authHealthFlow.value[platform]?.let { return it }
        val hasCookie = getCookie(platform).isNotBlank()
        return PlatformAuthHealth(
            platform = platform,
            status = if (hasCookie) PlatformAuthStatus.UNVERIFIED else PlatformAuthStatus.NOT_LOGGED_IN
        )
    }

    override suspend fun setCookie(platform: Platform, cookie: String) {
        if (!platform.supportsAccountLogin) return
        val cleaned = cookie.trim()
        withReconciledWriteLock {
            val snapshot = editDataStoreAtomic { prefs ->
                val currentCookies = decodeCookies(prefs).toMutableMap()
                val prevDurableHealth = decodeAuthHealth(prefs)
                val currentHealth = prevDurableHealth.toMutableMap()
                val oldCookie = currentCookies[platform].orEmpty()

                if (cleaned.isEmpty()) {
                    currentCookies.remove(platform)
                    currentHealth.remove(platform)
                    synchronized(stateLock) {
                        verifyingOverlay.remove(platform)
                    }
                } else {
                    currentCookies[platform] = cleaned
                    if (cleaned != oldCookie) {
                        synchronized(stateLock) {
                            verifyingOverlay.remove(platform)
                        }
                        // Unconditionally reset durable health to clean UNVERIFIED whenever a distinct
                        // cookie is explicitly saved (account switch or fresh login), preventing stale
                        // accountName / accountId / auto-renewed metadata from leaking across accounts.
                        currentHealth[platform] = PlatformAuthHealth(
                            platform = platform,
                            status = PlatformAuthStatus.UNVERIFIED
                        )
                    }
                }
                prefs[KEY_PLATFORM_COOKIES] = encodeCookies(currentCookies)
                prefs[KEY_PLATFORM_AUTH_HEALTH] = encodeAuthHealth(currentHealth, prevDurableHealth)
            }
            updateCachedCookieAndHealthState(
                cookies = decodeCookies(snapshot),
                durableHealth = decodeAuthHealth(snapshot)
            )
            currentCoroutineContext().ensureActive()
        }
    }

    override suspend fun updateCookieIfMatch(
        platform: Platform,
        expectedCookie: String,
        newCookie: String
    ): Boolean {
        if (!platform.supportsAccountLogin) return false
        val expected = expectedCookie.trim()
        val replacement = newCookie.trim()
        return withReconciledWriteLock {
            var matched = false
            val snapshot = editDataStoreAtomic { prefs ->
                matched = false
                val currentCookies = decodeCookies(prefs).toMutableMap()
                val prevDurableHealth = decodeAuthHealth(prefs)
                val currentHealth = prevDurableHealth.toMutableMap()
                val stored = currentCookies[platform].orEmpty().trim()
                if (stored == expected) {
                    matched = true
                    if (replacement.isEmpty()) {
                        currentCookies.remove(platform)
                        currentHealth.remove(platform)
                        synchronized(stateLock) {
                            verifyingOverlay.remove(platform)
                        }
                        prefs[KEY_PLATFORM_AUTH_HEALTH] = encodeAuthHealth(currentHealth, prevDurableHealth)
                    } else {
                        currentCookies[platform] = replacement
                    }
                    prefs[KEY_PLATFORM_COOKIES] = encodeCookies(currentCookies)
                }
            }

            if (matched) {
                updateCachedCookieAndHealthState(
                    cookies = decodeCookies(snapshot),
                    durableHealth = decodeAuthHealth(snapshot)
                )
            }
            currentCoroutineContext().ensureActive()
            matched
        }
    }

    override suspend fun clearCookie(platform: Platform) {
        if (!platform.supportsAccountLogin) return
        withReconciledWriteLock {
            val snapshot = editDataStoreAtomic { prefs ->
                val currentCookies = decodeCookies(prefs).toMutableMap()
                val prevDurableHealth = decodeAuthHealth(prefs)
                val currentHealth = prevDurableHealth.toMutableMap()
                currentCookies.remove(platform)
                currentHealth.remove(platform)
                synchronized(stateLock) {
                    verifyingOverlay.remove(platform)
                }
                prefs[KEY_PLATFORM_COOKIES] = encodeCookies(currentCookies)
                prefs[KEY_PLATFORM_AUTH_HEALTH] = encodeAuthHealth(currentHealth, prevDurableHealth)
            }
            updateCachedCookieAndHealthState(
                cookies = decodeCookies(snapshot),
                durableHealth = decodeAuthHealth(snapshot)
            )
            currentCoroutineContext().ensureActive()
        }
    }

    override suspend fun updateAuthHealth(
        platform: Platform,
        transform: (PlatformAuthHealth) -> PlatformAuthHealth
    ) {
        if (!platform.supportsAccountLogin) return
        updateAuthHealth(platform = platform, expectedCookie = null, transform = transform)
    }

    override suspend fun updateAuthHealth(
        platform: Platform,
        expectedCookie: String?,
        transform: (PlatformAuthHealth) -> PlatformAuthHealth
    ) {
        if (!platform.supportsAccountLogin) return
        withReconciledWriteLock {
            var applied = true
            val snapshot = editDataStoreAtomic { prefs ->
                applied = true
                val currentCookies = decodeCookies(prefs)
                val prevDurableHealth = decodeAuthHealth(prefs)
                val currentHealth = prevDurableHealth.toMutableMap()
                val storedCookie = currentCookies[platform].orEmpty().trim()
                val hasCookie = storedCookie.isNotEmpty()

                if (expectedCookie != null && storedCookie != expectedCookie.trim()) {
                    applied = false
                    return@editDataStoreAtomic
                }

                if (!hasCookie) {
                    currentHealth.remove(platform)
                    synchronized(stateLock) {
                        verifyingOverlay.remove(platform)
                    }
                    prefs[KEY_PLATFORM_AUTH_HEALTH] = encodeAuthHealth(currentHealth, prevDurableHealth)
                } else {
                    val baseHealth = synchronized(stateLock) { verifyingOverlay[platform] }
                        ?: currentHealth[platform]
                        ?: PlatformAuthHealth(platform = platform, status = PlatformAuthStatus.UNVERIFIED)
                    val next = transform(baseHealth).copy(platform = platform)

                    if (next.status == PlatformAuthStatus.VERIFYING) {
                        synchronized(stateLock) {
                            verifyingOverlay[platform] = next
                        }
                        val fallbackDurableStatus = prevDurableHealth[platform]?.status
                            ?.takeIf {
                                it != PlatformAuthStatus.VERIFYING &&
                                    it != PlatformAuthStatus.NOT_LOGGED_IN
                            }
                            ?: PlatformAuthStatus.UNVERIFIED
                        currentHealth[platform] = next.copy(status = fallbackDurableStatus)
                    } else {
                        synchronized(stateLock) {
                            verifyingOverlay.remove(platform)
                        }
                        if (next.status == PlatformAuthStatus.NOT_LOGGED_IN) {
                            currentHealth.remove(platform)
                        } else {
                            currentHealth[platform] = next
                        }
                    }
                    prefs[KEY_PLATFORM_AUTH_HEALTH] = encodeAuthHealth(currentHealth, prevDurableHealth)
                }
            }
            if (applied) {
                updateCachedCookieAndHealthState(
                    cookies = decodeCookies(snapshot),
                    durableHealth = decodeAuthHealth(snapshot)
                )
            }
            currentCoroutineContext().ensureActive()
        }
    }

    override fun notifyAuthAnomaly(platform: Platform, failedCookie: String, reason: String) {
        if (!platform.supportsAccountLogin) return
        _authAnomalyEvents.tryEmit(
            PlatformAuthAnomaly(
                platform = platform,
                failedCookie = failedCookie,
                reason = reason
            )
        )
    }

    private fun decodePreferences(prefs: Preferences): AppPreferences {
        val raw = prefs[KEY_APP_PREFERENCES] ?: return AppPreferences()
        return runCatching {
            json.decodeFromString(AppPreferences.serializer(), raw)
        }.getOrElse { AppPreferences() }
    }

    private fun decodePendingBackupRestore(prefs: Preferences): PendingBackupRestore? {
        val raw = prefs[KEY_PENDING_BACKUP_RESTORE] ?: return null
        return runCatching {
            json.decodeFromString(PendingBackupRestore.serializer(), raw)
        }.getOrNull()
    }

    private fun decodeEffectivePreferences(prefs: Preferences): AppPreferences {
        val pending = decodePendingBackupRestore(prefs)
        if (pending != null && pending.txId != committedPendingTxId) {
            return pending.previousPreferences
        }
        return decodePreferences(prefs)
    }

    private fun decodeCookies(prefs: Preferences): Map<Platform, String> {
        val raw = prefs[KEY_PLATFORM_COOKIES] ?: return emptyMap()
        val rawMap = runCatching {
            json.decodeFromString(cookieMapSerializer, raw)
        }.getOrElse { return emptyMap() }

        return buildMap {
            for ((platformId, cookieValue) in rawMap) {
                val platform = resolvePlatformKey(platformId)
                val trimmed = cookieValue.trim()
                if (platform != null && platform.supportsAccountLogin && trimmed.isNotEmpty()) {
                    put(platform, trimmed)
                }
            }
        }
    }

    private fun encodeCookies(cookies: Map<Platform, String>): String {
        val serializable = cookies
            .filter { (platform, value) -> platform.supportsAccountLogin && value.isNotBlank() }
            .mapKeys { (platform, _) -> platform.id }
        return json.encodeToString(cookieMapSerializer, serializable)
    }

    private fun decodeAuthHealth(prefs: Preferences): Map<Platform, PlatformAuthHealth> {
        val raw = prefs[KEY_PLATFORM_AUTH_HEALTH] ?: return emptyMap()
        val rawMap = runCatching {
            json.decodeFromString(authHealthMapSerializer, raw)
        }.getOrElse { return emptyMap() }

        return buildMap {
            for ((platformId, record) in rawMap) {
                val platform = resolvePlatformKey(platformId) ?: continue
                if (!platform.supportsAccountLogin) continue
                val durableStatus = when (record.status) {
                    PlatformAuthStatus.VERIFYING -> PlatformAuthStatus.UNVERIFIED
                    else -> record.status
                }
                if (durableStatus != PlatformAuthStatus.NOT_LOGGED_IN) {
                    put(platform, record.copy(platform = platform, status = durableStatus))
                }
            }
        }
    }

    private fun encodeAuthHealth(
        healthMap: Map<Platform, PlatformAuthHealth>,
        previousDurable: Map<Platform, PlatformAuthHealth>
    ): String {
        val serializable = LinkedHashMap<String, PlatformAuthHealth>()
        for ((platform, record) in healthMap) {
            if (!platform.supportsAccountLogin) continue
            val sanitizedStatus = if (record.status == PlatformAuthStatus.VERIFYING) {
                previousDurable[platform]?.status
                    ?.takeIf {
                        it != PlatformAuthStatus.VERIFYING &&
                            it != PlatformAuthStatus.NOT_LOGGED_IN
                    }
                    ?: PlatformAuthStatus.UNVERIFIED
            } else {
                record.status
            }
            if (sanitizedStatus != PlatformAuthStatus.NOT_LOGGED_IN) {
                serializable[platform.id] = record.copy(
                    platform = platform,
                    status = sanitizedStatus
                )
            }
        }
        return json.encodeToString(authHealthMapSerializer, serializable)
    }

    private fun resolvePlatformKey(platformId: String): Platform? =
        Platform.fromId(platformId)
            ?: Platform.entries.firstOrNull { it.name.equals(platformId, ignoreCase = true) }

    companion object {
        private const val PRELOAD_TIMEOUT_MS = 500L

        internal val KEY_APP_PREFERENCES = stringPreferencesKey("app_preferences_json")
        internal val KEY_PENDING_BACKUP_RESTORE = stringPreferencesKey("pending_backup_restore_json")
        internal val KEY_PLATFORM_COOKIES = stringPreferencesKey("platform_cookies_json")
        internal val KEY_PLATFORM_AUTH_HEALTH = stringPreferencesKey("platform_auth_health_json")

        private val cookieMapSerializer = MapSerializer(String.serializer(), String.serializer())
        private val authHealthMapSerializer =
            MapSerializer(String.serializer(), PlatformAuthHealth.serializer())

        internal val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            coerceInputValues = true
        }

        internal fun buildCompleteAuthHealthMap(
            cookies: Map<Platform, String>,
            durableHealth: Map<Platform, PlatformAuthHealth>,
            verifying: Map<Platform, PlatformAuthHealth>
        ): Map<Platform, PlatformAuthHealth> {
            return Platform.entries.associateWith { platform ->
                if (!platform.supportsAccountLogin) {
                    return@associateWith PlatformAuthHealth(
                        platform = platform,
                        status = PlatformAuthStatus.NOT_LOGGED_IN
                    )
                }
                val cookie = cookies[platform].orEmpty()
                if (cookie.isBlank()) {
                    PlatformAuthHealth(
                        platform = platform,
                        status = PlatformAuthStatus.NOT_LOGGED_IN
                    )
                } else {
                    val transient = verifying[platform]
                    val persisted = durableHealth[platform]
                    when {
                        transient != null -> transient.copy(
                            platform = platform,
                            status = PlatformAuthStatus.VERIFYING
                        )
                        persisted != null &&
                            persisted.status != PlatformAuthStatus.NOT_LOGGED_IN &&
                            persisted.status != PlatformAuthStatus.VERIFYING ->
                            persisted.copy(platform = platform)
                        else -> PlatformAuthHealth(
                            platform = platform,
                            status = PlatformAuthStatus.UNVERIFIED
                        )
                    }
                }
            }
        }
    }
}
