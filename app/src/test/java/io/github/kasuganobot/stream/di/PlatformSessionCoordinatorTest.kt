package io.github.kasuganobot.stream.di

import io.github.kasuganobot.stream.core.model.DanmakuEvent
import io.github.kasuganobot.stream.core.model.LiveCategory
import io.github.kasuganobot.stream.core.model.LiveCategoryGroup
import io.github.kasuganobot.stream.core.model.LiveRoom
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.PlatformAuthHealth
import io.github.kasuganobot.stream.core.model.PlatformAuthStatus
import io.github.kasuganobot.stream.core.model.PlayableStream
import io.github.kasuganobot.stream.core.platform.DanmakuClient
import io.github.kasuganobot.stream.core.platform.LivePlatformExtractor
import io.github.kasuganobot.stream.core.platform.LivePlatformRegistry
import io.github.kasuganobot.stream.core.platform.PlatformAuthStore
import io.github.kasuganobot.stream.core.platform.PlatformSessionCheckResult
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlatformSessionCoordinatorTest {

    private class InMemoryPlatformAuthStore : PlatformAuthStore {
        private val lock = Any()
        private val _cookiesFlow = MutableStateFlow<Map<Platform, String>>(emptyMap())
        private val _authHealthFlow = MutableStateFlow(
            Platform.entries.associateWith { p ->
                PlatformAuthHealth(platform = p, status = PlatformAuthStatus.NOT_LOGGED_IN)
            }
        )

        override val cookiesFlow: StateFlow<Map<Platform, String>> = _cookiesFlow
        override val authHealthFlow: StateFlow<Map<Platform, PlatformAuthHealth>> = _authHealthFlow

        override fun getCookie(platform: Platform): String =
            synchronized(lock) { _cookiesFlow.value[platform].orEmpty() }

        override suspend fun setCookie(platform: Platform, cookie: String) {
            synchronized(lock) {
                _cookiesFlow.value = _cookiesFlow.value + (platform to cookie.trim())
            }
        }

        override suspend fun updateCookieIfMatch(
            platform: Platform,
            expectedCookie: String,
            newCookie: String
        ): Boolean = synchronized(lock) {
            val current = _cookiesFlow.value[platform].orEmpty().trim()
            if (current != expectedCookie.trim()) return false
            _cookiesFlow.value = _cookiesFlow.value + (platform to newCookie.trim())
            true
        }

        override suspend fun clearCookie(platform: Platform) {
            synchronized(lock) {
                _cookiesFlow.value = _cookiesFlow.value - platform
                _authHealthFlow.value = _authHealthFlow.value + (
                    platform to PlatformAuthHealth(platform = platform, status = PlatformAuthStatus.NOT_LOGGED_IN)
                )
            }
        }

        override fun getAuthHealth(platform: Platform): PlatformAuthHealth = synchronized(lock) {
            _authHealthFlow.value[platform]
                ?: PlatformAuthHealth(platform = platform, status = PlatformAuthStatus.NOT_LOGGED_IN)
        }

        override suspend fun updateAuthHealth(
            platform: Platform,
            transform: (PlatformAuthHealth) -> PlatformAuthHealth
        ) = updateAuthHealth(platform, expectedCookie = null, transform = transform)

        override suspend fun updateAuthHealth(
            platform: Platform,
            expectedCookie: String?,
            transform: (PlatformAuthHealth) -> PlatformAuthHealth
        ) = synchronized(lock) {
            if (expectedCookie != null) {
                val current = _cookiesFlow.value[platform].orEmpty().trim()
                if (current != expectedCookie.trim()) return@synchronized
            }
            val prev = _authHealthFlow.value[platform]
                ?: PlatformAuthHealth(platform = platform, status = PlatformAuthStatus.NOT_LOGGED_IN)
            _authHealthFlow.value = _authHealthFlow.value + (platform to transform(prev))
        }
    }

    private fun buildRegistry(
        inspectHandlers: Map<Platform, suspend (String) -> PlatformSessionCheckResult>
    ): LivePlatformRegistry {
        val extractors = Platform.entries.map { p ->
            object : LivePlatformExtractor {
                override val platform: Platform = p
                override suspend fun getPopularRooms(page: Int) = Result.success(emptyList<LiveRoom>())
                override suspend fun getCategories() = Result.success(emptyList<LiveCategoryGroup>())
                override suspend fun getCategoryRooms(category: LiveCategory, page: Int) = Result.success(emptyList<LiveRoom>())
                override suspend fun searchRooms(keyword: String, page: Int) = Result.success(emptyList<LiveRoom>())
                override suspend fun getRoomDetail(roomId: String) = Result.failure<LiveRoom>(UnsupportedOperationException())
                override suspend fun resolvePlayableStream(
                    roomId: String,
                    preferredQualityId: String?,
                    preferredLineId: String?
                ) = Result.failure<PlayableStream>(UnsupportedOperationException())
                override fun createDanmakuClient(room: LiveRoom): DanmakuClient = object : DanmakuClient {
                    override val events = emptyFlow<DanmakuEvent>()
                    override fun connect() {}
                    override fun disconnect() {}
                }
                override suspend fun inspectAndRenewSession(
                    rawCookie: String,
                    allowRenewal: Boolean
                ): PlatformSessionCheckResult {
                    return inspectHandlers[p]?.invoke(rawCookie)
                        ?: PlatformSessionCheckResult.TransientError("unconfigured")
                }
            }
        }
        return LivePlatformRegistry(extractors)
    }

    @Test
    fun `hung inspectAndRenewSession times out at 10s into TransientError without downgrading VALID`() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val authStore = InMemoryPlatformAuthStore()
        val inspectHandlers = HashMap<Platform, suspend (String) -> PlatformSessionCheckResult>()

        val coordinator = PlatformSessionCoordinator(
            authStore = authStore,
            registry = buildRegistry(inspectHandlers),
            ioDispatcher = ioDispatcher,
            nowEpochMsProvider = { 1_760_000_000_000L + testScheduler.currentTime },
            monotonicNowMsProvider = { testScheduler.currentTime }
        )

        authStore.setCookie(Platform.DOUYIN, "sessionid=dy_valid_token")
        inspectHandlers[Platform.DOUYIN] = {
            PlatformSessionCheckResult.Valid(
                accountName = "流光抖音号",
                accountId = "8888",
                statusMessage = "登录有效"
            )
        }

        val initial = coordinator.verifyPlatformSession(Platform.DOUYIN, force = true)
        assertEquals(PlatformAuthStatus.VALID, initial.status)
        assertEquals("流光抖音号", initial.accountName)

        // Simulate 44-second live.douyin.com/passport/token/beat/v2/ hang
        inspectHandlers[Platform.DOUYIN] = {
            delay(44_000L)
            PlatformSessionCheckResult.Expired("不应到达")
        }

        val deferred = async {
            coordinator.verifyPlatformSession(Platform.DOUYIN, force = true)
        }
        runCurrent()
        assertEquals(PlatformAuthStatus.VERIFYING, authStore.getAuthHealth(Platform.DOUYIN).status)

        advanceTimeBy(9_999L)
        runCurrent()
        assertFalse("Should still be waiting just before 10,000 ms", deferred.isCompleted)

        advanceTimeBy(1L) // Exact 10,000 ms PER_PLATFORM_VERIFY_TIMEOUT_MS
        runCurrent()
        assertTrue("Must fail fast at 10,000 ms instead of hanging 44s", deferred.isCompleted)

        val afterTimeout = deferred.await()
        assertEquals(PlatformAuthStatus.VALID, afterTimeout.status)
        assertFalse(afterTimeout.hasExpiredAlert)
        assertEquals("流光抖音号", afterTimeout.accountName)
        assertEquals("8888", afterTimeout.accountId)
        assertEquals(1_760_000_000_000L + 10_000L, afterTimeout.lastCheckedAtEpochMs)
    }

    @Test
    fun `parent job cancellation during inspectAndRenewSession restores durable status and rethrows CancellationException`() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val authStore = InMemoryPlatformAuthStore()
        val entered = CompletableDeferred<Unit>()
        val inspectHandlers = mapOf<Platform, suspend (String) -> PlatformSessionCheckResult>(
            Platform.BILIBILI to {
                entered.complete(Unit)
                delay(30_000L)
                PlatformSessionCheckResult.Valid(accountName = "B站用户")
            }
        )

        val coordinator = PlatformSessionCoordinator(
            authStore = authStore,
            registry = buildRegistry(inspectHandlers),
            ioDispatcher = ioDispatcher,
            nowEpochMsProvider = { 1_760_000_000_000L + testScheduler.currentTime },
            monotonicNowMsProvider = { testScheduler.currentTime }
        )

        authStore.setCookie(Platform.BILIBILI, "SESSDATA=bili_tok")
        authStore.updateAuthHealth(Platform.BILIBILI) {
            PlatformAuthHealth(
                platform = Platform.BILIBILI,
                status = PlatformAuthStatus.VALID,
                accountName = "B站用户",
                accountId = "100"
            )
        }

        val job = async {
            coordinator.verifyPlatformSession(Platform.BILIBILI, force = true)
        }
        runCurrent()
        entered.await()
        assertEquals(PlatformAuthStatus.VERIFYING, authStore.getAuthHealth(Platform.BILIBILI).status)

        job.cancel(CancellationException("Parent scope cancelled"))
        job.join()

        assertTrue(job.isCancelled)
        assertEquals(PlatformAuthStatus.VALID, authStore.getAuthHealth(Platform.BILIBILI).status)
        assertEquals("B站用户", authStore.getAuthHealth(Platform.BILIBILI).accountName)
    }

    @Test
    fun `verifyAllPlatformSessions does not crash when updateAuthHealth throws IOException from pending restore barrier`() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val delegateStore = InMemoryPlatformAuthStore()
        var blockAuthHealthWrites = true
        val inspectCalls = AtomicInteger(0)

        val barrierAuthStore = object : PlatformAuthStore by delegateStore {
            override suspend fun updateAuthHealth(
                platform: Platform,
                transform: (PlatformAuthHealth) -> PlatformAuthHealth
            ) {
                if (blockAuthHealthWrites) {
                    throw IOException("pending restore cannot be reconciled")
                }
                delegateStore.updateAuthHealth(platform, transform)
            }

            override suspend fun updateAuthHealth(
                platform: Platform,
                expectedCookie: String?,
                transform: (PlatformAuthHealth) -> PlatformAuthHealth
            ) {
                if (blockAuthHealthWrites) {
                    throw IOException("pending restore cannot be reconciled")
                }
                delegateStore.updateAuthHealth(platform, expectedCookie, transform)
            }
        }

        val inspectHandlers = mapOf<Platform, suspend (String) -> PlatformSessionCheckResult>(
            Platform.BILIBILI to {
                inspectCalls.incrementAndGet()
                PlatformSessionCheckResult.Valid(
                    accountName = "B站用户",
                    accountId = "2026"
                )
            }
        )

        val coordinator = PlatformSessionCoordinator(
            authStore = barrierAuthStore,
            registry = buildRegistry(inspectHandlers),
            ioDispatcher = ioDispatcher,
            nowEpochMsProvider = { 1_760_000_000_000L + testScheduler.currentTime },
            monotonicNowMsProvider = { testScheduler.currentTime }
        )

        delegateStore.setCookie(Platform.BILIBILI, "SESSDATA=saved_cookie")
        delegateStore.updateAuthHealth(Platform.BILIBILI) {
            PlatformAuthHealth(
                platform = Platform.BILIBILI,
                status = PlatformAuthStatus.VALID,
                accountName = "B站用户",
                accountId = "2026"
            )
        }

        // Exact Codex repro: pending-restore barrier throws IOException on updateAuthHealth
        val resultMap = coordinator.verifyAllPlatformSessions(force = true)
        assertEquals(PlatformAuthStatus.VALID, resultMap.getValue(Platform.BILIBILI).status)
        assertEquals(
            "Verification must defer without rotating unpersistable tokens while storage barrier is active",
            0,
            inspectCalls.get()
        )
        assertNull(
            "lastFullCheckMonotonicMs must remain unset so foreground recheck retries once storage recovers",
            coordinator.lastFullCheckMonotonicMs
        )

        // Once the pending restore barrier clears, verification succeeds normally
        blockAuthHealthWrites = false
        val recoveredMap = coordinator.verifyAllPlatformSessions(force = true)
        assertEquals(PlatformAuthStatus.VALID, recoveredMap.getValue(Platform.BILIBILI).status)
        assertEquals(1, inspectCalls.get())
        assertNotNull(coordinator.lastFullCheckMonotonicMs)
    }

    @Test
    fun `storage IOException during cookie CAS renewal or cancellation cleanup never crashes or masks CancellationException`() = runTest {
        val ioDispatcher = StandardTestDispatcher(testScheduler)
        val delegateStore = InMemoryPlatformAuthStore()
        var throwOnCasCookie = true
        var throwOnUpdateHealth = false

        val flakyStore = object : PlatformAuthStore by delegateStore {
            override suspend fun updateCookieIfMatch(
                platform: Platform,
                expectedCookie: String,
                newCookie: String
            ): Boolean {
                if (throwOnCasCookie) {
                    throw IOException("pending restore cannot be reconciled during cookie CAS")
                }
                return delegateStore.updateCookieIfMatch(platform, expectedCookie, newCookie)
            }

            override suspend fun updateAuthHealth(
                platform: Platform,
                expectedCookie: String?,
                transform: (PlatformAuthHealth) -> PlatformAuthHealth
            ) {
                if (throwOnUpdateHealth) {
                    throw IOException("pending restore cannot be reconciled during health write")
                }
                delegateStore.updateAuthHealth(platform, expectedCookie, transform)
            }
        }

        val enteredCancel = CompletableDeferred<Unit>()
        var mode = "renew"
        val inspectHandlers = mapOf<Platform, suspend (String) -> PlatformSessionCheckResult>(
            Platform.DOUYIN to {
                if (mode == "renew") {
                    PlatformSessionCheckResult.Valid(
                        accountName = "抖音号",
                        updatedCookie = "sessionid=rotated_cookie",
                        autoRenewed = true
                    )
                } else {
                    enteredCancel.complete(Unit)
                    delay(30_000L)
                    PlatformSessionCheckResult.Valid(accountName = "抖音号")
                }
            }
        )

        val coordinator = PlatformSessionCoordinator(
            authStore = flakyStore,
            registry = buildRegistry(inspectHandlers),
            ioDispatcher = ioDispatcher,
            nowEpochMsProvider = { 1_760_000_000_000L + testScheduler.currentTime },
            monotonicNowMsProvider = { testScheduler.currentTime }
        )

        delegateStore.setCookie(Platform.DOUYIN, "sessionid=original_cookie")
        delegateStore.updateAuthHealth(Platform.DOUYIN) {
            PlatformAuthHealth(
                platform = Platform.DOUYIN,
                status = PlatformAuthStatus.VALID,
                accountName = "抖音号"
            )
        }

        // Case 1: updateCookieIfMatch throws IOException -> must not crash or falsely record auto-renewal
        val afterCasFail = coordinator.verifyPlatformSession(Platform.DOUYIN, force = true)
        assertEquals(PlatformAuthStatus.VALID, afterCasFail.status)
        assertEquals(0L, afterCasFail.lastAutoRenewedAtEpochMs)
        assertEquals("sessionid=original_cookie", delegateStore.getCookie(Platform.DOUYIN))

        // Case 2: Parent cancels while inspectAndRenewSession is running AND restore updateAuthHealth throws IOException
        // -> must still propagate CancellationException (never crash parent with IOException)
        mode = "cancel"
        throwOnCasCookie = false
        val job = async {
            coordinator.verifyPlatformSession(Platform.DOUYIN, force = true)
        }
        runCurrent()
        enteredCancel.await()
        throwOnUpdateHealth = true
        job.cancel(CancellationException("Parent cancelled"))
        job.join()
        assertTrue(job.isCancelled)
    }
}
