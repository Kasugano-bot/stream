package io.github.kasuganobot.stream.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import io.github.kasuganobot.stream.core.platform.HlsPublishedSegmentPartSpec
import io.github.kasuganobot.stream.core.platform.HlsStreamTapListener
import io.github.kasuganobot.stream.core.platform.HlsTapBootstrap
import io.github.kasuganobot.stream.core.platform.HlsTapByteRange
import io.github.kasuganobot.stream.core.platform.HlsTappedSegment
import io.github.kasuganobot.stream.core.media.HlsPlaylistParser
import java.io.IOException
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.Condition
import java.util.concurrent.locks.ReentrantLock
import kotlin.math.abs
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Optional post-redirect URL accessor for pure-JVM unit test [DataSource] fakes where Android's
 * stubbed [Uri.parse] returns `null`. Production Media3 [DataSource] implementations always expose
 * [DataSource.getUri].
 */
internal interface ResolvedUrlProvider {
    val resolvedUrl: String?
}

/**
 * Thread-safe, zero-disk-I/O HLS playlist metadata registry, always-on `#EXT-X-MAP` initialization
 * segment cache, and clean-EOF media segment multiplexer backing [StreamPlayerController.attachHlsTap].
 *
 * Hot-path design:
 * - [activeListener], [hasIncompatibleExternalAudio], and [currentSourceGeneration] are `@Volatile`
 *   so [TeeingHlsDataSource.read] incurs **0 allocations, 0 copies, and 0 lock acquisitions** on
 *   media segment reads while unattached.
 * - `#EXT-X-MAP` initialization segments (bounded `<= 2` entries, each `<= 512 KiB`) are cached
 *   automatically even while unattached so clicking Record mid-stream on an fMP4 HLS broadcast
 *   delivers [HlsTapBootstrap.initMapBytes] immediately with **0 extra HTTP requests**.
 */
internal class HlsStreamTapHub {

    internal data class TapResourceKey(
        val url: String,
        val byteRange: HlsTapByteRange?
    )

    internal data class RegisteredInitSegment(
        val url: String,
        val byteRange: HlsTapByteRange?,
        val cacheKey: String,
        val hasInvalidByteRange: Boolean = false,
        val sourceScopeRevision: Long = 0L
    )

    internal data class PreOpenRegisteredResource(
        val initSegment: RegisteredInitSegment?,
        val mediaSegment: RegisteredMediaSegment?,
        val sourceScopeRevision: Long,
        val isExternalAudio: Boolean
    )

    internal data class RegisteredMediaSegment(
        val url: String,
        val byteRange: HlsTapByteRange?,
        val sequenceNumber: Long,
        val partIndex: Int?,
        val initMap: RegisteredInitSegment?,
        val durationSec: Double = 0.0,
        val targetDurationSec: Double = 0.0,
        val sourceScopeKey: String = "",
        val sourceScopeRevision: Long = 0L,
        val hasInvalidByteRange: Boolean = false
    )

    internal data class AttachResult(
        val bootstrap: HlsTapBootstrap,
        val registration: ListenerRegistration,
        val replacedRegistrations: List<ListenerRegistration>
    )

    internal class ListenerRegistration(
        val listener: HlsStreamTapListener
    ) {
        val closed = AtomicBoolean(false)
        val inFlightCount = AtomicInteger(0)
        private val drainLock = ReentrantLock()
        private val drainedCondition: Condition = drainLock.newCondition()

        fun awaitInFlightCallbacks() {
            if ((callbackDepth.get() ?: 0) > 0) return
            if (inFlightCount.get() == 0) return
            var interrupted = false
            drainLock.lock()
            try {
                while (inFlightCount.get() > 0) {
                    try {
                        drainedCondition.await()
                    } catch (_: InterruptedException) {
                        interrupted = true
                    }
                }
            } finally {
                drainLock.unlock()
            }
            if (interrupted) {
                Thread.currentThread().interrupt()
            }
        }

        fun onCallbackFinished() {
            if (inFlightCount.decrementAndGet() == 0) {
                drainLock.lock()
                try {
                    drainedCondition.signalAll()
                } finally {
                    drainLock.unlock()
                }
            }
        }
    }

    private data class ScopedPublishedSpecKey(
        val sourceScopeKey: String,
        val sequenceNumber: Long
    )

    private val lock = Any()
    private var activeRegistration: ListenerRegistration? = null
    private val drainingRegistrations = ArrayList<ListenerRegistration>(2)
    private var nextSourceScopeRevision: Long = 0L
    private var playlistOpenOrderSeq: Long = 0L
    private var lastAcceptedPlaylistOpenOrder: Long = 0L

    @Volatile
    var activeListener: HlsStreamTapListener? = null
        private set

    @Volatile
    var currentSourceGeneration: Long = 0L
        private set

    @Volatile
    var currentSourceScopeKey: String = ""
        private set

    @Volatile
    var currentSourceScopeRevision: Long = 0L
        private set

    @Volatile
    private var stoppingOrSwitchingGeneration: Long = 0L

    @Volatile
    var playlistKnown: Boolean = false
        private set

    @Volatile
    var usesFmp4InitMap: Boolean = false
        private set

    @Volatile
    var hasIncompatibleExternalAudio: Boolean = false
        private set

    private var latestInitMap: RegisteredInitSegment? = null

    private val externalAudioUrls = object : LinkedHashMap<String, Boolean>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean =
            size > MAX_EXTERNAL_AUDIO_URLS
    }

    private val demuxedVariantUrls = object : LinkedHashMap<String, Boolean>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean =
            size > MAX_EXTERNAL_AUDIO_URLS
    }

    private val externalAudioSegmentUrls = object : LinkedHashMap<String, Boolean>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean =
            size > MAX_EXTERNAL_AUDIO_SEGMENT_URLS
    }

    private val publishedSegmentPartSpecs =
        object : LinkedHashMap<ScopedPublishedSpecKey, HlsPublishedSegmentPartSpec>(32, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<ScopedPublishedSpecKey, HlsPublishedSegmentPartSpec>?
            ): Boolean = size > MAX_PUBLISHED_PART_SPECS
        }

    private val registeredInitSegments =
        object : LinkedHashMap<TapResourceKey, RegisteredInitSegment>(16, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<TapResourceKey, RegisteredInitSegment>?
            ): Boolean = size > MAX_REGISTERED_INIT_SEGMENTS
        }

    private val initSegmentBytesCache =
        object : LinkedHashMap<String, ByteArray>(4, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, ByteArray>?
            ): Boolean = size > MAX_CACHED_INIT_SEGMENTS
        }

    private val registeredMediaPathQueries = HashSet<String>(256)
    private val mediaSegmentsByPathQuery = HashMap<TapResourceKey, RegisteredMediaSegment>(256)
    private val mediaSegmentsByPathOnly = HashMap<TapResourceKey, RegisteredMediaSegment>(256)

    private val registeredMediaSegments =
        object : LinkedHashMap<TapResourceKey, RegisteredMediaSegment>(256, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<TapResourceKey, RegisteredMediaSegment>?
            ): Boolean {
                val shouldEvict = size > MAX_REGISTERED_MEDIA_SEGMENTS
                if (shouldEvict && eldest != null) {
                    unindexMediaSegmentLocked(eldest.key, eldest.value)
                }
                return shouldEvict
            }
        }

    fun ensureInitialSourceGeneration(sourceGeneration: Long) {
        if (sourceGeneration == 0L) return
        synchronized(lock) {
            if (currentSourceGeneration == 0L) {
                currentSourceGeneration = sourceGeneration
                if (currentSourceScopeRevision == 0L) {
                    nextSourceScopeRevision += 1L
                    currentSourceScopeRevision = nextSourceScopeRevision
                }
            }
        }
    }

    /**
     * Advances to a new [sourceGeneration] for the same room (e.g. quality switch, line switch,
     * 2s stall refresh, or live-edge resync) while keeping [activeListener] attached and preserving
     * bounded `#EXT-X-MAP` cached bytes in case the reloaded variant references the same init map.
     */
    fun markPlaybackStoppingOrSwitching(sourceGeneration: Long = currentSourceGeneration) {
        synchronized(lock) {
            val target = if (sourceGeneration > 0L) sourceGeneration else currentSourceGeneration
            if (target > stoppingOrSwitchingGeneration) {
                stoppingOrSwitchingGeneration = target
            }
        }
    }

    fun isPlaybackStoppingOrSwitching(
        sourceGeneration: Long,
        sourceScopeRevision: Long = 0L
    ): Boolean {
        if (sourceGeneration <= 0L) return true
        if (sourceGeneration != currentSourceGeneration) return true
        if (stoppingOrSwitchingGeneration >= sourceGeneration) return true
        if (activeListener == null || hasIncompatibleExternalAudio) return true
        if (sourceScopeRevision > 0L && sourceScopeRevision < currentSourceScopeRevision) return true
        return false
    }

    internal fun nextPlaylistOpenOrder(sourceGeneration: Long): Long {
        if (sourceGeneration <= 0L || sourceGeneration != currentSourceGeneration) return 0L
        synchronized(lock) {
            if (sourceGeneration != currentSourceGeneration) return 0L
            playlistOpenOrderSeq += 1L
            return playlistOpenOrderSeq
        }
    }

    fun advanceSourceGeneration(
        sourceGeneration: Long,
        initialIncompatibleExternalAudio: Boolean = false
    ) {
        val reg: ListenerRegistration?
        synchronized(lock) {
            currentSourceGeneration = sourceGeneration
            if (stoppingOrSwitchingGeneration >= sourceGeneration) {
                stoppingOrSwitchingGeneration = (sourceGeneration - 1L).coerceAtLeast(0L)
            }
            nextSourceScopeRevision += 1L
            currentSourceScopeRevision = nextSourceScopeRevision
            lastAcceptedPlaylistOpenOrder = 0L
            currentSourceScopeKey = ""
            playlistKnown = false
            usesFmp4InitMap = false
            hasIncompatibleExternalAudio = initialIncompatibleExternalAudio
            latestInitMap = null
            externalAudioUrls.clear()
            demuxedVariantUrls.clear()
            externalAudioSegmentUrls.clear()
            publishedSegmentPartSpecs.clear()
            registeredInitSegments.clear()
            clearMediaSegmentsLocked()
            reg = if (initialIncompatibleExternalAudio) acquireActiveRegistrationLocked() else null
        }
        if (reg != null) {
            dispatchWithBarrier(reg, expectedSourceGeneration = sourceGeneration) { listener ->
                listener.onPlaylistFormatResolved(
                    sourceGeneration = sourceGeneration,
                    usesFmp4InitMap = false,
                    hasIncompatibleExternalAudio = true
                )
            }
        }
    }

    private fun pruneDrainingRegistrationsLocked() {
        if (drainingRegistrations.isEmpty()) return
        drainingRegistrations.removeAll { it.inFlightCount.get() == 0 }
    }

    private fun trackDrainingLocked(reg: ListenerRegistration) {
        if (reg.inFlightCount.get() > 0 && drainingRegistrations.none { it === reg }) {
            drainingRegistrations.add(reg)
        }
    }

    internal fun collectDrainingRegistrations(
        listener: HlsStreamTapListener? = null
    ): List<ListenerRegistration> {
        synchronized(lock) {
            pruneDrainingRegistrationsLocked()
            if (drainingRegistrations.isEmpty()) return emptyList()
            return if (listener == null) {
                ArrayList(drainingRegistrations)
            } else {
                drainingRegistrations.filter { it.listener === listener }
            }
        }
    }

    /**
     * Attaches [listener] and atomically snapshots the current [HlsTapBootstrap] state without
     * awaiting any previously replaced listener's in-flight callbacks (caller MUST invoke
     * `awaitInFlightCallbacks()` on every entry in `replacedRegistrations` outside external locks).
     */
    internal fun attachListenerNoWait(
        listener: HlsStreamTapListener,
        fallbackSourceGeneration: Long
    ): AttachResult {
        synchronized(lock) {
            pruneDrainingRegistrationsLocked()
            if (currentSourceGeneration == 0L && fallbackSourceGeneration != 0L) {
                currentSourceGeneration = fallbackSourceGeneration
            }
            val prev = activeRegistration
            val replaced = ArrayList<ListenerRegistration>(2)
            if (prev != null && prev.listener !== listener) {
                prev.closed.set(true)
                trackDrainingLocked(prev)
                replaced.add(prev)
            }
            val next = if (prev != null && prev.listener === listener && !prev.closed.get()) {
                prev
            } else {
                ListenerRegistration(listener)
            }
            activeRegistration = next
            activeListener = listener
            return AttachResult(
                bootstrap = snapshotBootstrapLocked(currentSourceGeneration),
                registration = next,
                replacedRegistrations = replaced
            )
        }
    }

    /**
     * Attaches [listener] and atomically snapshots the current [HlsTapBootstrap] state.
     */
    fun attachListener(listener: HlsStreamTapListener, fallbackSourceGeneration: Long): HlsTapBootstrap {
        val result = attachListenerNoWait(listener, fallbackSourceGeneration)
        for (reg in result.replacedRegistrations) {
            reg.awaitInFlightCallbacks()
        }
        return result.bootstrap
    }

    /**
     * Marks [registration] closed under [lock], removes it if still active, and records it in
     * [drainingRegistrations] while callbacks remain in flight so ALL concurrent closers await
     * the exact same completion barrier.
     */
    internal fun beginDetachRegistration(registration: ListenerRegistration): ListenerRegistration {
        synchronized(lock) {
            pruneDrainingRegistrationsLocked()
            registration.closed.set(true)
            if (activeRegistration === registration) {
                activeRegistration = null
                activeListener = null
            }
            trackDrainingLocked(registration)
            return registration
        }
    }

    /**
     * Detaches [listener] under [lock] and returns ALL matching closed/draining
     * [ListenerRegistration] barriers so every concurrent caller waits until in-flight callbacks finish.
     */
    internal fun beginDetachListener(listener: HlsStreamTapListener? = null): List<ListenerRegistration> {
        synchronized(lock) {
            pruneDrainingRegistrationsLocked()
            val toAwait = ArrayList<ListenerRegistration>(2)
            val current = activeRegistration
            if (current != null && (listener == null || current.listener === listener)) {
                current.closed.set(true)
                activeRegistration = null
                activeListener = null
                trackDrainingLocked(current)
                toAwait.add(current)
            }
            for (draining in drainingRegistrations) {
                if ((listener == null || draining.listener === listener) &&
                    toAwait.none { it === draining }
                ) {
                    toAwait.add(draining)
                }
            }
            return toAwait
        }
    }

    /**
     * Detaches [listener] if it is currently the active listener and waits until all in-flight
     * producer callbacks on that listener have returned (unless called reentrantly from a callback),
     * even when racing with another concurrent `detachListener()` / `clear()` call.
     */
    fun detachListener(listener: HlsStreamTapListener? = null) {
        val regs = beginDetachListener(listener)
        for (reg in regs) {
            reg.awaitInFlightCallbacks()
        }
    }

    /**
     * Clears all cached `#EXT-X-MAP` bytes, segment indices, and playlist metadata, returning ALL
     * detached/draining [ListenerRegistration] barriers so callers holding an outer lock can await
     * them outside that lock.
     */
    internal fun clearNoWait(detachActiveListener: Boolean = false): List<ListenerRegistration> {
        synchronized(lock) {
            pruneDrainingRegistrationsLocked()
            val toAwait = ArrayList<ListenerRegistration>(2)
            if (detachActiveListener) {
                activeRegistration?.let { active ->
                    active.closed.set(true)
                    activeRegistration = null
                    activeListener = null
                    trackDrainingLocked(active)
                    toAwait.add(active)
                }
                for (draining in drainingRegistrations) {
                    if (toAwait.none { it === draining }) {
                        toAwait.add(draining)
                    }
                }
            }
            currentSourceGeneration = 0L
            currentSourceScopeKey = ""
            currentSourceScopeRevision = 0L
            lastAcceptedPlaylistOpenOrder = 0L
            stoppingOrSwitchingGeneration = 0L
            playlistKnown = false
            usesFmp4InitMap = false
            hasIncompatibleExternalAudio = false
            latestInitMap = null
            externalAudioUrls.clear()
            demuxedVariantUrls.clear()
            externalAudioSegmentUrls.clear()
            publishedSegmentPartSpecs.clear()
            registeredInitSegments.clear()
            initSegmentBytesCache.clear()
            clearMediaSegmentsLocked()
            return toAwait
        }
    }

    /**
     * Clears all cached `#EXT-X-MAP` bytes, segment indices, and playlist metadata.
     */
    fun clear(detachActiveListener: Boolean = false) {
        val regs = clearNoWait(detachActiveListener)
        for (reg in regs) {
            reg.awaitInFlightCallbacks()
        }
    }

    private fun acquireActiveRegistrationLocked(): ListenerRegistration? {
        val reg = activeRegistration ?: return null
        if (reg.closed.get()) return null
        reg.inFlightCount.incrementAndGet()
        return reg
    }

    private inline fun dispatchWithBarrier(
        reg: ListenerRegistration,
        expectedSourceGeneration: Long = 0L,
        minScopeRevision: Long = 0L,
        block: (HlsStreamTapListener) -> Unit
    ) {
        val prevDepth = callbackDepth.get() ?: 0
        callbackDepth.set(prevDepth + 1)
        try {
            if ((expectedSourceGeneration == 0L || currentSourceGeneration == expectedSourceGeneration) &&
                (minScopeRevision == 0L || minScopeRevision >= currentSourceScopeRevision)
            ) {
                block(reg.listener)
            }
        } finally {
            if (prevDepth == 0) {
                callbackDepth.remove()
            } else {
                callbackDepth.set(prevDepth)
            }
            reg.onCallbackFinished()
        }
    }

    fun snapshotBootstrap(sourceGeneration: Long = currentSourceGeneration): HlsTapBootstrap {
        synchronized(lock) {
            val effectiveGen = if (currentSourceGeneration != 0L) currentSourceGeneration else sourceGeneration
            return snapshotBootstrapLocked(effectiveGen)
        }
    }

    private fun snapshotBootstrapLocked(sourceGeneration: Long): HlsTapBootstrap {
        val init = latestInitMap
        val cachedBytes = init?.takeIf { !it.hasInvalidByteRange }?.let { initSegmentBytesCache[it.cacheKey] }
        val activeScope = currentSourceScopeKey
        val specsSnapshot = if (publishedSegmentPartSpecs.isEmpty()) {
            emptyList()
        } else {
            publishedSegmentPartSpecs.values.filter { activeScope.isEmpty() || it.sourceScopeKey == activeScope }
        }
        return HlsTapBootstrap(
            sourceGeneration = sourceGeneration,
            playlistKnown = playlistKnown,
            usesFmp4InitMap = usesFmp4InitMap,
            hasIncompatibleExternalAudio = hasIncompatibleExternalAudio,
            initMapCacheKey = init?.takeIf { !it.hasInvalidByteRange }?.cacheKey,
            initMapUrl = init?.takeIf { !it.hasInvalidByteRange }?.url,
            initMapByteRange = init?.takeIf { !it.hasInvalidByteRange }?.byteRange,
            initMapBytes = cachedBytes,
            publishedSegmentPartSpecs = specsSnapshot,
            sourceScopeKey = activeScope,
            sourceScopeRevision = currentSourceScopeRevision
        )
    }

    fun peekRegisteredResource(
        requestUrl: String,
        byteRange: HlsTapByteRange?
    ): PreOpenRegisteredResource {
        synchronized(lock) {
            val scopeRev = currentSourceScopeRevision
            if (isExternalAudioResourceLocked(requestUrl, "")) {
                return PreOpenRegisteredResource(
                    initSegment = null,
                    mediaSegment = null,
                    sourceScopeRevision = scopeRev,
                    isExternalAudio = true
                )
            }
            val matchedMedia = findMediaSegmentLocked(
                requestUrl = requestUrl,
                resolvedUrl = "",
                byteRange = byteRange,
                enableCrossHostPathFallback = false
            )
            val matchedInit = if (registeredInitSegments.isNotEmpty() && matchedMedia == null) {
                lookupInBoundedMapLocked(
                    map = registeredInitSegments,
                    requestUrl = requestUrl,
                    resolvedUrl = "",
                    byteRange = byteRange,
                    enableCrossHostPathFallback = false
                )
            } else {
                null
            }
            return PreOpenRegisteredResource(
                initSegment = matchedInit,
                mediaSegment = if (matchedInit == null) matchedMedia else null,
                sourceScopeRevision = scopeRev,
                isExternalAudio = false
            )
        }
    }

    fun findInitSegment(
        requestUrl: String,
        resolvedUrl: String,
        byteRange: HlsTapByteRange?
    ): RegisteredInitSegment? {
        synchronized(lock) {
            if (registeredInitSegments.isEmpty()) return null
            // If requestUrl/resolvedUrl matches a registered media segment (exact or path+query),
            // never allow fuzzy path-only init matching to misclassify query-distinguished media
            // fragments (e.g. `fragment.mp4?part=101` vs `fragment.mp4?part=init`) as init maps!
            if (registeredMediaSegments.isNotEmpty() &&
                findMediaSegmentLocked(
                    requestUrl = requestUrl,
                    resolvedUrl = resolvedUrl,
                    byteRange = byteRange,
                    enableCrossHostPathFallback = false
                ) != null
            ) {
                return null
            }
            return lookupInBoundedMapLocked(registeredInitSegments, requestUrl, resolvedUrl, byteRange)
        }
    }

    fun findMediaSegment(
        requestUrl: String,
        resolvedUrl: String,
        byteRange: HlsTapByteRange?
    ): RegisteredMediaSegment? {
        synchronized(lock) {
            return findMediaSegmentLocked(requestUrl, resolvedUrl, byteRange)
        }
    }

    private fun findMediaSegmentLocked(
        requestUrl: String,
        resolvedUrl: String,
        byteRange: HlsTapByteRange?,
        enableCrossHostPathFallback: Boolean = true
    ): RegisteredMediaSegment? {
        if (registeredMediaSegments.isEmpty()) return null
        if (requestUrl.isNotEmpty()) {
            registeredMediaSegments[TapResourceKey(requestUrl, byteRange)]?.let { return it }
            val normReq = normalizeUrl(requestUrl)
            if (normReq != requestUrl) {
                registeredMediaSegments[TapResourceKey(normReq, byteRange)]?.let { return it }
            }
        }
        if (resolvedUrl.isNotEmpty() && resolvedUrl != requestUrl) {
            registeredMediaSegments[TapResourceKey(resolvedUrl, byteRange)]?.let { return it }
            val normRes = normalizeUrl(resolvedUrl)
            if (normRes != resolvedUrl) {
                registeredMediaSegments[TapResourceKey(normRes, byteRange)]?.let { return it }
            }
        }

        val probeUrl = requestUrl.ifEmpty { resolvedUrl }
        if (probeUrl.isEmpty()) return null
        val reqPathAndQuery = extractPathAndQuery(probeUrl)
        if (reqPathAndQuery.isNotEmpty() &&
            (byteRange != null || registeredMediaPathQueries.contains(reqPathAndQuery))
        ) {
            mediaSegmentsByPathQuery[TapResourceKey(reqPathAndQuery, byteRange)]?.let { return it }
        }
        if (resolvedUrl.isNotEmpty() && resolvedUrl != probeUrl) {
            val resPathAndQuery = extractPathAndQuery(resolvedUrl)
            if (resPathAndQuery.isNotEmpty() &&
                resPathAndQuery != reqPathAndQuery &&
                (byteRange != null || registeredMediaPathQueries.contains(resPathAndQuery))
            ) {
                mediaSegmentsByPathQuery[TapResourceKey(resPathAndQuery, byteRange)]?.let { return it }
            }
        }

        if (enableCrossHostPathFallback &&
            requestUrl.isNotEmpty() &&
            resolvedUrl.isNotEmpty() &&
            resolvedUrl != requestUrl &&
            '?' !in probeUrl.substringBefore('#') &&
            extractAuthority(requestUrl) != extractAuthority(resolvedUrl)
        ) {
            val targetPathOnly = extractPathOnly(probeUrl)
            if (hasNonTrivialFileName(targetPathOnly)) {
                mediaSegmentsByPathOnly[TapResourceKey(targetPathOnly, byteRange)]?.let { return it }
            }
        }
        return null
    }

    fun isRegisteredMediaSegment(
        requestUrl: String,
        resolvedUrl: String,
        byteRange: HlsTapByteRange?
    ): Boolean = isKnownMediaSegment(requestUrl, resolvedUrl, byteRange)

    fun isKnownMediaSegment(
        requestUrl: String,
        resolvedUrl: String,
        byteRange: HlsTapByteRange? = null
    ): Boolean {
        synchronized(lock) {
            return findMediaSegmentLocked(requestUrl, resolvedUrl, byteRange) != null
        }
    }

    fun isExternalAudioResource(requestUrl: String, resolvedUrl: String): Boolean {
        synchronized(lock) {
            return isExternalAudioResourceLocked(requestUrl, resolvedUrl)
        }
    }

    fun onExternalAudioResourceOpened(
        sourceGeneration: Long,
        openedAtScopeRevision: Long = 0L,
        playlistOpenOrder: Long = 0L
    ) {
        if (sourceGeneration != currentSourceGeneration) return
        var notifyReg: ListenerRegistration? = null
        var notifyUsesInitMap = false
        var dispatchMinScopeRevision = 0L
        synchronized(lock) {
            if (sourceGeneration != currentSourceGeneration) return
            if (playlistOpenOrder > 0L) {
                if (playlistOpenOrder < lastAcceptedPlaylistOpenOrder) return
                lastAcceptedPlaylistOpenOrder = playlistOpenOrder
            } else if (openedAtScopeRevision > 0L && openedAtScopeRevision < currentSourceScopeRevision) {
                return
            }
            if (!hasIncompatibleExternalAudio) {
                hasIncompatibleExternalAudio = true
                notifyUsesInitMap = usesFmp4InitMap
                dispatchMinScopeRevision = currentSourceScopeRevision
                notifyReg = acquireActiveRegistrationLocked()
            }
        }
        val reg = notifyReg ?: return
        dispatchWithBarrier(
            reg,
            expectedSourceGeneration = sourceGeneration,
            minScopeRevision = dispatchMinScopeRevision
        ) { listener ->
            listener.onPlaylistFormatResolved(
                sourceGeneration = sourceGeneration,
                usesFmp4InitMap = notifyUsesInitMap,
                hasIncompatibleExternalAudio = true
            )
        }
    }

    private fun isExternalAudioResourceLocked(requestUrl: String, resolvedUrl: String): Boolean {
        if (externalAudioUrls.isEmpty() && externalAudioSegmentUrls.isEmpty()) return false
        if (matchesUrlSetLocked(externalAudioUrls, requestUrl, resolvedUrl)) return true
        if (matchesUrlSetLocked(externalAudioSegmentUrls, requestUrl, resolvedUrl)) return true
        return false
    }

    fun onPlaylistLoaded(
        sourceGeneration: Long,
        requestUrl: String,
        resolvedUrl: String,
        rawText: String,
        openedAtScopeRevision: Long = 0L,
        playlistOpenOrder: Long = 0L
    ) {
        if (sourceGeneration != currentSourceGeneration) return
        val cleanedText = rawText.removePrefix("\uFEFF").trim()
        if (cleanedText.isEmpty()) return

        val baseUrl = resolvedUrl.ifEmpty { requestUrl }
        val parsed = runCatching { HlsPlaylistParser.parse(cleanedText, baseUrl) }.getOrNull() ?: return

        var notifyReg: ListenerRegistration? = null
        var notifyUsesInitMap = false
        var notifyIncompatibleAudio = false
        var notifyPartSpecs: List<HlsPublishedSegmentPartSpec> = emptyList()
        var notifyScopeKey = ""
        var notifyScopeRevision = 0L
        var notifyScopeChanged = false
        var dispatchMinScopeRevision = 0L

        synchronized(lock) {
            if (sourceGeneration != currentSourceGeneration) return
            if (playlistOpenOrder > 0L) {
                if (playlistOpenOrder < lastAcceptedPlaylistOpenOrder) {
                    // Stale playlist fetch opened BEFORE an already-committed newer playlist:
                    // return immediately BEFORE any Master/Media/demuxed/external-audio state mutation.
                    return
                }
                lastAcceptedPlaylistOpenOrder = playlistOpenOrder
            } else if (openedAtScopeRevision > 0L && openedAtScopeRevision < currentSourceScopeRevision) {
                // Legacy / direct callers without playlistOpenOrder: fall back to scope revision
                // check BEFORE any Master/Media/demuxed/external-audio branch or state mutation.
                return
            }
            when (parsed) {
                is HlsPlaylistParser.HlsParsedPlaylist.Master -> {
                    for (audioUrl in parsed.externalAudioUrls) {
                        rememberUrlInMapLocked(externalAudioUrls, audioUrl)
                    }
                    for (variant in parsed.variants) {
                        if (parsed.hasExternalDemuxedAudioFor(variant)) {
                            rememberUrlInMapLocked(demuxedVariantUrls, variant.url)
                        }
                    }
                    // Immediately flag incompatible external audio when NO muxed video variant exists
                    // in the master playlist. When a master contains muxed variants or a mixed
                    // muxed+external audio group (RFC 8216 §4.3.4.2.1), wait to see whether ExoPlayer
                    // actually loads a demuxed variant or an external audio rendition URI.
                    if (parsed.hasExternalDemuxedAudio && parsed.bestMuxedVariant() == null) {
                        hasIncompatibleExternalAudio = true
                        notifyUsesInitMap = usesFmp4InitMap
                        notifyIncompatibleAudio = true
                        notifyReg = acquireActiveRegistrationLocked()
                    }
                }

                is HlsPlaylistParser.HlsParsedPlaylist.Media -> {
                    if (matchesUrlSetLocked(externalAudioUrls, requestUrl, resolvedUrl)) {
                        rememberUrlInMapLocked(externalAudioUrls, requestUrl)
                        rememberUrlInMapLocked(externalAudioUrls, resolvedUrl)
                        for (seg in parsed.segments) {
                            rememberUrlInMapLocked(externalAudioSegmentUrls, seg.url)
                        }
                        for (part in parsed.partSegments) {
                            rememberUrlInMapLocked(externalAudioSegmentUrls, part.url)
                        }
                        // ExoPlayer actually opened an external audio rendition playlist: the
                        // active audio track is external (not muxed in video segments).
                        if (!hasIncompatibleExternalAudio) {
                            hasIncompatibleExternalAudio = true
                            notifyUsesInitMap = usesFmp4InitMap
                            notifyIncompatibleAudio = true
                            dispatchMinScopeRevision = currentSourceScopeRevision
                            notifyReg = acquireActiveRegistrationLocked()
                        }
                    } else if (matchesUrlSetLocked(demuxedVariantUrls, requestUrl, resolvedUrl)) {
                        if (!hasIncompatibleExternalAudio) {
                            hasIncompatibleExternalAudio = true
                        }
                        playlistKnown = true
                        usesFmp4InitMap = parsed.hasInitMap
                        notifyUsesInitMap = usesFmp4InitMap
                        notifyIncompatibleAudio = true
                        dispatchMinScopeRevision = currentSourceScopeRevision
                        notifyReg = acquireActiveRegistrationLocked()
                    } else {
                        val scopeKey = buildTapSourceScopeKey(sourceGeneration, baseUrl)
                        val scopeChanged = currentSourceScopeKey != scopeKey
                        if (scopeChanged) {
                            nextSourceScopeRevision += 1L
                            currentSourceScopeRevision = nextSourceScopeRevision
                            publishedSegmentPartSpecs.clear()
                            latestInitMap = null
                            usesFmp4InitMap = parsed.segments.any { it.initMap != null } ||
                                parsed.partSegments.any { it.initMap != null }
                            currentSourceScopeKey = scopeKey
                            notifyScopeKey = scopeKey
                            notifyScopeRevision = currentSourceScopeRevision
                            notifyScopeChanged = true
                        } else if (currentSourceScopeRevision == 0L) {
                            nextSourceScopeRevision += 1L
                            currentSourceScopeRevision = nextSourceScopeRevision
                        }
                        val activeScopeRevision = currentSourceScopeRevision
                        dispatchMinScopeRevision = activeScopeRevision

                        // If requestUrl differed from post-redirect resolvedUrl (e.g. CDN redirect on media playlist),
                        // also parse relative URLs against requestUrl if needed; primary resolution uses resolvedUrl.
                        parsed.latestInitMap?.let { registerInitSegmentLocked(it, activeScopeRevision) }
                        for (seg in parsed.segments) {
                            val regInit = seg.initMap?.let { registerInitSegmentLocked(it, activeScopeRevision) }
                            val tapRange = seg.byteRange?.toTapByteRange()
                            val entry = RegisteredMediaSegment(
                                url = seg.url,
                                byteRange = tapRange,
                                sequenceNumber = seg.sequenceNumber,
                                partIndex = null,
                                initMap = regInit,
                                durationSec = seg.durationSec,
                                targetDurationSec = parsed.targetDurationSec,
                                sourceScopeKey = scopeKey,
                                sourceScopeRevision = activeScopeRevision,
                                hasInvalidByteRange = seg.hasInvalidByteRange
                            )
                            putMediaSegmentLocked(seg.url, tapRange, entry)
                        }
                        for (part in parsed.partSegments) {
                            val regInit = part.initMap?.let { registerInitSegmentLocked(it, activeScopeRevision) }
                            val tapRange = part.byteRange?.toTapByteRange()
                            val entry = RegisteredMediaSegment(
                                url = part.url,
                                byteRange = tapRange,
                                sequenceNumber = part.parentSequenceNumber,
                                partIndex = part.partIndex,
                                initMap = regInit,
                                durationSec = part.durationSec,
                                targetDurationSec = parsed.targetDurationSec,
                                sourceScopeKey = scopeKey,
                                sourceScopeRevision = activeScopeRevision,
                                hasInvalidByteRange = part.hasInvalidByteRange
                            )
                            putMediaSegmentLocked(part.url, tapRange, entry)
                        }

                        val extractedSpecs = extractPublishedSegmentPartSpecs(parsed, scopeKey, activeScopeRevision)
                        if (extractedSpecs.isNotEmpty()) {
                            for (spec in extractedSpecs) {
                                publishedSegmentPartSpecs[ScopedPublishedSpecKey(spec.sourceScopeKey, spec.sequenceNumber)] = spec
                            }
                            notifyPartSpecs = extractedSpecs
                        }

                        playlistKnown = true
                        usesFmp4InitMap = parsed.hasInitMap
                        latestInitMap = parsed.latestInitMap?.toRegisteredInitSegment(activeScopeRevision)
                        notifyUsesInitMap = usesFmp4InitMap
                        notifyIncompatibleAudio = hasIncompatibleExternalAudio
                        notifyReg = acquireActiveRegistrationLocked()
                    }
                }
            }
        }

        val reg = notifyReg ?: return
        dispatchWithBarrier(
            reg,
            expectedSourceGeneration = sourceGeneration,
            minScopeRevision = dispatchMinScopeRevision
        ) { listener ->
            if (notifyScopeChanged && notifyScopeKey.isNotEmpty()) {
                listener.onSourceScopeChanged(
                    sourceGeneration = sourceGeneration,
                    sourceScopeKey = notifyScopeKey,
                    sourceScopeRevision = notifyScopeRevision
                )
            }
            listener.onPlaylistFormatResolved(
                sourceGeneration = sourceGeneration,
                usesFmp4InitMap = notifyUsesInitMap,
                hasIncompatibleExternalAudio = notifyIncompatibleAudio
            )
            if (notifyPartSpecs.isNotEmpty() && !notifyIncompatibleAudio) {
                listener.onPublishedSegmentPartSpecs(
                    sourceGeneration = sourceGeneration,
                    specs = notifyPartSpecs
                )
            }
        }
    }

    fun onInitSegmentLoaded(
        sourceGeneration: Long,
        initSegment: RegisteredInitSegment,
        bytes: ByteArray,
        sourceScopeRevision: Long = 0L
    ) {
        if (initSegment.hasInvalidByteRange) return
        if (bytes.isEmpty() || bytes.size > MAX_INIT_SEGMENT_BYTES) return
        if (sourceGeneration != currentSourceGeneration) return

        val reg: ListenerRegistration?
        val effectiveScopeRevision: Long
        synchronized(lock) {
            if (sourceGeneration != currentSourceGeneration) return
            val candidateScopeRevision = if (sourceScopeRevision > 0L) {
                sourceScopeRevision
            } else {
                initSegment.sourceScopeRevision
            }
            if (candidateScopeRevision > 0L && candidateScopeRevision < currentSourceScopeRevision) {
                return
            }
            effectiveScopeRevision = if (candidateScopeRevision > 0L) {
                candidateScopeRevision
            } else {
                currentSourceScopeRevision
            }
            initSegmentBytesCache[initSegment.cacheKey] = bytes
            if (latestInitMap == null) {
                latestInitMap = initSegment
            }
            usesFmp4InitMap = true
            reg = acquireActiveRegistrationLocked()
        }

        if (reg != null) {
            dispatchWithBarrier(
                reg,
                expectedSourceGeneration = sourceGeneration,
                minScopeRevision = effectiveScopeRevision
            ) { listener ->
                listener.onInitSegment(
                    sourceGeneration = sourceGeneration,
                    cacheKey = initSegment.cacheKey,
                    url = initSegment.url,
                    byteRange = initSegment.byteRange,
                    bytes = bytes
                )
            }
        }
    }

    fun onMediaSegmentLoaded(
        sourceGeneration: Long,
        requestUrl: String,
        resolvedUrl: String,
        requestByteRange: HlsTapByteRange?,
        matchedAtOpen: RegisteredMediaSegment?,
        chunks: List<ByteArray>,
        chunkLengths: IntArray,
        totalBytes: Int,
        openedScopeRevision: Long = 0L
    ) {
        if (sourceGeneration != currentSourceGeneration) return
        if (totalBytes <= 0) {
            val effectiveUrl = matchedAtOpen?.url ?: requestUrl.ifEmpty { resolvedUrl }
            val effectiveRange = matchedAtOpen?.byteRange ?: requestByteRange
            val dedupKey = HlsPlaylistParser.normalizeSegmentDedupKey(
                rawUrl = effectiveUrl,
                rangeOffset = effectiveRange?.offset,
                rangeLength = effectiveRange?.length
            )
            val recoveryKey = if (dedupKey.isNotEmpty()) {
                val seq = matchedAtOpen?.sequenceNumber
                val scope = matchedAtOpen?.sourceScopeKey.orEmpty()
                if (seq != null && scope.isNotEmpty()) "seg:$dedupKey|seq:$scope#$seq" else "seg:$dedupKey"
            } else {
                null
            }
            val effectiveRevision = matchedAtOpen?.sourceScopeRevision?.takeIf { it > 0L } ?: openedScopeRevision
            onMediaSegmentDropped(
                sourceGeneration = sourceGeneration,
                reason = encodeDropReason("HLS 分片返回空内容（0 字节）", recoveryKey),
                sourceScopeRevision = effectiveRevision
            )
            return
        }
        if (activeListener == null || hasIncompatibleExternalAudio) return

        var tappedSegment: HlsTappedSegment? = null
        var dropReason: String? = null
        var dropScopeRevision = 0L
        val reg: ListenerRegistration
        synchronized(lock) {
            if (sourceGeneration != currentSourceGeneration || hasIncompatibleExternalAudio) return
            if (isExternalAudioResourceLocked(requestUrl, resolvedUrl)) return

            val meta = matchedAtOpen ?: findMediaSegmentLocked(requestUrl, resolvedUrl, requestByteRange)
            val metaScopeRevision = meta?.sourceScopeRevision ?: 0L
            val effectiveOpenRevision = if (metaScopeRevision > 0L) metaScopeRevision else openedScopeRevision
            if (effectiveOpenRevision > 0L && effectiveOpenRevision < currentSourceScopeRevision) {
                // Late segment from an earlier rendition within the same generation (e.g. rendition A
                // finished after rendition B became active): drop silently so we never revert scope back to A.
                return
            }
            val effectiveScopeRevision = if (effectiveOpenRevision > 0L) {
                effectiveOpenRevision
            } else {
                currentSourceScopeRevision
            }
            val initMap = if (meta != null) meta.initMap else latestInitMap
            if (meta?.hasInvalidByteRange == true || meta?.initMap?.hasInvalidByteRange == true) {
                dropReason = "Invalid #EXT-X-BYTERANGE declaration in HLS playlist"
                dropScopeRevision = effectiveScopeRevision
                reg = acquireActiveRegistrationLocked() ?: return
            } else if (initMap?.hasInvalidByteRange == true) {
                dropReason = "Invalid #EXT-X-MAP BYTERANGE declaration in HLS playlist"
                dropScopeRevision = effectiveScopeRevision
                reg = acquireActiveRegistrationLocked() ?: return
            } else {
                val effectiveUsesInitMap = if (meta != null) {
                    meta.initMap != null
                } else {
                    initMap != null || usesFmp4InitMap
                }
                val effectiveUrl = meta?.url ?: requestUrl.ifEmpty { resolvedUrl }
                val effectiveRange = meta?.byteRange ?: requestByteRange
                val effectiveScopeKey = meta?.sourceScopeKey?.ifEmpty { currentSourceScopeKey }
                    ?.ifEmpty { "gen:$sourceGeneration" }
                    ?: currentSourceScopeKey.ifEmpty { "gen:$sourceGeneration" }

                tappedSegment = HlsTappedSegment(
                    sourceGeneration = sourceGeneration,
                    url = effectiveUrl,
                    byteRange = effectiveRange,
                    sequenceNumber = meta?.sequenceNumber,
                    partIndex = meta?.partIndex,
                    usesFmp4InitMap = effectiveUsesInitMap,
                    initMapCacheKey = initMap?.cacheKey,
                    initMapUrl = initMap?.url,
                    initMapByteRange = initMap?.byteRange,
                    chunks = chunks,
                    chunkLengths = chunkLengths,
                    totalBytes = totalBytes,
                    durationSec = meta?.durationSec ?: 0.0,
                    targetDurationSec = meta?.targetDurationSec ?: 0.0,
                    sourceScopeKey = effectiveScopeKey,
                    sourceScopeRevision = effectiveScopeRevision
                )
                reg = acquireActiveRegistrationLocked() ?: return
            }
        }

        val reason = dropReason
        if (reason != null) {
            dispatchWithBarrier(
                reg,
                expectedSourceGeneration = sourceGeneration,
                minScopeRevision = dropScopeRevision
            ) { listener ->
                listener.onMediaSegmentDropped(
                    sourceGeneration = sourceGeneration,
                    reason = reason,
                    sourceScopeRevision = dropScopeRevision
                )
            }
            return
        }
        val segment = tappedSegment ?: return
        dispatchWithBarrier(
            reg,
            expectedSourceGeneration = sourceGeneration,
            minScopeRevision = segment.sourceScopeRevision
        ) { listener ->
            listener.onMediaSegment(segment)
        }
    }

    fun onMediaSegmentDropped(
        sourceGeneration: Long,
        reason: String,
        sourceScopeRevision: Long = 0L
    ) {
        if (sourceGeneration != currentSourceGeneration) return
        if (activeListener == null || hasIncompatibleExternalAudio) return
        val reg: ListenerRegistration
        val effectiveScopeRevision: Long
        synchronized(lock) {
            if (sourceGeneration != currentSourceGeneration || hasIncompatibleExternalAudio) return
            if (sourceScopeRevision > 0L && sourceScopeRevision < currentSourceScopeRevision) return
            effectiveScopeRevision = if (sourceScopeRevision > 0L) {
                sourceScopeRevision
            } else {
                currentSourceScopeRevision
            }
            reg = acquireActiveRegistrationLocked() ?: return
        }
        dispatchWithBarrier(
            reg,
            expectedSourceGeneration = sourceGeneration,
            minScopeRevision = effectiveScopeRevision
        ) { listener ->
            listener.onMediaSegmentDropped(
                sourceGeneration = sourceGeneration,
                reason = reason,
                sourceScopeRevision = effectiveScopeRevision
            )
        }
    }

    private fun putMediaSegmentLocked(
        url: String,
        byteRange: HlsTapByteRange?,
        entry: RegisteredMediaSegment
    ) {
        val key = TapResourceKey(url, byteRange)
        val pq = extractPathAndQuery(url)
        if (pq.isNotEmpty()) {
            mediaSegmentsByPathQuery[TapResourceKey(pq, byteRange)] = entry
            if (byteRange == null) {
                registeredMediaPathQueries.add(pq)
            }
        }
        if ('?' !in url.substringBefore('#')) {
            val po = extractPathOnly(url)
            if (po.isNotEmpty()) {
                mediaSegmentsByPathOnly[TapResourceKey(po, byteRange)] = entry
            }
        }
        registeredMediaSegments[key] = entry
    }

    private fun unindexMediaSegmentLocked(
        key: TapResourceKey,
        value: RegisteredMediaSegment
    ) {
        val pq = extractPathAndQuery(key.url)
        if (pq.isNotEmpty()) {
            val pqKey = TapResourceKey(pq, key.byteRange)
            if (mediaSegmentsByPathQuery[pqKey] === value) {
                mediaSegmentsByPathQuery.remove(pqKey)
                if (key.byteRange == null) {
                    registeredMediaPathQueries.remove(pq)
                }
            }
        }
        if ('?' !in key.url.substringBefore('#')) {
            val po = extractPathOnly(key.url)
            if (po.isNotEmpty()) {
                val poKey = TapResourceKey(po, key.byteRange)
                if (mediaSegmentsByPathOnly[poKey] === value) {
                    mediaSegmentsByPathOnly.remove(poKey)
                }
            }
        }
    }

    private fun clearMediaSegmentsLocked() {
        registeredMediaSegments.clear()
        registeredMediaPathQueries.clear()
        mediaSegmentsByPathQuery.clear()
        mediaSegmentsByPathOnly.clear()
    }

    private fun registerInitSegmentLocked(
        initSegment: HlsPlaylistParser.HlsInitSegment,
        sourceScopeRevision: Long = 0L
    ): RegisteredInitSegment {
        val registered = initSegment.toRegisteredInitSegment(sourceScopeRevision)
        registeredInitSegments[TapResourceKey(registered.url, registered.byteRange)] = registered
        return registered
    }

    private fun <V> lookupInBoundedMapLocked(
        map: LinkedHashMap<TapResourceKey, V>,
        requestUrl: String,
        resolvedUrl: String,
        byteRange: HlsTapByteRange?,
        enableCrossHostPathFallback: Boolean = true
    ): V? {
        // 1. Prioritize exact pre-redirect DataSpec URL + byteRange
        if (requestUrl.isNotEmpty()) {
            map[TapResourceKey(requestUrl, byteRange)]?.let { return it }
            val normReq = normalizeUrl(requestUrl)
            if (normReq != requestUrl) {
                map[TapResourceKey(normReq, byteRange)]?.let { return it }
            }
        }

        // 2. Post-redirect resolved URL + byteRange
        if (resolvedUrl.isNotEmpty() && resolvedUrl != requestUrl) {
            map[TapResourceKey(resolvedUrl, byteRange)]?.let { return it }
            val normRes = normalizeUrl(resolvedUrl)
            if (normRes != resolvedUrl) {
                map[TapResourceKey(normRes, byteRange)]?.let { return it }
            }
        }

        // 3. Path+query fallback across CDN host redirects, plus path-only fallback ONLY when a
        //    cross-host redirect occurred AND neither requestUrl nor the registered key uses
        //    query parameters to distinguish resources on the same path.
        val probeUrl = requestUrl.ifEmpty { resolvedUrl }
        if (probeUrl.isEmpty()) return null
        val reqPathAndQuery = extractPathAndQuery(probeUrl)
        val resPathAndQuery = if (resolvedUrl.isNotEmpty() && resolvedUrl != probeUrl) {
            extractPathAndQuery(resolvedUrl)
        } else {
            ""
        }
        val isCrossHostRedirect = requestUrl.isNotEmpty() &&
            resolvedUrl.isNotEmpty() &&
            resolvedUrl != requestUrl &&
            extractAuthority(requestUrl) != extractAuthority(resolvedUrl)
        val reqHasQuery = '?' in probeUrl.substringBefore('#')
        val targetPathOnly = extractPathOnly(probeUrl)
        val allowPathOnlyFallback = enableCrossHostPathFallback &&
            isCrossHostRedirect &&
            !reqHasQuery &&
            hasNonTrivialFileName(targetPathOnly)

        var pathAndQueryMatch: V? = null
        var pathOnlyMatch: V? = null
        for ((key, value) in map.entries) {
            if (key.byteRange != byteRange) continue
            val keyPathAndQuery = extractPathAndQuery(key.url)
            if ((reqPathAndQuery.isNotEmpty() && keyPathAndQuery == reqPathAndQuery) ||
                (resPathAndQuery.isNotEmpty() && keyPathAndQuery == resPathAndQuery)
            ) {
                pathAndQueryMatch = value
            } else if (allowPathOnlyFallback &&
                '?' !in key.url.substringBefore('#') &&
                extractPathOnly(key.url) == targetPathOnly
            ) {
                pathOnlyMatch = value
            }
        }
        return pathAndQueryMatch ?: pathOnlyMatch
    }

    private fun rememberUrlInMapLocked(target: MutableMap<String, Boolean>, url: String) {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return
        target[trimmed] = true
        val normalized = normalizeUrl(trimmed)
        if (normalized != trimmed) {
            target[normalized] = true
        }
    }

    private fun matchesUrlSetLocked(
        urlMap: Map<String, Boolean>,
        requestUrl: String,
        resolvedUrl: String
    ): Boolean {
        if (urlMap.isEmpty()) return false
        if (requestUrl.isNotEmpty()) {
            if (urlMap.containsKey(requestUrl)) return true
            val normReq = normalizeUrl(requestUrl)
            if (normReq != requestUrl && urlMap.containsKey(normReq)) return true
        }
        if (resolvedUrl.isNotEmpty() && resolvedUrl != requestUrl) {
            if (urlMap.containsKey(resolvedUrl)) return true
            val normRes = normalizeUrl(resolvedUrl)
            if (normRes != resolvedUrl && urlMap.containsKey(normRes)) return true
        }
        return false
    }

    companion object {
        internal const val MAX_PLAYLIST_BYTES: Int = 512 * 1024
        internal const val MAX_INIT_SEGMENT_BYTES: Int = 512 * 1024
        internal const val MAX_SINGLE_HLS_SEGMENT_BYTES: Int = 16 * 1024 * 1024
        internal const val SEGMENT_SLAB_BYTES: Int = 64 * 1024

        internal const val MAX_REGISTERED_INIT_SEGMENTS: Int = 16
        internal const val MAX_CACHED_INIT_SEGMENTS: Int = 2
        internal const val MAX_REGISTERED_MEDIA_SEGMENTS: Int = 192
        private const val MAX_EXTERNAL_AUDIO_URLS: Int = 64
        private const val MAX_EXTERNAL_AUDIO_SEGMENT_URLS: Int = 128
        private const val MAX_PUBLISHED_PART_SPECS: Int = 32
        private const val PUBLISHED_PART_DURATION_EPSILON_SEC: Double = 0.05
        internal const val DROP_RECOVERY_KEY_DELIMITER: String = "\u001Fkey="

        private val callbackDepth = ThreadLocal<Int>()

        internal fun encodeDropReason(displayReason: String, recoveryKey: String?): String =
            if (recoveryKey.isNullOrEmpty()) {
                displayReason
            } else {
                "$displayReason$DROP_RECOVERY_KEY_DELIMITER$recoveryKey"
            }

        internal fun parseDropReason(rawReason: String): Pair<String, String?> {
            val idx = rawReason.indexOf(DROP_RECOVERY_KEY_DELIMITER)
            if (idx < 0) return rawReason to null
            val display = rawReason.substring(0, idx)
            val key = rawReason.substring(idx + DROP_RECOVERY_KEY_DELIMITER.length).takeIf { it.isNotEmpty() }
            return display to key
        }

        internal fun buildTapSourceScopeKey(sourceGeneration: Long, mediaPlaylistUrl: String): String {
            val normalized = HlsPlaylistParser.normalizePlaylistScopeUrl(mediaPlaylistUrl)
            return if (normalized.isNotEmpty()) {
                "gen:$sourceGeneration:$normalized"
            } else {
                "gen:$sourceGeneration"
            }
        }

        internal fun extractPublishedSegmentPartSpecs(
            media: HlsPlaylistParser.HlsParsedPlaylist.Media,
            sourceScopeKey: String,
            sourceScopeRevision: Long = 0L
        ): List<HlsPublishedSegmentPartSpec> {
            if (sourceScopeKey.isEmpty() || media.segments.isEmpty() || media.partSegments.isEmpty()) {
                return emptyList()
            }
            val partsBySeq = HashMap<Long, ArrayList<HlsPlaylistParser.HlsPartSegment>>()
            for (part in media.partSegments) {
                if (part.isPreloadHint) continue
                partsBySeq.getOrPut(part.parentSequenceNumber) { ArrayList() }.add(part)
            }
            if (partsBySeq.isEmpty()) return emptyList()
            val result = ArrayList<HlsPublishedSegmentPartSpec>()
            for (seg in media.segments) {
                if (seg.durationSec <= 0.0) continue
                if (seg.hasInvalidByteRange || seg.initMap?.hasInvalidByteRange == true) continue
                val parts = partsBySeq[seg.sequenceNumber] ?: continue
                if (parts.isEmpty()) continue
                val sorted = if (parts.size > 1) parts.sortedBy { it.partIndex } else parts
                var contiguous = true
                var sumDur = 0.0
                val expectedKeys = ArrayList<String>(sorted.size)
                for (i in sorted.indices) {
                    val p = sorted[i]
                    if (p.partIndex != i || p.hasInvalidByteRange || p.initMap?.hasInvalidByteRange == true) {
                        contiguous = false
                        break
                    }
                    val partKey = HlsPlaylistParser.normalizeSegmentDedupKey(
                        rawUrl = p.url,
                        rangeOffset = p.byteRange?.offset,
                        rangeLength = p.byteRange?.length
                    )
                    if (partKey.isEmpty()) {
                        contiguous = false
                        break
                    }
                    expectedKeys.add(partKey)
                    sumDur += p.durationSec.coerceAtLeast(0.0)
                }
                if (contiguous && abs(sumDur - seg.durationSec) <= PUBLISHED_PART_DURATION_EPSILON_SEC) {
                    result.add(
                        HlsPublishedSegmentPartSpec(
                            sequenceNumber = seg.sequenceNumber,
                            durationSec = seg.durationSec,
                            expectedPartCount = sorted.size,
                            sourceScopeKey = sourceScopeKey,
                            expectedPartKeys = expectedKeys,
                            sourceScopeRevision = sourceScopeRevision
                        )
                    )
                }
            }
            return result
        }

        private fun HlsPlaylistParser.HlsByteRange.toTapByteRange(): HlsTapByteRange =
            HlsTapByteRange(offset = offset, length = length)

        private fun HlsPlaylistParser.HlsInitSegment.toRegisteredInitSegment(
            sourceScopeRevision: Long = 0L
        ): RegisteredInitSegment =
            RegisteredInitSegment(
                url = url,
                byteRange = byteRange?.toTapByteRange(),
                cacheKey = cacheKey,
                hasInvalidByteRange = hasInvalidByteRange,
                sourceScopeRevision = sourceScopeRevision
            )

        internal fun normalizeUrl(url: String): String {
            val trimmed = url.trim()
            if (trimmed.isEmpty()) return ""
            return trimmed.toHttpUrlOrNull()?.toString() ?: trimmed
        }

        internal fun extractPathOnly(url: String): String {
            val noFragment = url.substringBefore('#')
            val noQuery = noFragment.substringBefore('?')
            val schemeIdx = noQuery.indexOf("://")
            if (schemeIdx < 0) return noQuery
            val pathIdx = noQuery.indexOf('/', startIndex = schemeIdx + 3)
            return if (pathIdx >= 0) noQuery.substring(pathIdx) else "/"
        }

        internal fun extractPathAndQuery(url: String): String {
            val noFragment = url.substringBefore('#')
            val schemeIdx = noFragment.indexOf("://")
            if (schemeIdx < 0) return noFragment
            val pathIdx = noFragment.indexOf('/', startIndex = schemeIdx + 3)
            return if (pathIdx >= 0) noFragment.substring(pathIdx) else "/"
        }

        internal fun extractAuthority(url: String): String {
            val noFragment = url.substringBefore('#').substringBefore('?')
            val schemeIdx = noFragment.indexOf("://")
            if (schemeIdx < 0) return ""
            val authStart = schemeIdx + 3
            val pathIdx = noFragment.indexOf('/', startIndex = authStart)
            return (if (pathIdx >= 0) noFragment.substring(authStart, pathIdx) else noFragment.substring(authStart))
                .lowercase(Locale.US)
        }

        private fun hasNonTrivialFileName(path: String): Boolean {
            if (path.isEmpty() || path == "/" || path.endsWith('/')) return false
            val fileName = path.substringAfterLast('/')
            return fileName.isNotEmpty()
        }
    }
}

/**
 * Zero-blocking Media3 [DataSource] decorator around ExoPlayer's `HlsMediaSource` upstream data
 * source that intercepts HLS playlists, caches `#EXT-X-MAP` initialization segments, and tees
 * complete (`RESULT_END_OF_INPUT`) media/LL-HLS part segments into `64 KiB` in-memory byte slabs.
 *
 * When [HlsStreamTapHub.activeListener] is `null`, media segment `read()` calls pass directly
 * through to [delegate] with **0 allocations and 0 byte copies**.
 */
@OptIn(UnstableApi::class)
internal class TeeingHlsDataSource(
    private val delegate: DataSource,
    private val hub: HlsStreamTapHub,
    private val sourceGeneration: Long
) : DataSource {

    class Factory(
        private val delegateFactory: DataSource.Factory,
        private val hub: HlsStreamTapHub,
        private val sourceGeneration: Long
    ) : DataSource.Factory {
        init {
            hub.ensureInitialSourceGeneration(sourceGeneration)
        }

        override fun createDataSource(): DataSource =
            TeeingHlsDataSource(
                delegate = delegateFactory.createDataSource(),
                hub = hub,
                sourceGeneration = sourceGeneration
            )
    }

    private enum class CaptureMode {
        PASS_THROUGH,
        PROBE_EXTM3U_PREFIX,
        PLAYLIST,
        INIT_SEGMENT,
        MEDIA_SEGMENT
    }

    private enum class PrefixMatch {
        MATCH,
        MISMATCH,
        NEED_MORE_BYTES
    }

    private var mode: CaptureMode = CaptureMode.PASS_THROUGH
    private var requestUrl: String = ""
    private var resolvedUrl: String = ""
    private var requestByteRange: HlsTapByteRange? = null
    private var expectedLength: Long = C.LENGTH_UNSET.toLong()
    private var maxCaptureBytes: Int = 0
    private var activeInitSegment: HlsStreamTapHub.RegisteredInitSegment? = null
    private var activeMediaSegment: HlsStreamTapHub.RegisteredMediaSegment? = null
    private var activeScopeRevision: Long = 0L
    private var openedPlaylistOrder: Long = 0L
    private var checkMediaForExtM3uPrefix: Boolean = false
    private var captureOverflowed: Boolean = false
    private var captureInvalidRange: Boolean = false
    private var invalidRangeReason: String? = null
    private var invalidRangeNotified: Boolean = false
    private var eofHandled: Boolean = false

    private val prefixScratch = ByteArray(MAX_EXTM3U_PROBE_BYTES)
    private var prefixLen: Int = 0

    private val slabs = ArrayList<ByteArray>()
    private var currentSlabOffset: Int = 0
    private var totalStagedBytes: Int = 0

    override fun addTransferListener(transferListener: TransferListener) {
        delegate.addTransferListener(transferListener)
    }

    override fun getUri(): Uri? = delegate.uri

    override fun getResponseHeaders(): Map<String, List<String>> = delegate.responseHeaders

    @Throws(IOException::class)
    override fun open(dataSpec: DataSpec): Long {
        abortCapture()
        eofHandled = false

        val reqUrl = extractDataSpecUrl(dataSpec)
        val byteRange = extractByteRange(dataSpec)
        val specLength = dataSpec.length
        val isPartialTailResume = byteRange == null &&
            (dataSpec.position > 0L || hasOpenEndedSubrangeHeader(dataSpec))

        val scopeRevisionAtOpenStart = hub.currentSourceScopeRevision
        val isPlaylistOrSniffCandidate = !isPartialTailResume &&
            byteRange == null &&
            dataSpec.position == 0L &&
            specLength == C.LENGTH_UNSET.toLong() &&
            !hasKnownMediaSegmentExtension(reqUrl, reqUrl) &&
            !hasSubtitleOrKeyExtension(reqUrl)
        val playlistOrderAtOpenStart = if (isPlaylistOrSniffCandidate &&
            sourceGeneration == hub.currentSourceGeneration
        ) {
            hub.nextPlaylistOpenOrder(sourceGeneration)
        } else {
            0L
        }
        val preOpen = if (!isPartialTailResume &&
            sourceGeneration == hub.currentSourceGeneration &&
            hub.activeListener != null &&
            !hub.hasIncompatibleExternalAudio
        ) {
            hub.peekRegisteredResource(reqUrl, byteRange)
        } else {
            null
        }

        val openedLength = try {
            delegate.open(dataSpec)
        } catch (t: Throwable) {
            val isNonCancelFailure = t is IOException || (t is Exception && t !is CancellationException)
            if (isNonCancelFailure &&
                !isPartialTailResume &&
                sourceGeneration == hub.currentSourceGeneration &&
                hub.activeListener != null &&
                !hub.hasIncompatibleExternalAudio
            ) {
                val matched = preOpen ?: hub.peekRegisteredResource(reqUrl, byteRange)
                if (!matched.isExternalAudio) {
                    val initSeg = matched.initSegment
                    val mediaSeg = matched.mediaSegment
                    val detail = t.localizedMessage?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                    if (initSeg != null) {
                        val openedScopeRev = initSeg.sourceScopeRevision.takeIf { it > 0L }
                            ?: matched.sourceScopeRevision.takeIf { it > 0L }
                            ?: scopeRevisionAtOpenStart
                        if (!hub.isPlaybackStoppingOrSwitching(sourceGeneration, openedScopeRev)) {
                            emitKeyedDropIfEligible(
                                captureMode = CaptureMode.INIT_SEGMENT,
                                initSeg = initSeg,
                                mediaSeg = null,
                                reqUrl = reqUrl,
                                resUrl = reqUrl,
                                range = initSeg.byteRange ?: byteRange,
                                scopeRevision = openedScopeRev,
                                displayReason = "共享 HLS 初始化分片打开失败（$detail）"
                            )
                        }
                    } else if (mediaSeg != null) {
                        val openedScopeRev = mediaSeg.sourceScopeRevision.takeIf { it > 0L }
                            ?: matched.sourceScopeRevision.takeIf { it > 0L }
                            ?: scopeRevisionAtOpenStart
                        if (!hub.isPlaybackStoppingOrSwitching(sourceGeneration, openedScopeRev)) {
                            emitKeyedDropIfEligible(
                                captureMode = CaptureMode.MEDIA_SEGMENT,
                                initSeg = null,
                                mediaSeg = mediaSeg,
                                reqUrl = reqUrl,
                                resUrl = reqUrl,
                                range = mediaSeg.byteRange ?: byteRange,
                                scopeRevision = openedScopeRev,
                                displayReason = "共享 HLS 分片打开失败（$detail）"
                            )
                        }
                    }
                }
            }
            throw t
        }
        val resUrl = extractResolvedUrl(delegate, reqUrl)

        if (sourceGeneration != hub.currentSourceGeneration) {
            mode = CaptureMode.PASS_THROUGH
            return openedLength
        }

        // Guard against Media3 HlsMediaChunk mid-segment partial resume retries (`dataSpec.subrange(nextLoadPosition)`
        // after a transient read failure, which sets `position > 0` with `length == LENGTH_UNSET` or open-ended
        // `Range: bytes=<offset>-`): never cache or emit a headless partial tail as an init map or media segment!
        if (isPartialTailResume) {
            mode = CaptureMode.PASS_THROUGH
            return openedLength
        }

        requestUrl = reqUrl
        resolvedUrl = resUrl
        requestByteRange = byteRange
        expectedLength = specLength
        activeScopeRevision = preOpen?.sourceScopeRevision?.takeIf { it > 0L } ?: scopeRevisionAtOpenStart
        openedPlaylistOrder = playlistOrderAtOpenStart

        val headers = runCatching { delegate.responseHeaders }.getOrDefault(emptyMap())

        // 1. Always-on #EXT-X-MAP initialization segment interception (checked before media segments
        //    so byte-ranged init maps sharing the same .mp4 URI as media segments are classified as init maps).
        val matchedInit = hub.findInitSegment(reqUrl, resUrl, byteRange)
        if (matchedInit != null) {
            if (matchedInit.sourceScopeRevision > 0L) {
                activeScopeRevision = matchedInit.sourceScopeRevision
            }
            if (matchedInit.hasInvalidByteRange) {
                if (hub.activeListener != null && !hub.hasIncompatibleExternalAudio) {
                    captureInvalidRange = true
                    invalidRangeReason = "Invalid #EXT-X-MAP BYTERANGE declaration in HLS playlist"
                    invalidRangeNotified = false
                }
                mode = CaptureMode.PASS_THROUGH
                return openedLength
            }
            val expectedInitRange = matchedInit.byteRange ?: byteRange
            if (expectedInitRange != null) {
                val rangeErr = validateOpenedByteRange(
                    dataSpec = dataSpec,
                    delegate = delegate,
                    responseHeaders = headers,
                    expectedRange = expectedInitRange
                )
                if (rangeErr != null) {
                    if (hub.activeListener != null && !hub.hasIncompatibleExternalAudio) {
                        captureInvalidRange = true
                        invalidRangeReason = HlsStreamTapHub.encodeDropReason(
                            displayReason = rangeErr,
                            recoveryKey = "init:${matchedInit.cacheKey}"
                        )
                        invalidRangeNotified = false
                    }
                    mode = CaptureMode.PASS_THROUGH
                    return openedLength
                }
                expectedLength = expectedInitRange.length
            } else {
                val rangelessCheck = validateOpenedRangelessResponse(
                    delegate = delegate,
                    responseHeaders = headers,
                    openedLength = openedLength
                )
                if (rangelessCheck.error != null) {
                    if (hub.activeListener != null && !hub.hasIncompatibleExternalAudio) {
                        captureInvalidRange = true
                        invalidRangeReason = HlsStreamTapHub.encodeDropReason(
                            displayReason = rangelessCheck.error,
                            recoveryKey = "init:${matchedInit.cacheKey}"
                        )
                        invalidRangeNotified = false
                    }
                    mode = CaptureMode.PASS_THROUGH
                    return openedLength
                }
                if (rangelessCheck.expectedLength != C.LENGTH_UNSET.toLong()) {
                    expectedLength = rangelessCheck.expectedLength
                }
            }
            val knownLen = if (expectedLength != C.LENGTH_UNSET.toLong()) expectedLength else openedLength
            if (knownLen == C.LENGTH_UNSET.toLong() || knownLen <= HlsStreamTapHub.MAX_INIT_SEGMENT_BYTES.toLong()) {
                activeInitSegment = matchedInit
                maxCaptureBytes = HlsStreamTapHub.MAX_INIT_SEGMENT_BYTES
                mode = CaptureMode.INIT_SEGMENT
            } else {
                mode = CaptureMode.PASS_THROUGH
            }
            return openedLength
        }

        // 2. Known playlist (.m3u8 / .m3u path or Content-Type containing mpegurl)
        if (isKnownPlaylistRequest(reqUrl, resUrl, headers)) {
            if (byteRange != null || dataSpec.position != 0L || specLength != C.LENGTH_UNSET.toLong()) {
                mode = CaptureMode.PASS_THROUGH
                return openedLength
            }
            if (delegate is HttpDataSource && delegate.responseCode != 200) {
                mode = CaptureMode.PASS_THROUGH
                return openedLength
            }
            val rangelessCheck = validateOpenedRangelessResponse(
                delegate = delegate,
                responseHeaders = headers,
                openedLength = openedLength
            )
            if (rangelessCheck.error != null) {
                mode = CaptureMode.PASS_THROUGH
                return openedLength
            }
            if (rangelessCheck.expectedLength != C.LENGTH_UNSET.toLong()) {
                expectedLength = rangelessCheck.expectedLength
            }
            val knownLen = if (expectedLength != C.LENGTH_UNSET.toLong()) expectedLength else openedLength
            if (knownLen == C.LENGTH_UNSET.toLong() || knownLen <= HlsStreamTapHub.MAX_PLAYLIST_BYTES.toLong()) {
                maxCaptureBytes = HlsStreamTapHub.MAX_PLAYLIST_BYTES
                mode = CaptureMode.PLAYLIST
            } else {
                mode = CaptureMode.PASS_THROUGH
            }
            return openedLength
        }

        // 3. Subtitles, encryption keys, or known external demuxed audio resources -> pass-through
        if (hub.isExternalAudioResource(reqUrl, resUrl)) {
            hub.onExternalAudioResourceOpened(
                sourceGeneration = sourceGeneration,
                openedAtScopeRevision = activeScopeRevision,
                playlistOpenOrder = openedPlaylistOrder
            )
            mode = CaptureMode.PASS_THROUGH
            return openedLength
        }
        if (isNonMediaAuxiliaryRequest(reqUrl, resUrl, headers)) {
            mode = CaptureMode.PASS_THROUGH
            return openedLength
        }

        // 4. Media / LL-HLS partial segment teeing (only when an active listener is attached)
        val listenerAttached = hub.activeListener != null && !hub.hasIncompatibleExternalAudio
        if (listenerAttached) {
            val matchedMedia = hub.findMediaSegment(reqUrl, resUrl, byteRange)
            if (matchedMedia != null && matchedMedia.sourceScopeRevision > 0L) {
                activeScopeRevision = matchedMedia.sourceScopeRevision
            }
            if (matchedMedia != null &&
                (matchedMedia.hasInvalidByteRange || matchedMedia.initMap?.hasInvalidByteRange == true)
            ) {
                captureInvalidRange = true
                invalidRangeReason = "Invalid #EXT-X-BYTERANGE declaration in HLS playlist"
                invalidRangeNotified = false
                mode = CaptureMode.PASS_THROUGH
                return openedLength
            }
            if (byteRange != null && matchedMedia == null) {
                // Shifted sub-range retry on a byte-ranged init or media segment (e.g. `origOffset + nextLoadPosition`):
                // pass through cleanly so partial tails are never emitted as standalone segments.
                mode = CaptureMode.PASS_THROUGH
                return openedLength
            }
            val expectedMediaRange = matchedMedia?.byteRange ?: byteRange
            val dropRecoveryKey = buildDropRecoveryKey(
                captureMode = CaptureMode.MEDIA_SEGMENT,
                initSeg = null,
                mediaSeg = matchedMedia,
                reqUrl = reqUrl,
                resUrl = resUrl,
                range = expectedMediaRange
            )
            if (expectedMediaRange != null) {
                val rangeErr = validateOpenedByteRange(
                    dataSpec = dataSpec,
                    delegate = delegate,
                    responseHeaders = headers,
                    expectedRange = expectedMediaRange
                )
                if (rangeErr != null) {
                    captureInvalidRange = true
                    invalidRangeReason = HlsStreamTapHub.encodeDropReason(rangeErr, dropRecoveryKey)
                    invalidRangeNotified = false
                    mode = CaptureMode.PASS_THROUGH
                    return openedLength
                }
                expectedLength = expectedMediaRange.length
            } else {
                val rangelessCheck = validateOpenedRangelessResponse(
                    delegate = delegate,
                    responseHeaders = headers,
                    openedLength = openedLength
                )
                if (rangelessCheck.error != null) {
                    captureInvalidRange = true
                    invalidRangeReason = HlsStreamTapHub.encodeDropReason(rangelessCheck.error, dropRecoveryKey)
                    invalidRangeNotified = false
                    mode = CaptureMode.PASS_THROUGH
                    return openedLength
                }
                if (rangelessCheck.expectedLength != C.LENGTH_UNSET.toLong()) {
                    expectedLength = rangelessCheck.expectedLength
                }
            }
            val knownLen = if (expectedLength != C.LENGTH_UNSET.toLong()) expectedLength else openedLength
            if (knownLen != C.LENGTH_UNSET.toLong() &&
                knownLen > HlsStreamTapHub.MAX_SINGLE_HLS_SEGMENT_BYTES.toLong()
            ) {
                hub.onMediaSegmentDropped(
                    sourceGeneration = sourceGeneration,
                    reason = "HLS 分片体积过大（${knownLen} 字节超过 ${HlsStreamTapHub.MAX_SINGLE_HLS_SEGMENT_BYTES} 字节单分片上限）",
                    sourceScopeRevision = activeScopeRevision
                )
                mode = CaptureMode.PASS_THROUGH
                return openedLength
            }
            activeMediaSegment = matchedMedia
            maxCaptureBytes = HlsStreamTapHub.MAX_SINGLE_HLS_SEGMENT_BYTES
            checkMediaForExtM3uPrefix = matchedMedia == null &&
                byteRange == null &&
                dataSpec.position == 0L &&
                specLength == C.LENGTH_UNSET.toLong() &&
                (delegate !is HttpDataSource || delegate.responseCode == 200) &&
                !hasKnownMediaSegmentExtension(reqUrl, resUrl)
            mode = CaptureMode.MEDIA_SEGMENT
            return openedLength
        }

        // 5. Unattached playback: 0-overhead pass-through for all known media segments, with a
        //    0-allocation first-bytes #EXTM3U probe only for extensionless non-ranged URLs.
        if (byteRange != null ||
            dataSpec.position > 0L ||
            specLength != C.LENGTH_UNSET.toLong() ||
            hasKnownMediaSegmentExtension(reqUrl, resUrl) ||
            hub.isRegisteredMediaSegment(reqUrl, resUrl, null)
        ) {
            mode = CaptureMode.PASS_THROUGH
        } else if (delegate is HttpDataSource && delegate.responseCode != 200) {
            mode = CaptureMode.PASS_THROUGH
        } else {
            val rangelessCheck = validateOpenedRangelessResponse(
                delegate = delegate,
                responseHeaders = headers,
                openedLength = openedLength
            )
            if (rangelessCheck.error != null ||
                (rangelessCheck.expectedLength != C.LENGTH_UNSET.toLong() &&
                    rangelessCheck.expectedLength > HlsStreamTapHub.MAX_PLAYLIST_BYTES.toLong())
            ) {
                mode = CaptureMode.PASS_THROUGH
            } else {
                if (rangelessCheck.expectedLength != C.LENGTH_UNSET.toLong()) {
                    expectedLength = rangelessCheck.expectedLength
                }
                mode = CaptureMode.PROBE_EXTM3U_PREFIX
            }
        }
        return openedLength
    }

    @Throws(IOException::class)
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (mode == CaptureMode.PASS_THROUGH) {
            if (!captureInvalidRange) {
                return delegate.read(buffer, offset, length)
            }
            val n = delegate.read(buffer, offset, length)
            if (n == C.RESULT_END_OF_INPUT && !invalidRangeNotified) {
                invalidRangeNotified = true
                hub.onMediaSegmentDropped(
                    sourceGeneration = sourceGeneration,
                    reason = invalidRangeReason ?: "共享 HLS 字节范围响应 Content-Range 校验失败",
                    sourceScopeRevision = activeScopeRevision
                )
            }
            return n
        }
        if (length == 0) {
            return delegate.read(buffer, offset, 0)
        }

        val bytesRead = try {
            delegate.read(buffer, offset, length)
        } catch (t: Throwable) {
            val failedMode = mode
            val failedInit = activeInitSegment
            val failedMedia = activeMediaSegment
            val failedReqUrl = requestUrl
            val failedResUrl = resolvedUrl
            val failedRange = requestByteRange
            val failedScopeRevision = activeScopeRevision
            abortCapture()
            if (t is IOException &&
                !hub.isPlaybackStoppingOrSwitching(sourceGeneration, failedScopeRevision)
            ) {
                val detail = t.localizedMessage?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                val msg = if (failedMode == CaptureMode.INIT_SEGMENT) {
                    "共享 HLS 初始化分片读取失败（$detail）"
                } else {
                    "共享 HLS 分片读取失败（$detail）"
                }
                emitKeyedDropIfEligible(
                    captureMode = failedMode,
                    initSeg = failedInit,
                    mediaSeg = failedMedia,
                    reqUrl = failedReqUrl,
                    resUrl = failedResUrl,
                    range = failedRange,
                    scopeRevision = failedScopeRevision,
                    displayReason = msg
                )
            }
            throw t
        }

        if (bytesRead == C.RESULT_END_OF_INPUT) {
            onCleanEof()
            return C.RESULT_END_OF_INPUT
        }
        if (bytesRead <= 0) {
            return bytesRead
        }

        if (sourceGeneration != hub.currentSourceGeneration) {
            abortCapture()
            return bytesRead
        }

        if (mode == CaptureMode.PROBE_EXTM3U_PREFIX) {
            handleExtM3uPrefixProbeBytes(buffer, offset, bytesRead)
            return bytesRead
        }

        // If listener detached mid-segment during MEDIA_SEGMENT capture (and we don't need playlist prefix check),
        // immediately drop staged slabs and revert to zero-overhead pass-through for remaining reads.
        if (mode == CaptureMode.MEDIA_SEGMENT &&
            !checkMediaForExtM3uPrefix &&
            (hub.activeListener == null || hub.hasIncompatibleExternalAudio)
        ) {
            abortCapture()
            return bytesRead
        }

        stageBytes(buffer, offset, bytesRead)

        if (mode == CaptureMode.MEDIA_SEGMENT && checkMediaForExtM3uPrefix && !captureOverflowed) {
            val firstSlab = slabs.firstOrNull()
            if (firstSlab != null) {
                val inspectLen = minOf(totalStagedBytes, firstSlab.size, MAX_EXTM3U_PROBE_BYTES)
                when (classifyExtM3uPrefix(firstSlab, inspectLen)) {
                    PrefixMatch.MATCH -> {
                        checkMediaForExtM3uPrefix = false
                        maxCaptureBytes = HlsStreamTapHub.MAX_PLAYLIST_BYTES
                        if (totalStagedBytes > maxCaptureBytes) {
                            captureOverflowed = true
                            clearSlabs()
                        } else {
                            mode = CaptureMode.PLAYLIST
                        }
                    }

                    PrefixMatch.MISMATCH -> {
                        checkMediaForExtM3uPrefix = false
                        if (hub.activeListener == null || hub.hasIncompatibleExternalAudio) {
                            abortCapture()
                        }
                    }

                    PrefixMatch.NEED_MORE_BYTES -> Unit
                }
            }
        }

        return bytesRead
    }

    @Throws(IOException::class)
    override fun close() {
        if (captureInvalidRange && !invalidRangeNotified) {
            invalidRangeNotified = true
            hub.onMediaSegmentDropped(
                sourceGeneration = sourceGeneration,
                reason = invalidRangeReason ?: "共享 HLS 字节范围响应 Content-Range 校验失败",
                sourceScopeRevision = activeScopeRevision
            )
        } else if (!eofHandled &&
            !captureOverflowed &&
            (mode == CaptureMode.MEDIA_SEGMENT || mode == CaptureMode.INIT_SEGMENT) &&
            !hub.isPlaybackStoppingOrSwitching(sourceGeneration, activeScopeRevision)
        ) {
            val msg = if (mode == CaptureMode.INIT_SEGMENT) {
                "共享 HLS 初始化分片未完整读取即提前关闭"
            } else {
                "共享 HLS 分片未完整读取即提前关闭"
            }
            emitKeyedDropIfEligible(
                captureMode = mode,
                initSeg = activeInitSegment,
                mediaSeg = activeMediaSegment,
                reqUrl = requestUrl,
                resUrl = resolvedUrl,
                range = requestByteRange,
                scopeRevision = activeScopeRevision,
                displayReason = msg
            )
        }
        // Any close() prior to RESULT_END_OF_INPUT discards incomplete slabs without emitting.
        abortCapture()
        delegate.close()
    }

    private fun emitKeyedDropIfEligible(
        captureMode: CaptureMode,
        initSeg: HlsStreamTapHub.RegisteredInitSegment?,
        mediaSeg: HlsStreamTapHub.RegisteredMediaSegment?,
        reqUrl: String,
        resUrl: String,
        range: HlsTapByteRange?,
        scopeRevision: Long,
        displayReason: String
    ) {
        if (captureMode != CaptureMode.MEDIA_SEGMENT && captureMode != CaptureMode.INIT_SEGMENT) return
        if (captureMode == CaptureMode.MEDIA_SEGMENT &&
            mediaSeg == null &&
            !hasKnownMediaSegmentExtension(reqUrl, resUrl)
        ) {
            return
        }
        if (captureMode == CaptureMode.INIT_SEGMENT && initSeg == null) return
        if (hub.activeListener == null || hub.hasIncompatibleExternalAudio) return
        val recoveryKey = buildDropRecoveryKey(
            captureMode = captureMode,
            initSeg = initSeg,
            mediaSeg = mediaSeg,
            reqUrl = reqUrl,
            resUrl = resUrl,
            range = range
        )
        hub.onMediaSegmentDropped(
            sourceGeneration = sourceGeneration,
            reason = HlsStreamTapHub.encodeDropReason(displayReason, recoveryKey),
            sourceScopeRevision = scopeRevision
        )
    }

    private fun handleExtM3uPrefixProbeBytes(buffer: ByteArray, offset: Int, bytesRead: Int) {
        // Fast 0-copy path when prefixLen == 0 and first read already has enough bytes
        if (prefixLen == 0) {
            val inspectLen = minOf(bytesRead, MAX_EXTM3U_PROBE_BYTES)
            when (classifyExtM3uPrefix(buffer, inspectLen, startOffset = offset)) {
                PrefixMatch.MISMATCH -> {
                    mode = CaptureMode.PASS_THROUGH
                    return
                }

                PrefixMatch.MATCH -> {
                    mode = CaptureMode.PLAYLIST
                    maxCaptureBytes = HlsStreamTapHub.MAX_PLAYLIST_BYTES
                    stageBytes(buffer, offset, bytesRead)
                    return
                }

                PrefixMatch.NEED_MORE_BYTES -> {
                    System.arraycopy(buffer, offset, prefixScratch, 0, inspectLen)
                    prefixLen = inspectLen
                    return
                }
            }
        }

        val prevPrefixLen = prefixLen
        val toCopy = minOf(bytesRead, MAX_EXTM3U_PROBE_BYTES - prevPrefixLen).coerceAtLeast(0)
        if (toCopy > 0) {
            System.arraycopy(buffer, offset, prefixScratch, prevPrefixLen, toCopy)
            prefixLen = prevPrefixLen + toCopy
        }

        when (classifyExtM3uPrefix(prefixScratch, prefixLen, startOffset = 0)) {
            PrefixMatch.MATCH -> {
                mode = CaptureMode.PLAYLIST
                maxCaptureBytes = HlsStreamTapHub.MAX_PLAYLIST_BYTES
                stageBytes(prefixScratch, 0, prevPrefixLen)
                prefixLen = 0
                stageBytes(buffer, offset, bytesRead)
            }

            PrefixMatch.MISMATCH -> {
                prefixLen = 0
                mode = CaptureMode.PASS_THROUGH
            }

            PrefixMatch.NEED_MORE_BYTES -> Unit
        }
    }

    private fun stageBytes(buffer: ByteArray, offset: Int, length: Int) {
        if (captureOverflowed || length <= 0) return
        val newTotal = totalStagedBytes.toLong() + length.toLong()
        if (newTotal > maxCaptureBytes.toLong()) {
            captureOverflowed = true
            clearSlabs()
            if (mode == CaptureMode.MEDIA_SEGMENT) {
                hub.onMediaSegmentDropped(
                    sourceGeneration = sourceGeneration,
                    reason = "HLS 分片体积超过 ${maxCaptureBytes} 字节单分片缓冲上限",
                    sourceScopeRevision = activeScopeRevision
                )
            }
            return
        }

        var srcPos = offset
        var remaining = length
        while (remaining > 0) {
            var slab = slabs.lastOrNull()
            if (slab == null || currentSlabOffset >= slab.size) {
                val allocSize = computeNextSlabSize(remaining)
                slab = ByteArray(allocSize)
                slabs.add(slab)
                currentSlabOffset = 0
            }
            val space = slab.size - currentSlabOffset
            val copyCount = minOf(space, remaining)
            System.arraycopy(buffer, srcPos, slab, currentSlabOffset, copyCount)
            srcPos += copyCount
            currentSlabOffset += copyCount
            totalStagedBytes += copyCount
            remaining -= copyCount
        }
    }

    private fun computeNextSlabSize(incomingBytes: Int): Int {
        val stdSlab = HlsStreamTapHub.SEGMENT_SLAB_BYTES
        if (mode == CaptureMode.MEDIA_SEGMENT) {
            return stdSlab
        }
        if (slabs.isEmpty() && expectedLength in 1L..stdSlab.toLong()) {
            return expectedLength.toInt()
        }
        if (mode == CaptureMode.PLAYLIST && slabs.isEmpty()) {
            return maxOf(8 * 1024, minOf(stdSlab, incomingBytes * 2))
        }
        return stdSlab
    }

    private fun onCleanEof() {
        if (eofHandled) return
        eofHandled = true

        try {
            if (captureOverflowed) return
            if (sourceGeneration != hub.currentSourceGeneration) return
            if (totalStagedBytes <= 0) {
                val msg = when {
                    mode == CaptureMode.INIT_SEGMENT && expectedLength > 0L ->
                        "共享 HLS 初始化分片读取提前截断（0 / $expectedLength 字节）"
                    mode == CaptureMode.INIT_SEGMENT ->
                        "共享 HLS 初始化分片返回空响应体（0 字节）"
                    expectedLength > 0L ->
                        "共享 HLS 分片读取提前截断（0 / $expectedLength 字节）"
                    else ->
                        "HLS 分片返回空响应体（0 字节）"
                }
                emitKeyedDropIfEligible(
                    captureMode = mode,
                    initSeg = activeInitSegment,
                    mediaSeg = activeMediaSegment,
                    reqUrl = requestUrl,
                    resUrl = resolvedUrl,
                    range = requestByteRange,
                    scopeRevision = activeScopeRevision,
                    displayReason = msg
                )
                return
            }
            if (expectedLength != C.LENGTH_UNSET.toLong() && totalStagedBytes.toLong() != expectedLength) {
                // Byte-range or Content-Length DataSpec truncated before reaching full expected length
                val msg = if (mode == CaptureMode.INIT_SEGMENT) {
                    "共享 HLS 初始化分片读取提前截断（$totalStagedBytes / $expectedLength 字节）"
                } else {
                    "共享 HLS 分片读取提前截断（$totalStagedBytes / $expectedLength 字节）"
                }
                emitKeyedDropIfEligible(
                    captureMode = mode,
                    initSeg = activeInitSegment,
                    mediaSeg = activeMediaSegment,
                    reqUrl = requestUrl,
                    resUrl = resolvedUrl,
                    range = requestByteRange,
                    scopeRevision = activeScopeRevision,
                    displayReason = msg
                )
                return
            }

            when (mode) {
                CaptureMode.PLAYLIST -> {
                    val bytes = flattenSlabs()
                    val text = bytes.toString(Charsets.UTF_8)
                    hub.onPlaylistLoaded(
                        sourceGeneration = sourceGeneration,
                        requestUrl = requestUrl,
                        resolvedUrl = resolvedUrl,
                        rawText = text,
                        openedAtScopeRevision = activeScopeRevision,
                        playlistOpenOrder = openedPlaylistOrder
                    )
                }

                CaptureMode.INIT_SEGMENT -> {
                    val initSeg = activeInitSegment ?: return
                    val bytes = flattenSlabs()
                    hub.onInitSegmentLoaded(
                        sourceGeneration = sourceGeneration,
                        initSegment = initSeg,
                        bytes = bytes,
                        sourceScopeRevision = activeScopeRevision
                    )
                }

                CaptureMode.MEDIA_SEGMENT -> {
                    if (checkMediaForExtM3uPrefix && totalStagedBytes <= HlsStreamTapHub.MAX_PLAYLIST_BYTES) {
                        val firstSlab = slabs.firstOrNull()
                        if (firstSlab != null &&
                            classifyExtM3uPrefix(
                                firstSlab,
                                minOf(totalStagedBytes, firstSlab.size)
                            ) == PrefixMatch.MATCH
                        ) {
                            val text = flattenSlabs().toString(Charsets.UTF_8)
                            hub.onPlaylistLoaded(
                                sourceGeneration = sourceGeneration,
                                requestUrl = requestUrl,
                                resolvedUrl = resolvedUrl,
                                rawText = text,
                                openedAtScopeRevision = activeScopeRevision,
                                playlistOpenOrder = openedPlaylistOrder
                            )
                            return
                        }
                    }

                    val slabCount = slabs.size
                    if (slabCount == 0) return
                    val chunkList = ArrayList<ByteArray>(slabCount)
                    val chunkLengths = IntArray(slabCount)
                    for (i in 0 until slabCount - 1) {
                        val s = slabs[i]
                        chunkList.add(s)
                        chunkLengths[i] = s.size
                    }
                    chunkList.add(slabs[slabCount - 1])
                    chunkLengths[slabCount - 1] = currentSlabOffset

                    hub.onMediaSegmentLoaded(
                        sourceGeneration = sourceGeneration,
                        requestUrl = requestUrl,
                        resolvedUrl = resolvedUrl,
                        requestByteRange = requestByteRange,
                        matchedAtOpen = activeMediaSegment,
                        chunks = chunkList,
                        chunkLengths = chunkLengths,
                        totalBytes = totalStagedBytes,
                        openedScopeRevision = activeScopeRevision
                    )
                }

                CaptureMode.PASS_THROUGH,
                CaptureMode.PROBE_EXTM3U_PREFIX -> Unit
            }
        } finally {
            abortCapture()
        }
    }

    private fun flattenSlabs(): ByteArray {
        val out = ByteArray(totalStagedBytes)
        var dstPos = 0
        val lastIdx = slabs.lastIndex
        for (i in 0..lastIdx) {
            val slab = slabs[i]
            val validLen = if (i == lastIdx) currentSlabOffset else slab.size
            if (validLen > 0) {
                System.arraycopy(slab, 0, out, dstPos, validLen)
                dstPos += validLen
            }
        }
        return out
    }

    private fun clearSlabs() {
        slabs.clear()
        currentSlabOffset = 0
        totalStagedBytes = 0
    }

    private fun abortCapture() {
        clearSlabs()
        prefixLen = 0
        activeInitSegment = null
        activeMediaSegment = null
        activeScopeRevision = 0L
        openedPlaylistOrder = 0L
        checkMediaForExtM3uPrefix = false
        captureOverflowed = false
        captureInvalidRange = false
        invalidRangeReason = null
        invalidRangeNotified = false
        maxCaptureBytes = 0
        mode = CaptureMode.PASS_THROUGH
    }

    companion object {
        private const val MAX_EXTM3U_PROBE_BYTES = 16
        private val EXTM3U_MAGIC = byteArrayOf(
            '#'.code.toByte(),
            'E'.code.toByte(),
            'X'.code.toByte(),
            'T'.code.toByte(),
            'M'.code.toByte(),
            '3'.code.toByte(),
            'U'.code.toByte()
        )

        @Suppress("USELESS_CAST")
        internal fun extractDataSpecUrl(dataSpec: DataSpec): String {
            val uriStr = (dataSpec.uri as Uri?)?.toString()
            if (!uriStr.isNullOrEmpty()) return uriStr
            return (dataSpec.customData as? String) ?: dataSpec.key.orEmpty()
        }

        internal fun extractResolvedUrl(delegate: DataSource, fallbackUrl: String): String {
            val uriStr = delegate.uri?.toString()
            if (!uriStr.isNullOrEmpty()) return uriStr
            return (delegate as? ResolvedUrlProvider)?.resolvedUrl?.takeIf { it.isNotEmpty() } ?: fallbackUrl
        }

        internal fun extractByteRange(dataSpec: DataSpec): HlsTapByteRange? {
            if (dataSpec.length != C.LENGTH_UNSET.toLong() && dataSpec.length > 0L) {
                return HlsTapByteRange(offset = dataSpec.position, length = dataSpec.length)
            }
            val rangeHeader = dataSpec.httpRequestHeaders.entries
                .firstOrNull { it.key.equals("Range", ignoreCase = true) }
                ?.value
            if (rangeHeader != null) {
                parseHttpRangeHeader(rangeHeader)?.let { return it }
            }
            return null
        }

        private fun hasOpenEndedSubrangeHeader(dataSpec: DataSpec): Boolean {
            val rangeHeader = dataSpec.httpRequestHeaders.entries
                .firstOrNull { it.key.equals("Range", ignoreCase = true) }
                ?.value
                ?.trim()
                ?: return false
            if (!rangeHeader.startsWith("bytes=", ignoreCase = true)) return false
            val spec = rangeHeader.substring(6).substringBefore(',').trim()
            val dashIdx = spec.indexOf('-')
            if (dashIdx <= 0) return false
            val start = spec.substring(0, dashIdx).trim().toLongOrNull() ?: return false
            val endStr = spec.substring(dashIdx + 1).trim()
            return endStr.isEmpty() && start > 0L
        }

        private fun parseHttpRangeHeader(rawHeader: String): HlsTapByteRange? {
            val trimmed = rawHeader.trim()
            if (!trimmed.startsWith("bytes=", ignoreCase = true)) return null
            val spec = trimmed.substring(6).substringBefore(',').trim()
            val dashIdx = spec.indexOf('-')
            if (dashIdx <= 0 || dashIdx >= spec.length - 1) return null
            val start = HlsPlaylistParser.parseStrictAsciiDigitsLong(spec.substring(0, dashIdx).trim()) ?: return null
            val endInclusive = HlsPlaylistParser.parseStrictAsciiDigitsLong(spec.substring(dashIdx + 1).trim()) ?: return null
            if (start < 0L || endInclusive < start || endInclusive - start == Long.MAX_VALUE) return null
            return HlsTapByteRange(offset = start, length = (endInclusive - start) + 1L)
        }

        private data class RangelessResponseCheck(
            val error: String?,
            val expectedLength: Long = C.LENGTH_UNSET.toLong()
        )

        private fun buildDropRecoveryKey(
            captureMode: CaptureMode,
            initSeg: HlsStreamTapHub.RegisteredInitSegment?,
            mediaSeg: HlsStreamTapHub.RegisteredMediaSegment?,
            reqUrl: String,
            resUrl: String,
            range: HlsTapByteRange?
        ): String? {
            return when (captureMode) {
                CaptureMode.INIT_SEGMENT ->
                    initSeg?.cacheKey?.takeIf { it.isNotEmpty() }?.let { "init:$it" }

                CaptureMode.MEDIA_SEGMENT -> {
                    val effectiveUrl = mediaSeg?.url ?: reqUrl.ifEmpty { resUrl }
                    val effectiveRange = mediaSeg?.byteRange ?: range
                    val dedupKey = HlsPlaylistParser.normalizeSegmentDedupKey(
                        rawUrl = effectiveUrl,
                        rangeOffset = effectiveRange?.offset,
                        rangeLength = effectiveRange?.length
                    )
                    if (dedupKey.isEmpty()) {
                        null
                    } else {
                        val seq = mediaSeg?.sequenceNumber
                        val scope = mediaSeg?.sourceScopeKey.orEmpty()
                        if (seq != null && scope.isNotEmpty()) {
                            "seg:$dedupKey|seq:$scope#$seq"
                        } else {
                            "seg:$dedupKey"
                        }
                    }
                }

                else -> null
            }
        }

        private fun parseConsistentContentLength(
            responseHeaders: Map<String, List<String>>
        ): Pair<Long?, String?> {
            val rawValues = findAllHeaderValues(responseHeaders, "Content-Length")
            if (rawValues.isEmpty()) return null to null
            var resolved: Long? = null
            for (raw in rawValues) {
                val parts = raw.split(',')
                for (part in parts) {
                    val trimmed = part.trim()
                    val parsed = HlsPlaylistParser.parseStrictAsciiDigitsLong(trimmed)
                        ?: return null to "共享 HLS 响应包含无效的 Content-Length（${rawValues.joinToString(",")}）"
                    if (resolved != null && resolved != parsed) {
                        return null to "共享 HLS 响应包含冲突的 Content-Length（${rawValues.joinToString(",")}）"
                    }
                    resolved = parsed
                }
            }
            return resolved to null
        }

        private fun validateOpenedRangelessResponse(
            delegate: DataSource,
            responseHeaders: Map<String, List<String>>,
            openedLength: Long
        ): RangelessResponseCheck {
            if (delegate is HttpDataSource && delegate.responseCode == 206) {
                return RangelessResponseCheck(
                    error = "共享 HLS 非字节范围请求意外收到 HTTP 206 Partial Content 响应"
                )
            }
            val contentEncoding = findHeaderValue(responseHeaders, "Content-Encoding")?.trim()
            val isIdentityEncoding = contentEncoding.isNullOrEmpty() ||
                contentEncoding.equals("identity", ignoreCase = true)
            if (!isIdentityEncoding) {
                return RangelessResponseCheck(error = null, expectedLength = C.LENGTH_UNSET.toLong())
            }
            val (parsedContentLength, clErr) = parseConsistentContentLength(responseHeaders)
            if (clErr != null) {
                return RangelessResponseCheck(error = clErr)
            }
            if (parsedContentLength != null) {
                if (openedLength >= 0L && openedLength != parsedContentLength) {
                    return RangelessResponseCheck(
                        error = "共享 HLS 响应 Content-Length（$parsedContentLength）与打开长度（$openedLength）冲突"
                    )
                }
                return RangelessResponseCheck(error = null, expectedLength = parsedContentLength)
            }
            return RangelessResponseCheck(
                error = null,
                expectedLength = if (openedLength >= 0L) openedLength else C.LENGTH_UNSET.toLong()
            )
        }

        private fun validateByteRangeContentLength(
            responseHeaders: Map<String, List<String>>,
            expectedLength: Long
        ): String? {
            val (parsedContentLength, clErr) = parseConsistentContentLength(responseHeaders)
            if (clErr != null) return clErr
            if (parsedContentLength != null && parsedContentLength != expectedLength) {
                return "共享 HLS HTTP 206 响应 Content-Length（$parsedContentLength）与预期字节长度 $expectedLength 冲突"
            }
            return null
        }

        internal fun validateOpenedByteRange(
            dataSpec: DataSpec,
            delegate: DataSource,
            responseHeaders: Map<String, List<String>>,
            expectedRange: HlsTapByteRange
        ): String? {
            if (expectedRange.offset < 0L ||
                expectedRange.length <= 0L ||
                expectedRange.offset > Long.MAX_VALUE - (expectedRange.length - 1L)
            ) {
                return "无效或溢出的 HLS 字节范围请求（${expectedRange.offset}:${expectedRange.length}）"
            }

            val contentRangeValues = findAllHeaderValues(responseHeaders, "Content-Range")
            if (delegate is HttpDataSource) {
                val responseCode = delegate.responseCode
                return when (responseCode) {
                    206 -> {
                        val value = contentRangeValues.singleOrNull()
                        if (value.isNullOrBlank() ||
                            !HlsPlaylistParser.validateByteContentRange(
                                header = value,
                                expectedOffset = expectedRange.offset,
                                expectedLength = expectedRange.length
                            )
                        ) {
                            "共享 HLS HTTP 206 响应缺失或返回不匹配的 Content-Range（${contentRangeValues.joinToString(",")}）"
                        } else {
                            validateByteRangeContentLength(responseHeaders, expectedRange.length)
                        }
                    }

                    200 -> {
                        val contentEncoding = findHeaderValue(responseHeaders, "Content-Encoding")?.trim()
                        if (!contentEncoding.isNullOrEmpty() &&
                            !contentEncoding.equals("identity", ignoreCase = true)
                        ) {
                            return "共享 HLS HTTP 200 字节范围回退包含不支持的 Content-Encoding（$contentEncoding）"
                        }
                        if (dataSpec.position != expectedRange.offset ||
                            (dataSpec.length != expectedRange.length && dataSpec.length != C.LENGTH_UNSET.toLong())
                        ) {
                            return "共享 HLS HTTP 200 响应字节偏移或长度不匹配（pos=${dataSpec.position}, len=${dataSpec.length}）"
                        }
                        val (parsedContentLength, clErr) = parseConsistentContentLength(responseHeaders)
                        if (clErr != null) return clErr
                        if (parsedContentLength != null &&
                            expectedRange.offset <= Long.MAX_VALUE - expectedRange.length &&
                            parsedContentLength < expectedRange.offset + expectedRange.length
                        ) {
                            return "共享 HLS HTTP 200 字节范围回退 Content-Length（$parsedContentLength）短于预期范围"
                        }
                        if (contentRangeValues.isNotEmpty()) {
                            val value = contentRangeValues.singleOrNull()
                            if (value.isNullOrBlank() ||
                                !HlsPlaylistParser.validateByteContentRange(
                                    header = value,
                                    expectedOffset = expectedRange.offset,
                                    expectedLength = expectedRange.length
                                )
                            ) {
                                return "共享 HLS HTTP 200 响应包含不匹配的 Content-Range（${contentRangeValues.joinToString(",")}）"
                            }
                        }
                        null
                    }

                    else -> "共享 HLS 字节范围请求返回异常 HTTP 状态码 $responseCode"
                }
            }

            if (dataSpec.position != expectedRange.offset ||
                (dataSpec.length != expectedRange.length && dataSpec.length != C.LENGTH_UNSET.toLong())
            ) {
                return "共享 HLS 字节范围请求偏移不匹配（pos=${dataSpec.position}, expected=${expectedRange.offset}）"
            }
            if (contentRangeValues.isNotEmpty()) {
                val value = contentRangeValues.singleOrNull()
                if (value.isNullOrBlank() ||
                    !HlsPlaylistParser.validateByteContentRange(
                        header = value,
                        expectedOffset = expectedRange.offset,
                        expectedLength = expectedRange.length
                    )
                ) {
                    return "共享 HLS 响应包含不匹配的 Content-Range（${contentRangeValues.joinToString(",")}）"
                }
            }
            return null
        }

        private fun findAllHeaderValues(
            headers: Map<String, List<String>>,
            name: String
        ): List<String> {
            if (headers.isEmpty()) return emptyList()
            var singleMatch: List<String>? = null
            var merged: ArrayList<String>? = null
            for ((k, v) in headers) {
                if (k.equals(name, ignoreCase = true)) {
                    if (singleMatch == null) {
                        singleMatch = v
                    } else {
                        if (merged == null) {
                            merged = ArrayList(singleMatch)
                        }
                        merged.addAll(v)
                    }
                }
            }
            return merged ?: singleMatch ?: emptyList()
        }

        private fun isKnownPlaylistRequest(
            requestUrl: String,
            resolvedUrl: String,
            responseHeaders: Map<String, List<String>>
        ): Boolean {
            if (hasPlaylistExtension(requestUrl) || (resolvedUrl != requestUrl && hasPlaylistExtension(resolvedUrl))) {
                return true
            }
            val contentType = findHeaderValue(responseHeaders, "Content-Type")
            return contentType != null && contentType.contains("mpegurl", ignoreCase = true)
        }

        private fun hasPlaylistExtension(url: String): Boolean {
            if (url.isEmpty()) return false
            val path = HlsStreamTapHub.extractPathOnly(url).lowercase(Locale.US)
            return path.endsWith(".m3u8") || path.endsWith(".m3u")
        }

        private fun isNonMediaAuxiliaryRequest(
            requestUrl: String,
            resolvedUrl: String,
            responseHeaders: Map<String, List<String>>
        ): Boolean {
            if (hasSubtitleOrKeyExtension(requestUrl) ||
                (resolvedUrl != requestUrl && hasSubtitleOrKeyExtension(resolvedUrl))
            ) {
                return true
            }
            val contentType = findHeaderValue(responseHeaders, "Content-Type")
            if (contentType != null) {
                val lower = contentType.lowercase(Locale.US)
                if (lower.contains("text/vtt") || lower.contains("webvtt") || lower.contains("ttml")) {
                    return true
                }
            }
            return false
        }

        private fun hasSubtitleOrKeyExtension(url: String): Boolean {
            if (url.isEmpty()) return false
            val path = HlsStreamTapHub.extractPathOnly(url).lowercase(Locale.US)
            return path.endsWith(".vtt") ||
                path.endsWith(".webvtt") ||
                path.endsWith(".srt") ||
                path.endsWith(".ttml") ||
                path.endsWith(".dfxp") ||
                path.endsWith(".key")
        }

        private fun hasKnownMediaSegmentExtension(requestUrl: String, resolvedUrl: String): Boolean =
            hasMediaExt(requestUrl) || (resolvedUrl != requestUrl && hasMediaExt(resolvedUrl))

        private fun hasMediaExt(url: String): Boolean {
            if (url.isEmpty()) return false
            val path = HlsStreamTapHub.extractPathOnly(url).lowercase(Locale.US)
            return path.endsWith(".ts") ||
                path.endsWith(".m4s") ||
                path.endsWith(".mp4") ||
                path.endsWith(".m4f") ||
                path.endsWith(".cmfv") ||
                path.endsWith(".cmfa") ||
                path.endsWith(".aac") ||
                path.endsWith(".mp3")
        }

        private fun findHeaderValue(
            headers: Map<String, List<String>>,
            name: String
        ): String? {
            if (headers.isEmpty()) return null
            headers[name]?.firstOrNull()?.let { return it }
            for ((k, v) in headers) {
                if (k.equals(name, ignoreCase = true)) {
                    return v.firstOrNull()
                }
            }
            return null
        }

        private fun classifyExtM3uPrefix(
            buf: ByteArray,
            availableLen: Int,
            startOffset: Int = 0
        ): PrefixMatch {
            if (availableLen <= 0) return PrefixMatch.NEED_MORE_BYTES
            var pos = startOffset
            val limit = startOffset + availableLen

            // Optional 3-byte UTF-8 BOM: 0xEF, 0xBB, 0xBF
            if ((buf[pos].toInt() and 0xFF) == 0xEF) {
                if (limit - pos == 1) return PrefixMatch.NEED_MORE_BYTES
                if ((buf[pos + 1].toInt() and 0xFF) != 0xBB) return PrefixMatch.MISMATCH
                if (limit - pos == 2) return PrefixMatch.NEED_MORE_BYTES
                if ((buf[pos + 2].toInt() and 0xFF) != 0xBF) return PrefixMatch.MISMATCH
                pos += 3
            }

            // Skip optional leading ASCII whitespace
            while (pos < limit) {
                val b = buf[pos].toInt() and 0xFF
                if (b == ' '.code || b == '\t'.code || b == '\r'.code || b == '\n'.code) {
                    pos += 1
                } else {
                    break
                }
            }
            if (pos >= limit) {
                return if (availableLen >= MAX_EXTM3U_PROBE_BYTES) {
                    PrefixMatch.MISMATCH
                } else {
                    PrefixMatch.NEED_MORE_BYTES
                }
            }

            val magic = EXTM3U_MAGIC
            var mIdx = 0
            while (pos < limit && mIdx < magic.size) {
                if (buf[pos] != magic[mIdx]) {
                    return PrefixMatch.MISMATCH
                }
                pos += 1
                mIdx += 1
            }
            return if (mIdx == magic.size) PrefixMatch.MATCH else PrefixMatch.NEED_MORE_BYTES
        }
    }
}
