package io.github.kasuganobot.stream.di

import io.github.kasuganobot.stream.core.log.AppLog
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlatformAuthHealth
import io.github.kasuganobot.stream.core.model.PlatformAuthStatus
import io.github.kasuganobot.stream.core.platform.LivePlatformRegistry
import io.github.kasuganobot.stream.core.platform.PlatformAuthAnomaly
import io.github.kasuganobot.stream.core.platform.PlatformAuthStore
import io.github.kasuganobot.stream.core.platform.PlatformSessionCheckResult
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * Event-driven, zero-polling platform authentication health & silent renewal coordinator.
 *
 * Guarantees:
 * - Per-[Platform] [Mutex] serialization so concurrent startup/foreground/anomaly/manual checks never race.
 * - Atomic CAS cookie persistence via [PlatformAuthStore.updateCookieIfMatch] so background auto-renewal
 *   can never overwrite a user's concurrent logout or account switch.
 * - Zero false-positive expiration: [PlatformSessionCheckResult.TransientError] (network timeout, DNS error,
 *   HTTP 5xx, rate-limit) strictly restores the pre-check durable status and never downgrades [PlatformAuthStatus.VALID].
 */
internal class PlatformSessionCoordinator(
    private val authStore: PlatformAuthStore,
    private val registry: LivePlatformRegistry,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val nowEpochMsProvider: () -> Long = { System.currentTimeMillis() },
    private val monotonicNowMsProvider: () -> Long = { System.nanoTime() / 1_000_000L }
) {
    private val platformMutexes: Map<Platform, Mutex> =
        Platform.entries.associateWith { Mutex() }

    private val anomalyCooldownLock = Any()
    private val lastAnomalyVerifyAtMs = HashMap<Platform, Long>()
    private val lastInProcessVerifiedAtMs = ConcurrentHashMap<Platform, Long>()

    @Volatile
    var lastFullCheckMonotonicMs: Long? = null
        private set

    fun resetPlatformCooldowns(platform: Platform) {
        synchronized(anomalyCooldownLock) {
            lastAnomalyVerifyAtMs.remove(platform)
        }
        lastInProcessVerifiedAtMs.remove(platform)
    }

    private sealed interface CasCookieOutcome {
        data object Committed : CasCookieOutcome
        data object Mismatch : CasCookieOutcome
        data object StorageError : CasCookieOutcome
    }

    private suspend fun safeUpdateAuthHealth(
        platform: Platform,
        expectedCookie: String? = null,
        stage: String,
        onStorageError: (() -> Unit)? = null,
        transform: (PlatformAuthHealth) -> PlatformAuthHealth
    ): Boolean {
        return try {
            authStore.updateAuthHealth(
                platform = platform,
                expectedCookie = expectedCookie,
                transform = transform
            )
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            onStorageError?.invoke()
            AppLog.w(
                "Auth",
                "Deferred auth health write for ${platform.id} ($stage): ${t.message ?: t.javaClass.simpleName}"
            )
            false
        }
    }

    private suspend fun safeUpdateCookieIfMatch(
        platform: Platform,
        expectedCookie: String,
        newCookie: String,
        onStorageError: (() -> Unit)? = null
    ): CasCookieOutcome {
        return try {
            val committed = authStore.updateCookieIfMatch(
                platform = platform,
                expectedCookie = expectedCookie,
                newCookie = newCookie
            )
            if (committed) CasCookieOutcome.Committed else CasCookieOutcome.Mismatch
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            onStorageError?.invoke()
            AppLog.w(
                "Auth",
                "Deferred renewed cookie persistence for ${platform.id}: ${t.message ?: t.javaClass.simpleName}"
            )
            CasCookieOutcome.StorageError
        }
    }

    suspend fun verifyPlatformSession(
        platform: Platform,
        force: Boolean = true
    ): PlatformAuthHealth = verifyPlatformSessionInternal(
        platform = platform,
        force = force,
        onStorageError = null
    )

    private suspend fun verifyPlatformSessionInternal(
        platform: Platform,
        force: Boolean,
        onStorageError: (() -> Unit)?
    ): PlatformAuthHealth {
        if (!platform.supportsAccountLogin) {
            return PlatformAuthHealth(
                platform = platform,
                status = PlatformAuthStatus.NOT_LOGGED_IN
            )
        }
        return platformMutexes.getValue(platform).withLock {
            val snapshotCookie = authStore.getCookie(platform).trim()
            if (snapshotCookie.isEmpty()) {
                val notLoggedIn = PlatformAuthHealth(
                    platform = platform,
                    status = PlatformAuthStatus.NOT_LOGGED_IN
                )
                safeUpdateAuthHealth(
                    platform = platform,
                    stage = "clear_empty_cookie",
                    onStorageError = onStorageError
                ) { notLoggedIn }
                return@withLock authStore.getAuthHealth(platform)
            }

            val currentHealth = authStore.getAuthHealth(platform)
            val priorDurableHealth = if (
                currentHealth.status == PlatformAuthStatus.VERIFYING ||
                currentHealth.status == PlatformAuthStatus.NOT_LOGGED_IN
            ) {
                currentHealth.copy(platform = platform, status = PlatformAuthStatus.UNVERIFIED)
            } else {
                currentHealth.copy(platform = platform)
            }

            if (!force) {
                val monoNow = monotonicNowMsProvider()
                val nowEpochSec = nowEpochMsProvider() / 1000L
                val lastInProc = lastInProcessVerifiedAtMs[platform]
                val expiringSoon = isExpiringWithinThreshold(
                    health = priorDurableHealth,
                    nowEpochSec = nowEpochSec,
                    thresholdSec = FOREGROUND_EXPIRY_SOON_THRESHOLD_SEC
                )
                if (priorDurableHealth.status != PlatformAuthStatus.UNVERIFIED &&
                    !expiringSoon &&
                    lastInProc != null &&
                    (monoNow - lastInProc) in 0 until MIN_NON_FORCE_RECHECK_INTERVAL_MS
                ) {
                    return@withLock priorDurableHealth
                }
            }

            // Expose transient VERIFYING in memory (DataStore keeps prior durable status on disk).
            // If storage cannot persist (e.g., an unreconciled pending backup restore barrier),
            // defer verification cleanly rather than crashing or rotating unpersistable tokens.
            val markedVerifying = safeUpdateAuthHealth(
                platform = platform,
                expectedCookie = snapshotCookie,
                stage = "mark_verifying",
                onStorageError = onStorageError
            ) { prev ->
                prev.copy(platform = platform, status = PlatformAuthStatus.VERIFYING)
            }
            if (!markedVerifying) {
                return@withLock authStore.getAuthHealth(platform)
            }

            val checkResult = try {
                withContext(ioDispatcher) {
                    withTimeout(PER_PLATFORM_VERIFY_TIMEOUT_MS) {
                        registry.get(platform).inspectAndRenewSession(
                            rawCookie = snapshotCookie,
                            allowRenewal = true
                        )
                    }
                }
            } catch (_: TimeoutCancellationException) {
                try {
                    currentCoroutineContext().ensureActive()
                } catch (ce: CancellationException) {
                    withContext(NonCancellable) {
                        safeUpdateAuthHealth(
                            platform = platform,
                            expectedCookie = snapshotCookie,
                            stage = "restore_after_timeout_cancel",
                            onStorageError = onStorageError
                        ) { priorDurableHealth }
                    }
                    throw ce
                }
                PlatformSessionCheckResult.TransientError("会话巡检超时")
            } catch (ce: CancellationException) {
                withContext(NonCancellable) {
                    safeUpdateAuthHealth(
                        platform = platform,
                        expectedCookie = snapshotCookie,
                        stage = "restore_after_cancel",
                        onStorageError = onStorageError
                    ) { priorDurableHealth }
                }
                throw ce
            } catch (t: Throwable) {
                PlatformSessionCheckResult.TransientError(t.message ?: "网络请求异常")
            }

            // If user logged out or switched cookie while inspectAndRenewSession was running, discard stale result
            val afterCookie = authStore.getCookie(platform).trim()
            if (afterCookie != snapshotCookie) {
                if (afterCookie.isNotEmpty() &&
                    authStore.getAuthHealth(platform).status == PlatformAuthStatus.VERIFYING
                ) {
                    safeUpdateAuthHealth(
                        platform = platform,
                        expectedCookie = afterCookie,
                        stage = "clear_stale_verifying",
                        onStorageError = onStorageError
                    ) {
                        it.copy(platform = platform, status = PlatformAuthStatus.UNVERIFIED)
                    }
                }
                return@withLock authStore.getAuthHealth(platform)
            }

            var didCasUpdateCookie = false
            var effectiveCookie = snapshotCookie
            if (checkResult is PlatformSessionCheckResult.Valid) {
                val cleanedUpdated = checkResult.updatedCookie?.trim().orEmpty()
                if (cleanedUpdated.isNotEmpty() && cleanedUpdated != snapshotCookie) {
                    when (
                        safeUpdateCookieIfMatch(
                            platform = platform,
                            expectedCookie = snapshotCookie,
                            newCookie = cleanedUpdated,
                            onStorageError = onStorageError
                        )
                    ) {
                        CasCookieOutcome.Committed -> {
                            didCasUpdateCookie = true
                            effectiveCookie = cleanedUpdated
                        }
                        CasCookieOutcome.Mismatch -> {
                            // Concurrent logout or fresh login won the race: discard stale Valid result
                            return@withLock authStore.getAuthHealth(platform)
                        }
                        CasCookieOutcome.StorageError -> {
                            // Renewed cookie could not be persisted; restore prior durable status if possible
                            // without falsely claiming auto-renewal succeeded.
                            safeUpdateAuthHealth(
                                platform = platform,
                                expectedCookie = snapshotCookie,
                                stage = "restore_after_cookie_storage_error",
                                onStorageError = onStorageError
                            ) { priorDurableHealth }
                            return@withLock authStore.getAuthHealth(platform)
                        }
                    }
                }
            }

            val nowEpochMs = nowEpochMsProvider()
            val nextHealth = resolveNextAuthHealth(
                platform = platform,
                priorDurableHealth = priorDurableHealth,
                result = checkResult,
                didCasUpdateCookie = didCasUpdateCookie,
                nowEpochMs = nowEpochMs
            )
            val persisted = safeUpdateAuthHealth(
                platform = platform,
                expectedCookie = effectiveCookie,
                stage = "commit_result",
                onStorageError = onStorageError
            ) { nextHealth }
            if (persisted) {
                lastInProcessVerifiedAtMs[platform] = monotonicNowMsProvider()
            }
            authStore.getAuthHealth(platform)
        }
    }

    suspend fun verifyAllPlatformSessions(
        force: Boolean = true
    ): Map<Platform, PlatformAuthHealth> = coroutineScope {
        val hadStorageError = AtomicBoolean(false)
        Platform.loginSupportedEntries.map { platform ->
            async {
                if (authStore.getCookie(platform).isNotBlank()) {
                    verifyPlatformSessionInternal(
                        platform = platform,
                        force = force,
                        onStorageError = { hadStorageError.set(true) }
                    )
                }
            }
        }.awaitAll()
        if (!hadStorageError.get()) {
            lastFullCheckMonotonicMs = monotonicNowMsProvider()
        }
        authStore.authHealthFlow.value
    }

    fun shouldRunForegroundRecheck(): Boolean = shouldRunForegroundAuthCheck(
        cookies = authStore.cookiesFlow.value,
        healthMap = authStore.authHealthFlow.value,
        lastFullCheckMonotonicMs = lastFullCheckMonotonicMs,
        nowMonotonicMs = monotonicNowMsProvider(),
        nowEpochSec = nowEpochMsProvider() / 1000L
    )

    /**
     * Responds immediately to a passive auth rejection / guest-degradation signal when [anomaly.failedCookie]
     * matches the currently active cookie for [anomaly.platform], guarded by a 60s per-platform debounce.
     */
    suspend fun handleAuthAnomaly(anomaly: PlatformAuthAnomaly): PlatformAuthHealth? {
        if (!anomaly.platform.supportsAccountLogin) return null
        val failed = anomaly.failedCookie.trim()
        if (failed.isEmpty()) return null
        val current = authStore.getCookie(anomaly.platform).trim()
        if (current.isEmpty() || failed != current) return null

        val nowMono = monotonicNowMsProvider()
        val allowed = synchronized(anomalyCooldownLock) {
            val lastAt = lastAnomalyVerifyAtMs[anomaly.platform]
            if (lastAt != null && (nowMono - lastAt) in 0 until ANOMALY_VERIFY_COOLDOWN_MS) {
                false
            } else {
                lastAnomalyVerifyAtMs[anomaly.platform] = nowMono
                true
            }
        }
        if (!allowed) return null
        return verifyPlatformSession(anomaly.platform, force = true)
    }

    companion object {
        const val STARTUP_AUTH_INSPECT_DELAY_MS = 2_500L
        const val PER_PLATFORM_VERIFY_TIMEOUT_MS = 10_000L
        const val FOREGROUND_FULL_RECHECK_INTERVAL_MS = 30 * 60_000L
        const val FOREGROUND_EXPIRY_SOON_THRESHOLD_SEC = 15 * 60L
        const val ANOMALY_VERIFY_COOLDOWN_MS = 60_000L
        const val MIN_NON_FORCE_RECHECK_INTERVAL_MS = 30_000L

        internal fun isExpiringWithinThreshold(
            health: PlatformAuthHealth?,
            nowEpochSec: Long,
            thresholdSec: Long = FOREGROUND_EXPIRY_SOON_THRESHOLD_SEC
        ): Boolean {
            val exp = health?.expiresAtEpochSec ?: return false
            return exp > 0L && (exp - nowEpochSec) <= thresholdSec
        }

        internal fun shouldRunForegroundAuthCheck(
            cookies: Map<Platform, String>,
            healthMap: Map<Platform, PlatformAuthHealth>,
            lastFullCheckMonotonicMs: Long?,
            nowMonotonicMs: Long,
            nowEpochSec: Long
        ): Boolean {
            val configuredPlatforms = Platform.loginSupportedEntries.filter { !cookies[it].isNullOrBlank() }
            if (configuredPlatforms.isEmpty()) return false

            if (configuredPlatforms.any { p ->
                    val h = healthMap[p]
                    h == null || h.status == PlatformAuthStatus.UNVERIFIED
                }
            ) {
                return true
            }

            if (configuredPlatforms.any { p ->
                    isExpiringWithinThreshold(healthMap[p], nowEpochSec, FOREGROUND_EXPIRY_SOON_THRESHOLD_SEC)
                }
            ) {
                return true
            }

            if (lastFullCheckMonotonicMs == null ||
                (nowMonotonicMs - lastFullCheckMonotonicMs) >= FOREGROUND_FULL_RECHECK_INTERVAL_MS
            ) {
                return true
            }

            return false
        }

        internal fun resolveNextAuthHealth(
            platform: Platform,
            priorDurableHealth: PlatformAuthHealth,
            result: PlatformSessionCheckResult,
            didCasUpdateCookie: Boolean = false,
            nowEpochMs: Long
        ): PlatformAuthHealth {
            val safePriorStatus = when (priorDurableHealth.status) {
                PlatformAuthStatus.VERIFYING,
                PlatformAuthStatus.NOT_LOGGED_IN -> PlatformAuthStatus.UNVERIFIED
                else -> priorDurableHealth.status
            }

            return when (result) {
                PlatformSessionCheckResult.NotLoggedIn -> PlatformAuthHealth(
                    platform = platform,
                    status = PlatformAuthStatus.NOT_LOGGED_IN,
                    lastCheckedAtEpochMs = nowEpochMs
                )

                is PlatformSessionCheckResult.InvalidFormat -> priorDurableHealth.copy(
                    platform = platform,
                    status = PlatformAuthStatus.INVALID_FORMAT,
                    statusMessage = result.reason.ifBlank { "凭证缺少核心登录字段" },
                    lastCheckedAtEpochMs = nowEpochMs
                )

                is PlatformSessionCheckResult.Valid -> {
                    val autoRenewed = result.autoRenewed || didCasUpdateCookie
                    val resolvedMessage = if (autoRenewed) {
                        result.statusMessage.takeIf { it.isNotBlank() && it.contains("续期") }
                            ?: "凭证已自动续期"
                    } else {
                        result.statusMessage
                    }
                    val resolvedExpires = result.expiresAtEpochSec
                        ?: if (autoRenewed) null else priorDurableHealth.expiresAtEpochSec

                    priorDurableHealth.copy(
                        platform = platform,
                        status = PlatformAuthStatus.VALID,
                        accountName = result.accountName.ifBlank { priorDurableHealth.accountName },
                        accountId = result.accountId.ifBlank { priorDurableHealth.accountId },
                        statusMessage = resolvedMessage,
                        lastCheckedAtEpochMs = nowEpochMs,
                        lastVerifiedValidAtEpochMs = nowEpochMs,
                        lastAutoRenewedAtEpochMs = if (autoRenewed) {
                            nowEpochMs
                        } else {
                            priorDurableHealth.lastAutoRenewedAtEpochMs
                        },
                        expiresAtEpochSec = resolvedExpires
                    )
                }

                is PlatformSessionCheckResult.Expired -> {
                    val preservedName = priorDurableHealth.accountName.ifBlank { result.previousAccountName }
                    val preservedId = priorDurableHealth.accountId.ifBlank { result.previousAccountId }
                    priorDurableHealth.copy(
                        platform = platform,
                        status = PlatformAuthStatus.EXPIRED,
                        accountName = preservedName,
                        accountId = preservedId,
                        statusMessage = result.reason.ifBlank { "登录凭证已过期，请重新登录" },
                        lastCheckedAtEpochMs = nowEpochMs
                    )
                }

                is PlatformSessionCheckResult.TransientError -> {
                    // ZERO FALSE-POSITIVE IRON RULE: Never downgrade VALID to EXPIRED on transient failures!
                    val restoredMessage = if (safePriorStatus == PlatformAuthStatus.VALID) {
                        priorDurableHealth.statusMessage
                    } else {
                        priorDurableHealth.statusMessage.ifBlank { "网络波动，待稍后复核" }
                    }
                    priorDurableHealth.copy(
                        platform = platform,
                        status = safePriorStatus,
                        statusMessage = restoredMessage,
                        lastCheckedAtEpochMs = nowEpochMs
                    )
                }
            }
        }
    }
}
