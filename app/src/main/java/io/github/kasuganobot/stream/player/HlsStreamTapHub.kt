package io.github.kasuganobot.stream.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import io.github.kasuganobot.stream.core.platform.HlsPublishedSegmentPartSpec
import io.github.kasuganobot.stream.core.platform.HlsStreamTapListener
import io.github.kasuganobot.stream.core.platform.HlsTapBootstrap
import io.github.kasuganobot.stream.core.platform.HlsTapByteRange
import io.github.kasuganobot.stream.core.platform.HlsTappedSegment
import io.github.kasuganobot.stream.core.media.HlsPlaylistParser
import java.io.IOException
import java.util.Locale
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
        val cacheKey: String
    )

    internal data class RegisteredMediaSegment(
        val url: String,
        val byteRange: HlsTapByteRange?,
        val sequenceNumber: Long,
        val partIndex: Int?,
        val initMap: RegisteredInitSegment?,
        val durationSec: Double = 0.0,
        val targetDurationSec: Double = 0.0
    )

    private val lock = Any()

    @Volatile
    var activeListener: HlsStreamTapListener? = null
        private set

    @Volatile
    var currentSourceGeneration: Long = 0L
        private set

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
        object : LinkedHashMap<Long, HlsPublishedSegmentPartSpec>(32, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<Long, HlsPublishedSegmentPartSpec>?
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
            }
        }
    }

    /**
     * Advances to a new [sourceGeneration] for the same room (e.g. quality switch, line switch,
     * 2s stall refresh, or live-edge resync) while keeping [activeListener] attached and preserving
     * bounded `#EXT-X-MAP` cached bytes in case the reloaded variant references the same init map.
     */
    fun advanceSourceGeneration(sourceGeneration: Long) {
        synchronized(lock) {
            currentSourceGeneration = sourceGeneration
            playlistKnown = false
            usesFmp4InitMap = false
            hasIncompatibleExternalAudio = false
            latestInitMap = null
            externalAudioUrls.clear()
            demuxedVariantUrls.clear()
            externalAudioSegmentUrls.clear()
            publishedSegmentPartSpecs.clear()
            registeredInitSegments.clear()
            clearMediaSegmentsLocked()
        }
    }

    /**
     * Attaches [listener] and atomically snapshots the current [HlsTapBootstrap] state.
     */
    fun attachListener(listener: HlsStreamTapListener, fallbackSourceGeneration: Long): HlsTapBootstrap {
        synchronized(lock) {
            if (currentSourceGeneration == 0L && fallbackSourceGeneration != 0L) {
                currentSourceGeneration = fallbackSourceGeneration
            }
            activeListener = listener
            return snapshotBootstrapLocked(currentSourceGeneration)
        }
    }

    /**
     * Detaches [listener] if it is currently the active listener.
     */
    fun detachListener(listener: HlsStreamTapListener? = null) {
        synchronized(lock) {
            if (listener == null || activeListener === listener) {
                activeListener = null
            }
        }
    }

    /**
     * Clears all cached `#EXT-X-MAP` bytes, segment indices, and playlist metadata.
     */
    fun clear(detachActiveListener: Boolean = false) {
        synchronized(lock) {
            if (detachActiveListener) {
                activeListener = null
            }
            currentSourceGeneration = 0L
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
        val cachedBytes = init?.let { initSegmentBytesCache[it.cacheKey] }
        val specsSnapshot = if (publishedSegmentPartSpecs.isEmpty()) {
            emptyList()
        } else {
            ArrayList(publishedSegmentPartSpecs.values)
        }
        return HlsTapBootstrap(
            sourceGeneration = sourceGeneration,
            playlistKnown = playlistKnown,
            usesFmp4InitMap = usesFmp4InitMap,
            hasIncompatibleExternalAudio = hasIncompatibleExternalAudio,
            initMapCacheKey = init?.cacheKey,
            initMapUrl = init?.url,
            initMapByteRange = init?.byteRange,
            initMapBytes = cachedBytes,
            publishedSegmentPartSpecs = specsSnapshot
        )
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

    fun onExternalAudioResourceOpened(sourceGeneration: Long) {
        if (sourceGeneration != currentSourceGeneration) return
        var notifyListener: HlsStreamTapListener? = null
        var notifyUsesInitMap = false
        synchronized(lock) {
            if (sourceGeneration != currentSourceGeneration) return
            if (!hasIncompatibleExternalAudio) {
                hasIncompatibleExternalAudio = true
                notifyListener = activeListener
                notifyUsesInitMap = usesFmp4InitMap
            }
        }
        val listener = notifyListener
        if (listener != null && activeListener === listener && sourceGeneration == currentSourceGeneration) {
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
        rawText: String
    ) {
        if (sourceGeneration != currentSourceGeneration) return
        val cleanedText = rawText.removePrefix("\uFEFF").trim()
        if (cleanedText.isEmpty()) return

        val baseUrl = resolvedUrl.ifEmpty { requestUrl }
        val parsed = runCatching { HlsPlaylistParser.parse(cleanedText, baseUrl) }.getOrNull() ?: return

        var notifyListener: HlsStreamTapListener? = null
        var notifyUsesInitMap = false
        var notifyIncompatibleAudio = false
        var notifyPartSpecs: List<HlsPublishedSegmentPartSpec> = emptyList()

        synchronized(lock) {
            if (sourceGeneration != currentSourceGeneration) return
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
                        notifyListener = activeListener
                        notifyUsesInitMap = usesFmp4InitMap
                        notifyIncompatibleAudio = true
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
                            notifyListener = activeListener
                            notifyUsesInitMap = usesFmp4InitMap
                            notifyIncompatibleAudio = true
                        }
                    } else if (matchesUrlSetLocked(demuxedVariantUrls, requestUrl, resolvedUrl)) {
                        if (!hasIncompatibleExternalAudio) {
                            hasIncompatibleExternalAudio = true
                        }
                        playlistKnown = true
                        usesFmp4InitMap = parsed.hasInitMap
                        notifyListener = activeListener
                        notifyUsesInitMap = usesFmp4InitMap
                        notifyIncompatibleAudio = true
                    } else {
                        // If requestUrl differed from post-redirect resolvedUrl (e.g. CDN redirect on media playlist),
                        // also parse relative URLs against requestUrl if needed; primary resolution uses resolvedUrl.
                        parsed.latestInitMap?.let { registerInitSegmentLocked(it) }
                        for (seg in parsed.segments) {
                            val regInit = seg.initMap?.let { registerInitSegmentLocked(it) }
                            val tapRange = seg.byteRange?.toTapByteRange()
                            val entry = RegisteredMediaSegment(
                                url = seg.url,
                                byteRange = tapRange,
                                sequenceNumber = seg.sequenceNumber,
                                partIndex = null,
                                initMap = regInit,
                                durationSec = seg.durationSec,
                                targetDurationSec = parsed.targetDurationSec
                            )
                            putMediaSegmentLocked(seg.url, tapRange, entry)
                        }
                        for (part in parsed.partSegments) {
                            val regInit = part.initMap?.let { registerInitSegmentLocked(it) }
                            val tapRange = part.byteRange?.toTapByteRange()
                            val entry = RegisteredMediaSegment(
                                url = part.url,
                                byteRange = tapRange,
                                sequenceNumber = part.parentSequenceNumber,
                                partIndex = part.partIndex,
                                initMap = regInit,
                                durationSec = part.durationSec,
                                targetDurationSec = parsed.targetDurationSec
                            )
                            putMediaSegmentLocked(part.url, tapRange, entry)
                        }

                        val extractedSpecs = extractPublishedSegmentPartSpecs(parsed)
                        if (extractedSpecs.isNotEmpty()) {
                            for (spec in extractedSpecs) {
                                publishedSegmentPartSpecs[spec.sequenceNumber] = spec
                            }
                            notifyPartSpecs = extractedSpecs
                        }

                        playlistKnown = true
                        usesFmp4InitMap = parsed.hasInitMap
                        latestInitMap = parsed.latestInitMap?.toRegisteredInitSegment()
                        notifyListener = activeListener
                        notifyUsesInitMap = usesFmp4InitMap
                        notifyIncompatibleAudio = hasIncompatibleExternalAudio
                    }
                }
            }
        }

        val listener = notifyListener
        if (listener != null && activeListener === listener && sourceGeneration == currentSourceGeneration) {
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
        bytes: ByteArray
    ) {
        if (bytes.isEmpty() || bytes.size > MAX_INIT_SEGMENT_BYTES) return
        if (sourceGeneration != currentSourceGeneration) return

        val listener: HlsStreamTapListener?
        synchronized(lock) {
            if (sourceGeneration != currentSourceGeneration) return
            initSegmentBytesCache[initSegment.cacheKey] = bytes
            if (latestInitMap == null) {
                latestInitMap = initSegment
            }
            usesFmp4InitMap = true
            listener = activeListener
        }

        if (listener != null && activeListener === listener && sourceGeneration == currentSourceGeneration) {
            listener.onInitSegment(
                sourceGeneration = sourceGeneration,
                cacheKey = initSegment.cacheKey,
                url = initSegment.url,
                byteRange = initSegment.byteRange,
                bytes = bytes
            )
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
        totalBytes: Int
    ) {
        if (sourceGeneration != currentSourceGeneration) return
        if (totalBytes <= 0) {
            onMediaSegmentDropped(sourceGeneration, "HLS 分片返回空内容（0 字节）")
            return
        }
        val snapshotListener = activeListener ?: return
        if (hasIncompatibleExternalAudio) return

        val tappedSegment: HlsTappedSegment
        synchronized(lock) {
            if (sourceGeneration != currentSourceGeneration || hasIncompatibleExternalAudio) return
            if (activeListener !== snapshotListener) return
            if (isExternalAudioResourceLocked(requestUrl, resolvedUrl)) return

            val meta = matchedAtOpen ?: findMediaSegmentLocked(requestUrl, resolvedUrl, requestByteRange)
            val initMap = meta?.initMap ?: latestInitMap
            val effectiveUsesInitMap = initMap != null || usesFmp4InitMap
            val effectiveUrl = meta?.url ?: requestUrl.ifEmpty { resolvedUrl }
            val effectiveRange = meta?.byteRange ?: requestByteRange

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
                targetDurationSec = meta?.targetDurationSec ?: 0.0
            )
        }

        if (activeListener === snapshotListener &&
            !hasIncompatibleExternalAudio &&
            sourceGeneration == currentSourceGeneration
        ) {
            snapshotListener.onMediaSegment(tappedSegment)
        }
    }

    fun onMediaSegmentDropped(sourceGeneration: Long, reason: String) {
        if (sourceGeneration != currentSourceGeneration) return
        val snapshotListener = activeListener ?: return
        if (hasIncompatibleExternalAudio) return
        if (activeListener === snapshotListener &&
            !hasIncompatibleExternalAudio &&
            sourceGeneration == currentSourceGeneration
        ) {
            snapshotListener.onMediaSegmentDropped(sourceGeneration, reason)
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

    private fun registerInitSegmentLocked(initSegment: HlsPlaylistParser.HlsInitSegment): RegisteredInitSegment {
        val registered = initSegment.toRegisteredInitSegment()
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

        internal fun extractPublishedSegmentPartSpecs(
            media: HlsPlaylistParser.HlsParsedPlaylist.Media
        ): List<HlsPublishedSegmentPartSpec> {
            if (media.segments.isEmpty() || media.partSegments.isEmpty()) return emptyList()
            val partsBySeq = HashMap<Long, ArrayList<HlsPlaylistParser.HlsPartSegment>>()
            for (part in media.partSegments) {
                if (part.isPreloadHint) continue
                partsBySeq.getOrPut(part.parentSequenceNumber) { ArrayList() }.add(part)
            }
            if (partsBySeq.isEmpty()) return emptyList()
            val result = ArrayList<HlsPublishedSegmentPartSpec>()
            for (seg in media.segments) {
                if (seg.durationSec <= 0.0) continue
                val parts = partsBySeq[seg.sequenceNumber] ?: continue
                if (parts.isEmpty()) continue
                val sorted = if (parts.size > 1) parts.sortedBy { it.partIndex } else parts
                var contiguous = true
                var sumDur = 0.0
                for (i in sorted.indices) {
                    val p = sorted[i]
                    if (p.partIndex != i) {
                        contiguous = false
                        break
                    }
                    sumDur += p.durationSec.coerceAtLeast(0.0)
                }
                if (contiguous && abs(sumDur - seg.durationSec) <= PUBLISHED_PART_DURATION_EPSILON_SEC) {
                    result.add(
                        HlsPublishedSegmentPartSpec(
                            sequenceNumber = seg.sequenceNumber,
                            durationSec = seg.durationSec,
                            expectedPartCount = sorted.size
                        )
                    )
                }
            }
            return result
        }

        private fun HlsPlaylistParser.HlsByteRange.toTapByteRange(): HlsTapByteRange =
            HlsTapByteRange(offset = offset, length = length)

        private fun HlsPlaylistParser.HlsInitSegment.toRegisteredInitSegment(): RegisteredInitSegment =
            RegisteredInitSegment(
                url = url,
                byteRange = byteRange?.toTapByteRange(),
                cacheKey = cacheKey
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
    private var checkMediaForExtM3uPrefix: Boolean = false
    private var captureOverflowed: Boolean = false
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

        val openedLength = delegate.open(dataSpec)
        val resUrl = extractResolvedUrl(delegate, reqUrl)

        if (sourceGeneration != hub.currentSourceGeneration) {
            mode = CaptureMode.PASS_THROUGH
            return openedLength
        }

        // Guard against Media3 HlsMediaChunk mid-segment partial resume retries (`dataSpec.subrange(nextLoadPosition)`
        // after a transient read failure, which sets `position > 0` with `length == LENGTH_UNSET` or open-ended
        // `Range: bytes=<offset>-`): never cache or emit a headless partial tail as an init map or media segment!
        if (byteRange == null && (dataSpec.position > 0L || hasOpenEndedSubrangeHeader(dataSpec))) {
            mode = CaptureMode.PASS_THROUGH
            return openedLength
        }

        requestUrl = reqUrl
        resolvedUrl = resUrl
        requestByteRange = byteRange
        expectedLength = specLength

        val headers = runCatching { delegate.responseHeaders }.getOrDefault(emptyMap())

        // 1. Always-on #EXT-X-MAP initialization segment interception (checked before media segments
        //    so byte-ranged init maps sharing the same .mp4 URI as media segments are classified as init maps).
        val matchedInit = hub.findInitSegment(reqUrl, resUrl, byteRange)
        if (matchedInit != null) {
            val knownLen = if (specLength != C.LENGTH_UNSET.toLong()) specLength else openedLength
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
            val knownLen = if (specLength != C.LENGTH_UNSET.toLong()) specLength else openedLength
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
            hub.onExternalAudioResourceOpened(sourceGeneration)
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
            val knownLen = if (specLength != C.LENGTH_UNSET.toLong()) specLength else openedLength
            if (knownLen != C.LENGTH_UNSET.toLong() &&
                knownLen > HlsStreamTapHub.MAX_SINGLE_HLS_SEGMENT_BYTES.toLong()
            ) {
                hub.onMediaSegmentDropped(
                    sourceGeneration = sourceGeneration,
                    reason = "HLS 分片体积过大（${knownLen} 字节超过 ${HlsStreamTapHub.MAX_SINGLE_HLS_SEGMENT_BYTES} 字节单分片上限）"
                )
                mode = CaptureMode.PASS_THROUGH
                return openedLength
            }
            val matchedMedia = hub.findMediaSegment(reqUrl, resUrl, byteRange)
            if (byteRange != null && matchedMedia == null) {
                // Shifted sub-range retry on a byte-ranged init or media segment (e.g. `origOffset + nextLoadPosition`):
                // pass through cleanly so partial tails are never emitted as standalone segments.
                mode = CaptureMode.PASS_THROUGH
                return openedLength
            }
            activeMediaSegment = matchedMedia
            maxCaptureBytes = HlsStreamTapHub.MAX_SINGLE_HLS_SEGMENT_BYTES
            checkMediaForExtM3uPrefix = matchedMedia == null &&
                byteRange == null &&
                dataSpec.position == 0L &&
                !hasKnownMediaSegmentExtension(reqUrl, resUrl)
            mode = CaptureMode.MEDIA_SEGMENT
            return openedLength
        }

        // 5. Unattached playback: 0-overhead pass-through for all known media segments, with a
        //    0-allocation first-bytes #EXTM3U probe only for extensionless non-ranged URLs.
        if (byteRange != null ||
            dataSpec.position > 0L ||
            hasKnownMediaSegmentExtension(reqUrl, resUrl) ||
            hub.isRegisteredMediaSegment(reqUrl, resUrl, null)
        ) {
            mode = CaptureMode.PASS_THROUGH
        } else {
            mode = CaptureMode.PROBE_EXTM3U_PREFIX
        }
        return openedLength
    }

    @Throws(IOException::class)
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (mode == CaptureMode.PASS_THROUGH) {
            return delegate.read(buffer, offset, length)
        }
        if (length == 0) {
            return delegate.read(buffer, offset, 0)
        }

        val bytesRead = try {
            delegate.read(buffer, offset, length)
        } catch (t: Throwable) {
            abortCapture()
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
        // Any close() prior to RESULT_END_OF_INPUT discards incomplete slabs without emitting.
        abortCapture()
        delegate.close()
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
                    reason = "HLS 分片体积超过 ${maxCaptureBytes} 字节单分片缓冲上限"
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
                if (mode == CaptureMode.MEDIA_SEGMENT &&
                    (activeMediaSegment != null || hasKnownMediaSegmentExtension(requestUrl, resolvedUrl))
                ) {
                    hub.onMediaSegmentDropped(
                        sourceGeneration = sourceGeneration,
                        reason = "HLS 分片返回空响应体（0 字节）"
                    )
                }
                return
            }
            if (expectedLength != C.LENGTH_UNSET.toLong() && totalStagedBytes.toLong() != expectedLength) {
                // Byte-range or Content-Length DataSpec truncated before reaching full expected length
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
                        rawText = text
                    )
                }

                CaptureMode.INIT_SEGMENT -> {
                    val initSeg = activeInitSegment ?: return
                    val bytes = flattenSlabs()
                    hub.onInitSegmentLoaded(
                        sourceGeneration = sourceGeneration,
                        initSegment = initSeg,
                        bytes = bytes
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
                                rawText = text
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
                        totalBytes = totalStagedBytes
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
        checkMediaForExtM3uPrefix = false
        captureOverflowed = false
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
            val start = spec.substring(0, dashIdx).trim().toLongOrNull() ?: return null
            val endInclusive = spec.substring(dashIdx + 1).trim().toLongOrNull() ?: return null
            if (start < 0L || endInclusive < start) return null
            return HlsTapByteRange(offset = start, length = endInclusive - start + 1L)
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
