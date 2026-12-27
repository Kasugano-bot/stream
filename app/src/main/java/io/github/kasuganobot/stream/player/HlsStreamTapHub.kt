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

internal enum class HlsContainerKind {
    MPEG_TS,
    FMP4,
    UNKNOWN
}

internal data class HlsContainerAdjudication(
    val kind: HlsContainerKind,
    val hasInitMediaConflict: Boolean,
    val initByteKind: HlsContainerKind,
    val mediaByteKind: HlsContainerKind
) {
    fun isCompatibleWithOutput(outputIsFmp4: Boolean): Boolean {
        if (hasInitMediaConflict) return false
        val expected = if (outputIsFmp4) HlsContainerKind.FMP4 else HlsContainerKind.MPEG_TS
        if (initByteKind != HlsContainerKind.UNKNOWN && initByteKind != expected) return false
        if (mediaByteKind != HlsContainerKind.UNKNOWN && mediaByteKind != expected) return false
        return kind == expected
    }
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
        val sourceScopeRevision: Long = 0L,
        val isRfcFallback: Boolean = false,
        val rfcFallbackInit: RegisteredInitSegment? = null,
        val registeredAtPlaylistSeq: Long = 0L,
        val roleEstablishedAtPlaylistSeq: Long = registeredAtPlaylistSeq
    )

    internal data class PreOpenRegisteredResource(
        val initSegment: RegisteredInitSegment?,
        val mediaSegment: RegisteredMediaSegment?,
        val sourceScopeRevision: Long,
        val isExternalAudio: Boolean,
        val masterGeneration: Long = 0L,
        val blockedDropReason: String? = null,
        val conflictDropReason: String? = null,
        val openStartPlaylistSeq: Long = -1L
    )

    internal class InFlightCaptureToken(
        val sourceGeneration: Long,
        val openStartScopeRevision: Long,
        val openStartPlaylistSeq: Long,
        val requestUrl: String,
        val requestByteRange: HlsTapByteRange?,
        val boundAtOpen: Boolean,
        var boundRole: BoundCaptureRole,
        var boundKeyUrl: String,
        var boundByteRange: HlsTapByteRange?,
        var boundIsRfcFallback: Boolean,
        var boundInitUrl: String = "",
        var boundInitByteRange: HlsTapByteRange? = null,
        var boundInitIsRfcFallback: Boolean = false,
        var boundInitCacheKey: String = "",
        var resolvedUrl: String = "",
        var boundAndVerified: Boolean = boundAtOpen,
        var invalidatedDropReason: String? = null,
        var supersededByNewerInit: Boolean = false,
        val captureOpenOrder: Long = 0L
    ) {
        internal enum class BoundCaptureRole {
            UNBOUND,
            INIT,
            MEDIA
        }
    }

    internal data class InFlightOpenCapture(
        val preOpen: PreOpenRegisteredResource,
        val token: InFlightCaptureToken
    )

    internal data class PostOpenInitResolution(
        val initSegment: RegisteredInitSegment? = null,
        val conflictDropReason: String? = null
    )

    internal data class PostOpenMediaResolution(
        val mediaSegment: RegisteredMediaSegment? = null,
        val blockedOrConflictReason: String? = null
    )

    internal data class PlaylistOpenContext(
        val openOrder: Long,
        val openedAsSameActiveVariantRefresh: Boolean,
        val openedAtVideoSelectionOrder: Long,
        val openedWhileActiveVideoUsedAudio: Boolean = false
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
        val hasInvalidByteRange: Boolean = false,
        val isRfcFallback: Boolean = false,
        val registeredAtPlaylistSeq: Long = 0L,
        val roleEstablishedAtPlaylistSeq: Long = registeredAtPlaylistSeq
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
        val deliveredInitKeys = HashSet<String>(4)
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

    private data class ObservedExternalAudio(
        val openOrder: Long,
        val masterGeneration: Long,
        val activeVideoUrlsAtObservation: Set<String>,
        val audioOpenedWhileActiveVideoUsedIt: Boolean,
        val audioGroupIdAtObservation: String? = null
    )

    private data class MasterTopologySnapshot(
        val demuxedOnly: Boolean,
        val externalAudioScopeUrls: Set<String>,
        val demuxedVariantScopeUrls: Set<String>,
        val variantAssociatedAudioScopeUrls: Map<String, Set<String>>,
        val variantAudioGroupIdByScopeUrl: Map<String, String?> = emptyMap()
    )

    private data class MasterPlaylistClassification(
        val isDemuxedVideo: Boolean,
        val associatedAudio: Set<String>?,
        val isExternalAudio: Boolean,
        val matchedViaRequestUrl: Boolean
    )

    private data class ConflictPlaylistSeqEntry(
        val minValidOpenPlaylistSeq: Long,
        val reason: String
    )

    private class CachedInitSegmentBytes(
        val bytes: ByteArray,
        val openStartPlaylistSeq: Long,
        val openOrder: Long = 0L,
        val commitVersion: Long = 0L,
        val sourceScopeRevision: Long = 0L
    )

    private data class PendingInitRevocation(
        val cacheKey: String,
        val sourceScopeRevision: Long,
        val revokedUpToCommitVersion: Long
    )

    private data class CommittedInitOpenAge(
        val openStartPlaylistSeq: Long,
        val openOrder: Long
    ) {
        fun isStrictlyNewerThan(otherSeq: Long, otherOrder: Long): Boolean {
            if (openStartPlaylistSeq != otherSeq) {
                return openStartPlaylistSeq > otherSeq
            }
            return otherOrder > 0L && openOrder > otherOrder
        }
    }

    private fun maxOfCommittedInitOpenAge(
        current: CommittedInitOpenAge?,
        candidate: CommittedInitOpenAge
    ): CommittedInitOpenAge {
        if (current == null) return candidate
        return when {
            candidate.openStartPlaylistSeq > current.openStartPlaylistSeq -> candidate
            candidate.openStartPlaylistSeq < current.openStartPlaylistSeq -> current
            candidate.openOrder > current.openOrder -> candidate
            else -> current
        }
    }

    private val lock = Any()
    private var activeRegistration: ListenerRegistration? = null
    private val drainingRegistrations = ArrayList<ListenerRegistration>(2)
    private var nextSourceScopeRevision: Long = 0L
    private var mediaPlaylistCommitSeq: Long = 0L
    private var playlistOpenOrderSeq: Long = 0L
    private var nextInitCommitVersion: Long = 0L
    private var maxEvictedInitCommitVersion: Long = 0L
    private var maxEvictedRevokedInitCommitVersion: Long = 0L
    private var maxEvictedCommittedInitOpenAge: CommittedInitOpenAge? = null
    private var nextCaptureOpenOrder: Long = 0L

    @Volatile
    internal var beforeInitCallbackDispatchForTest: ((cacheKey: String, commitVersion: Long) -> Unit)? = null

    @Volatile
    internal var beforeInitRevokedCallbackDispatchForTest: ((cacheKey: String, revokedUpToCommitVersion: Long) -> Unit)? = null
    private var videoVariantCommitEpoch: Long = 0L
    private var lastVideoVariantSwitchOpenOrder: Long = 0L
    private var previousVideoVariantSwitchOpenOrder: Long = 0L
    private var previousVideoVariantSwitchScopeRevision: Long = 0L
    private var lastAcceptedMasterPlaylistOpenOrder: Long = 0L
    private var lastMasterSwitchOpenOrder: Long = 0L
    private var lastMasterSwitchGeneration: Long = 0L
    private var lastAcceptedMasterScopeUrl: String = ""
    private var lastAcceptedMasterTopology: MasterTopologySnapshot? = null
    private var lastAcceptedVideoSelectionOpenOrder: Long = 0L
    private var masterHasNoMuxedVariants: Boolean = false

    @Volatile
    var currentMasterGeneration: Long = 0L
        private set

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
    var currentScopeHasRegisteredMedia: Boolean = false
        private set

    @Volatile
    var currentScopeHasUnresolvedPlaylistVariables: Boolean = false
        private set

    @Volatile
    var currentScopeHasUnresolvedInitMap: Boolean = false
        private set

    @Volatile
    var currentScopeHasUnverifiedDeltaSkip: Boolean = false
        private set

    @Volatile
    var currentScopeUsesDefineVariables: Boolean = false
        private set

    @Volatile
    var usesFmp4InitMap: Boolean = false
        private set

    @Volatile
    var hasIncompatibleExternalAudio: Boolean = false
        private set

    private var latestInitMap: RegisteredInitSegment? = null

    private var masterDefinedVariablesVersion: Long = 0L
    private val masterDefinedVariables = LinkedHashMap<String, String>()
    private val masterMedia3DefinedVariables = LinkedHashMap<String, String>()

    private var lastTrustedDeltaHistoryPlaylistVersion: Long = 0L
    private var lastTrustedDeltaHistoryPlaylist: HlsPlaylistParser.HlsParsedPlaylist.Media? = null
    private var lastTrustedDeltaHistoryScopeKey: String = ""

    private val variantInvalidatedAtOrderByScopeUrl =
        object : LinkedHashMap<String, Long>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean =
                size > MAX_EXTERNAL_AUDIO_URLS
        }

    private val audioInvalidatedAtOrderByScopeUrl =
        object : LinkedHashMap<String, Long>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean =
                size > MAX_EXTERNAL_AUDIO_URLS
        }

    private val audioInvalidatedAtMasterGenByScopeUrl =
        object : LinkedHashMap<String, Long>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean =
                size > MAX_EXTERNAL_AUDIO_URLS
        }

    private val lastAcceptedSameVariantRefreshOrderByScope =
        object : LinkedHashMap<String, Long>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean =
                size > MAX_SAME_VARIANT_REFRESH_SCOPES
        }

    private val externalAudioUrls = object : LinkedHashMap<String, Boolean>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean =
            size > MAX_EXTERNAL_AUDIO_URLS
    }

    private val demuxedVariantUrls = object : LinkedHashMap<String, Boolean>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean =
            size > MAX_EXTERNAL_AUDIO_URLS
    }

    private val externalAudioSegmentOwners =
        object : LinkedHashMap<TapResourceKey, MutableSet<String>>(32, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<TapResourceKey, MutableSet<String>>?
            ): Boolean = size > MAX_EXTERNAL_AUDIO_SEGMENT_URLS
        }

    private val variantAssociatedAudioUrls =
        object : LinkedHashMap<String, Set<String>>(16, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, Set<String>>?
            ): Boolean = size > MAX_EXTERNAL_AUDIO_URLS
        }

    private val variantAudioGroupIds =
        object : LinkedHashMap<String, String>(16, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, String>?
            ): Boolean = size > MAX_EXTERNAL_AUDIO_URLS
        }

    // Secondary RFC-canonical Master role tables (populated ONLY for variants/audio whose
    // media3CompatUrl differs from canonical RFC url, and strictly excluding any URL declared
    // in Primary Media3 Master tables so RFC aliases can NEVER shadow Primary entries).
    private val rfcFallbackExternalAudioUrls = object : LinkedHashMap<String, Boolean>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean =
            size > MAX_EXTERNAL_AUDIO_URLS
    }

    private val rfcFallbackDemuxedVariantUrls = object : LinkedHashMap<String, Boolean>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean =
            size > MAX_EXTERNAL_AUDIO_URLS
    }

    private val rfcFallbackVariantAssociatedAudioUrls =
        object : LinkedHashMap<String, Set<String>>(16, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, Set<String>>?
            ): Boolean = size > MAX_EXTERNAL_AUDIO_URLS
        }

    private val rfcFallbackVariantAudioGroupIds =
        object : LinkedHashMap<String, String>(16, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, String>?
            ): Boolean = size > MAX_EXTERNAL_AUDIO_URLS
        }

    private val observedExternalAudioPlaylists =
        object : LinkedHashMap<String, ObservedExternalAudio>(16, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, ObservedExternalAudio>?
            ): Boolean = size > MAX_EXTERNAL_AUDIO_URLS
        }

    private val activeVideoVariantUrls = HashSet<String>(4)
    private val previousActiveVideoAssociatedAudioUrls = HashSet<String>(4)
    private var previousActiveVideoAudioGroupId: String? = null

    private val lastSwitchedAwayFromAudioOpenOrderByScopeUrl =
        object : LinkedHashMap<String, Long>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean =
                size > MAX_EXTERNAL_AUDIO_URLS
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

    private val registeredInitSegmentsRfcFallback =
        object : LinkedHashMap<TapResourceKey, RegisteredInitSegment>(16, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<TapResourceKey, RegisteredInitSegment>?
            ): Boolean = size > MAX_REGISTERED_INIT_SEGMENTS
        }

    private val conflictingPrimaryInitKeys =
        object : LinkedHashMap<TapResourceKey, String>(16, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<TapResourceKey, String>?
            ): Boolean = size > MAX_REGISTERED_INIT_SEGMENTS
        }

    private val conflictingRfcFallbackInitKeys =
        object : LinkedHashMap<TapResourceKey, String>(16, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<TapResourceKey, String>?
            ): Boolean = size > MAX_REGISTERED_INIT_SEGMENTS
        }

    private val initSegmentBytesCache =
        object : LinkedHashMap<String, CachedInitSegmentBytes>(4, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, CachedInitSegmentBytes>?
            ): Boolean = size > MAX_CACHED_INIT_SEGMENTS
        }

    private val latestInitCommitVersionByKey =
        object : LinkedHashMap<String, Long>(16, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, Long>?
            ): Boolean {
                val shouldEvict = size > MAX_TRACKED_INIT_COMMIT_VERSIONS
                if (shouldEvict && eldest != null && eldest.value > maxEvictedInitCommitVersion) {
                    maxEvictedInitCommitVersion = eldest.value
                }
                return shouldEvict
            }
        }

    private val latestRevokedInitCommitVersionByKey =
        object : LinkedHashMap<String, Long>(32, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, Long>?
            ): Boolean {
                val shouldEvict = size > MAX_TRACKED_REVOKED_INIT_COMMIT_VERSIONS
                if (shouldEvict && eldest != null && eldest.value > maxEvictedRevokedInitCommitVersion) {
                    maxEvictedRevokedInitCommitVersion = eldest.value
                }
                return shouldEvict
            }
        }

    private val latestCommittedInitOpenAgeByKey =
        object : LinkedHashMap<String, CommittedInitOpenAge>(32, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, CommittedInitOpenAge>?
            ): Boolean {
                val shouldEvict = size > MAX_REGISTERED_MEDIA_SEGMENTS
                if (shouldEvict && eldest != null) {
                    maxEvictedCommittedInitOpenAge = maxOfCommittedInitOpenAge(
                        current = maxEvictedCommittedInitOpenAge,
                        candidate = eldest.value
                    )
                }
                return shouldEvict
            }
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

    private val registeredMediaSegmentsRfcFallback =
        object : LinkedHashMap<TapResourceKey, RegisteredMediaSegment>(64, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<TapResourceKey, RegisteredMediaSegment>?
            ): Boolean = size > MAX_REGISTERED_MEDIA_SEGMENTS
        }

    private val conflictingPrimaryMediaKeys =
        object : LinkedHashMap<TapResourceKey, String>(32, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<TapResourceKey, String>?
            ): Boolean = size > MAX_REGISTERED_MEDIA_SEGMENTS
        }

    private val conflictingRfcFallbackMediaKeys =
        object : LinkedHashMap<TapResourceKey, String>(32, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<TapResourceKey, String>?
            ): Boolean = size > MAX_REGISTERED_MEDIA_SEGMENTS
        }

    private val activeInFlightCaptures = HashSet<InFlightCaptureToken>(8)
    private var maxEvictedPrimaryConflictMinValidOpenSeq: Long = 0L
    private var lastEvictedPrimaryConflictReason: String = DEFINE_ROLE_AMBIGUITY_DROP_REASON
    private var maxEvictedRfcConflictMinValidOpenSeq: Long = 0L
    private var lastEvictedRfcConflictReason: String = DEFINE_ROLE_AMBIGUITY_DROP_REASON

    private val lastPrimaryConflictPlaylistSeq =
        object : LinkedHashMap<TapResourceKey, ConflictPlaylistSeqEntry>(32, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<TapResourceKey, ConflictPlaylistSeqEntry>?
            ): Boolean {
                val shouldEvict = size > MAX_REGISTERED_MEDIA_SEGMENTS
                if (shouldEvict && eldest != null &&
                    eldest.value.minValidOpenPlaylistSeq >= maxEvictedPrimaryConflictMinValidOpenSeq
                ) {
                    maxEvictedPrimaryConflictMinValidOpenSeq = eldest.value.minValidOpenPlaylistSeq
                    lastEvictedPrimaryConflictReason = eldest.value.reason
                }
                return shouldEvict
            }
        }

    private val lastRfcConflictPlaylistSeq =
        object : LinkedHashMap<TapResourceKey, ConflictPlaylistSeqEntry>(32, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<TapResourceKey, ConflictPlaylistSeqEntry>?
            ): Boolean {
                val shouldEvict = size > MAX_REGISTERED_MEDIA_SEGMENTS
                if (shouldEvict && eldest != null &&
                    eldest.value.minValidOpenPlaylistSeq >= maxEvictedRfcConflictMinValidOpenSeq
                ) {
                    maxEvictedRfcConflictMinValidOpenSeq = eldest.value.minValidOpenPlaylistSeq
                    lastEvictedRfcConflictReason = eldest.value.reason
                }
                return shouldEvict
            }
        }

    private val blockedUnresolvedInitMediaKeys =
        object : LinkedHashMap<TapResourceKey, String>(64, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<TapResourceKey, String>?
            ): Boolean = size > MAX_REGISTERED_MEDIA_SEGMENTS
        }

    private val blockedUnresolvedInitPathQueries =
        object : LinkedHashMap<TapResourceKey, String>(64, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<TapResourceKey, String>?
            ): Boolean = size > MAX_REGISTERED_MEDIA_SEGMENTS
        }

    private val blockedUnresolvedInitRfcFallbackMediaKeys =
        object : LinkedHashMap<TapResourceKey, String>(32, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<TapResourceKey, String>?
            ): Boolean = size > MAX_REGISTERED_MEDIA_SEGMENTS
        }

    private val blockedUnverifiedDeltaMediaKeys =
        object : LinkedHashMap<TapResourceKey, String>(64, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<TapResourceKey, String>?
            ): Boolean = size > MAX_REGISTERED_MEDIA_SEGMENTS
        }

    private val blockedUnverifiedDeltaPathQueries =
        object : LinkedHashMap<TapResourceKey, String>(64, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<TapResourceKey, String>?
            ): Boolean = size > MAX_REGISTERED_MEDIA_SEGMENTS
        }

    private val blockedUnverifiedDeltaRfcFallbackMediaKeys =
        object : LinkedHashMap<TapResourceKey, String>(32, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<TapResourceKey, String>?
            ): Boolean = size > MAX_REGISTERED_MEDIA_SEGMENTS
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
    ): Boolean = isPlaybackStoppingOrSwitchingLocked(sourceGeneration, sourceScopeRevision)

    private fun isPlaybackStoppingOrSwitchingLocked(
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

    internal fun nextPlaylistOpenOrder(sourceGeneration: Long): Long =
        capturePlaylistOpenContext(sourceGeneration, "").openOrder

    internal fun capturePlaylistOpenContext(
        sourceGeneration: Long,
        requestUrl: String,
        byteRange: HlsTapByteRange? = null
    ): PlaylistOpenContext {
        if (sourceGeneration <= 0L || sourceGeneration != currentSourceGeneration) {
            return PlaylistOpenContext(
                openOrder = 0L,
                openedAsSameActiveVariantRefresh = false,
                openedAtVideoSelectionOrder = 0L,
                openedWhileActiveVideoUsedAudio = false
            )
        }
        synchronized(lock) {
            if (sourceGeneration != currentSourceGeneration) {
                return PlaylistOpenContext(
                    openOrder = 0L,
                    openedAsSameActiveVariantRefresh = false,
                    openedAtVideoSelectionOrder = 0L,
                    openedWhileActiveVideoUsedAudio = false
                )
            }
            playlistOpenOrderSeq += 1L
            val openedAsRefresh = requestUrl.isNotEmpty() &&
                activeVideoVariantUrls.isNotEmpty() &&
                matchesActiveVideoVariantLocked(requestUrl)
            val activeAssoc = findAssociatedExternalAudioForActiveVideoLocked()
            val openedWhileActiveUsedAudio = if (requestUrl.isNotEmpty() &&
                activeVideoVariantUrls.isNotEmpty() &&
                activeAssoc != null &&
                activeAssoc.isNotEmpty()
            ) {
                val audioForms = if (byteRange == null) {
                    resolveMatchedExternalAudioPlaylistFormsLocked(requestUrl, "")
                } else {
                    emptySet()
                }
                val owningPlaylists = findOwningAudioPlaylistsLocked(
                    collectUrlForms(requestUrl, ""),
                    byteRange
                )
                audioForms.any { it in activeAssoc } || owningPlaylists.any { it in activeAssoc }
            } else {
                false
            }
            return PlaylistOpenContext(
                openOrder = playlistOpenOrderSeq,
                openedAsSameActiveVariantRefresh = openedAsRefresh,
                openedAtVideoSelectionOrder = lastAcceptedVideoSelectionOpenOrder,
                openedWhileActiveVideoUsedAudio = openedWhileActiveUsedAudio
            )
        }
    }

    fun advanceSourceGeneration(
        sourceGeneration: Long,
        initialIncompatibleExternalAudio: Boolean = false
    ) {
        val reg: ListenerRegistration?
        val newScopeRevision: Long
        synchronized(lock) {
            currentSourceGeneration = sourceGeneration
            if (stoppingOrSwitchingGeneration >= sourceGeneration) {
                stoppingOrSwitchingGeneration = (sourceGeneration - 1L).coerceAtLeast(0L)
            }
            nextSourceScopeRevision += 1L
            currentSourceScopeRevision = nextSourceScopeRevision
            newScopeRevision = currentSourceScopeRevision
            currentMasterGeneration = 0L
            videoVariantCommitEpoch = 0L
            lastVideoVariantSwitchOpenOrder = 0L
            previousVideoVariantSwitchOpenOrder = 0L
            previousVideoVariantSwitchScopeRevision = 0L
            lastAcceptedMasterPlaylistOpenOrder = 0L
            lastMasterSwitchOpenOrder = 0L
            lastMasterSwitchGeneration = 0L
            lastAcceptedMasterScopeUrl = ""
            lastAcceptedMasterTopology = null
            lastAcceptedVideoSelectionOpenOrder = 0L
            lastAcceptedSameVariantRefreshOrderByScope.clear()
            variantInvalidatedAtOrderByScopeUrl.clear()
            audioInvalidatedAtOrderByScopeUrl.clear()
            audioInvalidatedAtMasterGenByScopeUrl.clear()
            lastSwitchedAwayFromAudioOpenOrderByScopeUrl.clear()
            previousActiveVideoAssociatedAudioUrls.clear()
            previousActiveVideoAudioGroupId = null
            masterDefinedVariables.clear()
            masterMedia3DefinedVariables.clear()
            masterDefinedVariablesVersion += 1L
            lastTrustedDeltaHistoryPlaylist = null
            lastTrustedDeltaHistoryScopeKey = ""
            lastTrustedDeltaHistoryPlaylistVersion += 1L
            masterHasNoMuxedVariants = false
            currentSourceScopeKey = ""
            playlistKnown = false
            currentScopeHasRegisteredMedia = false
            currentScopeHasUnresolvedPlaylistVariables = false
            currentScopeHasUnresolvedInitMap = false
            currentScopeHasUnverifiedDeltaSkip = false
            currentScopeUsesDefineVariables = false
            usesFmp4InitMap = false
            hasIncompatibleExternalAudio = initialIncompatibleExternalAudio
            latestInitMap = null
            externalAudioUrls.clear()
            demuxedVariantUrls.clear()
            externalAudioSegmentOwners.clear()
            variantAssociatedAudioUrls.clear()
            variantAudioGroupIds.clear()
            rfcFallbackExternalAudioUrls.clear()
            rfcFallbackDemuxedVariantUrls.clear()
            rfcFallbackVariantAssociatedAudioUrls.clear()
            rfcFallbackVariantAudioGroupIds.clear()
            observedExternalAudioPlaylists.clear()
            activeVideoVariantUrls.clear()
            publishedSegmentPartSpecs.clear()
            registeredInitSegments.clear()
            registeredInitSegmentsRfcFallback.clear()
            conflictingPrimaryInitKeys.clear()
            conflictingRfcFallbackInitKeys.clear()
            activeInFlightCaptures.removeAll { it.sourceGeneration != sourceGeneration }
            clearMediaSegmentsLocked()
            reg = if (initialIncompatibleExternalAudio) acquireActiveRegistrationLocked() else null
        }
        if (reg != null) {
            dispatchWithBarrier(
                reg,
                expectedSourceGeneration = sourceGeneration,
                minScopeRevision = newScopeRevision
            ) { listener ->
                listener.onPlaylistFormatResolved(
                    sourceGeneration = sourceGeneration,
                    usesFmp4InitMap = false,
                    hasIncompatibleExternalAudio = true,
                    sourceScopeRevision = newScopeRevision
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
            val boot = snapshotBootstrapLocked(currentSourceGeneration)
            if (boot.initMapBytes != null && !boot.initMapCacheKey.isNullOrEmpty()) {
                next.deliveredInitKeys.add(boot.initMapCacheKey)
            }
            return AttachResult(
                bootstrap = boot,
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
            currentMasterGeneration = 0L
            videoVariantCommitEpoch = 0L
            lastVideoVariantSwitchOpenOrder = 0L
            previousVideoVariantSwitchOpenOrder = 0L
            previousVideoVariantSwitchScopeRevision = 0L
            lastAcceptedMasterPlaylistOpenOrder = 0L
            lastMasterSwitchOpenOrder = 0L
            lastMasterSwitchGeneration = 0L
            lastAcceptedMasterScopeUrl = ""
            lastAcceptedMasterTopology = null
            lastAcceptedVideoSelectionOpenOrder = 0L
            lastAcceptedSameVariantRefreshOrderByScope.clear()
            variantInvalidatedAtOrderByScopeUrl.clear()
            audioInvalidatedAtOrderByScopeUrl.clear()
            audioInvalidatedAtMasterGenByScopeUrl.clear()
            lastSwitchedAwayFromAudioOpenOrderByScopeUrl.clear()
            previousActiveVideoAssociatedAudioUrls.clear()
            previousActiveVideoAudioGroupId = null
            masterDefinedVariables.clear()
            masterMedia3DefinedVariables.clear()
            masterDefinedVariablesVersion += 1L
            lastTrustedDeltaHistoryPlaylist = null
            lastTrustedDeltaHistoryScopeKey = ""
            lastTrustedDeltaHistoryPlaylistVersion += 1L
            masterHasNoMuxedVariants = false
            stoppingOrSwitchingGeneration = 0L
            playlistKnown = false
            currentScopeHasRegisteredMedia = false
            currentScopeHasUnresolvedPlaylistVariables = false
            currentScopeHasUnresolvedInitMap = false
            currentScopeHasUnverifiedDeltaSkip = false
            currentScopeUsesDefineVariables = false
            usesFmp4InitMap = false
            hasIncompatibleExternalAudio = false
            latestInitMap = null
            externalAudioUrls.clear()
            demuxedVariantUrls.clear()
            externalAudioSegmentOwners.clear()
            variantAssociatedAudioUrls.clear()
            variantAudioGroupIds.clear()
            rfcFallbackExternalAudioUrls.clear()
            rfcFallbackDemuxedVariantUrls.clear()
            rfcFallbackVariantAssociatedAudioUrls.clear()
            rfcFallbackVariantAudioGroupIds.clear()
            observedExternalAudioPlaylists.clear()
            activeVideoVariantUrls.clear()
            publishedSegmentPartSpecs.clear()
            registeredInitSegments.clear()
            registeredInitSegmentsRfcFallback.clear()
            conflictingPrimaryInitKeys.clear()
            conflictingRfcFallbackInitKeys.clear()
            if (nextInitCommitVersion > maxEvictedInitCommitVersion) {
                maxEvictedInitCommitVersion = nextInitCommitVersion
            }
            for (revokedVer in latestRevokedInitCommitVersionByKey.values) {
                if (revokedVer > maxEvictedRevokedInitCommitVersion) {
                    maxEvictedRevokedInitCommitVersion = revokedVer
                }
            }
            initSegmentBytesCache.clear()
            latestInitCommitVersionByKey.clear()
            latestRevokedInitCommitVersionByKey.clear()
            activeInFlightCaptures.clear()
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

    private fun resolveEffectiveInitForCacheLocked(
        candidate: RegisteredInitSegment?
    ): RegisteredInitSegment? {
        if (candidate == null) return null
        if (!candidate.isRfcFallback &&
            candidate.rfcFallbackInit != null &&
            !initSegmentBytesCache.containsKey(candidate.cacheKey)
        ) {
            val fbInit = candidate.rfcFallbackInit
            val fbKey = TapResourceKey(fbInit.url, fbInit.byteRange)
            val fbNormKey = TapResourceKey(normalizeUrl(fbInit.url), fbInit.byteRange)
            val shadowedByPrimary = registeredInitSegments.containsKey(fbKey) ||
                registeredInitSegments.containsKey(fbNormKey) ||
                registeredMediaSegments.containsKey(fbKey) ||
                registeredMediaSegments.containsKey(fbNormKey) ||
                conflictingPrimaryInitKeys.containsKey(fbKey) ||
                conflictingPrimaryInitKeys.containsKey(fbNormKey) ||
                conflictingPrimaryMediaKeys.containsKey(fbKey) ||
                conflictingPrimaryMediaKeys.containsKey(fbNormKey)
            val fbConflicting = conflictingRfcFallbackInitKeys.containsKey(fbKey) ||
                conflictingRfcFallbackInitKeys.containsKey(fbNormKey) ||
                conflictingRfcFallbackMediaKeys.containsKey(fbKey) ||
                conflictingRfcFallbackMediaKeys.containsKey(fbNormKey)
            if (!shadowedByPrimary && !fbConflicting && initSegmentBytesCache.containsKey(fbInit.cacheKey)) {
                return fbInit
            }
        }
        return candidate
    }

    private fun snapshotBootstrapLocked(sourceGeneration: Long): HlsTapBootstrap {
        val init = resolveEffectiveInitForCacheLocked(latestInitMap)
        val cachedInitEntry = init?.takeIf { !it.hasInvalidByteRange }?.let { initSegmentBytesCache[it.cacheKey] }
        val cachedBytes = cachedInitEntry?.bytes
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
            sourceScopeRevision = currentSourceScopeRevision,
            initMapCommitVersion = cachedInitEntry?.commitVersion ?: 0L
        )
    }

    internal fun activeInFlightCaptureCount(): Int = synchronized(lock) {
        activeInFlightCaptures.size
    }

    internal fun beginInFlightCapture(
        sourceGeneration: Long,
        requestUrl: String,
        byteRange: HlsTapByteRange?
    ): InFlightOpenCapture? {
        synchronized(lock) {
            if (sourceGeneration != currentSourceGeneration) return null
            val preOpen = peekRegisteredResourceLocked(requestUrl, byteRange)
            val initSeg = preOpen.initSegment
            val mediaSeg = preOpen.mediaSegment
            val boundAtOpen: Boolean
            val boundRole: InFlightCaptureToken.BoundCaptureRole
            val boundKeyUrl: String
            val boundByteRange: HlsTapByteRange?
            val boundIsRfcFallback: Boolean
            var boundInitUrl = ""
            var boundInitByteRange: HlsTapByteRange? = null
            var boundInitIsRfcFallback = false
            var boundInitCacheKey = ""
            when {
                initSeg != null -> {
                    boundAtOpen = true
                    boundRole = InFlightCaptureToken.BoundCaptureRole.INIT
                    boundKeyUrl = initSeg.url
                    boundByteRange = initSeg.byteRange ?: byteRange
                    boundIsRfcFallback = initSeg.isRfcFallback
                    boundInitCacheKey = initSeg.cacheKey
                }

                mediaSeg != null -> {
                    boundAtOpen = true
                    boundRole = InFlightCaptureToken.BoundCaptureRole.MEDIA
                    boundKeyUrl = mediaSeg.url
                    boundByteRange = mediaSeg.byteRange ?: byteRange
                    boundIsRfcFallback = mediaSeg.isRfcFallback
                    mediaSeg.initMap?.let { initMap ->
                        boundInitUrl = initMap.url
                        boundInitByteRange = initMap.byteRange
                        boundInitIsRfcFallback = initMap.isRfcFallback
                    }
                }

                else -> {
                    boundAtOpen = false
                    boundRole = InFlightCaptureToken.BoundCaptureRole.UNBOUND
                    boundKeyUrl = requestUrl
                    boundByteRange = byteRange
                    boundIsRfcFallback = false
                }
            }
            val token = InFlightCaptureToken(
                sourceGeneration = sourceGeneration,
                openStartScopeRevision = preOpen.sourceScopeRevision,
                openStartPlaylistSeq = preOpen.openStartPlaylistSeq,
                requestUrl = requestUrl,
                requestByteRange = byteRange,
                boundAtOpen = boundAtOpen,
                boundRole = boundRole,
                boundKeyUrl = boundKeyUrl,
                boundByteRange = boundByteRange,
                boundIsRfcFallback = boundIsRfcFallback,
                boundInitUrl = boundInitUrl,
                boundInitByteRange = boundInitByteRange,
                boundInitIsRfcFallback = boundInitIsRfcFallback,
                boundInitCacheKey = boundInitCacheKey,
                boundAndVerified = boundAtOpen,
                invalidatedDropReason = preOpen.conflictDropReason,
                captureOpenOrder = ++nextCaptureOpenOrder
            )
            activeInFlightCaptures.add(token)
            return InFlightOpenCapture(preOpen = preOpen, token = token)
        }
    }

    internal fun releaseInFlightCapture(token: InFlightCaptureToken?) {
        if (token == null) return
        synchronized(lock) {
            activeInFlightCaptures.remove(token)
        }
    }

    internal fun releaseInFlightCaptureAndReadInvalidation(token: InFlightCaptureToken?): String? {
        if (token == null) return null
        synchronized(lock) {
            activeInFlightCaptures.remove(token)
            return token.invalidatedDropReason
        }
    }

    internal fun resolveAndBindPostOpenInit(
        requestUrl: String,
        resolvedUrl: String,
        byteRange: HlsTapByteRange?,
        preOpen: PreOpenRegisteredResource?,
        openStartScopeRevision: Long,
        openStartPlaylistSeq: Long,
        captureToken: InFlightCaptureToken?
    ): PostOpenInitResolution {
        synchronized(lock) {
            if (openStartScopeRevision > 0L && openStartScopeRevision < currentSourceScopeRevision) {
                return PostOpenInitResolution()
            }
            captureToken?.invalidatedDropReason?.let { reason ->
                return PostOpenInitResolution(conflictDropReason = reason)
            }
            preOpen?.conflictDropReason?.let { reason ->
                return PostOpenInitResolution(conflictDropReason = reason)
            }
            val preOpenConflict = findPrimaryAliasConflictDropReasonLocked(
                requestUrl = requestUrl,
                resolvedUrl = resolvedUrl,
                byteRange = byteRange,
                matchedInit = preOpen?.initSegment,
                matchedMedia = preOpen?.mediaSegment
            ) ?: findInitConflictDropReasonLocked(
                requestUrl = requestUrl,
                resolvedUrl = resolvedUrl,
                byteRange = byteRange,
                matchedInit = preOpen?.initSegment,
                matchedMedia = preOpen?.mediaSegment,
                openStartPlaylistSeq = openStartPlaylistSeq,
                captureToken = captureToken,
                checkEvictionWatermark = false
            )
            if (preOpenConflict != null) {
                return PostOpenInitResolution(conflictDropReason = preOpenConflict)
            }
            val matchedInit = when {
                preOpen?.initSegment != null -> preOpen.initSegment
                preOpen?.mediaSegment == null ->
                    findInitSegmentLocked(
                        requestUrl = requestUrl,
                        resolvedUrl = resolvedUrl,
                        byteRange = byteRange,
                        maxScopeRevision = openStartScopeRevision
                    )
                else -> null
            } ?: return PostOpenInitResolution()

            val postBindConflict = findPrimaryAliasConflictDropReasonLocked(
                requestUrl = requestUrl,
                resolvedUrl = resolvedUrl,
                byteRange = byteRange,
                matchedInit = matchedInit,
                matchedMedia = null
            ) ?: findInitConflictDropReasonLocked(
                requestUrl = requestUrl,
                resolvedUrl = resolvedUrl,
                byteRange = byteRange,
                matchedInit = matchedInit,
                matchedMedia = null,
                openStartPlaylistSeq = openStartPlaylistSeq,
                captureToken = captureToken,
                checkEvictionWatermark = captureToken == null || !captureToken.boundAndVerified
            )
            if (postBindConflict != null) {
                return PostOpenInitResolution(conflictDropReason = postBindConflict)
            }
            if ((captureToken == null || !captureToken.boundAtOpen) &&
                openStartPlaylistSeq >= 0L &&
                matchedInit.roleEstablishedAtPlaylistSeq > 0L &&
                openStartPlaylistSeq < matchedInit.roleEstablishedAtPlaylistSeq
            ) {
                return PostOpenInitResolution(conflictDropReason = DEFINE_ROLE_AMBIGUITY_DROP_REASON)
            }
            if (captureToken != null) {
                captureToken.boundRole = InFlightCaptureToken.BoundCaptureRole.INIT
                captureToken.boundKeyUrl = matchedInit.url
                captureToken.boundByteRange = matchedInit.byteRange ?: byteRange
                captureToken.boundIsRfcFallback = matchedInit.isRfcFallback
                captureToken.boundInitCacheKey = matchedInit.cacheKey
                captureToken.resolvedUrl = resolvedUrl
                captureToken.boundAndVerified = true
            }
            return PostOpenInitResolution(initSegment = matchedInit)
        }
    }

    internal fun resolveAndBindPostOpenMedia(
        requestUrl: String,
        resolvedUrl: String,
        byteRange: HlsTapByteRange?,
        preOpen: PreOpenRegisteredResource?,
        openStartScopeRevision: Long,
        openStartPlaylistSeq: Long,
        captureToken: InFlightCaptureToken?
    ): PostOpenMediaResolution {
        synchronized(lock) {
            if (openStartScopeRevision > 0L && openStartScopeRevision < currentSourceScopeRevision) {
                return PostOpenMediaResolution()
            }
            captureToken?.invalidatedDropReason?.let { reason ->
                return PostOpenMediaResolution(blockedOrConflictReason = reason)
            }
            preOpen?.conflictDropReason?.let { reason ->
                return PostOpenMediaResolution(blockedOrConflictReason = reason)
            }
            val preOpenBlockedOrConflict = findBlockedOrConflictMediaReasonLocked(
                requestUrl = requestUrl,
                resolvedUrl = resolvedUrl,
                byteRange = byteRange,
                matchedAtOpen = preOpen?.mediaSegment,
                openStartPlaylistSeq = openStartPlaylistSeq,
                captureToken = captureToken,
                checkEvictionWatermark = false
            )
            if (preOpenBlockedOrConflict != null) {
                return PostOpenMediaResolution(blockedOrConflictReason = preOpenBlockedOrConflict)
            }
            val matchedMedia = when {
                preOpen?.mediaSegment != null -> preOpen.mediaSegment
                preOpen?.initSegment == null ->
                    findMediaSegmentLocked(
                        requestUrl = requestUrl,
                        resolvedUrl = resolvedUrl,
                        byteRange = byteRange,
                        maxScopeRevision = openStartScopeRevision
                    )
                else -> null
            } ?: return PostOpenMediaResolution()

            val postBindBlockedOrConflict = findBlockedOrConflictMediaReasonLocked(
                requestUrl = requestUrl,
                resolvedUrl = resolvedUrl,
                byteRange = byteRange,
                matchedAtOpen = matchedMedia,
                openStartPlaylistSeq = openStartPlaylistSeq,
                captureToken = captureToken,
                checkEvictionWatermark = captureToken == null || !captureToken.boundAndVerified
            )
            if (postBindBlockedOrConflict != null) {
                return PostOpenMediaResolution(blockedOrConflictReason = postBindBlockedOrConflict)
            }
            if ((captureToken == null || !captureToken.boundAtOpen) &&
                openStartPlaylistSeq >= 0L &&
                matchedMedia.roleEstablishedAtPlaylistSeq > 0L &&
                openStartPlaylistSeq < matchedMedia.roleEstablishedAtPlaylistSeq
            ) {
                return PostOpenMediaResolution(blockedOrConflictReason = DEFINE_ROLE_AMBIGUITY_DROP_REASON)
            }
            if (captureToken != null) {
                captureToken.boundRole = InFlightCaptureToken.BoundCaptureRole.MEDIA
                captureToken.boundKeyUrl = matchedMedia.url
                captureToken.boundByteRange = matchedMedia.byteRange ?: byteRange
                captureToken.boundIsRfcFallback = matchedMedia.isRfcFallback
                matchedMedia.initMap?.let { initMap ->
                    captureToken.boundInitUrl = initMap.url
                    captureToken.boundInitByteRange = initMap.byteRange
                    captureToken.boundInitIsRfcFallback = initMap.isRfcFallback
                }
                captureToken.resolvedUrl = resolvedUrl
                captureToken.boundAndVerified = true
            }
            return PostOpenMediaResolution(mediaSegment = matchedMedia)
        }
    }

    fun peekRegisteredResource(
        requestUrl: String,
        byteRange: HlsTapByteRange?
    ): PreOpenRegisteredResource {
        synchronized(lock) {
            return peekRegisteredResourceLocked(requestUrl, byteRange)
        }
    }

    private fun peekRegisteredResourceLocked(
        requestUrl: String,
        byteRange: HlsTapByteRange?
    ): PreOpenRegisteredResource {
        val scopeRev = currentSourceScopeRevision
        val masterGen = currentMasterGeneration
        val openPlaylistSeq = mediaPlaylistCommitSeq
        // Check exact primary Media3 conflict / blocked state FIRST before falling back to RFC aliases.
        val primaryInitConflict = lookupExactInMapLocked(conflictingPrimaryInitKeys, requestUrl, byteRange)
        val primaryMediaConflict = lookupExactInMapLocked(conflictingPrimaryMediaKeys, requestUrl, byteRange)
        if (primaryInitConflict != null || primaryMediaConflict != null) {
            return PreOpenRegisteredResource(
                initSegment = null,
                mediaSegment = null,
                sourceScopeRevision = scopeRev,
                isExternalAudio = false,
                masterGeneration = masterGen,
                conflictDropReason = primaryInitConflict ?: primaryMediaConflict,
                openStartPlaylistSeq = openPlaylistSeq
            )
        }
        // Check exact URL+byteRange in primary registeredInitSegments before registeredMediaSegments
        // (matching Step 1 vs Step 4 in TeeingHlsDataSource.open(), especially for byte-ranged
        // init maps sharing the same .mp4 URI as media segments). Primary Media3 entries ALWAYS
        // take precedence over secondary RFC fallback entries.
        val exactPrimaryInit = if (registeredInitSegments.isNotEmpty()) {
            lookupExactInMapLocked(registeredInitSegments, requestUrl, byteRange)
        } else {
            null
        }
        val exactPrimaryMedia = if (registeredMediaSegments.isNotEmpty()) {
            lookupExactInMapLocked(registeredMediaSegments, requestUrl, byteRange)
        } else {
            null
        }
        val primaryBlocked = lookupExactInMapLocked(blockedUnresolvedInitMediaKeys, requestUrl, byteRange)
            ?: lookupExactInMapLocked(blockedUnverifiedDeltaMediaKeys, requestUrl, byteRange)
        if (primaryBlocked != null && exactPrimaryInit == null && exactPrimaryMedia == null) {
            return PreOpenRegisteredResource(
                initSegment = null,
                mediaSegment = null,
                sourceScopeRevision = scopeRev,
                isExternalAudio = false,
                masterGeneration = masterGen,
                blockedDropReason = primaryBlocked,
                openStartPlaylistSeq = openPlaylistSeq
            )
        }

        var exactRfcInit: RegisteredInitSegment? = null
        var exactRfcMedia: RegisteredMediaSegment? = null
        if (exactPrimaryInit == null && exactPrimaryMedia == null) {
            val rfcInitConflict = lookupExactInMapLocked(conflictingRfcFallbackInitKeys, requestUrl, byteRange)
            val rfcMediaConflict = lookupExactInMapLocked(conflictingRfcFallbackMediaKeys, requestUrl, byteRange)
            if (rfcInitConflict != null || rfcMediaConflict != null) {
                return PreOpenRegisteredResource(
                    initSegment = null,
                    mediaSegment = null,
                    sourceScopeRevision = scopeRev,
                    isExternalAudio = false,
                    masterGeneration = masterGen,
                    conflictDropReason = rfcInitConflict ?: rfcMediaConflict,
                    openStartPlaylistSeq = openPlaylistSeq
                )
            }
            val rfcBlocked = lookupExactInMapLocked(blockedUnresolvedInitRfcFallbackMediaKeys, requestUrl, byteRange)
                ?: lookupExactInMapLocked(blockedUnverifiedDeltaRfcFallbackMediaKeys, requestUrl, byteRange)
            if (registeredInitSegmentsRfcFallback.isNotEmpty()) {
                exactRfcInit = lookupExactInMapLocked(registeredInitSegmentsRfcFallback, requestUrl, byteRange)
            }
            if (rfcBlocked == null && registeredMediaSegmentsRfcFallback.isNotEmpty()) {
                exactRfcMedia = lookupExactInMapLocked(registeredMediaSegmentsRfcFallback, requestUrl, byteRange)
            }
            if (exactRfcInit == null && exactRfcMedia == null && rfcBlocked != null) {
                return PreOpenRegisteredResource(
                    initSegment = null,
                    mediaSegment = null,
                    sourceScopeRevision = scopeRev,
                    isExternalAudio = false,
                    masterGeneration = masterGen,
                    blockedDropReason = rfcBlocked,
                    openStartPlaylistSeq = openPlaylistSeq
                )
            }
        }

        val exactInit = exactPrimaryInit ?: exactRfcInit
        val exactMedia = exactPrimaryMedia ?: exactRfcMedia
        // Active current-scope exact video init/media registration takes precedence over
        // external audio entries so shared-URI resources are never misclassified as audio.
        val activeExactInit = exactInit?.takeIf {
            scopeRev > 0L && it.sourceScopeRevision == scopeRev && !hasIncompatibleExternalAudio
        }
        val activeExactMedia = exactMedia?.takeIf {
            scopeRev > 0L && it.sourceScopeRevision == scopeRev && !hasIncompatibleExternalAudio
        }
        if (activeExactInit != null &&
            (activeExactMedia == null || activeExactInit.sourceScopeRevision >= activeExactMedia.sourceScopeRevision)
        ) {
            return PreOpenRegisteredResource(
                initSegment = activeExactInit,
                mediaSegment = null,
                sourceScopeRevision = scopeRev,
                isExternalAudio = false,
                masterGeneration = masterGen,
                openStartPlaylistSeq = openPlaylistSeq
            )
        }
        if (activeExactMedia != null) {
            return PreOpenRegisteredResource(
                initSegment = null,
                mediaSegment = activeExactMedia,
                sourceScopeRevision = scopeRev,
                isExternalAudio = false,
                masterGeneration = masterGen,
                openStartPlaylistSeq = openPlaylistSeq
            )
        }
        if (isExternalAudioResourceLocked(requestUrl, "", byteRange)) {
            return PreOpenRegisteredResource(
                initSegment = null,
                mediaSegment = null,
                sourceScopeRevision = scopeRev,
                isExternalAudio = true,
                masterGeneration = masterGen,
                openStartPlaylistSeq = openPlaylistSeq
            )
        }
        // ONLY pin EXACT URL+byteRange matches before delegate.open()! Never pin fuzzy
        // host-ignoring path+query fallbacks here so redirects like
        // alias.test/init.m4s -> streams.test/seg-44.m4s never swallow exact post-redirect media.
        val matchedInit: RegisteredInitSegment?
        val matchedMedia: RegisteredMediaSegment?
        when {
            exactInit != null && (exactMedia == null || exactInit.sourceScopeRevision >= exactMedia.sourceScopeRevision) -> {
                matchedInit = exactInit
                matchedMedia = null
            }

            exactMedia != null -> {
                matchedInit = null
                matchedMedia = exactMedia
            }

            else -> {
                matchedInit = null
                matchedMedia = null
            }
        }
        return PreOpenRegisteredResource(
            initSegment = matchedInit,
            mediaSegment = matchedMedia,
            sourceScopeRevision = scopeRev,
            isExternalAudio = false,
            masterGeneration = masterGen,
            openStartPlaylistSeq = openPlaylistSeq
        )
    }

    fun findInitSegment(
        requestUrl: String,
        resolvedUrl: String,
        byteRange: HlsTapByteRange?,
        maxScopeRevision: Long = Long.MAX_VALUE
    ): RegisteredInitSegment? {
        synchronized(lock) {
            return findInitSegmentLocked(
                requestUrl = requestUrl,
                resolvedUrl = resolvedUrl,
                byteRange = byteRange,
                maxScopeRevision = maxScopeRevision
            )
        }
    }

    private fun findInitSegmentLocked(
        requestUrl: String,
        resolvedUrl: String,
        byteRange: HlsTapByteRange?,
        maxScopeRevision: Long = Long.MAX_VALUE
    ): RegisteredInitSegment? {
        if (registeredInitSegments.isEmpty() && registeredInitSegmentsRfcFallback.isEmpty()) return null
        if (findPrimaryAliasConflictDropReasonLocked(requestUrl, resolvedUrl, byteRange) != null ||
            findInitConflictDropReasonLocked(requestUrl, resolvedUrl, byteRange, null, null) != null
        ) {
            return null
        }
            // 1. Tier 1 (Primary Media3) exact init FIRST
            val primaryExactInit = lookupExactInMapLocked(registeredInitSegments, requestUrl, byteRange)
                ?.takeIf { it.sourceScopeRevision <= maxScopeRevision }
                ?: if (resolvedUrl.isNotEmpty() && resolvedUrl != requestUrl) {
                    lookupExactInMapLocked(registeredInitSegments, resolvedUrl, byteRange)
                        ?.takeIf { it.sourceScopeRevision <= maxScopeRevision }
                } else {
                    null
                }
            val hasExactPrimaryInit = primaryExactInit != null
            // Tier 1 exact Primary Media3 media segment (or Primary media conflict) ALWAYS takes
            // precedence over Tier 2 RFC fallback init maps and fuzzy init matching.
            val hasPrimaryMediaOrConflict = !hasExactPrimaryInit && (
                lookupExactInMapLocked(registeredMediaSegments, requestUrl, byteRange)
                    ?.let { it.sourceScopeRevision <= maxScopeRevision } == true ||
                    lookupExactInMapLocked(conflictingPrimaryMediaKeys, requestUrl, byteRange) != null ||
                    (resolvedUrl.isNotEmpty() && resolvedUrl != requestUrl && (
                        lookupExactInMapLocked(registeredMediaSegments, resolvedUrl, byteRange)
                            ?.let { it.sourceScopeRevision <= maxScopeRevision } == true ||
                            lookupExactInMapLocked(conflictingPrimaryMediaKeys, resolvedUrl, byteRange) != null
                        ))
                )
            if (hasPrimaryMediaOrConflict) {
                return null
            }
            // 2. Tier 2 (Secondary RFC fallback) exact init ONLY when no Tier 1 exact entry matched
            val rfcExactInit = if (!hasExactPrimaryInit && registeredInitSegmentsRfcFallback.isNotEmpty()) {
                lookupExactInMapLocked(registeredInitSegmentsRfcFallback, requestUrl, byteRange)
                    ?.takeIf { it.sourceScopeRevision <= maxScopeRevision }
                    ?: if (resolvedUrl.isNotEmpty() && resolvedUrl != requestUrl) {
                        lookupExactInMapLocked(registeredInitSegmentsRfcFallback, resolvedUrl, byteRange)
                            ?.takeIf { it.sourceScopeRevision <= maxScopeRevision }
                    } else {
                        null
                    }
            } else {
                null
            }
            val hasExactInit = hasExactPrimaryInit || rfcExactInit != null
            // If resolvedUrl has an EXACT match in registeredMediaSegments (or RFC fallback media)
            // within maxScopeRevision and neither requestUrl nor resolvedUrl is an EXACT registered
            // init segment, never let fuzzy path+query init matching swallow the exact media segment!
            if (!hasExactInit && resolvedUrl.isNotEmpty() &&
                (registeredMediaSegments.isNotEmpty() || registeredMediaSegmentsRfcFallback.isNotEmpty())
            ) {
                val exactResMedia = (lookupExactInMapLocked(registeredMediaSegments, resolvedUrl, byteRange)
                    ?: lookupExactInMapLocked(registeredMediaSegmentsRfcFallback, resolvedUrl, byteRange))
                    ?.takeIf { it.sourceScopeRevision <= maxScopeRevision }
                if (exactResMedia != null) {
                    return null
                }
            }
            val initMatch = primaryExactInit
                ?: rfcExactInit
                ?: lookupInBoundedMapLocked(
                    map = registeredInitSegments,
                    requestUrl = requestUrl,
                    resolvedUrl = resolvedUrl,
                    byteRange = byteRange,
                    maxScopeRevision = maxScopeRevision,
                    scopeRevisionOf = { it.sourceScopeRevision }
                )
                ?: if (registeredInitSegmentsRfcFallback.isNotEmpty()) {
                    lookupInBoundedMapLocked(
                        map = registeredInitSegmentsRfcFallback,
                        requestUrl = requestUrl,
                        resolvedUrl = resolvedUrl,
                        byteRange = byteRange,
                        maxScopeRevision = maxScopeRevision,
                        scopeRevisionOf = { it.sourceScopeRevision }
                    )
                } else {
                    null
                }
                ?: return null
            // If requestUrl/resolvedUrl matches a registered media segment (exact or path+query),
            // never allow fuzzy path-only init matching to misclassify query-distinguished media
            // fragments (e.g. `fragment.mp4?part=101` vs `fragment.mp4?part=init`) as init maps!
            if (registeredMediaSegments.isNotEmpty() || registeredMediaSegmentsRfcFallback.isNotEmpty()) {
                val mediaMatch = findMediaSegmentLocked(
                    requestUrl = requestUrl,
                    resolvedUrl = resolvedUrl,
                    byteRange = byteRange,
                    enableCrossHostPathFallback = false,
                    maxScopeRevision = maxScopeRevision
                )
                if (mediaMatch != null && mediaMatch.sourceScopeRevision >= initMatch.sourceScopeRevision) {
                    if (!hasExactInit || mediaMatch.sourceScopeRevision > initMatch.sourceScopeRevision) {
                        return null
                    }
                }
            }
            return initMatch
    }

    fun findMediaSegment(
        requestUrl: String,
        resolvedUrl: String,
        byteRange: HlsTapByteRange?,
        maxScopeRevision: Long = Long.MAX_VALUE
    ): RegisteredMediaSegment? {
        synchronized(lock) {
            return findMediaSegmentLocked(
                requestUrl = requestUrl,
                resolvedUrl = resolvedUrl,
                byteRange = byteRange,
                maxScopeRevision = maxScopeRevision
            )
        }
    }

    private fun findMediaSegmentLocked(
        requestUrl: String,
        resolvedUrl: String,
        byteRange: HlsTapByteRange?,
        enableCrossHostPathFallback: Boolean = true,
        maxScopeRevision: Long = Long.MAX_VALUE
    ): RegisteredMediaSegment? {
        if (registeredMediaSegments.isEmpty() && registeredMediaSegmentsRfcFallback.isEmpty()) return null
        // 1. Primary Media3 exact match FIRST (never shadowed by RFC fallback!)
        if (requestUrl.isNotEmpty()) {
            if (lookupExactInMapLocked(conflictingPrimaryMediaKeys, requestUrl, byteRange) != null ||
                lookupExactInMapLocked(conflictingPrimaryInitKeys, requestUrl, byteRange) != null
            ) {
                return null
            }
            lookupExactInMapLocked(registeredMediaSegments, requestUrl, byteRange)?.let { entry ->
                return if (entry.sourceScopeRevision <= maxScopeRevision) entry else null
            }
        }
        if (resolvedUrl.isNotEmpty() && resolvedUrl != requestUrl) {
            if (lookupExactInMapLocked(conflictingPrimaryMediaKeys, resolvedUrl, byteRange) != null ||
                lookupExactInMapLocked(conflictingPrimaryInitKeys, resolvedUrl, byteRange) != null
            ) {
                return null
            }
            lookupExactInMapLocked(registeredMediaSegments, resolvedUrl, byteRange)?.let { entry ->
                return if (entry.sourceScopeRevision <= maxScopeRevision) entry else null
            }
        }

        // 2. Secondary RFC fallback exact match ONLY when NOT found in Primary Media3 (media OR init)
        if (registeredMediaSegmentsRfcFallback.isNotEmpty() ||
            conflictingRfcFallbackMediaKeys.isNotEmpty() ||
            conflictingRfcFallbackInitKeys.isNotEmpty()
        ) {
            if (requestUrl.isNotEmpty() &&
                lookupExactInMapLocked(registeredInitSegments, requestUrl, byteRange) == null &&
                lookupExactInMapLocked(conflictingPrimaryInitKeys, requestUrl, byteRange) == null
            ) {
                if (lookupExactInMapLocked(conflictingRfcFallbackMediaKeys, requestUrl, byteRange) != null ||
                    lookupExactInMapLocked(conflictingRfcFallbackInitKeys, requestUrl, byteRange) != null
                ) {
                    return null
                }
                lookupExactInMapLocked(registeredMediaSegmentsRfcFallback, requestUrl, byteRange)?.let { entry ->
                    return if (entry.sourceScopeRevision <= maxScopeRevision) entry else null
                }
            }
            if (resolvedUrl.isNotEmpty() && resolvedUrl != requestUrl &&
                lookupExactInMapLocked(registeredInitSegments, resolvedUrl, byteRange) == null &&
                lookupExactInMapLocked(conflictingPrimaryInitKeys, resolvedUrl, byteRange) == null
            ) {
                if (lookupExactInMapLocked(conflictingRfcFallbackMediaKeys, resolvedUrl, byteRange) != null ||
                    lookupExactInMapLocked(conflictingRfcFallbackInitKeys, resolvedUrl, byteRange) != null
                ) {
                    return null
                }
                lookupExactInMapLocked(registeredMediaSegmentsRfcFallback, resolvedUrl, byteRange)?.let { entry ->
                    return if (entry.sourceScopeRevision <= maxScopeRevision) entry else null
                }
            }
        }

        // 3. Primary path+query fallback across CDN host redirects
        val probeUrl = requestUrl.ifEmpty { resolvedUrl }
        if (probeUrl.isEmpty()) return null
        val reqPathAndQuery = extractPathAndQuery(probeUrl)
        if (reqPathAndQuery.isNotEmpty() &&
            (byteRange != null || registeredMediaPathQueries.contains(reqPathAndQuery))
        ) {
            mediaSegmentsByPathQuery[TapResourceKey(reqPathAndQuery, byteRange)]
                ?.takeIf { it.sourceScopeRevision <= maxScopeRevision }
                ?.let { return it }
        }
        if (resolvedUrl.isNotEmpty() && resolvedUrl != probeUrl) {
            val resPathAndQuery = extractPathAndQuery(resolvedUrl)
            if (resPathAndQuery.isNotEmpty() &&
                resPathAndQuery != reqPathAndQuery &&
                (byteRange != null || registeredMediaPathQueries.contains(resPathAndQuery))
            ) {
                mediaSegmentsByPathQuery[TapResourceKey(resPathAndQuery, byteRange)]
                    ?.takeIf { it.sourceScopeRevision <= maxScopeRevision }
                    ?.let { return it }
            }
        }

        // 4. Primary cross-host path-only fallback
        if (enableCrossHostPathFallback &&
            requestUrl.isNotEmpty() &&
            resolvedUrl.isNotEmpty() &&
            resolvedUrl != requestUrl &&
            '?' !in probeUrl.substringBefore('#') &&
            extractAuthority(requestUrl) != extractAuthority(resolvedUrl)
        ) {
            val targetPathOnly = extractPathOnly(probeUrl)
            if (hasNonTrivialFileName(targetPathOnly)) {
                mediaSegmentsByPathOnly[TapResourceKey(targetPathOnly, byteRange)]
                    ?.takeIf { it.sourceScopeRevision <= maxScopeRevision }
                    ?.let { return it }
            }
        }

        // 5. Secondary RFC fallback path+query / cross-host path-only lookup
        if (registeredMediaSegmentsRfcFallback.isNotEmpty()) {
            return lookupInBoundedMapLocked(
                map = registeredMediaSegmentsRfcFallback,
                requestUrl = requestUrl,
                resolvedUrl = resolvedUrl,
                byteRange = byteRange,
                enableCrossHostPathFallback = enableCrossHostPathFallback,
                maxScopeRevision = maxScopeRevision,
                scopeRevisionOf = { it.sourceScopeRevision }
            )
        }
        return null
    }

    fun isRegisteredMediaSegment(
        requestUrl: String,
        resolvedUrl: String,
        byteRange: HlsTapByteRange?,
        maxScopeRevision: Long = Long.MAX_VALUE
    ): Boolean = isKnownMediaSegment(requestUrl, resolvedUrl, byteRange, maxScopeRevision)

    fun isKnownMediaSegment(
        requestUrl: String,
        resolvedUrl: String,
        byteRange: HlsTapByteRange? = null,
        maxScopeRevision: Long = Long.MAX_VALUE
    ): Boolean {
        synchronized(lock) {
            return findMediaSegmentLocked(
                requestUrl = requestUrl,
                resolvedUrl = resolvedUrl,
                byteRange = byteRange,
                maxScopeRevision = maxScopeRevision
            ) != null
        }
    }

    fun isExternalAudioResource(
        requestUrl: String,
        resolvedUrl: String,
        byteRange: HlsTapByteRange? = null
    ): Boolean {
        synchronized(lock) {
            return isExternalAudioResourceLocked(requestUrl, resolvedUrl, byteRange)
        }
    }

    internal fun isConfirmedExternalAudioResource(
        requestUrl: String,
        resolvedUrl: String,
        byteRange: HlsTapByteRange? = null
    ): Boolean {
        synchronized(lock) {
            return isConfirmedExternalAudioResourceLocked(requestUrl, resolvedUrl, byteRange)
        }
    }

    private fun isDistinctRedirectUrl(requestUrl: String, resolvedUrl: String): Boolean {
        if (requestUrl.isEmpty() || resolvedUrl.isEmpty() || resolvedUrl == requestUrl) return false
        val normReq = normalizeUrl(requestUrl)
        val normRes = normalizeUrl(resolvedUrl)
        return normRes.isNotEmpty() && normRes != normReq
    }

    private fun isResolvedUrlConflictingExternalAudioLocked(
        requestUrl: String,
        resolvedUrl: String,
        byteRange: HlsTapByteRange?
    ): Boolean {
        if (!isDistinctRedirectUrl(requestUrl, resolvedUrl)) return false
        val resolvedIsExternalAudio = isExternalAudioResourceLocked(resolvedUrl, "", byteRange) ||
            (byteRange != null && isExternalAudioResourceLocked(resolvedUrl, "", null))
        if (!resolvedIsExternalAudio) return false
        if (!hasIncompatibleExternalAudio &&
            (findExactCurrentScopeInitSegmentLocked(resolvedUrl, "", byteRange) != null ||
                findExactCurrentScopeMediaSegmentLocked(resolvedUrl, "", byteRange) != null)
        ) {
            return false
        }
        return true
    }

    internal fun hasRedirectRoleConflict(
        requestUrl: String,
        resolvedUrl: String,
        byteRange: HlsTapByteRange?,
        pinnedInit: RegisteredInitSegment? = null,
        pinnedMedia: RegisteredMediaSegment? = null
    ): Boolean {
        synchronized(lock) {
            return hasRedirectRoleConflictLocked(
                requestUrl = requestUrl,
                resolvedUrl = resolvedUrl,
                byteRange = byteRange,
                pinnedInit = pinnedInit,
                pinnedMedia = pinnedMedia
            )
        }
    }

    private fun hasRedirectRoleConflictLocked(
        requestUrl: String,
        resolvedUrl: String,
        byteRange: HlsTapByteRange?,
        pinnedInit: RegisteredInitSegment?,
        pinnedMedia: RegisteredMediaSegment?
    ): Boolean {
        val effectiveRequestUrl = requestUrl.ifEmpty { pinnedInit?.url ?: pinnedMedia?.url.orEmpty() }
        if (!isDistinctRedirectUrl(effectiveRequestUrl, resolvedUrl)) return false
        // 1. Pinned video init/media (or exact current-scope video init/media) redirected to a
        //    known external audio URL that is NOT itself an exact current-scope video resource.
        if ((pinnedInit != null || pinnedMedia != null ||
                findExactCurrentScopeInitSegmentLocked(effectiveRequestUrl, "", byteRange) != null ||
                findExactCurrentScopeMediaSegmentLocked(effectiveRequestUrl, "", byteRange) != null) &&
            isResolvedUrlConflictingExternalAudioLocked(effectiveRequestUrl, resolvedUrl, byteRange)
        ) {
            return true
        }
        // 2. Pinned init redirected to an exact current-scope media segment (and NOT an exact init).
        if (pinnedInit != null &&
            findExactCurrentScopeMediaSegmentLocked(resolvedUrl, "", byteRange) != null &&
            findExactCurrentScopeInitSegmentLocked(resolvedUrl, "", byteRange) == null
        ) {
            return true
        }
        // 3. Pinned media redirected to an exact current-scope init segment (and NOT an exact media).
        if (pinnedMedia != null &&
            findExactCurrentScopeInitSegmentLocked(resolvedUrl, "", byteRange) != null &&
            findExactCurrentScopeMediaSegmentLocked(resolvedUrl, "", byteRange) == null
        ) {
            return true
        }
        // 4. Same-role media redirect identity conflict: pinned (or exact current-scope) media
        //    segment redirected to a DIFFERENT concrete registered media segment (e.g. seg41 -> seg42).
        val effectivePinnedMedia = pinnedMedia
            ?: if (pinnedInit == null) {
                findExactCurrentScopeMediaSegmentLocked(effectiveRequestUrl, "", byteRange)
            } else {
                null
            }
        if (effectivePinnedMedia != null) {
            val resMedia = lookupExactMediaPreferPrimaryLocked(resolvedUrl, byteRange)
                ?: if (effectivePinnedMedia.byteRange != byteRange) {
                    lookupExactMediaPreferPrimaryLocked(resolvedUrl, effectivePinnedMedia.byteRange)
                } else {
                    null
                }
                ?: if (byteRange != null && effectivePinnedMedia.byteRange != null) {
                    lookupExactMediaPreferPrimaryLocked(resolvedUrl, null)
                } else {
                    null
                }
            if (resMedia != null &&
                (resMedia.sequenceNumber != effectivePinnedMedia.sequenceNumber ||
                    resMedia.partIndex != effectivePinnedMedia.partIndex ||
                    resMedia.sourceScopeKey != effectivePinnedMedia.sourceScopeKey ||
                    resMedia.sourceScopeRevision != effectivePinnedMedia.sourceScopeRevision ||
                    resMedia.byteRange != effectivePinnedMedia.byteRange ||
                    resMedia.initMap?.cacheKey != effectivePinnedMedia.initMap?.cacheKey)
            ) {
                return true
            }
        }
        // 5. Same-role init redirect identity conflict: pinned (or exact current-scope) init
        //    segment redirected to a DIFFERENT concrete registered init segment (e.g. init-a -> init-b).
        val effectivePinnedInit = pinnedInit
            ?: if (pinnedMedia == null) {
                findExactCurrentScopeInitSegmentLocked(effectiveRequestUrl, "", byteRange)
            } else {
                null
            }
        if (effectivePinnedInit != null) {
            val resInit = lookupExactInitPreferPrimaryLocked(resolvedUrl, byteRange)
                ?: if (effectivePinnedInit.byteRange != byteRange) {
                    lookupExactInitPreferPrimaryLocked(resolvedUrl, effectivePinnedInit.byteRange)
                } else {
                    null
                }
                ?: if (byteRange != null && effectivePinnedInit.byteRange != null) {
                    lookupExactInitPreferPrimaryLocked(resolvedUrl, null)
                } else {
                    null
                }
            if (resInit != null &&
                (resInit.cacheKey != effectivePinnedInit.cacheKey ||
                    resInit.byteRange != effectivePinnedInit.byteRange ||
                    resInit.sourceScopeRevision != effectivePinnedInit.sourceScopeRevision)
            ) {
                return true
            }
        }
        return false
    }

    private fun lookupExactInitPreferPrimaryLocked(
        url: String,
        byteRange: HlsTapByteRange?
    ): RegisteredInitSegment? {
        if (url.isEmpty()) return null
        if (lookupExactInMapLocked(conflictingPrimaryInitKeys, url, byteRange) != null ||
            lookupExactInMapLocked(conflictingPrimaryMediaKeys, url, byteRange) != null
        ) {
            return null
        }
        lookupExactInMapLocked(registeredInitSegments, url, byteRange)?.let { return it }
        if (lookupExactInMapLocked(registeredMediaSegments, url, byteRange) != null) {
            return null
        }
        if (lookupExactInMapLocked(conflictingRfcFallbackInitKeys, url, byteRange) != null ||
            lookupExactInMapLocked(conflictingRfcFallbackMediaKeys, url, byteRange) != null
        ) {
            return null
        }
        return lookupExactInMapLocked(registeredInitSegmentsRfcFallback, url, byteRange)
    }

    private fun lookupExactMediaPreferPrimaryLocked(
        url: String,
        byteRange: HlsTapByteRange?
    ): RegisteredMediaSegment? {
        if (url.isEmpty()) return null
        if (lookupExactInMapLocked(conflictingPrimaryMediaKeys, url, byteRange) != null ||
            lookupExactInMapLocked(conflictingPrimaryInitKeys, url, byteRange) != null
        ) {
            return null
        }
        lookupExactInMapLocked(registeredMediaSegments, url, byteRange)?.let { return it }
        if (lookupExactInMapLocked(registeredInitSegments, url, byteRange) != null) {
            return null
        }
        if (lookupExactInMapLocked(conflictingRfcFallbackMediaKeys, url, byteRange) != null ||
            lookupExactInMapLocked(conflictingRfcFallbackInitKeys, url, byteRange) != null
        ) {
            return null
        }
        return lookupExactInMapLocked(registeredMediaSegmentsRfcFallback, url, byteRange)
    }

    private fun hasExactPrimaryValidAtUrlLocked(
        url: String,
        byteRange: HlsTapByteRange?
    ): Boolean {
        if (url.isEmpty()) return false
        if (lookupExactInMapLocked(conflictingPrimaryInitKeys, url, byteRange) != null ||
            lookupExactInMapLocked(conflictingPrimaryMediaKeys, url, byteRange) != null
        ) {
            return false
        }
        return lookupExactInMapLocked(registeredInitSegments, url, byteRange) != null ||
            lookupExactInMapLocked(registeredMediaSegments, url, byteRange) != null
    }

    private fun isConfirmedExternalAudioResourceLocked(
        requestUrl: String,
        resolvedUrl: String,
        byteRange: HlsTapByteRange? = null
    ): Boolean {
        if (isResolvedUrlConflictingExternalAudioLocked(requestUrl, resolvedUrl, byteRange)) {
            return true
        }
        if (!isExternalAudioResourceLocked(requestUrl, resolvedUrl, byteRange)) return false
        if (!hasIncompatibleExternalAudio) {
            // ONLY an exact host+resource+byteRange registration in the current active video scope
            // may override a confirmed external audio resource (NEVER host-ignoring path+query fallback!).
            if (findExactCurrentScopeInitSegmentLocked(requestUrl, resolvedUrl, byteRange) != null ||
                findExactCurrentScopeMediaSegmentLocked(requestUrl, resolvedUrl, byteRange) != null
            ) {
                return false
            }
        }
        return true
    }

    private fun findExactCurrentScopeInitSegmentLocked(
        requestUrl: String,
        resolvedUrl: String,
        byteRange: HlsTapByteRange?
    ): RegisteredInitSegment? {
        if (currentSourceScopeRevision <= 0L ||
            (registeredInitSegments.isEmpty() && registeredInitSegmentsRfcFallback.isEmpty())
        ) {
            return null
        }
        val reqMatch = lookupExactInitPreferPrimaryLocked(requestUrl, byteRange)
            ?.takeIf { it.sourceScopeRevision == currentSourceScopeRevision }
        if (reqMatch != null) return reqMatch
        if (resolvedUrl.isNotEmpty() && resolvedUrl != requestUrl) {
            return lookupExactInitPreferPrimaryLocked(resolvedUrl, byteRange)
                ?.takeIf { it.sourceScopeRevision == currentSourceScopeRevision }
        }
        return null
    }

    private fun findExactCurrentScopeMediaSegmentLocked(
        requestUrl: String,
        resolvedUrl: String,
        byteRange: HlsTapByteRange?
    ): RegisteredMediaSegment? {
        if (currentSourceScopeRevision <= 0L ||
            (registeredMediaSegments.isEmpty() && registeredMediaSegmentsRfcFallback.isEmpty())
        ) {
            return null
        }
        val reqMatch = lookupExactMediaPreferPrimaryLocked(requestUrl, byteRange)
            ?.takeIf { it.sourceScopeRevision == currentSourceScopeRevision }
        if (reqMatch != null) return reqMatch
        if (resolvedUrl.isNotEmpty() && resolvedUrl != requestUrl) {
            return lookupExactMediaPreferPrimaryLocked(resolvedUrl, byteRange)
                ?.takeIf { it.sourceScopeRevision == currentSourceScopeRevision }
        }
        return null
    }

    internal fun findPrimaryAliasConflictDropReason(
        requestUrl: String,
        resolvedUrl: String,
        byteRange: HlsTapByteRange?,
        matchedInit: RegisteredInitSegment? = null,
        matchedMedia: RegisteredMediaSegment? = null
    ): String? {
        synchronized(lock) {
            return findPrimaryAliasConflictDropReasonLocked(
                requestUrl = requestUrl,
                resolvedUrl = resolvedUrl,
                byteRange = byteRange,
                matchedInit = matchedInit,
                matchedMedia = matchedMedia
            )
        }
    }

    private fun findPrimaryAliasConflictDropReasonLocked(
        requestUrl: String,
        resolvedUrl: String,
        byteRange: HlsTapByteRange?,
        matchedInit: RegisteredInitSegment? = null,
        matchedMedia: RegisteredMediaSegment? = null
    ): String? {
        if (conflictingPrimaryInitKeys.isEmpty() && conflictingPrimaryMediaKeys.isEmpty()) return null
        fun lookupPrimaryConflict(url: String, range: HlsTapByteRange?): String? {
            if (url.isEmpty()) return null
            return lookupExactInMapLocked(conflictingPrimaryInitKeys, url, range)
                ?: lookupExactInMapLocked(conflictingPrimaryMediaKeys, url, range)
        }
        lookupPrimaryConflict(requestUrl, byteRange)?.let { return it }
        if (resolvedUrl.isNotEmpty() && resolvedUrl != requestUrl) {
            lookupPrimaryConflict(resolvedUrl, byteRange)?.let { return it }
        }
        if (matchedInit != null) {
            lookupPrimaryConflict(matchedInit.url, matchedInit.byteRange)?.let { return it }
        }
        if (matchedMedia != null) {
            lookupPrimaryConflict(matchedMedia.url, matchedMedia.byteRange)?.let { return it }
        }
        return null
    }

    internal fun findBlockedOrConflictMediaReason(
        requestUrl: String,
        resolvedUrl: String,
        byteRange: HlsTapByteRange?,
        matchedAtOpen: RegisteredMediaSegment? = null
    ): String? {
        synchronized(lock) {
            return findBlockedOrConflictMediaReasonLocked(
                requestUrl = requestUrl,
                resolvedUrl = resolvedUrl,
                byteRange = byteRange,
                matchedAtOpen = matchedAtOpen
            )
        }
    }

    private fun findBlockedOrConflictMediaReasonLocked(
        requestUrl: String,
        resolvedUrl: String,
        byteRange: HlsTapByteRange?,
        matchedAtOpen: RegisteredMediaSegment?,
        openStartPlaylistSeq: Long = -1L,
        captureToken: InFlightCaptureToken? = null,
        checkEvictionWatermark: Boolean = false
    ): String? {
        findPrimaryAliasConflictDropReasonLocked(
            requestUrl = requestUrl,
            resolvedUrl = resolvedUrl,
            byteRange = byteRange,
            matchedInit = null,
            matchedMedia = matchedAtOpen
        )?.let { return it }
        findBlockedMediaSegmentReasonLocked(
            requestUrl = requestUrl,
            resolvedUrl = resolvedUrl,
            byteRange = byteRange,
            matchedAtOpen = matchedAtOpen
        )?.let { return it }
        return findMediaConflictDropReasonLocked(
            requestUrl = requestUrl,
            resolvedUrl = resolvedUrl,
            byteRange = byteRange,
            matchedAtOpen = matchedAtOpen,
            openStartPlaylistSeq = openStartPlaylistSeq,
            captureToken = captureToken,
            checkEvictionWatermark = checkEvictionWatermark
        )
    }

    private fun findBlockedMediaSegmentReasonLocked(
        requestUrl: String,
        resolvedUrl: String,
        byteRange: HlsTapByteRange?,
        matchedAtOpen: RegisteredMediaSegment?
    ): String? {
        val hasPrimaryBlocked = blockedUnresolvedInitMediaKeys.isNotEmpty() ||
            blockedUnverifiedDeltaMediaKeys.isNotEmpty() ||
            blockedUnresolvedInitPathQueries.isNotEmpty() ||
            blockedUnverifiedDeltaPathQueries.isNotEmpty()
        val hasRfcBlocked = blockedUnresolvedInitRfcFallbackMediaKeys.isNotEmpty() ||
            blockedUnverifiedDeltaRfcFallbackMediaKeys.isNotEmpty()
        if (!hasPrimaryBlocked && !hasRfcBlocked) return null

        fun lookupPrimaryBlockedExact(url: String, range: HlsTapByteRange?): String? {
            if (url.isEmpty()) return null
            return lookupExactInMapLocked(blockedUnresolvedInitMediaKeys, url, range)
                ?: lookupExactInMapLocked(blockedUnverifiedDeltaMediaKeys, url, range)
        }

        fun lookupRfcBlockedExact(url: String, range: HlsTapByteRange?): String? {
            if (url.isEmpty()) return null
            return lookupExactInMapLocked(blockedUnresolvedInitRfcFallbackMediaKeys, url, range)
                ?: lookupExactInMapLocked(blockedUnverifiedDeltaRfcFallbackMediaKeys, url, range)
        }

        // 1. Primary blocked exact match (checks requestUrl, resolvedUrl, and pinned matchedAtOpen)
        if (hasPrimaryBlocked) {
            lookupPrimaryBlockedExact(requestUrl, byteRange)?.let { return it }
            if (resolvedUrl.isNotEmpty() && resolvedUrl != requestUrl) {
                lookupPrimaryBlockedExact(resolvedUrl, byteRange)?.let { return it }
            }
            if (matchedAtOpen != null && !matchedAtOpen.isRfcFallback) {
                lookupPrimaryBlockedExact(matchedAtOpen.url, matchedAtOpen.byteRange)?.let { return it }
            }
        }

        val hasExactPrimaryValid = hasExactPrimaryValidAtUrlLocked(requestUrl, byteRange) ||
            (resolvedUrl.isNotEmpty() && resolvedUrl != requestUrl &&
                hasExactPrimaryValidAtUrlLocked(resolvedUrl, byteRange))

        // 2. Secondary RFC fallback blocked exact match ONLY when NOT validly registered in Primary (media OR init)
        if (hasRfcBlocked && (matchedAtOpen == null || matchedAtOpen.isRfcFallback)) {
            if (requestUrl.isNotEmpty() && !hasExactPrimaryValidAtUrlLocked(requestUrl, byteRange)) {
                lookupRfcBlockedExact(requestUrl, byteRange)?.let { return it }
            }
            if (resolvedUrl.isNotEmpty() &&
                resolvedUrl != requestUrl &&
                !hasExactPrimaryValidAtUrlLocked(resolvedUrl, byteRange)
            ) {
                lookupRfcBlockedExact(resolvedUrl, byteRange)?.let { return it }
            }
            if (matchedAtOpen != null &&
                matchedAtOpen.isRfcFallback &&
                !hasExactPrimaryValidAtUrlLocked(matchedAtOpen.url, matchedAtOpen.byteRange)
            ) {
                lookupRfcBlockedExact(matchedAtOpen.url, matchedAtOpen.byteRange)?.let { return it }
            }
        }

        // 3. Cross-host path+query blocked check ONLY when no exact valid registration exists
        val hasExactValid = hasExactPrimaryValid ||
            (requestUrl.isNotEmpty() && (
                lookupExactInMapLocked(registeredMediaSegmentsRfcFallback, requestUrl, byteRange) != null ||
                    lookupExactInMapLocked(registeredInitSegmentsRfcFallback, requestUrl, byteRange) != null
                )) ||
            (resolvedUrl.isNotEmpty() && resolvedUrl != requestUrl && (
                lookupExactInMapLocked(registeredMediaSegmentsRfcFallback, resolvedUrl, byteRange) != null ||
                    lookupExactInMapLocked(registeredInitSegmentsRfcFallback, resolvedUrl, byteRange) != null
                ))
        if (!hasExactValid &&
            (blockedUnresolvedInitPathQueries.isNotEmpty() || blockedUnverifiedDeltaPathQueries.isNotEmpty())
        ) {
            val probeUrls = arrayOf(requestUrl, resolvedUrl, matchedAtOpen?.url.orEmpty())
            val probeRanges = arrayOf(byteRange, byteRange, matchedAtOpen?.byteRange)
            for (i in probeUrls.indices) {
                val u = probeUrls[i]
                if (u.isEmpty()) continue
                val pq = extractPathAndQuery(u)
                if (pq.isEmpty()) continue
                val pqKey = TapResourceKey(pq, probeRanges[i])
                blockedUnresolvedInitPathQueries[pqKey]?.let { return it }
                blockedUnverifiedDeltaPathQueries[pqKey]?.let { return it }
            }
        }
        return null
    }

    private fun findMediaConflictDropReasonLocked(
        requestUrl: String,
        resolvedUrl: String,
        byteRange: HlsTapByteRange?,
        matchedAtOpen: RegisteredMediaSegment?,
        openStartPlaylistSeq: Long = -1L,
        captureToken: InFlightCaptureToken? = null,
        checkEvictionWatermark: Boolean = false
    ): String? {
        if (conflictingPrimaryMediaKeys.isNotEmpty()) {
            lookupExactInMapLocked(conflictingPrimaryMediaKeys, requestUrl, byteRange)?.let { return it }
            if (resolvedUrl.isNotEmpty() && resolvedUrl != requestUrl) {
                lookupExactInMapLocked(conflictingPrimaryMediaKeys, resolvedUrl, byteRange)?.let { return it }
            }
            if (matchedAtOpen != null && !matchedAtOpen.isRfcFallback) {
                lookupExactInMapLocked(conflictingPrimaryMediaKeys, matchedAtOpen.url, matchedAtOpen.byteRange)
                    ?.let { return it }
            }
        }
        if (conflictingRfcFallbackMediaKeys.isNotEmpty()) {
            val pinnedPrimary = matchedAtOpen != null && !matchedAtOpen.isRfcFallback
            if (!pinnedPrimary) {
                if (requestUrl.isNotEmpty() && !hasExactPrimaryValidAtUrlLocked(requestUrl, byteRange)) {
                    lookupExactInMapLocked(conflictingRfcFallbackMediaKeys, requestUrl, byteRange)?.let { return it }
                }
                if (resolvedUrl.isNotEmpty() &&
                    resolvedUrl != requestUrl &&
                    !hasExactPrimaryValidAtUrlLocked(resolvedUrl, byteRange)
                ) {
                    lookupExactInMapLocked(conflictingRfcFallbackMediaKeys, resolvedUrl, byteRange)?.let { return it }
                }
                if (matchedAtOpen != null &&
                    matchedAtOpen.isRfcFallback &&
                    !hasExactPrimaryValidAtUrlLocked(matchedAtOpen.url, matchedAtOpen.byteRange)
                ) {
                    lookupExactInMapLocked(conflictingRfcFallbackMediaKeys, matchedAtOpen.url, matchedAtOpen.byteRange)
                        ?.let { return it }
                }
            }
        }
        return findSupersededMediaConflictDropReasonLocked(
            requestUrl = requestUrl,
            resolvedUrl = resolvedUrl,
            byteRange = byteRange,
            matchedAtOpen = matchedAtOpen,
            openStartPlaylistSeq = openStartPlaylistSeq,
            captureToken = captureToken,
            checkEvictionWatermark = checkEvictionWatermark
        )
    }

    internal fun findInitConflictDropReason(
        requestUrl: String,
        resolvedUrl: String,
        byteRange: HlsTapByteRange?,
        matchedInit: RegisteredInitSegment? = null,
        matchedMedia: RegisteredMediaSegment? = null,
        openStartPlaylistSeq: Long = -1L
    ): String? {
        synchronized(lock) {
            return findInitConflictDropReasonLocked(
                requestUrl = requestUrl,
                resolvedUrl = resolvedUrl,
                byteRange = byteRange,
                matchedInit = matchedInit,
                matchedMedia = matchedMedia,
                openStartPlaylistSeq = openStartPlaylistSeq
            )
        }
    }

    private fun findInitConflictDropReasonLocked(
        requestUrl: String,
        resolvedUrl: String,
        byteRange: HlsTapByteRange?,
        matchedInit: RegisteredInitSegment?,
        matchedMedia: RegisteredMediaSegment? = null,
        openStartPlaylistSeq: Long = -1L,
        captureToken: InFlightCaptureToken? = null,
        checkEvictionWatermark: Boolean = false
    ): String? {
        if (conflictingPrimaryInitKeys.isNotEmpty()) {
            lookupExactInMapLocked(conflictingPrimaryInitKeys, requestUrl, byteRange)?.let { return it }
            if (resolvedUrl.isNotEmpty() && resolvedUrl != requestUrl) {
                lookupExactInMapLocked(conflictingPrimaryInitKeys, resolvedUrl, byteRange)?.let { return it }
            }
            if (matchedInit != null && !matchedInit.isRfcFallback) {
                lookupExactInMapLocked(conflictingPrimaryInitKeys, matchedInit.url, matchedInit.byteRange)
                    ?.let { return it }
            }
        }
        if (conflictingRfcFallbackInitKeys.isNotEmpty()) {
            val pinnedPrimary = (matchedInit != null && !matchedInit.isRfcFallback) ||
                (matchedMedia != null && !matchedMedia.isRfcFallback)
            if (!pinnedPrimary) {
                if (requestUrl.isNotEmpty() && !hasExactPrimaryValidAtUrlLocked(requestUrl, byteRange)) {
                    lookupExactInMapLocked(conflictingRfcFallbackInitKeys, requestUrl, byteRange)?.let { return it }
                }
                if (resolvedUrl.isNotEmpty() &&
                    resolvedUrl != requestUrl &&
                    !hasExactPrimaryValidAtUrlLocked(resolvedUrl, byteRange)
                ) {
                    lookupExactInMapLocked(conflictingRfcFallbackInitKeys, resolvedUrl, byteRange)?.let { return it }
                }
                if (matchedInit != null &&
                    matchedInit.isRfcFallback &&
                    !hasExactPrimaryValidAtUrlLocked(matchedInit.url, matchedInit.byteRange)
                ) {
                    lookupExactInMapLocked(conflictingRfcFallbackInitKeys, matchedInit.url, matchedInit.byteRange)
                        ?.let { return it }
                }
            }
        }
        return findSupersededInitConflictDropReasonLocked(
            requestUrl = requestUrl,
            resolvedUrl = resolvedUrl,
            byteRange = byteRange,
            matchedInit = matchedInit,
            matchedMedia = matchedMedia,
            openStartPlaylistSeq = openStartPlaylistSeq,
            captureToken = captureToken,
            checkEvictionWatermark = checkEvictionWatermark
        )
    }

    private fun computeEffectiveOpenStartSeq(
        openStartPlaylistSeq: Long,
        registeredAtPlaylistSeq: Long
    ): Long = when {
        openStartPlaylistSeq >= 0L && registeredAtPlaylistSeq > 0L ->
            minOf(openStartPlaylistSeq, registeredAtPlaylistSeq)
        openStartPlaylistSeq >= 0L -> openStartPlaylistSeq
        registeredAtPlaylistSeq > 0L -> registeredAtPlaylistSeq
        else -> -1L
    }

    private fun findSupersededConflictInMapLocked(
        map: Map<TapResourceKey, ConflictPlaylistSeqEntry>,
        url: String,
        byteRange: HlsTapByteRange?,
        effectiveOpenStartPlaylistSeq: Long
    ): String? {
        if (map.isEmpty() || url.isEmpty() || effectiveOpenStartPlaylistSeq < 0L) return null
        val entry = lookupExactInMapLocked(map, url, byteRange) ?: return null
        return if (entry.minValidOpenPlaylistSeq > 0L &&
            effectiveOpenStartPlaylistSeq < entry.minValidOpenPlaylistSeq
        ) {
            entry.reason
        } else {
            null
        }
    }

    private fun findSupersededInitConflictDropReasonLocked(
        requestUrl: String,
        resolvedUrl: String,
        byteRange: HlsTapByteRange?,
        matchedInit: RegisteredInitSegment?,
        matchedMedia: RegisteredMediaSegment? = null,
        openStartPlaylistSeq: Long = -1L,
        captureToken: InFlightCaptureToken? = null,
        checkEvictionWatermark: Boolean = false
    ): String? {
        val actualOpenSeq = when {
            captureToken != null && captureToken.openStartPlaylistSeq >= 0L -> captureToken.openStartPlaylistSeq
            openStartPlaylistSeq >= 0L -> openStartPlaylistSeq
            else -> -1L
        }
        val effectiveSeq = computeEffectiveOpenStartSeq(
            openStartPlaylistSeq = actualOpenSeq,
            registeredAtPlaylistSeq = matchedInit?.registeredAtPlaylistSeq ?: 0L
        )
        val pinnedPrimary = (matchedInit != null && !matchedInit.isRfcFallback) ||
            (matchedMedia != null && !matchedMedia.isRfcFallback)
        if (effectiveSeq >= 0L) {
            if (lastPrimaryConflictPlaylistSeq.isNotEmpty()) {
                findSupersededConflictInMapLocked(lastPrimaryConflictPlaylistSeq, requestUrl, byteRange, effectiveSeq)
                    ?.let { return it }
                if (resolvedUrl.isNotEmpty() && resolvedUrl != requestUrl) {
                    findSupersededConflictInMapLocked(lastPrimaryConflictPlaylistSeq, resolvedUrl, byteRange, effectiveSeq)
                        ?.let { return it }
                }
                if (matchedInit != null) {
                    findSupersededConflictInMapLocked(
                        lastPrimaryConflictPlaylistSeq,
                        matchedInit.url,
                        matchedInit.byteRange,
                        effectiveSeq
                    )?.let { return it }
                }
            }
            if (lastRfcConflictPlaylistSeq.isNotEmpty() && !pinnedPrimary) {
                if (requestUrl.isNotEmpty() &&
                    (matchedInit?.isRfcFallback == true || !hasExactPrimaryValidAtUrlLocked(requestUrl, byteRange))
                ) {
                    findSupersededConflictInMapLocked(lastRfcConflictPlaylistSeq, requestUrl, byteRange, effectiveSeq)
                        ?.let { return it }
                }
                if (resolvedUrl.isNotEmpty() &&
                    resolvedUrl != requestUrl &&
                    (matchedInit?.isRfcFallback == true || !hasExactPrimaryValidAtUrlLocked(resolvedUrl, byteRange))
                ) {
                    findSupersededConflictInMapLocked(lastRfcConflictPlaylistSeq, resolvedUrl, byteRange, effectiveSeq)
                        ?.let { return it }
                }
                if (matchedInit != null && matchedInit.isRfcFallback) {
                    findSupersededConflictInMapLocked(
                        lastRfcConflictPlaylistSeq,
                        matchedInit.url,
                        matchedInit.byteRange,
                        effectiveSeq
                    )?.let { return it }
                }
            }
        }
        if (checkEvictionWatermark &&
            actualOpenSeq >= 0L &&
            (captureToken == null || !captureToken.boundAndVerified)
        ) {
            if (matchedInit != null && matchedInit.isRfcFallback) {
                if (maxEvictedRfcConflictMinValidOpenSeq > 0L &&
                    actualOpenSeq < maxEvictedRfcConflictMinValidOpenSeq
                ) {
                    return lastEvictedRfcConflictReason
                }
                if (maxEvictedPrimaryConflictMinValidOpenSeq > 0L &&
                    actualOpenSeq < maxEvictedPrimaryConflictMinValidOpenSeq
                ) {
                    return lastEvictedPrimaryConflictReason
                }
            } else {
                if (maxEvictedPrimaryConflictMinValidOpenSeq > 0L &&
                    actualOpenSeq < maxEvictedPrimaryConflictMinValidOpenSeq
                ) {
                    return lastEvictedPrimaryConflictReason
                }
            }
        }
        val init = matchedInit ?: return null
        if (currentSourceScopeRevision > 0L) {
            if (!init.isRfcFallback) {
                val nowMedia = lookupExactInMapLocked(registeredMediaSegments, init.url, init.byteRange)
                    ?.takeIf { it.sourceScopeRevision == currentSourceScopeRevision }
                val nowInit = lookupExactInMapLocked(registeredInitSegments, init.url, init.byteRange)
                    ?.takeIf { it.sourceScopeRevision == currentSourceScopeRevision }
                if (nowMedia != null && nowInit == null) {
                    return DEFINE_ROLE_AMBIGUITY_DROP_REASON
                }
            } else {
                val nowMedia = lookupExactInMapLocked(registeredMediaSegmentsRfcFallback, init.url, init.byteRange)
                    ?.takeIf { it.sourceScopeRevision == currentSourceScopeRevision }
                val nowInit = lookupExactInMapLocked(registeredInitSegmentsRfcFallback, init.url, init.byteRange)
                    ?.takeIf { it.sourceScopeRevision == currentSourceScopeRevision }
                if (nowMedia != null && nowInit == null) {
                    return DEFINE_ROLE_AMBIGUITY_DROP_REASON
                }
            }
        }
        return null
    }

    private fun findSupersededMediaConflictDropReasonLocked(
        requestUrl: String,
        resolvedUrl: String,
        byteRange: HlsTapByteRange?,
        matchedAtOpen: RegisteredMediaSegment?,
        openStartPlaylistSeq: Long = -1L,
        captureToken: InFlightCaptureToken? = null,
        checkEvictionWatermark: Boolean = false
    ): String? {
        val actualOpenSeq = when {
            captureToken != null && captureToken.openStartPlaylistSeq >= 0L -> captureToken.openStartPlaylistSeq
            openStartPlaylistSeq >= 0L -> openStartPlaylistSeq
            else -> -1L
        }
        val effectiveSeq = computeEffectiveOpenStartSeq(
            openStartPlaylistSeq = actualOpenSeq,
            registeredAtPlaylistSeq = matchedAtOpen?.registeredAtPlaylistSeq ?: 0L
        )
        val pinnedPrimary = matchedAtOpen != null && !matchedAtOpen.isRfcFallback
        if (effectiveSeq >= 0L) {
            if (lastPrimaryConflictPlaylistSeq.isNotEmpty()) {
                findSupersededConflictInMapLocked(lastPrimaryConflictPlaylistSeq, requestUrl, byteRange, effectiveSeq)
                    ?.let { return it }
                if (resolvedUrl.isNotEmpty() && resolvedUrl != requestUrl) {
                    findSupersededConflictInMapLocked(lastPrimaryConflictPlaylistSeq, resolvedUrl, byteRange, effectiveSeq)
                        ?.let { return it }
                }
                if (matchedAtOpen != null) {
                    findSupersededConflictInMapLocked(
                        lastPrimaryConflictPlaylistSeq,
                        matchedAtOpen.url,
                        matchedAtOpen.byteRange,
                        effectiveSeq
                    )?.let { return it }
                }
            }
            if (lastRfcConflictPlaylistSeq.isNotEmpty() && !pinnedPrimary) {
                if (requestUrl.isNotEmpty() &&
                    (matchedAtOpen?.isRfcFallback == true || !hasExactPrimaryValidAtUrlLocked(requestUrl, byteRange))
                ) {
                    findSupersededConflictInMapLocked(lastRfcConflictPlaylistSeq, requestUrl, byteRange, effectiveSeq)
                        ?.let { return it }
                }
                if (resolvedUrl.isNotEmpty() &&
                    resolvedUrl != requestUrl &&
                    (matchedAtOpen?.isRfcFallback == true || !hasExactPrimaryValidAtUrlLocked(resolvedUrl, byteRange))
                ) {
                    findSupersededConflictInMapLocked(lastRfcConflictPlaylistSeq, resolvedUrl, byteRange, effectiveSeq)
                        ?.let { return it }
                }
                if (matchedAtOpen != null && matchedAtOpen.isRfcFallback) {
                    findSupersededConflictInMapLocked(
                        lastRfcConflictPlaylistSeq,
                        matchedAtOpen.url,
                        matchedAtOpen.byteRange,
                        effectiveSeq
                    )?.let { return it }
                }
            }
        }
        if (checkEvictionWatermark &&
            actualOpenSeq >= 0L &&
            (captureToken == null || !captureToken.boundAndVerified)
        ) {
            if (matchedAtOpen != null && matchedAtOpen.isRfcFallback) {
                if (maxEvictedRfcConflictMinValidOpenSeq > 0L &&
                    actualOpenSeq < maxEvictedRfcConflictMinValidOpenSeq
                ) {
                    return lastEvictedRfcConflictReason
                }
                if (maxEvictedPrimaryConflictMinValidOpenSeq > 0L &&
                    actualOpenSeq < maxEvictedPrimaryConflictMinValidOpenSeq
                ) {
                    return lastEvictedPrimaryConflictReason
                }
            } else {
                if (maxEvictedPrimaryConflictMinValidOpenSeq > 0L &&
                    actualOpenSeq < maxEvictedPrimaryConflictMinValidOpenSeq
                ) {
                    return lastEvictedPrimaryConflictReason
                }
            }
        }
        val media = matchedAtOpen ?: return null
        if (currentSourceScopeRevision > 0L) {
            if (!media.isRfcFallback) {
                val nowInit = lookupExactInMapLocked(registeredInitSegments, media.url, media.byteRange)
                    ?.takeIf { it.sourceScopeRevision == currentSourceScopeRevision }
                val nowMedia = lookupExactInMapLocked(registeredMediaSegments, media.url, media.byteRange)
                    ?.takeIf { it.sourceScopeRevision == currentSourceScopeRevision }
                if (nowInit != null && nowMedia == null) {
                    return DEFINE_ROLE_AMBIGUITY_DROP_REASON
                }
            } else {
                val nowInit = lookupExactInMapLocked(registeredInitSegmentsRfcFallback, media.url, media.byteRange)
                    ?.takeIf { it.sourceScopeRevision == currentSourceScopeRevision }
                val nowMedia = lookupExactInMapLocked(registeredMediaSegmentsRfcFallback, media.url, media.byteRange)
                    ?.takeIf { it.sourceScopeRevision == currentSourceScopeRevision }
                if (nowInit != null && nowMedia == null) {
                    return DEFINE_ROLE_AMBIGUITY_DROP_REASON
                }
            }
        }
        return null
    }

    private fun recordPrimaryConflictHistoryAndTaintLocked(
        keys: Collection<TapResourceKey>,
        minValidOpenPlaylistSeq: Long,
        reason: String,
        scopeRevision: Long
    ) {
        if (keys.isEmpty()) return
        val normKeys = HashSet<TapResourceKey>(keys.size * 2)
        for (rawKey in keys) {
            if (rawKey.url.isEmpty()) continue
            val normKey = TapResourceKey(normalizeUrl(rawKey.url), rawKey.byteRange)
            normKeys.add(normKey)
            val prevRaw = lastPrimaryConflictPlaylistSeq[rawKey]
            val effRawMinValid = maxOf(prevRaw?.minValidOpenPlaylistSeq ?: 0L, minValidOpenPlaylistSeq)
            lastPrimaryConflictPlaylistSeq[rawKey] = ConflictPlaylistSeqEntry(
                minValidOpenPlaylistSeq = effRawMinValid,
                reason = reason
            )
            if (normKey != rawKey) {
                val prevNorm = lastPrimaryConflictPlaylistSeq[normKey]
                val effNormMinValid = maxOf(prevNorm?.minValidOpenPlaylistSeq ?: 0L, minValidOpenPlaylistSeq)
                lastPrimaryConflictPlaylistSeq[normKey] = ConflictPlaylistSeqEntry(
                    minValidOpenPlaylistSeq = effNormMinValid,
                    reason = reason
                )
            }
        }
        taintActiveInFlightCapturesLocked(
            conflictNormKeys = normKeys,
            minValidOpenPlaylistSeq = minValidOpenPlaylistSeq,
            reason = reason,
            scopeRevision = scopeRevision,
            isRfcFallback = false
        )
    }

    private fun recordRfcConflictHistoryAndTaintLocked(
        keys: Collection<TapResourceKey>,
        minValidOpenPlaylistSeq: Long,
        reason: String,
        scopeRevision: Long
    ) {
        if (keys.isEmpty()) return
        val normKeys = HashSet<TapResourceKey>(keys.size * 2)
        for (rawKey in keys) {
            if (rawKey.url.isEmpty()) continue
            val normKey = TapResourceKey(normalizeUrl(rawKey.url), rawKey.byteRange)
            normKeys.add(normKey)
            val prevRaw = lastRfcConflictPlaylistSeq[rawKey]
            val effRawMinValid = maxOf(prevRaw?.minValidOpenPlaylistSeq ?: 0L, minValidOpenPlaylistSeq)
            lastRfcConflictPlaylistSeq[rawKey] = ConflictPlaylistSeqEntry(
                minValidOpenPlaylistSeq = effRawMinValid,
                reason = reason
            )
            if (normKey != rawKey) {
                val prevNorm = lastRfcConflictPlaylistSeq[normKey]
                val effNormMinValid = maxOf(prevNorm?.minValidOpenPlaylistSeq ?: 0L, minValidOpenPlaylistSeq)
                lastRfcConflictPlaylistSeq[normKey] = ConflictPlaylistSeqEntry(
                    minValidOpenPlaylistSeq = effNormMinValid,
                    reason = reason
                )
            }
        }
        taintActiveInFlightCapturesLocked(
            conflictNormKeys = normKeys,
            minValidOpenPlaylistSeq = minValidOpenPlaylistSeq,
            reason = reason,
            scopeRevision = scopeRevision,
            isRfcFallback = true
        )
    }

    private fun taintActiveInFlightCapturesLocked(
        conflictNormKeys: Set<TapResourceKey>,
        minValidOpenPlaylistSeq: Long,
        reason: String,
        scopeRevision: Long,
        isRfcFallback: Boolean
    ) {
        if (activeInFlightCaptures.isEmpty() || conflictNormKeys.isEmpty()) return
        fun matchesKey(url: String, byteRange: HlsTapByteRange?): Boolean {
            if (url.isEmpty()) return false
            if (TapResourceKey(url, byteRange) in conflictNormKeys) return true
            val norm = normalizeUrl(url)
            return norm != url && TapResourceKey(norm, byteRange) in conflictNormKeys
        }
        for (token in activeInFlightCaptures) {
            if (token.invalidatedDropReason != null) continue
            if (token.sourceGeneration != currentSourceGeneration) continue
            if (scopeRevision > 0L &&
                token.openStartScopeRevision > 0L &&
                token.openStartScopeRevision != scopeRevision
            ) {
                continue
            }
            if (token.openStartPlaylistSeq >= minValidOpenPlaylistSeq) continue
            val matched = if (!isRfcFallback) {
                matchesKey(token.boundKeyUrl, token.boundByteRange) ||
                    matchesKey(token.requestUrl, token.requestByteRange) ||
                    matchesKey(token.resolvedUrl, token.boundByteRange) ||
                    matchesKey(token.resolvedUrl, token.requestByteRange) ||
                    matchesKey(token.boundInitUrl, token.boundInitByteRange)
            } else {
                val tokenUsesRfcOrUnbound =
                    token.boundRole == InFlightCaptureToken.BoundCaptureRole.UNBOUND ||
                        token.boundIsRfcFallback
                val directMatch = tokenUsesRfcOrUnbound && (
                    matchesKey(token.boundKeyUrl, token.boundByteRange) ||
                        matchesKey(token.requestUrl, token.requestByteRange) ||
                        matchesKey(token.resolvedUrl, token.boundByteRange) ||
                        matchesKey(token.resolvedUrl, token.requestByteRange)
                    )
                val initMatch = token.boundInitUrl.isNotEmpty() &&
                    token.boundInitIsRfcFallback &&
                    matchesKey(token.boundInitUrl, token.boundInitByteRange)
                directMatch || initMatch
            }
            if (matched) {
                token.invalidatedDropReason = reason
            }
        }
    }

    private fun findInitConflictDropReasonForEntryLocked(init: RegisteredInitSegment): String? {
        lookupExactInMapLocked(conflictingPrimaryInitKeys, init.url, init.byteRange)?.let { return it }
        lookupExactInMapLocked(conflictingPrimaryMediaKeys, init.url, init.byteRange)?.let { return it }
        findSupersededInitConflictDropReasonLocked(
            requestUrl = init.url,
            resolvedUrl = init.url,
            byteRange = init.byteRange,
            matchedInit = init,
            openStartPlaylistSeq = init.registeredAtPlaylistSeq,
            captureToken = null,
            checkEvictionWatermark = false
        )?.let { return it }
        return if (init.isRfcFallback) {
            lookupExactInMapLocked(conflictingRfcFallbackInitKeys, init.url, init.byteRange)
                ?: lookupExactInMapLocked(conflictingRfcFallbackMediaKeys, init.url, init.byteRange)
        } else {
            null
        }
    }

    private fun exactMatchesUrlAndRange(
        segmentUrl: String,
        segmentByteRange: HlsTapByteRange?,
        requestUrl: String,
        resolvedUrl: String,
        byteRange: HlsTapByteRange?
    ): Boolean {
        if (segmentByteRange != byteRange) return false
        val normSeg = normalizeUrl(segmentUrl)
        if (requestUrl.isNotEmpty()) {
            if (segmentUrl == requestUrl || normSeg == requestUrl) return true
            val normReq = normalizeUrl(requestUrl)
            if (segmentUrl == normReq || normSeg == normReq) return true
        }
        if (resolvedUrl.isNotEmpty() && resolvedUrl != requestUrl) {
            if (segmentUrl == resolvedUrl || normSeg == resolvedUrl) return true
            val normRes = normalizeUrl(resolvedUrl)
            if (segmentUrl == normRes || normSeg == normRes) return true
        }
        return false
    }

    internal fun unresolvedScopeDropReasonOrNull(): String? = when {
        currentScopeHasUnresolvedInitMap && currentScopeHasUnresolvedPlaylistVariables ->
            UNRESOLVED_INIT_MAP_DEFINE_DROP_REASON
        currentScopeHasUnresolvedInitMap ->
            UNRESOLVED_INIT_MAP_DROP_REASON
        currentScopeHasUnverifiedDeltaSkip ->
            UNVERIFIED_DELTA_SKIP_DROP_REASON
        currentScopeHasUnresolvedPlaylistVariables ->
            UNRESOLVED_PLAYLIST_VARIABLE_DROP_REASON
        currentScopeUsesDefineVariables ->
            DEFINE_SEGMENT_MISMATCH_DROP_REASON
        else -> null
    }

    private fun selectPreviousMediaPlaylistForSameVariantLocked(
        requestUrl: String,
        resolvedUrl: String,
        candidateScopeKey: String,
        candidateVariantForms: Set<String>
    ): HlsPlaylistParser.HlsParsedPlaylist.Media? {
        val prev = lastTrustedDeltaHistoryPlaylist ?: return null
        if (candidateScopeKey.isEmpty() || candidateScopeKey != lastTrustedDeltaHistoryScopeKey) return null
        if (classifyMasterPlaylistLocked(requestUrl, resolvedUrl).isExternalAudio) return null
        val isSameActiveVariant = activeVideoVariantUrls.isNotEmpty() &&
            activeVideoVariantUrls.any { it in candidateVariantForms }
        return if (isSameActiveVariant) prev else null
    }

    fun onExternalAudioResourceOpened(
        sourceGeneration: Long,
        requestUrl: String = "",
        resolvedUrl: String = "",
        openedAtScopeRevision: Long = 0L,
        playlistOpenOrder: Long = 0L,
        byteRange: HlsTapByteRange? = null,
        openedAtMasterGeneration: Long = 0L,
        openedWhileActiveVideoUsedAudio: Boolean? = null
    ) {
        if (sourceGeneration != currentSourceGeneration) return
        var notifyReg: ListenerRegistration? = null
        var notifyUsesInitMap = false
        var dispatchMinScopeRevision = 0L
        synchronized(lock) {
            if (sourceGeneration != currentSourceGeneration) return
            val resourceUrls = collectUrlForms(requestUrl, resolvedUrl)
            val owningPlaylists = findOwningAudioPlaylistsLocked(resourceUrls, byteRange)
            val audioPlaylistForms = if (byteRange == null) {
                resolveMatchedExternalAudioPlaylistFormsLocked(requestUrl, resolvedUrl)
            } else {
                emptySet()
            }
            val audioCheckForms = when {
                owningPlaylists.isEmpty() -> audioPlaylistForms
                audioPlaylistForms.isEmpty() -> owningPlaylists
                else -> LinkedHashSet<String>(audioPlaylistForms.size + owningPlaylists.size).apply {
                    addAll(audioPlaylistForms)
                    addAll(owningPlaylists)
                }
            }
            if (isStaleMasterGenerationLocked(openedAtMasterGeneration, playlistOpenOrder, audioCheckForms) ||
                isStaleExternalAudioAcrossVideoSwitchLocked(
                    openedAtScopeRevision = openedAtScopeRevision,
                    playlistOpenOrder = playlistOpenOrder,
                    audioPlaylistForms = audioCheckForms,
                    openedWhileActiveVideoUsedAudio = openedWhileActiveVideoUsedAudio
                )
            ) {
                return
            }
            // External audio resources MUST NEVER advance video selection or refresh order.
            if (audioPlaylistForms.isNotEmpty()) {
                rememberObservedExternalAudioLocked(
                    forms = audioPlaylistForms,
                    openOrder = playlistOpenOrder,
                    preserveAcrossCurrentVideoSwitch = true
                )
            }
            if (owningPlaylists.isNotEmpty()) {
                rememberObservedExternalAudioLocked(
                    forms = owningPlaylists,
                    openOrder = playlistOpenOrder,
                    preserveAcrossCurrentVideoSwitch = true
                )
            }
            val shouldFlag = shouldFlagIncompatibleExternalAudioLocked(
                audioResourceUrls = audioPlaylistForms,
                owningAudioPlaylistUrls = owningPlaylists,
                openedAtScopeRevision = openedAtScopeRevision,
                playlistOpenOrder = playlistOpenOrder
            )
            if (shouldFlag && !hasIncompatibleExternalAudio) {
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
                hasIncompatibleExternalAudio = true,
                sourceScopeRevision = dispatchMinScopeRevision
            )
        }
    }

    private fun isExternalAudioResourceLocked(
        requestUrl: String,
        resolvedUrl: String,
        byteRange: HlsTapByteRange? = null
    ): Boolean {
        if (externalAudioUrls.isEmpty() &&
            rfcFallbackExternalAudioUrls.isEmpty() &&
            externalAudioSegmentOwners.isEmpty()
        ) {
            return false
        }
        // External audio playlists are never byte-ranged; only match when byteRange == null.
        if (byteRange == null &&
            resolveMatchedExternalAudioPlaylistFormsLocked(requestUrl, resolvedUrl).isNotEmpty()
        ) {
            return true
        }
        if (matchesExternalAudioSegmentLocked(requestUrl, resolvedUrl, byteRange)) return true
        return false
    }

    fun onPlaylistLoaded(
        sourceGeneration: Long,
        requestUrl: String,
        resolvedUrl: String,
        rawText: String,
        openedAtScopeRevision: Long = 0L,
        playlistOpenOrder: Long = 0L,
        openedAtMasterGeneration: Long = 0L,
        openedAsRefreshForActiveVariant: Boolean = false,
        openedAtVideoSelectionOrder: Long = 0L,
        openedWhileActiveVideoUsedAudio: Boolean? = null
    ) {
        if (sourceGeneration != currentSourceGeneration) return
        val cleanedText = rawText.removePrefix("\uFEFF").trim()
        if (cleanedText.isEmpty()) return

        val baseUrl = resolvedUrl.ifEmpty { requestUrl }
        val candidateScopeKey = buildTapSourceScopeKey(sourceGeneration, baseUrl)
        val candidateVariantForms = collectPrimaryPlaylistUrlForms(requestUrl, resolvedUrl)
        val mayNeedDeltaHistory = cleanedText.contains("#EXT-X-SKIP", ignoreCase = true)

        val inheritedVariablesSnapshot: Map<String, String>
        val inheritedMedia3VariablesSnapshot: Map<String, String>
        val capturedVarsVersion: Long
        val previousMediaSnapshot: HlsPlaylistParser.HlsParsedPlaylist.Media?
        val capturedPrevMediaVersion: Long
        synchronized(lock) {
            if (sourceGeneration != currentSourceGeneration) return
            capturedVarsVersion = masterDefinedVariablesVersion
            inheritedVariablesSnapshot = if (masterDefinedVariables.isEmpty()) {
                emptyMap()
            } else {
                HashMap(masterDefinedVariables)
            }
            inheritedMedia3VariablesSnapshot = if (masterMedia3DefinedVariables.isEmpty()) {
                emptyMap()
            } else {
                HashMap(masterMedia3DefinedVariables)
            }
            capturedPrevMediaVersion = lastTrustedDeltaHistoryPlaylistVersion
            previousMediaSnapshot = if (mayNeedDeltaHistory) {
                selectPreviousMediaPlaylistForSameVariantLocked(
                    requestUrl = requestUrl,
                    resolvedUrl = resolvedUrl,
                    candidateScopeKey = candidateScopeKey,
                    candidateVariantForms = candidateVariantForms
                )
            } else {
                null
            }
        }

        var parsedPlaylist = runCatching {
            HlsPlaylistParser.parse(
                playlistText = cleanedText,
                baseUrl = baseUrl,
                inheritedVariables = inheritedVariablesSnapshot,
                previousMediaPlaylist = previousMediaSnapshot,
                inheritedMedia3Variables = inheritedMedia3VariablesSnapshot
            )
        }.getOrNull() ?: return

        var notifyReg: ListenerRegistration? = null
        var notifyPlaylistFormatResolved = false
        var notifyUsesInitMap = false
        var notifyIncompatibleAudio = false
        var notifyPartSpecs: List<HlsPublishedSegmentPartSpec> = emptyList()
        var notifyScopeKey = ""
        var notifyScopeRevision = 0L
        var notifyScopeChanged = false
        var notifyDropReason: String? = null
        var notifyInitRevocations: List<PendingInitRevocation> = emptyList()
        var dispatchMinScopeRevision = 0L

        synchronized(lock) {
            if (sourceGeneration != currentSourceGeneration) return
            if (parsedPlaylist is HlsPlaylistParser.HlsParsedPlaylist.Media) {
                val varsChanged = capturedVarsVersion != masterDefinedVariablesVersion &&
                    cleanedText.contains("IMPORT", ignoreCase = true)
                val prevMediaNow = if (mayNeedDeltaHistory) {
                    selectPreviousMediaPlaylistForSameVariantLocked(
                        requestUrl = requestUrl,
                        resolvedUrl = resolvedUrl,
                        candidateScopeKey = candidateScopeKey,
                        candidateVariantForms = candidateVariantForms
                    )
                } else {
                    null
                }
                val prevMediaChanged = mayNeedDeltaHistory &&
                    (capturedPrevMediaVersion != lastTrustedDeltaHistoryPlaylistVersion ||
                        prevMediaNow !== previousMediaSnapshot)
                if (varsChanged || prevMediaChanged) {
                    parsedPlaylist = runCatching {
                        HlsPlaylistParser.parse(
                            playlistText = cleanedText,
                            baseUrl = baseUrl,
                            inheritedVariables = masterDefinedVariables,
                            previousMediaPlaylist = prevMediaNow,
                            inheritedMedia3Variables = masterMedia3DefinedVariables
                        )
                    }.getOrNull() ?: return
                }
            }
            when (val parsed = parsedPlaylist) {
                is HlsPlaylistParser.HlsParsedPlaylist.Master -> {
                    // Master playlists NEVER advance lastAcceptedVideoSelectionOpenOrder or
                    // lastAcceptedSameVariantRefreshOrderByScope.
                    if (playlistOpenOrder > 0L) {
                        if (playlistOpenOrder < lastAcceptedMasterPlaylistOpenOrder) {
                            return
                        }
                    } else if (openedAtScopeRevision > 0L && openedAtScopeRevision < currentSourceScopeRevision) {
                        return
                    }
                    val nonAudioVariants = parsed.variants.filterNot { it.isAudioOnly }
                    val parsedDemuxedOnly = when {
                        nonAudioVariants.isNotEmpty() ->
                            nonAudioVariants.all { parsed.hasMedia3ExternalDemuxedAudioFor(it) }
                        parsed.variants.isNotEmpty() -> false
                        else -> parsed.effectiveMedia3ExternalAudioUrls().isNotEmpty()
                    }
                    // Primary Media3 Master tables (strictly keyed by variant.media3CompatUrl ?: variant.url
                    // and Media3 audio URLs so RFC aliases NEVER shadow distinct literal variants).
                    val parsedVariantAudio = LinkedHashMap<String, MutableSet<String>>()
                    val parsedVariantAudioGroups = LinkedHashMap<String, String>()
                    val parsedDemuxedVariants = LinkedHashSet<String>()
                    val parsedMuxedOrMixedVariants = LinkedHashSet<String>()
                    for (variant in parsed.variants) {
                        if (variant.isAudioOnly) continue
                        val primaryVariantUrl = variant.media3CompatUrl ?: variant.url
                        val forms = collectPlaylistUrlForms(primaryVariantUrl, "")
                        val extAudioForms = LinkedHashSet<String>()
                        for (audioUrl in parsed.media3ExternalAudioUrlsFor(variant)) {
                            extAudioForms.addAll(collectPlaylistUrlForms(audioUrl, ""))
                        }
                        val audioGroupId = (variant.media3AudioGroupId ?: variant.audioGroupId)
                            ?.takeIf { it.isNotEmpty() }
                        for (variantForm in forms) {
                            parsedVariantAudio.getOrPut(variantForm) { LinkedHashSet() }.addAll(extAudioForms)
                            if (audioGroupId != null) {
                                parsedVariantAudioGroups[variantForm] = audioGroupId
                            }
                        }
                        if (parsed.hasMedia3ExternalDemuxedAudioFor(variant)) {
                            parsedDemuxedVariants.addAll(forms)
                        } else {
                            parsedMuxedOrMixedVariants.addAll(forms)
                        }
                    }
                    val parsedExternalAudioForms = LinkedHashSet<String>()
                    for (audioUrl in parsed.effectiveMedia3ExternalAudioUrls()) {
                        parsedExternalAudioForms.addAll(collectPlaylistUrlForms(audioUrl, ""))
                    }
                    val newMasterVideoForms = LinkedHashSet<String>(
                        parsedMuxedOrMixedVariants.size + parsedDemuxedVariants.size
                    ).apply {
                        addAll(parsedMuxedOrMixedVariants)
                        addAll(parsedDemuxedVariants)
                    }

                    // Secondary RFC fallback Master tables (ONLY for entries where media3CompatUrl != url,
                    // strictly excluding any URL declared in Primary Media3 Master tables).
                    val parsedRfcVariantAudio = LinkedHashMap<String, MutableSet<String>>()
                    val parsedRfcVariantAudioGroups = LinkedHashMap<String, String>()
                    val parsedRfcDemuxedVariants = LinkedHashSet<String>()
                    val parsedRfcMuxedOrMixedVariants = LinkedHashSet<String>()
                    for (variant in parsed.variants) {
                        if (variant.isAudioOnly) continue
                        val compatUrl = variant.media3CompatUrl
                        if (compatUrl == null || compatUrl == variant.url) continue
                        val rfcForms = collectPlaylistUrlForms(variant.url, "")
                            .filterNot { it in newMasterVideoForms || it in parsedExternalAudioForms }
                        if (rfcForms.isEmpty()) continue
                        val rfcExtAudioForms = LinkedHashSet<String>()
                        for (audioUrl in parsed.rfcExternalAudioUrlsFor(variant)) {
                            rfcExtAudioForms.addAll(collectPlaylistUrlForms(audioUrl, ""))
                        }
                        val audioGroupId = variant.audioGroupId?.takeIf { it.isNotEmpty() }
                        for (variantForm in rfcForms) {
                            parsedRfcVariantAudio.getOrPut(variantForm) { LinkedHashSet() }.addAll(rfcExtAudioForms)
                            if (audioGroupId != null) {
                                parsedRfcVariantAudioGroups[variantForm] = audioGroupId
                            }
                        }
                        if (parsed.hasRfcExternalDemuxedAudioFor(variant)) {
                            parsedRfcDemuxedVariants.addAll(rfcForms)
                        } else {
                            parsedRfcMuxedOrMixedVariants.addAll(rfcForms)
                        }
                    }
                    val parsedRfcVideoForms = LinkedHashSet<String>(
                        parsedRfcMuxedOrMixedVariants.size + parsedRfcDemuxedVariants.size
                    ).apply {
                        addAll(parsedRfcMuxedOrMixedVariants)
                        addAll(parsedRfcDemuxedVariants)
                    }
                    val parsedRfcExternalAudioForms = LinkedHashSet<String>()
                    for (audioUrl in parsed.effectiveRfcExternalAudioUrls()) {
                        for (form in collectPlaylistUrlForms(audioUrl, "")) {
                            if (form !in newMasterVideoForms &&
                                form !in parsedExternalAudioForms &&
                                form !in parsedRfcVideoForms
                            ) {
                                parsedRfcExternalAudioForms.add(form)
                            }
                        }
                    }

                    val activeVideoInThisMaster = activeVideoVariantUrls.isNotEmpty() && activeVideoVariantUrls.any {
                        parsedVariantAudio.containsKey(it) || parsedRfcVariantAudio.containsKey(it)
                    }
                    if (activeVideoVariantUrls.isNotEmpty() && parsedDemuxedOnly && !activeVideoInThisMaster) {
                        if (playlistOpenOrder == 0L || playlistOpenOrder < lastAcceptedVideoSelectionOpenOrder) {
                            return
                        }
                    }
                    val newTopology = buildMasterTopologySnapshot(parsed, parsedDemuxedOnly)
                    val oldTopology = lastAcceptedMasterTopology
                    val masterIdentityUrl = requestUrl.ifBlank { baseUrl }
                    val masterScopeUrl = HlsPlaylistParser.normalizePlaylistScopeUrl(masterIdentityUrl)
                    val isDifferentMaster = lastAcceptedMasterScopeUrl.isNotEmpty() &&
                        masterScopeUrl.isNotEmpty() &&
                        lastAcceptedMasterScopeUrl != masterScopeUrl
                    val topologyChanged = oldTopology != null && oldTopology != newTopology
                    val existingTopologyMutated = topologyChanged &&
                        hasExistingMasterTopologyMutated(oldTopology, newTopology)

                    // Compute per-active-variant impact BEFORE replacing variant/audio maps.
                    val oldActiveWasDemuxed = activeVideoVariantUrls.any {
                        demuxedVariantUrls.containsKey(it) || rfcFallbackDemuxedVariantUrls.containsKey(it)
                    }
                    val oldActiveAssocScopeUrls = activeVideoVariantUrls
                        .firstNotNullOfOrNull {
                            variantAssociatedAudioUrls[it] ?: rfcFallbackVariantAssociatedAudioUrls[it]
                        }
                        ?.mapTo(HashSet()) { normalizeMasterTopologyUrl(it) }
                    val oldActiveAudioGroupId = findAudioGroupIdForActiveVideoLocked()
                    val newActiveIsDemuxed = activeVideoVariantUrls.any {
                        it in parsedDemuxedVariants || it in parsedRfcDemuxedVariants
                    }
                    val newActiveAssocForms = activeVideoVariantUrls
                        .firstNotNullOfOrNull {
                            parsedVariantAudio[it] ?: parsedRfcVariantAudio[it]
                        }
                        ?.toSet()
                    val newActiveAssocScopeUrls = newActiveAssocForms
                        ?.mapTo(HashSet()) { normalizeMasterTopologyUrl(it) }
                    val newActiveAudioGroupId = activeVideoVariantUrls
                        .firstNotNullOfOrNull {
                            parsedVariantAudioGroups[it] ?: parsedRfcVariantAudioGroups[it]
                        }
                    val demotedActiveVideoToAudio = activeVideoVariantUrls.any {
                        it in parsedExternalAudioForms || it in parsedRfcExternalAudioForms
                    }
                    val activeVariantAudioUnchanged = activeVideoVariantUrls.isNotEmpty() &&
                        !demotedActiveVideoToAudio &&
                        activeVideoInThisMaster &&
                        oldActiveWasDemuxed == newActiveIsDemuxed &&
                        oldActiveAssocScopeUrls == newActiveAssocScopeUrls &&
                        oldActiveAudioGroupId == newActiveAudioGroupId

                    val advanceMasterGen = isDifferentMaster || existingTopologyMutated
                    lastAcceptedMasterTopology = newTopology
                    masterDefinedVariables.clear()
                    if (parsed.definedVariables.isNotEmpty()) {
                        masterDefinedVariables.putAll(parsed.definedVariables)
                    }
                    masterMedia3DefinedVariables.clear()
                    if (parsed.media3DefinedVariables.isNotEmpty()) {
                        masterMedia3DefinedVariables.putAll(parsed.media3DefinedVariables)
                    }
                    masterDefinedVariablesVersion += 1L
                    if (currentMasterGeneration == 0L) {
                        currentMasterGeneration = 1L
                    } else if (advanceMasterGen) {
                        currentMasterGeneration += 1L
                    }
                    if (playlistOpenOrder > 0L) {
                        lastAcceptedMasterPlaylistOpenOrder = playlistOpenOrder
                    }
                    if (isDifferentMaster) {
                        if (playlistOpenOrder > 0L) {
                            lastMasterSwitchOpenOrder = playlistOpenOrder
                        }
                        lastMasterSwitchGeneration = currentMasterGeneration
                    } else if (topologyChanged) {
                        recordChangedVariantInvalidationsLocked(
                            oldTopology = oldTopology,
                            newTopology = newTopology,
                            invalidationOrder = playlistOpenOrder,
                            invalidationMasterGen = currentMasterGeneration
                        )
                    }
                    if (masterScopeUrl.isNotEmpty()) {
                        lastAcceptedMasterScopeUrl = masterScopeUrl
                    }
                    masterHasNoMuxedVariants = parsedDemuxedOnly
                    if (isDifferentMaster) {
                        variantAssociatedAudioUrls.clear()
                        variantAudioGroupIds.clear()
                        demuxedVariantUrls.clear()
                        rfcFallbackVariantAssociatedAudioUrls.clear()
                        rfcFallbackVariantAudioGroupIds.clear()
                        rfcFallbackDemuxedVariantUrls.clear()
                        rfcFallbackExternalAudioUrls.clear()
                        observedExternalAudioPlaylists.clear()
                        variantInvalidatedAtOrderByScopeUrl.clear()
                        audioInvalidatedAtOrderByScopeUrl.clear()
                        audioInvalidatedAtMasterGenByScopeUrl.clear()
                        lastSwitchedAwayFromAudioOpenOrderByScopeUrl.clear()
                        previousActiveVideoAssociatedAudioUrls.clear()
                        previousActiveVideoAudioGroupId = null
                        lastVideoVariantSwitchOpenOrder = 0L
                        previousVideoVariantSwitchOpenOrder = 0L
                        previousVideoVariantSwitchScopeRevision = 0L
                        videoVariantCommitEpoch = 0L
                        lastAcceptedSameVariantRefreshOrderByScope.clear()
                        activeVideoVariantUrls.retainAll {
                            parsedVariantAudio.containsKey(it) || parsedRfcVariantAudio.containsKey(it)
                        }
                        if (demotedActiveVideoToAudio) {
                            nextSourceScopeRevision += 1L
                            currentSourceScopeRevision = nextSourceScopeRevision
                            currentSourceScopeKey = ""
                            publishedSegmentPartSpecs.clear()
                            clearMediaSegmentsLocked()
                            latestInitMap = null
                            currentScopeHasRegisteredMedia = false
                            currentScopeHasUnresolvedPlaylistVariables = false
                            currentScopeHasUnresolvedInitMap = false
                            currentScopeHasUnverifiedDeltaSkip = false
                            currentScopeUsesDefineVariables = false
                            lastTrustedDeltaHistoryPlaylist = null
                            lastTrustedDeltaHistoryScopeKey = ""
                            lastTrustedDeltaHistoryPlaylistVersion += 1L
                        }
                    } else if (topologyChanged) {
                        variantAssociatedAudioUrls.clear()
                        variantAudioGroupIds.clear()
                        demuxedVariantUrls.clear()
                        rfcFallbackVariantAssociatedAudioUrls.clear()
                        rfcFallbackVariantAudioGroupIds.clear()
                        rfcFallbackDemuxedVariantUrls.clear()
                        rfcFallbackExternalAudioUrls.clear()
                        activeVideoVariantUrls.retainAll {
                            parsedVariantAudio.containsKey(it) || parsedRfcVariantAudio.containsKey(it)
                        }
                        if (demotedActiveVideoToAudio) {
                            observedExternalAudioPlaylists.clear()
                            lastSwitchedAwayFromAudioOpenOrderByScopeUrl.clear()
                            previousActiveVideoAssociatedAudioUrls.clear()
                            previousActiveVideoAudioGroupId = null
                            lastVideoVariantSwitchOpenOrder = 0L
                            previousVideoVariantSwitchOpenOrder = 0L
                            previousVideoVariantSwitchScopeRevision = 0L
                            videoVariantCommitEpoch = 0L
                            lastAcceptedSameVariantRefreshOrderByScope.clear()
                            nextSourceScopeRevision += 1L
                            currentSourceScopeRevision = nextSourceScopeRevision
                            currentSourceScopeKey = ""
                            publishedSegmentPartSpecs.clear()
                            clearMediaSegmentsLocked()
                            latestInitMap = null
                            currentScopeHasRegisteredMedia = false
                            currentScopeHasUnresolvedPlaylistVariables = false
                            currentScopeHasUnresolvedInitMap = false
                            currentScopeHasUnverifiedDeltaSkip = false
                            currentScopeUsesDefineVariables = false
                            lastTrustedDeltaHistoryPlaylist = null
                            lastTrustedDeltaHistoryScopeKey = ""
                            lastTrustedDeltaHistoryPlaylistVersion += 1L
                        } else {
                            val updatedEntries = LinkedHashMap<String, ObservedExternalAudio>(
                                observedExternalAudioPlaylists.size
                            )
                            val iter = observedExternalAudioPlaylists.entries.iterator()
                            while (iter.hasNext()) {
                                val (audioForm, obs) = iter.next()
                                val audioScope = normalizeMasterTopologyUrl(audioForm)
                                val stillExternalAudio = (audioForm in parsedExternalAudioForms ||
                                    (audioScope.isNotEmpty() && audioScope in newTopology.externalAudioScopeUrls)) &&
                                    audioForm !in newMasterVideoForms &&
                                    (audioScope.isEmpty() || audioScope !in newTopology.variantAssociatedAudioScopeUrls)
                                if (!stillExternalAudio) {
                                    iter.remove()
                                    continue
                                }
                                val hasUnchangedOwner = audioScope.isNotEmpty() &&
                                    newTopology.variantAssociatedAudioScopeUrls.any { (v, newAuds) ->
                                        audioScope in newAuds &&
                                            oldTopology.variantAssociatedAudioScopeUrls[v] == newAuds &&
                                            oldTopology.variantAudioGroupIdByScopeUrl[v] ==
                                            newTopology.variantAudioGroupIdByScopeUrl[v] &&
                                            (v in oldTopology.demuxedVariantScopeUrls) ==
                                            (v in newTopology.demuxedVariantScopeUrls)
                                    }
                                val obsBelongsToActive = obs.activeVideoUrlsAtObservation.isNotEmpty() &&
                                    obs.activeVideoUrlsAtObservation.any { it in activeVideoVariantUrls }
                                val shouldPreserve = if (obs.audioOpenedWhileActiveVideoUsedIt) {
                                    if (obsBelongsToActive) {
                                        activeVariantAudioUnchanged &&
                                            newActiveAssocForms != null &&
                                            (audioForm in newActiveAssocForms ||
                                                (audioScope.isNotEmpty() &&
                                                    newActiveAssocScopeUrls != null &&
                                                    audioScope in newActiveAssocScopeUrls))
                                    } else {
                                        val obsVariantScopes = obs.activeVideoUrlsAtObservation.mapNotNull {
                                            normalizeMasterTopologyUrl(it).takeIf { s -> s.isNotEmpty() }
                                        }
                                        obsVariantScopes.any { v ->
                                            val oldAuds = oldTopology.variantAssociatedAudioScopeUrls[v]
                                            val newAuds = newTopology.variantAssociatedAudioScopeUrls[v]
                                            oldAuds != null && oldAuds == newAuds &&
                                                oldTopology.variantAudioGroupIdByScopeUrl[v] ==
                                                newTopology.variantAudioGroupIdByScopeUrl[v] &&
                                                (v in oldTopology.demuxedVariantScopeUrls) ==
                                                (v in newTopology.demuxedVariantScopeUrls)
                                        }
                                    }
                                } else {
                                    hasUnchangedOwner || !existingTopologyMutated
                                }
                                if (shouldPreserve) {
                                    updatedEntries[audioForm] = obs.copy(
                                        masterGeneration = currentMasterGeneration
                                    )
                                } else {
                                    iter.remove()
                                }
                            }
                            for ((k, v) in updatedEntries) {
                                observedExternalAudioPlaylists[k] = v
                            }
                            if (!activeVariantAudioUnchanged &&
                                existingTopologyMutated &&
                                activeVideoVariantUrls.isEmpty()
                            ) {
                                lastSwitchedAwayFromAudioOpenOrderByScopeUrl.clear()
                                previousActiveVideoAssociatedAudioUrls.clear()
                                previousActiveVideoAudioGroupId = null
                                lastVideoVariantSwitchOpenOrder = 0L
                                previousVideoVariantSwitchOpenOrder = 0L
                                previousVideoVariantSwitchScopeRevision = 0L
                                videoVariantCommitEpoch = 0L
                                lastAcceptedSameVariantRefreshOrderByScope.clear()
                            }
                        }
                    }
                    rememberUrlFormsInMapLocked(externalAudioUrls, parsedExternalAudioForms)
                    // Every video variant explicitly declared by this newer Master overrides any
                    // prior external audio classification for that URI (e.g. Master A audio -> Master B video).
                    if (newMasterVideoForms.isNotEmpty()) {
                        val newMasterVideoScopeUrls = HashSet<String>(newMasterVideoForms.size)
                        for (form in newMasterVideoForms) {
                            externalAudioUrls.remove(form)
                            rfcFallbackExternalAudioUrls.remove(form)
                            rfcFallbackDemuxedVariantUrls.remove(form)
                            rfcFallbackVariantAssociatedAudioUrls.remove(form)
                            rfcFallbackVariantAudioGroupIds.remove(form)
                            observedExternalAudioPlaylists.remove(form)
                            val scope = HlsPlaylistParser.normalizePlaylistScopeUrl(form)
                            if (scope.isNotEmpty()) {
                                newMasterVideoScopeUrls.add(scope)
                            }
                        }
                        if (newMasterVideoScopeUrls.isNotEmpty()) {
                            externalAudioUrls.keys.removeAll { key ->
                                key in newMasterVideoForms ||
                                    HlsPlaylistParser.normalizePlaylistScopeUrl(key) in newMasterVideoScopeUrls
                            }
                            rfcFallbackExternalAudioUrls.keys.removeAll { key ->
                                key in newMasterVideoForms ||
                                    HlsPlaylistParser.normalizePlaylistScopeUrl(key) in newMasterVideoScopeUrls
                            }
                            observedExternalAudioPlaylists.keys.removeAll { key ->
                                key in newMasterVideoForms ||
                                    HlsPlaylistParser.normalizePlaylistScopeUrl(key) in newMasterVideoScopeUrls
                            }
                        }
                    }
                    for (muxedForm in parsedMuxedOrMixedVariants) {
                        demuxedVariantUrls.remove(muxedForm)
                    }
                    rememberUrlFormsInMapLocked(demuxedVariantUrls, parsedDemuxedVariants)
                    for ((variantForm, audioSet) in parsedVariantAudio) {
                        variantAssociatedAudioUrls[variantForm] = audioSet.toSet()
                    }
                    for ((variantForm, groupId) in parsedVariantAudioGroups) {
                        variantAudioGroupIds[variantForm] = groupId
                    }
                    // Populate secondary RFC fallback Master tables cleanly without shadowing Primary entries.
                    for (audioForm in parsedExternalAudioForms) {
                        rfcFallbackExternalAudioUrls.remove(audioForm)
                        rfcFallbackDemuxedVariantUrls.remove(audioForm)
                        rfcFallbackVariantAssociatedAudioUrls.remove(audioForm)
                        rfcFallbackVariantAudioGroupIds.remove(audioForm)
                    }
                    rememberUrlFormsInMapLocked(rfcFallbackExternalAudioUrls, parsedRfcExternalAudioForms)
                    for (rfcVideoForm in parsedRfcVideoForms) {
                        rfcFallbackExternalAudioUrls.remove(rfcVideoForm)
                    }
                    for (muxedForm in parsedRfcMuxedOrMixedVariants) {
                        rfcFallbackDemuxedVariantUrls.remove(muxedForm)
                    }
                    rememberUrlFormsInMapLocked(rfcFallbackDemuxedVariantUrls, parsedRfcDemuxedVariants)
                    for ((variantForm, audioSet) in parsedRfcVariantAudio) {
                        rfcFallbackVariantAssociatedAudioUrls[variantForm] = audioSet.toSet()
                    }
                    for ((variantForm, groupId) in parsedRfcVariantAudioGroups) {
                        rfcFallbackVariantAudioGroupIds[variantForm] = groupId
                    }
                    // Immediately flag incompatible external audio when NO muxed video variant exists
                    // in the master playlist (or the currently active video variant just became demuxed).
                    // When a master contains muxed variants or a mixed muxed+external audio group
                    // (RFC 8216 §4.3.4.2.1), wait to see whether ExoPlayer actually loads a demuxed
                    // variant or an external audio rendition URI.
                    if (masterHasNoMuxedVariants || (activeVideoVariantUrls.isNotEmpty() && newActiveIsDemuxed)) {
                        hasIncompatibleExternalAudio = true
                        notifyPlaylistFormatResolved = true
                        notifyUsesInitMap = usesFmp4InitMap
                        notifyIncompatibleAudio = true
                        dispatchMinScopeRevision = currentSourceScopeRevision
                        notifyReg = acquireActiveRegistrationLocked()
                    }
                }

                is HlsPlaylistParser.HlsParsedPlaylist.Media -> {
                    val classification = classifyMasterPlaylistLocked(requestUrl, resolvedUrl)
                    val isCurrentMasterDemuxedVideo = classification.isDemuxedVideo
                    val associatedAudio = classification.associatedAudio
                    val isExternalAudioPlaylist = classification.isExternalAudio

                    if (isExternalAudioPlaylist) {
                        // External audio playlists MUST NEVER advance video selection or refresh order!
                        // Reject stale in-flight audio playlists opened under an older Master generation
                        // so they cannot overwrite newer Master metadata or poison a new Master's variant.
                        val audioPlaylistForms = if (classification.matchedViaRequestUrl) {
                            collectPlaylistUrlForms(requestUrl, "")
                        } else {
                            collectPlaylistUrlForms("", resolvedUrl)
                        }.ifEmpty { collectPrimaryPlaylistUrlForms(requestUrl, resolvedUrl) }
                        if (isStaleMasterGenerationLocked(openedAtMasterGeneration, playlistOpenOrder, audioPlaylistForms)) {
                            return
                        }
                        rememberUrlFormsInMapLocked(externalAudioUrls, audioPlaylistForms)
                        parsed.latestInitMap?.let { init ->
                            recordExternalAudioSegmentLocked(
                                init.url,
                                init.byteRange?.toTapByteRange(),
                                audioPlaylistForms
                            )
                            init.media3CompatUrl?.let { compatUrl ->
                                recordExternalAudioSegmentLocked(
                                    compatUrl,
                                    init.byteRange?.toTapByteRange(),
                                    audioPlaylistForms
                                )
                            }
                        }
                        for (seg in parsed.segments) {
                            seg.initMap?.let { init ->
                                recordExternalAudioSegmentLocked(
                                    init.url,
                                    init.byteRange?.toTapByteRange(),
                                    audioPlaylistForms
                                )
                                init.media3CompatUrl?.let { compatUrl ->
                                    recordExternalAudioSegmentLocked(
                                        compatUrl,
                                        init.byteRange?.toTapByteRange(),
                                        audioPlaylistForms
                                    )
                                }
                            }
                            recordExternalAudioSegmentLocked(
                                seg.url,
                                seg.byteRange?.toTapByteRange(),
                                audioPlaylistForms
                            )
                            seg.media3CompatUrl?.let { compatUrl ->
                                recordExternalAudioSegmentLocked(
                                    compatUrl,
                                    seg.byteRange?.toTapByteRange(),
                                    audioPlaylistForms
                                )
                            }
                        }
                        for (part in parsed.partSegments) {
                            part.initMap?.let { init ->
                                recordExternalAudioSegmentLocked(
                                    init.url,
                                    init.byteRange?.toTapByteRange(),
                                    audioPlaylistForms
                                )
                                init.media3CompatUrl?.let { compatUrl ->
                                    recordExternalAudioSegmentLocked(
                                        compatUrl,
                                        init.byteRange?.toTapByteRange(),
                                        audioPlaylistForms
                                    )
                                }
                            }
                            recordExternalAudioSegmentLocked(
                                part.url,
                                part.byteRange?.toTapByteRange(),
                                audioPlaylistForms
                            )
                            part.media3CompatUrl?.let { compatUrl ->
                                recordExternalAudioSegmentLocked(
                                    compatUrl,
                                    part.byteRange?.toTapByteRange(),
                                    audioPlaylistForms
                                )
                            }
                        }
                        if (!isStaleExternalAudioAcrossVideoSwitchLocked(
                                openedAtScopeRevision = openedAtScopeRevision,
                                playlistOpenOrder = playlistOpenOrder,
                                audioPlaylistForms = audioPlaylistForms,
                                openedWhileActiveVideoUsedAudio = openedWhileActiveVideoUsedAudio
                            )
                        ) {
                            rememberObservedExternalAudioLocked(
                                forms = audioPlaylistForms,
                                openOrder = playlistOpenOrder,
                                preserveAcrossCurrentVideoSwitch = true
                            )
                            // Only flag incompatible external audio when compatible with the currently
                            // selected video rendition (never prematurely before a muxed Master's video
                            // playlist commits).
                            val shouldFlag = shouldFlagIncompatibleExternalAudioLocked(
                                audioResourceUrls = audioPlaylistForms,
                                owningAudioPlaylistUrls = audioPlaylistForms,
                                openedAtScopeRevision = openedAtScopeRevision,
                                playlistOpenOrder = playlistOpenOrder
                            )
                            if (shouldFlag && !hasIncompatibleExternalAudio) {
                                hasIncompatibleExternalAudio = true
                                notifyPlaylistFormatResolved = true
                                notifyUsesInitMap = usesFmp4InitMap
                                notifyIncompatibleAudio = true
                                dispatchMinScopeRevision = currentSourceScopeRevision
                                notifyReg = acquireActiveRegistrationLocked()
                            }
                        }
                    } else if (isCurrentMasterDemuxedVideo) {
                        // Video media playlist (demuxed variant): enforce open-time refresh role,
                        // per-variant invalidation watermarks, and stable pre-redirect refresh watermarks!
                        val videoVariantForms = collectPrimaryPlaylistUrlForms(requestUrl, resolvedUrl)
                        val hadActiveVideoVariant = activeVideoVariantUrls.isNotEmpty()
                        val isSameActiveVariant = hadActiveVideoVariant &&
                            activeVideoVariantUrls.any { it in videoVariantForms }
                        val scopeKey = buildTapSourceScopeKey(sourceGeneration, baseUrl)
                        if (!acceptVideoPlaylistOrderLocked(
                                requestUrl = requestUrl,
                                resolvedUrl = resolvedUrl,
                                scopeKey = scopeKey,
                                openedAtScopeRevision = openedAtScopeRevision,
                                playlistOpenOrder = playlistOpenOrder,
                                isSameActiveVariant = isSameActiveVariant,
                                openedAsRefreshForActiveVariant = openedAsRefreshForActiveVariant,
                                openedAtVideoSelectionOrder = openedAtVideoSelectionOrder
                            )
                        ) {
                            return
                        }
                        val incomingAudioGroupId = findAudioGroupIdForVariantFormsLocked(videoVariantForms)
                        if (associatedAudio != null) {
                            val activeVideoSnapshot = videoVariantForms.toSet()
                            for (audioForm in associatedAudio) {
                                val obs = observedExternalAudioPlaylists[audioForm] ?: continue
                                if (obs.masterGeneration == currentMasterGeneration &&
                                    obs.activeVideoUrlsAtObservation.isEmpty()
                                ) {
                                    observedExternalAudioPlaylists[audioForm] = obs.copy(
                                        activeVideoUrlsAtObservation = activeVideoSnapshot,
                                        audioOpenedWhileActiveVideoUsedIt = true,
                                        audioGroupIdAtObservation = incomingAudioGroupId
                                    )
                                }
                            }
                        }
                        val switchedVariant = hadActiveVideoVariant && !isSameActiveVariant
                        commitActiveVideoVariantTrackingLocked(
                            videoVariantForms = videoVariantForms,
                            playlistOpenOrder = playlistOpenOrder,
                            incomingAudioGroupId = incomingAudioGroupId,
                            incomingAssociatedAudio = associatedAudio
                        )
                        val scopeChanged = currentSourceScopeKey != scopeKey || switchedVariant
                        if (scopeChanged) {
                            nextSourceScopeRevision += 1L
                            currentSourceScopeRevision = nextSourceScopeRevision
                            publishedSegmentPartSpecs.clear()
                            clearMediaSegmentsLocked()
                            latestInitMap = null
                            currentScopeHasRegisteredMedia = false
                            currentScopeHasUnresolvedPlaylistVariables = false
                            currentScopeHasUnresolvedInitMap = false
                            currentScopeHasUnverifiedDeltaSkip = false
                            currentScopeUsesDefineVariables = false
                            lastTrustedDeltaHistoryPlaylist = null
                            lastTrustedDeltaHistoryScopeKey = ""
                            lastTrustedDeltaHistoryPlaylistVersion += 1L
                            currentSourceScopeKey = scopeKey
                            notifyScopeKey = scopeKey
                            notifyScopeRevision = currentSourceScopeRevision
                            notifyScopeChanged = true
                        } else if (currentSourceScopeRevision == 0L) {
                            nextSourceScopeRevision += 1L
                            currentSourceScopeRevision = nextSourceScopeRevision
                        }
                        if (!hasIncompatibleExternalAudio) {
                            hasIncompatibleExternalAudio = true
                        }
                        playlistKnown = true
                        usesFmp4InitMap = classifyPlaylistUsesFmp4(parsed)
                        notifyPlaylistFormatResolved = true
                        notifyUsesInitMap = usesFmp4InitMap
                        notifyIncompatibleAudio = true
                        dispatchMinScopeRevision = currentSourceScopeRevision
                        notifyReg = acquireActiveRegistrationLocked()
                    } else {
                        // Video media playlist (muxed or mixed audio-group variant): enforce open-time
                        // refresh role, per-variant invalidation watermarks, and stable pre-redirect
                        // refresh watermarks BEFORE any state mutation.
                        val videoVariantForms = collectPrimaryPlaylistUrlForms(requestUrl, resolvedUrl)
                        val hadActiveVideoVariant = activeVideoVariantUrls.isNotEmpty()
                        val isSameActiveVariant = hadActiveVideoVariant &&
                            activeVideoVariantUrls.any { it in videoVariantForms }
                        val scopeKey = buildTapSourceScopeKey(sourceGeneration, baseUrl)
                        if (!acceptVideoPlaylistOrderLocked(
                                requestUrl = requestUrl,
                                resolvedUrl = resolvedUrl,
                                scopeKey = scopeKey,
                                openedAtScopeRevision = openedAtScopeRevision,
                                playlistOpenOrder = playlistOpenOrder,
                                isSameActiveVariant = isSameActiveVariant,
                                openedAsRefreshForActiveVariant = openedAsRefreshForActiveVariant,
                                openedAtVideoSelectionOrder = openedAtVideoSelectionOrder
                            )
                        ) {
                            return
                        }
                        val incomingAudioGroupId = findAudioGroupIdForVariantFormsLocked(videoVariantForms)
                        val matchedAudioForms = ArrayList<String>(4)
                        if (associatedAudio != null) {
                            for (audioForm in associatedAudio) {
                                val obs = observedExternalAudioPlaylists[audioForm] ?: continue
                                if (isObservedExternalAudioApplicableToVariantLocked(
                                        obs = obs,
                                        videoVariantForms = videoVariantForms,
                                        incomingAudioGroupId = incomingAudioGroupId
                                    )
                                ) {
                                    matchedAudioForms.add(audioForm)
                                }
                            }
                        }
                        val switchedVariant = hadActiveVideoVariant && !isSameActiveVariant
                        commitActiveVideoVariantTrackingLocked(
                            videoVariantForms = videoVariantForms,
                            playlistOpenOrder = playlistOpenOrder,
                            incomingAudioGroupId = incomingAudioGroupId,
                            incomingAssociatedAudio = associatedAudio
                        )
                        if (matchedAudioForms.isNotEmpty()) {
                            val activeVideoSnapshot = videoVariantForms.toSet()
                            for (audioForm in matchedAudioForms) {
                                val obs = observedExternalAudioPlaylists[audioForm] ?: continue
                                observedExternalAudioPlaylists[audioForm] = obs.copy(
                                    openOrder = maxOf(obs.openOrder, playlistOpenOrder),
                                    activeVideoUrlsAtObservation = activeVideoSnapshot,
                                    audioOpenedWhileActiveVideoUsedIt = true,
                                    audioGroupIdAtObservation = incomingAudioGroupId
                                )
                            }
                        }

                        val incompatibleForActiveVariant = when {
                            associatedAudio != null -> matchedAudioForms.isNotEmpty()
                            masterHasNoMuxedVariants -> true
                            else -> hasIncompatibleExternalAudio
                        }
                        hasIncompatibleExternalAudio = incompatibleForActiveVariant

                        val scopeHasUnresolvedInitMap = parsed.hasUnresolvedInitMap ||
                            parsed.segments.any { it.hasUnresolvedInitMap } ||
                            parsed.partSegments.any { it.hasUnresolvedInitMap }

                        val scopeChanged = currentSourceScopeKey != scopeKey || switchedVariant
                        if (scopeChanged) {
                            nextSourceScopeRevision += 1L
                            currentSourceScopeRevision = nextSourceScopeRevision
                            publishedSegmentPartSpecs.clear()
                            clearMediaSegmentsLocked()
                            latestInitMap = null
                            currentScopeHasRegisteredMedia = false
                            currentScopeHasUnresolvedPlaylistVariables = false
                            currentScopeHasUnresolvedInitMap = false
                            currentScopeHasUnverifiedDeltaSkip = false
                            currentScopeUsesDefineVariables = false
                            lastTrustedDeltaHistoryPlaylist = null
                            lastTrustedDeltaHistoryScopeKey = ""
                            lastTrustedDeltaHistoryPlaylistVersion += 1L
                            usesFmp4InitMap = false
                            currentSourceScopeKey = scopeKey
                            notifyScopeKey = scopeKey
                            notifyScopeRevision = currentSourceScopeRevision
                            notifyScopeChanged = true
                        } else if (currentSourceScopeRevision == 0L) {
                            nextSourceScopeRevision += 1L
                            currentSourceScopeRevision = nextSourceScopeRevision
                        }
                        currentScopeHasUnresolvedPlaylistVariables = parsed.hasUnresolvedVariables
                        currentScopeHasUnresolvedInitMap = scopeHasUnresolvedInitMap
                        currentScopeHasUnverifiedDeltaSkip = parsed.hasUnverifiedDeltaSkip
                        currentScopeUsesDefineVariables = parsed.usesDefineVariables
                        if (!parsed.hasUnverifiedDeltaSkip) {
                            lastTrustedDeltaHistoryPlaylist = parsed
                            lastTrustedDeltaHistoryScopeKey = scopeKey
                            lastTrustedDeltaHistoryPlaylistVersion += 1L
                        }
                        val activeScopeRevision = currentSourceScopeRevision
                        dispatchMinScopeRevision = activeScopeRevision

                        var resolvedLatestPrimaryInit: RegisteredInitSegment? = null
                        if (!parsed.hasUnverifiedDeltaSkip) {
                            mediaPlaylistCommitSeq += 1L
                            val currentPlaylistCommitSeq = mediaPlaylistCommitSeq
                            val partsCountBySeq = HashMap<Long, Int>()
                            for (part in parsed.partSegments) {
                                partsCountBySeq[part.parentSequenceNumber] =
                                    (partsCountBySeq[part.parentSequenceNumber] ?: 0) + 1
                            }

                            // Snapshot prior active-scope registrations and active conflicts BEFORE
                            // mutating tables for this playlist so we can distinguish harmless
                            // same-role refreshes (preserving roleEstablishedAtPlaylistSeq) from
                            // same-playlist role ambiguity and cross-refresh direct role flips.
                            val priorActivePrimaryInitByNormKey =
                                if (registeredInitSegments.isEmpty()) {
                                    emptyMap()
                                } else {
                                    HashMap<TapResourceKey, RegisteredInitSegment>(registeredInitSegments.size * 2).also { map ->
                                        for ((k, v) in registeredInitSegments) {
                                            if (v.sourceScopeRevision == activeScopeRevision) {
                                                map[TapResourceKey(normalizeUrl(k.url), k.byteRange)] = v
                                            }
                                        }
                                    }
                                }
                            val priorActivePrimaryMediaByNormKey =
                                if (registeredMediaSegments.isEmpty()) {
                                    emptyMap()
                                } else {
                                    HashMap<TapResourceKey, RegisteredMediaSegment>(registeredMediaSegments.size * 2).also { map ->
                                        for ((k, v) in registeredMediaSegments) {
                                            if (v.sourceScopeRevision == activeScopeRevision) {
                                                map[TapResourceKey(normalizeUrl(k.url), k.byteRange)] = v
                                            }
                                        }
                                    }
                                }
                            val priorActiveRfcInitByNormKey =
                                if (registeredInitSegmentsRfcFallback.isEmpty()) {
                                    emptyMap()
                                } else {
                                    HashMap<TapResourceKey, RegisteredInitSegment>(registeredInitSegmentsRfcFallback.size * 2).also { map ->
                                        for ((k, v) in registeredInitSegmentsRfcFallback) {
                                            if (v.sourceScopeRevision == activeScopeRevision) {
                                                map[TapResourceKey(normalizeUrl(k.url), k.byteRange)] = v
                                            }
                                        }
                                    }
                                }
                            val priorActiveRfcMediaByNormKey =
                                if (registeredMediaSegmentsRfcFallback.isEmpty()) {
                                    emptyMap()
                                } else {
                                    HashMap<TapResourceKey, RegisteredMediaSegment>(registeredMediaSegmentsRfcFallback.size * 2).also { map ->
                                        for ((k, v) in registeredMediaSegmentsRfcFallback) {
                                            if (v.sourceScopeRevision == activeScopeRevision) {
                                                map[TapResourceKey(normalizeUrl(k.url), k.byteRange)] = v
                                            }
                                        }
                                    }
                                }
                            val priorConflictingPrimaryNormKeys =
                                if (conflictingPrimaryInitKeys.isEmpty() && conflictingPrimaryMediaKeys.isEmpty()) {
                                    emptySet()
                                } else {
                                    HashSet<TapResourceKey>(
                                        (conflictingPrimaryInitKeys.size + conflictingPrimaryMediaKeys.size) * 2
                                    ).also { set ->
                                        for (k in conflictingPrimaryInitKeys.keys) {
                                            set.add(TapResourceKey(normalizeUrl(k.url), k.byteRange))
                                        }
                                        for (k in conflictingPrimaryMediaKeys.keys) {
                                            set.add(TapResourceKey(normalizeUrl(k.url), k.byteRange))
                                        }
                                    }
                                }
                            val priorConflictingRfcNormKeys =
                                if (conflictingRfcFallbackInitKeys.isEmpty() && conflictingRfcFallbackMediaKeys.isEmpty()) {
                                    emptySet()
                                } else {
                                    HashSet<TapResourceKey>(
                                        (conflictingRfcFallbackInitKeys.size + conflictingRfcFallbackMediaKeys.size) * 2
                                    ).also { set ->
                                        for (k in conflictingRfcFallbackInitKeys.keys) {
                                            set.add(TapResourceKey(normalizeUrl(k.url), k.byteRange))
                                        }
                                        for (k in conflictingRfcFallbackMediaKeys.keys) {
                                            set.add(TapResourceKey(normalizeUrl(k.url), k.byteRange))
                                        }
                                    }
                                }

                            val primaryInitInThisPlaylist = HashMap<TapResourceKey, HlsPlaylistParser.HlsInitSegment>()
                            val primaryInitConflictsThisPlaylist = HashSet<TapResourceKey>()
                            val rfcInitInThisPlaylist = HashMap<TapResourceKey, HlsPlaylistParser.HlsInitSegment>()
                            val rfcInitConflictsThisPlaylist = HashSet<TapResourceKey>()

                            val primaryMediaInThisPlaylist = HashMap<TapResourceKey, RegisteredMediaSegment>()
                            val primaryMediaConflictsThisPlaylist = HashSet<TapResourceKey>()
                            val rfcMediaInThisPlaylist = HashMap<TapResourceKey, RegisteredMediaSegment>()
                            val rfcMediaConflictsThisPlaylist = HashSet<TapResourceKey>()

                            val pendingInitRevocations = LinkedHashMap<String, PendingInitRevocation>()
                            fun revokeInitCacheKeyLocked(cacheKey: String?) {
                                if (cacheKey.isNullOrEmpty()) return
                                initSegmentBytesCache.remove(cacheKey)
                                activeRegistration?.deliveredInitKeys?.remove(cacheKey)
                                val revocationVersion = ++nextInitCommitVersion
                                latestInitCommitVersionByKey[cacheKey] = revocationVersion
                                latestRevokedInitCommitVersionByKey[cacheKey] = revocationVersion
                                pendingInitRevocations[cacheKey] = PendingInitRevocation(
                                    cacheKey = cacheKey,
                                    sourceScopeRevision = activeScopeRevision,
                                    revokedUpToCommitVersion = revocationVersion
                                )
                            }

                            fun registerInitForPlaylist(
                                initSeg: HlsPlaylistParser.HlsInitSegment
                            ): Pair<RegisteredInitSegment, RegisteredInitSegment> {
                                return registerInitSegmentForPlaylistLocked(
                                    initSegment = initSeg,
                                    sourceScopeKey = scopeKey,
                                    sourceScopeRevision = activeScopeRevision,
                                    playlistCommitSeq = currentPlaylistCommitSeq,
                                    primaryInitInThisPlaylist = primaryInitInThisPlaylist,
                                    primaryInitConflictsThisPlaylist = primaryInitConflictsThisPlaylist,
                                    rfcInitInThisPlaylist = rfcInitInThisPlaylist,
                                    rfcInitConflictsThisPlaylist = rfcInitConflictsThisPlaylist,
                                    priorActivePrimaryInitByNormKey = priorActivePrimaryInitByNormKey,
                                    priorActiveRfcInitByNormKey = priorActiveRfcInitByNormKey,
                                    priorConflictingPrimaryNormKeys = priorConflictingPrimaryNormKeys,
                                    priorConflictingRfcNormKeys = priorConflictingRfcNormKeys,
                                    onInitCacheKeyRevoked = ::revokeInitCacheKeyLocked
                                )
                            }

                            fun registerMediaOrPartItem(
                                canonicalUrl: String,
                                media3CompatUrl: String?,
                                byteRange: HlsPlaylistParser.HlsByteRange?,
                                sequenceNumber: Long,
                                partIndex: Int?,
                                initMap: HlsPlaylistParser.HlsInitSegment?,
                                durationSec: Double,
                                hasInvalidByteRange: Boolean,
                                hasUnresolvedInitMap: Boolean
                            ): Boolean {
                                val tapRange = byteRange?.toTapByteRange()
                                val m3Url = media3CompatUrl ?: canonicalUrl
                                val hasDistinctRfc = media3CompatUrl != null && media3CompatUrl != canonicalUrl
                                val partsCountForSeq = partsCountBySeq[sequenceNumber] ?: 0
                                if (hasUnresolvedInitMap) {
                                    val unresolvedInitReason = when {
                                        initMap?.hasInvalidByteRange == true ->
                                            "Invalid #EXT-X-MAP BYTERANGE declaration in HLS playlist"
                                        parsed.hasUnresolvedVariables ->
                                            UNRESOLVED_INIT_MAP_DEFINE_DROP_REASON
                                        else ->
                                            UNRESOLVED_INIT_MAP_DROP_REASON
                                    }
                                    evictPrimaryMediaSegmentKeyLocked(m3Url, tapRange)
                                    blockPrimaryMediaSegmentKeyLocked(
                                        map = blockedUnresolvedInitMediaKeys,
                                        pqMap = blockedUnresolvedInitPathQueries,
                                        url = m3Url,
                                        byteRange = tapRange,
                                        reason = unresolvedInitReason
                                    )
                                    if (hasDistinctRfc) {
                                        evictRfcFallbackMediaSegmentKeyLocked(canonicalUrl, tapRange)
                                        blockRfcFallbackMediaSegmentKeyLocked(
                                            map = blockedUnresolvedInitRfcFallbackMediaKeys,
                                            url = canonicalUrl,
                                            byteRange = tapRange,
                                            reason = unresolvedInitReason
                                        )
                                    }
                                    publishedSegmentPartSpecs.remove(ScopedPublishedSpecKey(scopeKey, sequenceNumber))
                                    return false
                                }

                                unblockPrimaryMediaSegmentKeyLocked(m3Url, tapRange)
                                if (hasDistinctRfc) {
                                    unblockRfcFallbackMediaSegmentKeyLocked(canonicalUrl, tapRange)
                                }

                                val initPair = initMap?.let(::registerInitForPlaylist)
                                val primaryInit = initPair?.first
                                val rfcInit = initPair?.second

                                // 1. Primary Media3 registration (keyed by m3Url = media3CompatUrl ?: canonicalUrl)
                                val rawM3Key = TapResourceKey(m3Url, tapRange)
                                val normM3Key = TapResourceKey(normalizeUrl(m3Url), tapRange)
                                val priorSamePrimaryMedia = priorActivePrimaryMediaByNormKey[normM3Key]
                                val primaryRoleEstablishedSeq = if (priorSamePrimaryMedia != null &&
                                    normM3Key !in priorConflictingPrimaryNormKeys &&
                                    priorSamePrimaryMedia.sequenceNumber == sequenceNumber &&
                                    priorSamePrimaryMedia.partIndex == partIndex &&
                                    priorSamePrimaryMedia.initMap?.cacheKey == primaryInit?.cacheKey &&
                                    priorSamePrimaryMedia.hasInvalidByteRange == hasInvalidByteRange
                                ) {
                                    priorSamePrimaryMedia.roleEstablishedAtPlaylistSeq
                                } else {
                                    currentPlaylistCommitSeq
                                }
                                val primaryEntry = RegisteredMediaSegment(
                                    url = m3Url,
                                    byteRange = tapRange,
                                    sequenceNumber = sequenceNumber,
                                    partIndex = partIndex,
                                    initMap = primaryInit,
                                    durationSec = durationSec,
                                    targetDurationSec = parsed.targetDurationSec,
                                    sourceScopeKey = scopeKey,
                                    sourceScopeRevision = activeScopeRevision,
                                    hasInvalidByteRange = hasInvalidByteRange,
                                    isRfcFallback = false,
                                    registeredAtPlaylistSeq = currentPlaylistCommitSeq,
                                    roleEstablishedAtPlaylistSeq = primaryRoleEstablishedSeq
                                )
                                val existingPrimary = primaryMediaInThisPlaylist[normM3Key]
                                val primaryTakeover = existingPrimary != null &&
                                    normM3Key !in primaryMediaConflictsThisPlaylist &&
                                    isWholeSegmentPartTakeover(existingPrimary, primaryEntry, partsCountForSeq)
                                val primaryCollides = normM3Key in primaryMediaConflictsThisPlaylist ||
                                    (existingPrimary != null &&
                                        !primaryTakeover &&
                                        (existingPrimary.sequenceNumber != primaryEntry.sequenceNumber ||
                                            existingPrimary.partIndex != primaryEntry.partIndex ||
                                            existingPrimary.initMap?.cacheKey != primaryEntry.initMap?.cacheKey))
                                if (primaryCollides) {
                                    primaryMediaConflictsThisPlaylist.add(normM3Key)
                                    evictPrimaryMediaSegmentKeyLocked(m3Url, tapRange)
                                    conflictingPrimaryMediaKeys[rawM3Key] = DEFINE_ALIAS_COLLISION_DROP_REASON
                                    conflictingPrimaryMediaKeys[normM3Key] = DEFINE_ALIAS_COLLISION_DROP_REASON
                                    recordPrimaryConflictHistoryAndTaintLocked(
                                        keys = listOf(rawM3Key, normM3Key),
                                        minValidOpenPlaylistSeq = currentPlaylistCommitSeq + 1L,
                                        reason = DEFINE_ALIAS_COLLISION_DROP_REASON,
                                        scopeRevision = activeScopeRevision
                                    )
                                } else {
                                    val effectivePrimary = if (primaryTakeover && existingPrimary.partIndex == null) {
                                        existingPrimary
                                    } else {
                                        primaryEntry
                                    }
                                    conflictingPrimaryMediaKeys.remove(rawM3Key)
                                    conflictingPrimaryMediaKeys.remove(normM3Key)
                                    primaryMediaInThisPlaylist[normM3Key] = effectivePrimary
                                    putMediaSegmentLocked(m3Url, tapRange, effectivePrimary)
                                }

                                // 2. Secondary RFC fallback registration ONLY when media3CompatUrl != canonicalUrl
                                if (hasDistinctRfc) {
                                    val rawRfcKey = TapResourceKey(canonicalUrl, tapRange)
                                    val normRfcKey = TapResourceKey(normalizeUrl(canonicalUrl), tapRange)
                                    val priorSameRfcMedia = priorActiveRfcMediaByNormKey[normRfcKey]
                                    val rfcRoleEstablishedSeq = if (priorSameRfcMedia != null &&
                                        normRfcKey !in priorConflictingRfcNormKeys &&
                                        priorSameRfcMedia.sequenceNumber == sequenceNumber &&
                                        priorSameRfcMedia.partIndex == partIndex &&
                                        priorSameRfcMedia.initMap?.cacheKey == rfcInit?.cacheKey &&
                                        priorSameRfcMedia.hasInvalidByteRange == hasInvalidByteRange
                                    ) {
                                        priorSameRfcMedia.roleEstablishedAtPlaylistSeq
                                    } else {
                                        currentPlaylistCommitSeq
                                    }
                                    val rfcEntry = RegisteredMediaSegment(
                                        url = canonicalUrl,
                                        byteRange = tapRange,
                                        sequenceNumber = sequenceNumber,
                                        partIndex = partIndex,
                                        initMap = rfcInit,
                                        durationSec = durationSec,
                                        targetDurationSec = parsed.targetDurationSec,
                                        sourceScopeKey = scopeKey,
                                        sourceScopeRevision = activeScopeRevision,
                                        hasInvalidByteRange = hasInvalidByteRange,
                                        isRfcFallback = true,
                                        registeredAtPlaylistSeq = currentPlaylistCommitSeq,
                                        roleEstablishedAtPlaylistSeq = rfcRoleEstablishedSeq
                                    )
                                    val existingRfc = rfcMediaInThisPlaylist[normRfcKey]
                                    val rfcTakeover = existingRfc != null &&
                                        normRfcKey !in rfcMediaConflictsThisPlaylist &&
                                        isWholeSegmentPartTakeover(existingRfc, rfcEntry, partsCountForSeq)
                                    val rfcCollides = normRfcKey in rfcMediaConflictsThisPlaylist ||
                                        (existingRfc != null &&
                                            !rfcTakeover &&
                                            (existingRfc.sequenceNumber != rfcEntry.sequenceNumber ||
                                                existingRfc.partIndex != rfcEntry.partIndex ||
                                                existingRfc.initMap?.cacheKey != rfcEntry.initMap?.cacheKey))
                                    if (rfcCollides) {
                                        rfcMediaConflictsThisPlaylist.add(normRfcKey)
                                        evictRfcFallbackMediaSegmentKeyLocked(canonicalUrl, tapRange)
                                        conflictingRfcFallbackMediaKeys[rawRfcKey] = DEFINE_ALIAS_COLLISION_DROP_REASON
                                        conflictingRfcFallbackMediaKeys[normRfcKey] = DEFINE_ALIAS_COLLISION_DROP_REASON
                                        recordRfcConflictHistoryAndTaintLocked(
                                            keys = listOf(rawRfcKey, normRfcKey),
                                            minValidOpenPlaylistSeq = currentPlaylistCommitSeq + 1L,
                                            reason = DEFINE_ALIAS_COLLISION_DROP_REASON,
                                            scopeRevision = activeScopeRevision
                                        )
                                    } else {
                                        val effectiveRfc = if (rfcTakeover && existingRfc.partIndex == null) {
                                            existingRfc
                                        } else {
                                            rfcEntry
                                        }
                                        conflictingRfcFallbackMediaKeys.remove(rawRfcKey)
                                        conflictingRfcFallbackMediaKeys.remove(normRfcKey)
                                        rfcMediaInThisPlaylist[normRfcKey] = effectiveRfc
                                        registeredMediaSegmentsRfcFallback[rawRfcKey] = effectiveRfc
                                    }
                                }
                                return !primaryCollides
                            }

                            var registeredAnyMedia = false
                            for (seg in parsed.segments) {
                                if (seg.isGap) continue
                                if (registerMediaOrPartItem(
                                        canonicalUrl = seg.url,
                                        media3CompatUrl = seg.media3CompatUrl,
                                        byteRange = seg.byteRange,
                                        sequenceNumber = seg.sequenceNumber,
                                        partIndex = null,
                                        initMap = seg.initMap,
                                        durationSec = seg.durationSec,
                                        hasInvalidByteRange = seg.hasInvalidByteRange,
                                        hasUnresolvedInitMap = seg.hasUnresolvedInitMap
                                    )
                                ) {
                                    registeredAnyMedia = true
                                }
                            }
                            for (part in parsed.partSegments) {
                                if (part.isGap) continue
                                if (registerMediaOrPartItem(
                                        canonicalUrl = part.url,
                                        media3CompatUrl = part.media3CompatUrl,
                                        byteRange = part.byteRange,
                                        sequenceNumber = part.parentSequenceNumber,
                                        partIndex = part.partIndex,
                                        initMap = part.initMap,
                                        durationSec = part.durationSec,
                                        hasInvalidByteRange = part.hasInvalidByteRange,
                                        hasUnresolvedInitMap = part.hasUnresolvedInitMap
                                    )
                                ) {
                                    registeredAnyMedia = true
                                }
                            }
                            parsed.latestInitMap?.let { latestInit ->
                                val (primaryLatest, _) = registerInitForPlaylist(latestInit)
                                val latestKey = TapResourceKey(normalizeUrl(primaryLatest.url), primaryLatest.byteRange)
                                if (latestKey !in primaryInitConflictsThisPlaylist &&
                                    latestKey !in primaryMediaConflictsThisPlaylist
                                ) {
                                    resolvedLatestPrimaryInit = primaryLatest
                                }
                            }

                            // Enforce Primary role ambiguity: the exact same (normalizedUrl, byteRange)
                            // in the same scope MUST NOT act as both a Primary #EXT-X-MAP init segment
                            // and a Primary media/part segment within this playlist; cross-refresh direct
                            // role transitions (INIT -> MEDIA or MEDIA -> INIT) cleanly adopt the new role
                            // for fresh requests (>= currentPlaylistCommitSeq) while evicting the prior
                            // opposite-role entry, recording minValidOpenPlaylistSeq = currentPlaylistCommitSeq,
                            // and tainting all pre-flip in-flight tokens so old requests & delayed redirects
                            // can NEVER masquerade as the new role!
                            val evictedRoleAmbiguousSequences = HashSet<Long>()
                            fun markPrimaryRoleAmbiguityLocked(
                                normKey: TapResourceKey,
                                extraRawInitKey: TapResourceKey? = null,
                                extraRawMediaKey: TapResourceKey? = null
                            ) {
                                val reason = lookupExactInMapLocked(conflictingPrimaryInitKeys, normKey.url, normKey.byteRange)
                                    ?: extraRawInitKey?.let { conflictingPrimaryInitKeys[it] }
                                    ?: lookupExactInMapLocked(conflictingPrimaryMediaKeys, normKey.url, normKey.byteRange)
                                    ?: extraRawMediaKey?.let { conflictingPrimaryMediaKeys[it] }
                                    ?: DEFINE_ROLE_AMBIGUITY_DROP_REASON

                                val evictedInitRawKeys = ArrayList<TapResourceKey>(2)
                                val revokedInitCacheKeys = LinkedHashSet<String>(2)
                                val initIter = registeredInitSegments.entries.iterator()
                                while (initIter.hasNext()) {
                                    val (k, v) = initIter.next()
                                    if (v.sourceScopeRevision == activeScopeRevision &&
                                        k.byteRange == normKey.byteRange &&
                                        normalizeUrl(k.url) == normKey.url
                                    ) {
                                        evictedInitRawKeys.add(k)
                                        revokedInitCacheKeys.add(v.cacheKey)
                                        initIter.remove()
                                    }
                                }
                                priorActivePrimaryInitByNormKey[normKey]?.let { priorInit ->
                                    revokedInitCacheKeys.add(priorInit.cacheKey)
                                }
                                primaryInitInThisPlaylist[normKey]?.let { initSeg ->
                                    val rawCacheKey = HlsPlaylistParser.HlsInitSegment.cacheKeyForUrl(
                                        effectiveUrl = initSeg.media3CompatUrl ?: initSeg.url,
                                        byteRange = initSeg.byteRange
                                    )
                                    revokedInitCacheKeys.add(
                                        buildScopedInitMapCacheKey(scopeKey, activeScopeRevision, rawCacheKey)
                                    )
                                }
                                for (revokedCacheKey in revokedInitCacheKeys) {
                                    revokeInitCacheKeyLocked(revokedCacheKey)
                                }

                                val evictedMediaRawKeys = ArrayList<TapResourceKey>(2)
                                val mediaIter = registeredMediaSegments.entries.iterator()
                                while (mediaIter.hasNext()) {
                                    val (k, v) = mediaIter.next()
                                    if (v.sourceScopeRevision == activeScopeRevision &&
                                        k.byteRange == normKey.byteRange &&
                                        normalizeUrl(k.url) == normKey.url
                                    ) {
                                        evictedMediaRawKeys.add(k)
                                        evictedRoleAmbiguousSequences.add(v.sequenceNumber)
                                        unindexMediaSegmentLocked(k, v)
                                        mediaIter.remove()
                                    }
                                }

                                val currentLatest = resolvedLatestPrimaryInit
                                if (currentLatest != null &&
                                    currentLatest.byteRange == normKey.byteRange &&
                                    normalizeUrl(currentLatest.url) == normKey.url
                                ) {
                                    resolvedLatestPrimaryInit = null
                                }

                                primaryInitConflictsThisPlaylist.add(normKey)
                                primaryMediaConflictsThisPlaylist.add(normKey)
                                val allConflictKeys = ArrayList<TapResourceKey>(
                                    1 + (if (extraRawInitKey != null) 1 else 0) +
                                        (if (extraRawMediaKey != null) 1 else 0) +
                                        evictedInitRawKeys.size + evictedMediaRawKeys.size
                                )
                                allConflictKeys.add(normKey)
                                extraRawInitKey?.let { allConflictKeys.add(it) }
                                extraRawMediaKey?.let { allConflictKeys.add(it) }
                                allConflictKeys.addAll(evictedInitRawKeys)
                                allConflictKeys.addAll(evictedMediaRawKeys)
                                for (k in allConflictKeys) {
                                    conflictingPrimaryInitKeys[k] = reason
                                    conflictingPrimaryMediaKeys[k] = reason
                                }
                                recordPrimaryConflictHistoryAndTaintLocked(
                                    keys = allConflictKeys,
                                    minValidOpenPlaylistSeq = currentPlaylistCommitSeq + 1L,
                                    reason = reason,
                                    scopeRevision = activeScopeRevision
                                )
                            }

                            val samePlaylistRoleAmbiguousKeys = LinkedHashSet<TapResourceKey>()
                            for (normInitKey in primaryInitInThisPlaylist.keys) {
                                if (normInitKey in primaryMediaInThisPlaylist ||
                                    normInitKey in primaryMediaConflictsThisPlaylist
                                ) {
                                    samePlaylistRoleAmbiguousKeys.add(normInitKey)
                                }
                            }
                            for (normInitConflictKey in primaryInitConflictsThisPlaylist) {
                                if (normInitConflictKey in primaryMediaInThisPlaylist ||
                                    normInitConflictKey in primaryMediaConflictsThisPlaylist
                                ) {
                                    samePlaylistRoleAmbiguousKeys.add(normInitConflictKey)
                                }
                            }
                            // Also escalate if a same-playlist alias collision hit a key that held
                            // the opposite role in a prior refresh of the same scope.
                            for (normMediaConflictKey in primaryMediaConflictsThisPlaylist) {
                                if (normMediaConflictKey in priorActivePrimaryInitByNormKey) {
                                    samePlaylistRoleAmbiguousKeys.add(normMediaConflictKey)
                                }
                            }
                            for (normInitConflictKey in primaryInitConflictsThisPlaylist) {
                                if (normInitConflictKey in priorActivePrimaryMediaByNormKey) {
                                    samePlaylistRoleAmbiguousKeys.add(normInitConflictKey)
                                }
                            }
                            for (ambiguousNormKey in samePlaylistRoleAmbiguousKeys) {
                                val initSeg = primaryInitInThisPlaylist[ambiguousNormKey]
                                val extraInitRaw = initSeg?.let {
                                    TapResourceKey(it.media3CompatUrl ?: it.url, it.byteRange?.toTapByteRange())
                                }
                                val mediaEntry = primaryMediaInThisPlaylist[ambiguousNormKey]
                                val extraMediaRaw = mediaEntry?.let { TapResourceKey(it.url, it.byteRange) }
                                markPrimaryRoleAmbiguityLocked(
                                    normKey = ambiguousNormKey,
                                    extraRawInitKey = extraInitRaw,
                                    extraRawMediaKey = extraMediaRaw
                                )
                            }

                            // Clear BOTH Primary conflict tables when this subsequent same-scope
                            // playlist cleanly resolves a key to a single non-ambiguous Primary role,
                            // evict any stale opposite-role prior entry at that same key, AND record
                            // direct role transitions (INIT -> MEDIA or MEDIA -> INIT) in conflict
                            // history + active in-flight tainting so pre-flip requests & delayed
                            // redirects can NEVER masquerade as the new role!
                            for ((normMediaKey, mediaEntry) in primaryMediaInThisPlaylist) {
                                if (normMediaKey in primaryMediaConflictsThisPlaylist ||
                                    normMediaKey in samePlaylistRoleAmbiguousKeys
                                ) {
                                    continue
                                }
                                val rawMediaKey = TapResourceKey(mediaEntry.url, mediaEntry.byteRange)
                                removeConflictKeysMatchingLocked(conflictingPrimaryMediaKeys, normMediaKey, rawMediaKey)
                                removeConflictKeysMatchingLocked(conflictingPrimaryInitKeys, normMediaKey, rawMediaKey)
                                val evictedInitKeys = ArrayList<TapResourceKey>(2)
                                val revokedInitCacheKeys = LinkedHashSet<String>(2)
                                if (normMediaKey !in primaryInitInThisPlaylist && registeredInitSegments.isNotEmpty()) {
                                    val initIter = registeredInitSegments.entries.iterator()
                                    while (initIter.hasNext()) {
                                        val (k, v) = initIter.next()
                                        if (k.byteRange == normMediaKey.byteRange &&
                                            normalizeUrl(k.url) == normMediaKey.url
                                        ) {
                                            evictedInitKeys.add(k)
                                            revokedInitCacheKeys.add(v.cacheKey)
                                            initIter.remove()
                                        }
                                    }
                                }
                                priorActivePrimaryInitByNormKey[normMediaKey]?.let { priorInit ->
                                    revokedInitCacheKeys.add(priorInit.cacheKey)
                                }
                                for (revokedCacheKey in revokedInitCacheKeys) {
                                    revokeInitCacheKeyLocked(revokedCacheKey)
                                }
                                if (normMediaKey in priorActivePrimaryInitByNormKey || evictedInitKeys.isNotEmpty()) {
                                    val flipKeys = ArrayList<TapResourceKey>(2 + evictedInitKeys.size)
                                    flipKeys.add(normMediaKey)
                                    flipKeys.add(rawMediaKey)
                                    flipKeys.addAll(evictedInitKeys)
                                    recordPrimaryConflictHistoryAndTaintLocked(
                                        keys = flipKeys,
                                        minValidOpenPlaylistSeq = currentPlaylistCommitSeq,
                                        reason = DEFINE_ROLE_AMBIGUITY_DROP_REASON,
                                        scopeRevision = activeScopeRevision
                                    )
                                }
                            }
                            for ((normInitKey, initSeg) in primaryInitInThisPlaylist) {
                                if (normInitKey in primaryInitConflictsThisPlaylist ||
                                    normInitKey in samePlaylistRoleAmbiguousKeys
                                ) {
                                    continue
                                }
                                val rawInitKey = TapResourceKey(
                                    initSeg.media3CompatUrl ?: initSeg.url,
                                    initSeg.byteRange?.toTapByteRange()
                                )
                                removeConflictKeysMatchingLocked(conflictingPrimaryInitKeys, normInitKey, rawInitKey)
                                removeConflictKeysMatchingLocked(conflictingPrimaryMediaKeys, normInitKey, rawInitKey)
                                val evictedMediaKeys = ArrayList<TapResourceKey>(2)
                                if (normInitKey !in primaryMediaInThisPlaylist && registeredMediaSegments.isNotEmpty()) {
                                    val mediaIter = registeredMediaSegments.entries.iterator()
                                    while (mediaIter.hasNext()) {
                                        val (k, v) = mediaIter.next()
                                        if (k.byteRange == normInitKey.byteRange &&
                                            normalizeUrl(k.url) == normInitKey.url
                                        ) {
                                            evictedMediaKeys.add(k)
                                            publishedSegmentPartSpecs.remove(
                                                ScopedPublishedSpecKey(scopeKey, v.sequenceNumber)
                                            )
                                            unindexMediaSegmentLocked(k, v)
                                            mediaIter.remove()
                                        }
                                    }
                                }
                                if (normInitKey in priorActivePrimaryMediaByNormKey || evictedMediaKeys.isNotEmpty()) {
                                    val flipKeys = ArrayList<TapResourceKey>(2 + evictedMediaKeys.size)
                                    flipKeys.add(normInitKey)
                                    flipKeys.add(rawInitKey)
                                    flipKeys.addAll(evictedMediaKeys)
                                    recordPrimaryConflictHistoryAndTaintLocked(
                                        keys = flipKeys,
                                        minValidOpenPlaylistSeq = currentPlaylistCommitSeq,
                                        reason = DEFINE_ROLE_AMBIGUITY_DROP_REASON,
                                        scopeRevision = activeScopeRevision
                                    )
                                }
                            }

                            // Symmetric RFC fallback role-ambiguity & direct role-transition enforcement
                            // (strictly isolated to RFC fallback tables so it can NEVER shadow valid Primary entries).
                            fun markRfcRoleAmbiguityLocked(
                                normKey: TapResourceKey,
                                extraRawInitKey: TapResourceKey? = null,
                                extraRawMediaKey: TapResourceKey? = null
                            ) {
                                val reason = lookupExactInMapLocked(conflictingRfcFallbackInitKeys, normKey.url, normKey.byteRange)
                                    ?: extraRawInitKey?.let { conflictingRfcFallbackInitKeys[it] }
                                    ?: lookupExactInMapLocked(conflictingRfcFallbackMediaKeys, normKey.url, normKey.byteRange)
                                    ?: extraRawMediaKey?.let { conflictingRfcFallbackMediaKeys[it] }
                                    ?: DEFINE_ROLE_AMBIGUITY_DROP_REASON

                                val evictedInitRawKeys = ArrayList<TapResourceKey>(2)
                                val revokedInitCacheKeys = LinkedHashSet<String>(2)
                                val initIter = registeredInitSegmentsRfcFallback.entries.iterator()
                                while (initIter.hasNext()) {
                                    val (k, v) = initIter.next()
                                    if (v.sourceScopeRevision == activeScopeRevision &&
                                        k.byteRange == normKey.byteRange &&
                                        normalizeUrl(k.url) == normKey.url
                                    ) {
                                        evictedInitRawKeys.add(k)
                                        revokedInitCacheKeys.add(v.cacheKey)
                                        initIter.remove()
                                    }
                                }
                                priorActiveRfcInitByNormKey[normKey]?.let { priorInit ->
                                    revokedInitCacheKeys.add(priorInit.cacheKey)
                                }
                                rfcInitInThisPlaylist[normKey]?.let { initSeg ->
                                    val rawCacheKey = HlsPlaylistParser.HlsInitSegment.cacheKeyForUrl(
                                        effectiveUrl = initSeg.url,
                                        byteRange = initSeg.byteRange
                                    )
                                    revokedInitCacheKeys.add(
                                        buildScopedInitMapCacheKey(scopeKey, activeScopeRevision, rawCacheKey)
                                    )
                                }
                                for (revokedCacheKey in revokedInitCacheKeys) {
                                    revokeInitCacheKeyLocked(revokedCacheKey)
                                }

                                val evictedMediaRawKeys = ArrayList<TapResourceKey>(2)
                                val mediaIter = registeredMediaSegmentsRfcFallback.entries.iterator()
                                while (mediaIter.hasNext()) {
                                    val (k, v) = mediaIter.next()
                                    if (v.sourceScopeRevision == activeScopeRevision &&
                                        k.byteRange == normKey.byteRange &&
                                        normalizeUrl(k.url) == normKey.url
                                    ) {
                                        evictedMediaRawKeys.add(k)
                                        mediaIter.remove()
                                    }
                                }

                                rfcInitConflictsThisPlaylist.add(normKey)
                                rfcMediaConflictsThisPlaylist.add(normKey)
                                val allConflictKeys = ArrayList<TapResourceKey>(
                                    1 + (if (extraRawInitKey != null) 1 else 0) +
                                        (if (extraRawMediaKey != null) 1 else 0) +
                                        evictedInitRawKeys.size + evictedMediaRawKeys.size
                                )
                                allConflictKeys.add(normKey)
                                extraRawInitKey?.let { allConflictKeys.add(it) }
                                extraRawMediaKey?.let { allConflictKeys.add(it) }
                                allConflictKeys.addAll(evictedInitRawKeys)
                                allConflictKeys.addAll(evictedMediaRawKeys)
                                for (k in allConflictKeys) {
                                    conflictingRfcFallbackInitKeys[k] = reason
                                    conflictingRfcFallbackMediaKeys[k] = reason
                                }
                                recordRfcConflictHistoryAndTaintLocked(
                                    keys = allConflictKeys,
                                    minValidOpenPlaylistSeq = currentPlaylistCommitSeq + 1L,
                                    reason = reason,
                                    scopeRevision = activeScopeRevision
                                )
                            }

                            if (rfcInitInThisPlaylist.isNotEmpty() ||
                                rfcMediaInThisPlaylist.isNotEmpty() ||
                                rfcInitConflictsThisPlaylist.isNotEmpty() ||
                                rfcMediaConflictsThisPlaylist.isNotEmpty()
                            ) {
                                val samePlaylistRfcRoleAmbiguousKeys = LinkedHashSet<TapResourceKey>()
                                for (normInitKey in rfcInitInThisPlaylist.keys) {
                                    if (normInitKey in rfcMediaInThisPlaylist ||
                                        normInitKey in rfcMediaConflictsThisPlaylist
                                    ) {
                                        samePlaylistRfcRoleAmbiguousKeys.add(normInitKey)
                                    }
                                }
                                for (normInitConflictKey in rfcInitConflictsThisPlaylist) {
                                    if (normInitConflictKey in rfcMediaInThisPlaylist ||
                                        normInitConflictKey in rfcMediaConflictsThisPlaylist
                                    ) {
                                        samePlaylistRfcRoleAmbiguousKeys.add(normInitConflictKey)
                                    }
                                }
                                for (normMediaConflictKey in rfcMediaConflictsThisPlaylist) {
                                    if (normMediaConflictKey in priorActiveRfcInitByNormKey) {
                                        samePlaylistRfcRoleAmbiguousKeys.add(normMediaConflictKey)
                                    }
                                }
                                for (normInitConflictKey in rfcInitConflictsThisPlaylist) {
                                    if (normInitConflictKey in priorActiveRfcMediaByNormKey) {
                                        samePlaylistRfcRoleAmbiguousKeys.add(normInitConflictKey)
                                    }
                                }
                                for (ambiguousNormKey in samePlaylistRfcRoleAmbiguousKeys) {
                                    val initSeg = rfcInitInThisPlaylist[ambiguousNormKey]
                                    val extraInitRaw = initSeg?.let {
                                        TapResourceKey(it.url, it.byteRange?.toTapByteRange())
                                    }
                                    val mediaEntry = rfcMediaInThisPlaylist[ambiguousNormKey]
                                    val extraMediaRaw = mediaEntry?.let { TapResourceKey(it.url, it.byteRange) }
                                    markRfcRoleAmbiguityLocked(
                                        normKey = ambiguousNormKey,
                                        extraRawInitKey = extraInitRaw,
                                        extraRawMediaKey = extraMediaRaw
                                    )
                                }
                                for ((normMediaKey, mediaEntry) in rfcMediaInThisPlaylist) {
                                    if (normMediaKey in rfcMediaConflictsThisPlaylist ||
                                        normMediaKey in samePlaylistRfcRoleAmbiguousKeys
                                    ) {
                                        continue
                                    }
                                    val rawMediaKey = TapResourceKey(mediaEntry.url, mediaEntry.byteRange)
                                    removeConflictKeysMatchingLocked(conflictingRfcFallbackMediaKeys, normMediaKey, rawMediaKey)
                                    removeConflictKeysMatchingLocked(conflictingRfcFallbackInitKeys, normMediaKey, rawMediaKey)
                                    val evictedInitKeys = ArrayList<TapResourceKey>(2)
                                    val revokedInitCacheKeys = LinkedHashSet<String>(2)
                                    if (normMediaKey !in rfcInitInThisPlaylist &&
                                        registeredInitSegmentsRfcFallback.isNotEmpty()
                                    ) {
                                        val initIter = registeredInitSegmentsRfcFallback.entries.iterator()
                                        while (initIter.hasNext()) {
                                            val (k, v) = initIter.next()
                                            if (k.byteRange == normMediaKey.byteRange &&
                                                normalizeUrl(k.url) == normMediaKey.url
                                            ) {
                                                evictedInitKeys.add(k)
                                                revokedInitCacheKeys.add(v.cacheKey)
                                                initIter.remove()
                                            }
                                        }
                                    }
                                    priorActiveRfcInitByNormKey[normMediaKey]?.let { priorInit ->
                                        revokedInitCacheKeys.add(priorInit.cacheKey)
                                    }
                                    for (revokedCacheKey in revokedInitCacheKeys) {
                                        revokeInitCacheKeyLocked(revokedCacheKey)
                                    }
                                    if (normMediaKey in priorActiveRfcInitByNormKey || evictedInitKeys.isNotEmpty()) {
                                        val flipKeys = ArrayList<TapResourceKey>(2 + evictedInitKeys.size)
                                        flipKeys.add(normMediaKey)
                                        flipKeys.add(rawMediaKey)
                                        flipKeys.addAll(evictedInitKeys)
                                        recordRfcConflictHistoryAndTaintLocked(
                                            keys = flipKeys,
                                            minValidOpenPlaylistSeq = currentPlaylistCommitSeq,
                                            reason = DEFINE_ROLE_AMBIGUITY_DROP_REASON,
                                            scopeRevision = activeScopeRevision
                                        )
                                    }
                                }
                                for ((normInitKey, initSeg) in rfcInitInThisPlaylist) {
                                    if (normInitKey in rfcInitConflictsThisPlaylist ||
                                        normInitKey in samePlaylistRfcRoleAmbiguousKeys
                                    ) {
                                        continue
                                    }
                                    val rawInitKey = TapResourceKey(initSeg.url, initSeg.byteRange?.toTapByteRange())
                                    removeConflictKeysMatchingLocked(conflictingRfcFallbackInitKeys, normInitKey, rawInitKey)
                                    removeConflictKeysMatchingLocked(conflictingRfcFallbackMediaKeys, normInitKey, rawInitKey)
                                    val evictedMediaKeys = ArrayList<TapResourceKey>(2)
                                    if (normInitKey !in rfcMediaInThisPlaylist &&
                                        registeredMediaSegmentsRfcFallback.isNotEmpty()
                                    ) {
                                        val mediaIter = registeredMediaSegmentsRfcFallback.entries.iterator()
                                        while (mediaIter.hasNext()) {
                                            val (k, _) = mediaIter.next()
                                            if (k.byteRange == normInitKey.byteRange &&
                                                normalizeUrl(k.url) == normInitKey.url
                                            ) {
                                                evictedMediaKeys.add(k)
                                                mediaIter.remove()
                                            }
                                        }
                                    }
                                    if (normInitKey in priorActiveRfcMediaByNormKey || evictedMediaKeys.isNotEmpty()) {
                                        val flipKeys = ArrayList<TapResourceKey>(2 + evictedMediaKeys.size)
                                        flipKeys.add(normInitKey)
                                        flipKeys.add(rawInitKey)
                                        flipKeys.addAll(evictedMediaKeys)
                                        recordRfcConflictHistoryAndTaintLocked(
                                            keys = flipKeys,
                                            minValidOpenPlaylistSeq = currentPlaylistCommitSeq,
                                            reason = DEFINE_ROLE_AMBIGUITY_DROP_REASON,
                                            scopeRevision = activeScopeRevision
                                        )
                                    }
                                }
                            }

                            if (pendingInitRevocations.isNotEmpty()) {
                                notifyInitRevocations = ArrayList(pendingInitRevocations.values)
                            }
                            if (registeredAnyMedia) {
                                currentScopeHasRegisteredMedia = true
                            }

                            val extractedSpecs = extractPublishedSegmentPartSpecs(
                                media = parsed,
                                sourceScopeKey = scopeKey,
                                sourceScopeRevision = activeScopeRevision,
                                preferMedia3CompatUrls = true
                            )
                            if (evictedRoleAmbiguousSequences.isNotEmpty()) {
                                for (evictedSeq in evictedRoleAmbiguousSequences) {
                                    publishedSegmentPartSpecs.remove(ScopedPublishedSpecKey(scopeKey, evictedSeq))
                                }
                            }
                            val effectiveSpecs = if (evictedRoleAmbiguousSequences.isEmpty()) {
                                extractedSpecs
                            } else {
                                extractedSpecs.filterNot { it.sequenceNumber in evictedRoleAmbiguousSequences }
                            }
                            if (effectiveSpecs.isNotEmpty()) {
                                for (spec in effectiveSpecs) {
                                    publishedSegmentPartSpecs[ScopedPublishedSpecKey(spec.sourceScopeKey, spec.sequenceNumber)] = spec
                                }
                                notifyPartSpecs = effectiveSpecs
                            }
                        } else {
                            for (seg in parsed.segments) {
                                val tapRange = seg.byteRange?.toTapByteRange()
                                val m3Url = seg.media3CompatUrl ?: seg.url
                                evictPrimaryMediaSegmentKeyLocked(m3Url, tapRange)
                                blockPrimaryMediaSegmentKeyLocked(
                                    map = blockedUnverifiedDeltaMediaKeys,
                                    pqMap = blockedUnverifiedDeltaPathQueries,
                                    url = m3Url,
                                    byteRange = tapRange,
                                    reason = UNVERIFIED_DELTA_SKIP_DROP_REASON
                                )
                                if (seg.media3CompatUrl != null && seg.media3CompatUrl != seg.url) {
                                    evictRfcFallbackMediaSegmentKeyLocked(seg.url, tapRange)
                                    blockRfcFallbackMediaSegmentKeyLocked(
                                        map = blockedUnverifiedDeltaRfcFallbackMediaKeys,
                                        url = seg.url,
                                        byteRange = tapRange,
                                        reason = UNVERIFIED_DELTA_SKIP_DROP_REASON
                                    )
                                }
                                publishedSegmentPartSpecs.remove(ScopedPublishedSpecKey(scopeKey, seg.sequenceNumber))
                            }
                            for (part in parsed.partSegments) {
                                val tapRange = part.byteRange?.toTapByteRange()
                                val m3Url = part.media3CompatUrl ?: part.url
                                evictPrimaryMediaSegmentKeyLocked(m3Url, tapRange)
                                blockPrimaryMediaSegmentKeyLocked(
                                    map = blockedUnverifiedDeltaMediaKeys,
                                    pqMap = blockedUnverifiedDeltaPathQueries,
                                    url = m3Url,
                                    byteRange = tapRange,
                                    reason = UNVERIFIED_DELTA_SKIP_DROP_REASON
                                )
                                if (part.media3CompatUrl != null && part.media3CompatUrl != part.url) {
                                    evictRfcFallbackMediaSegmentKeyLocked(part.url, tapRange)
                                    blockRfcFallbackMediaSegmentKeyLocked(
                                        map = blockedUnverifiedDeltaRfcFallbackMediaKeys,
                                        url = part.url,
                                        byteRange = tapRange,
                                        reason = UNVERIFIED_DELTA_SKIP_DROP_REASON
                                    )
                                }
                                publishedSegmentPartSpecs.remove(ScopedPublishedSpecKey(scopeKey, part.parentSequenceNumber))
                            }
                            if (!hasIncompatibleExternalAudio) {
                                notifyDropReason = UNVERIFIED_DELTA_SKIP_DROP_REASON
                            }
                        }

                        val hasTrustedHistoryInScope =
                            lastTrustedDeltaHistoryPlaylist != null &&
                                lastTrustedDeltaHistoryScopeKey == scopeKey
                        if (parsed.hasUnverifiedDeltaSkip) {
                            if (hasTrustedHistoryInScope) {
                                playlistKnown = true
                                // Keep usesFmp4InitMap and latestInitMap 100% unchanged from the
                                // trusted playlist in this scope; NEVER let a rejected unverified
                                // delta playlist's #EXT-X-MAP flip container format!
                                notifyPlaylistFormatResolved = true
                            } else {
                                playlistKnown = false
                                usesFmp4InitMap = false
                                latestInitMap = null
                                // Do NOT fire onPlaylistFormatResolved with an unverified format;
                                // only notify if we must flag incompatible external audio immediately.
                                notifyPlaylistFormatResolved = hasIncompatibleExternalAudio
                            }
                        } else {
                            val urlOnlyFormat = classifyPlaylistContainerOrNull(parsed)
                            val cachedInitForFormat = resolvedLatestPrimaryInit?.let { initSegmentBytesCache[it.cacheKey] }
                                ?: parsed.segments.firstOrNull { !it.isGap }?.initMap?.let { segInit ->
                                    val rawKey = HlsPlaylistParser.HlsInitSegment.cacheKeyForUrl(
                                        effectiveUrl = segInit.media3CompatUrl ?: segInit.url,
                                        byteRange = segInit.byteRange
                                    )
                                    initSegmentBytesCache[buildScopedInitMapCacheKey(scopeKey, activeScopeRevision, rawKey)]
                                }
                                ?: parsed.partSegments.firstOrNull { !it.isPreloadHint && !it.isGap }?.initMap?.let { partInit ->
                                    val rawKey = HlsPlaylistParser.HlsInitSegment.cacheKeyForUrl(
                                        effectiveUrl = partInit.media3CompatUrl ?: partInit.url,
                                        byteRange = partInit.byteRange
                                    )
                                    initSegmentBytesCache[buildScopedInitMapCacheKey(scopeKey, activeScopeRevision, rawKey)]
                                }
                            if (urlOnlyFormat != null) {
                                playlistKnown = true
                                usesFmp4InitMap = urlOnlyFormat ||
                                    (scopeHasUnresolvedInitMap &&
                                        !parsed.segments.any { !it.isGap && classifyContainerFromUrl(it.url) == HlsContainerKind.MPEG_TS })
                                latestInitMap = resolvedLatestPrimaryInit
                                notifyPlaylistFormatResolved = true
                            } else if (cachedInitForFormat != null) {
                                val cachedInitUrl = resolvedLatestPrimaryInit?.url ?: parsed.latestInitMap?.url
                                val sniffedKind = classifySegmentContainer(
                                    segmentUrl = parsed.segments.firstOrNull { !it.isGap }?.url
                                        ?: parsed.partSegments.firstOrNull { !it.isPreloadHint && !it.isGap }?.url,
                                    initMapUrl = cachedInitUrl,
                                    initBytes = cachedInitForFormat.bytes,
                                    hasInitMap = true
                                )
                                playlistKnown = true
                                usesFmp4InitMap = (sniffedKind != HlsContainerKind.MPEG_TS)
                                latestInitMap = resolvedLatestPrimaryInit
                                notifyPlaylistFormatResolved = true
                            } else if (!scopeChanged && playlistKnown) {
                                latestInitMap = resolvedLatestPrimaryInit
                                notifyPlaylistFormatResolved = true
                            } else {
                                // Ambiguous extension-less #EXT-X-MAP with no cached init bytes yet:
                                // defer locking usesFmp4InitMap until actual init or media bytes arrive.
                                playlistKnown = false
                                usesFmp4InitMap = false
                                latestInitMap = resolvedLatestPrimaryInit
                                notifyPlaylistFormatResolved = hasIncompatibleExternalAudio
                            }
                        }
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
            if (notifyInitRevocations.isNotEmpty()) {
                for (revocation in notifyInitRevocations) {
                    beforeInitRevokedCallbackDispatchForTest?.invoke(
                        revocation.cacheKey,
                        revocation.revokedUpToCommitVersion
                    )
                    listener.onInitSegmentRevoked(
                        sourceGeneration = sourceGeneration,
                        cacheKey = revocation.cacheKey,
                        sourceScopeRevision = revocation.sourceScopeRevision,
                        revokedUpToCommitVersion = revocation.revokedUpToCommitVersion
                    )
                }
            }
            if (notifyPlaylistFormatResolved) {
                listener.onPlaylistFormatResolved(
                    sourceGeneration = sourceGeneration,
                    usesFmp4InitMap = notifyUsesInitMap,
                    hasIncompatibleExternalAudio = notifyIncompatibleAudio,
                    sourceScopeRevision = dispatchMinScopeRevision
                )
            }
            if (notifyPartSpecs.isNotEmpty() && !notifyIncompatibleAudio) {
                listener.onPublishedSegmentPartSpecs(
                    sourceGeneration = sourceGeneration,
                    specs = notifyPartSpecs
                )
            }
            val dropReason = notifyDropReason
            if (dropReason != null && !notifyIncompatibleAudio) {
                listener.onMediaSegmentDropped(
                    sourceGeneration = sourceGeneration,
                    reason = dropReason,
                    sourceScopeRevision = dispatchMinScopeRevision
                )
            }
        }
    }

    private fun isInitCommitSupersededLocked(cacheKey: String, commitVersion: Long): Boolean {
        if (commitVersion <= 0L) return false
        val cached = initSegmentBytesCache[cacheKey]
        if (cached == null || cached.commitVersion != commitVersion) return true
        val latestVersion = latestInitCommitVersionByKey[cacheKey]
        if (latestVersion != null) {
            if (latestVersion > commitVersion) return true
        } else if (maxEvictedInitCommitVersion >= commitVersion) {
            return true
        }
        return false
    }

    fun onInitSegmentLoaded(
        sourceGeneration: Long,
        initSegment: RegisteredInitSegment,
        bytes: ByteArray,
        sourceScopeRevision: Long = 0L,
        requestUrl: String = initSegment.url,
        resolvedUrl: String = initSegment.url,
        openStartPlaylistSeq: Long = -1L,
        captureToken: InFlightCaptureToken? = null,
        openOrder: Long = captureToken?.captureOpenOrder ?: 0L
    ) {
        if (initSegment.hasInvalidByteRange) return
        if (bytes.isEmpty() || bytes.size > MAX_INIT_SEGMENT_BYTES) return
        if (sourceGeneration != currentSourceGeneration) return

        var reg: ListenerRegistration? = null
        var effectiveScopeRevision = 0L
        var conflictDropReason: String? = null
        var committedVersion = 0L
        var shouldNotifyFormatResolved = false
        var resolvedUsesFmp4 = false
        var resolvedIncompatibleAudio = false
        synchronized(lock) {
            if (sourceGeneration != currentSourceGeneration) return
            val effectiveRequestUrl = requestUrl.ifEmpty { initSegment.url }
            val initAliasConflict = captureToken?.invalidatedDropReason
                ?: findPrimaryAliasConflictDropReasonLocked(
                    requestUrl = effectiveRequestUrl,
                    resolvedUrl = resolvedUrl,
                    byteRange = initSegment.byteRange,
                    matchedInit = initSegment,
                    matchedMedia = null
                )
                ?: findInitConflictDropReasonLocked(
                    requestUrl = effectiveRequestUrl,
                    resolvedUrl = resolvedUrl,
                    byteRange = initSegment.byteRange,
                    matchedInit = initSegment,
                    matchedMedia = null,
                    openStartPlaylistSeq = openStartPlaylistSeq,
                    captureToken = captureToken,
                    checkEvictionWatermark = captureToken == null || !captureToken.boundAndVerified
                )
            if (initAliasConflict != null) {
                val effectiveConflictRevision =
                    initSegment.sourceScopeRevision.takeIf { it > 0L } ?: sourceScopeRevision
                if (!hasIncompatibleExternalAudio &&
                    !isPlaybackStoppingOrSwitchingLocked(sourceGeneration, effectiveConflictRevision)
                ) {
                    effectiveScopeRevision = if (effectiveConflictRevision > 0L) {
                        effectiveConflictRevision
                    } else {
                        currentSourceScopeRevision
                    }
                    conflictDropReason = initAliasConflict
                    reg = acquireActiveRegistrationLocked()
                }
                if (reg == null) return
            } else if (isResolvedUrlConflictingExternalAudioLocked(effectiveRequestUrl, resolvedUrl, initSegment.byteRange) ||
                hasRedirectRoleConflictLocked(
                    requestUrl = effectiveRequestUrl,
                    resolvedUrl = resolvedUrl,
                    byteRange = initSegment.byteRange,
                    pinnedInit = initSegment,
                    pinnedMedia = null
                )
            ) {
                val effectiveConflictRevision =
                    initSegment.sourceScopeRevision.takeIf { it > 0L } ?: sourceScopeRevision
                val isExactBoundInit = exactMatchesUrlAndRange(
                    segmentUrl = initSegment.url,
                    segmentByteRange = initSegment.byteRange,
                    requestUrl = effectiveRequestUrl,
                    resolvedUrl = "",
                    byteRange = initSegment.byteRange
                )
                if (isExactBoundInit &&
                    !isPlaybackStoppingOrSwitchingLocked(sourceGeneration, effectiveConflictRevision)
                ) {
                    effectiveScopeRevision = if (effectiveConflictRevision > 0L) {
                        effectiveConflictRevision
                    } else {
                        currentSourceScopeRevision
                    }
                    val recoveryKey = initSegment.cacheKey.takeIf { it.isNotEmpty() }?.let { "init:$it" }
                    conflictDropReason = encodeDropReason(
                        displayReason = "共享 HLS 初始化分片重定向至冲突资源，已跳过异常响应",
                        recoveryKey = recoveryKey
                    )
                    reg = acquireActiveRegistrationLocked()
                }
                if (reg == null) return
            } else {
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
                val actualOpenStartSeq = when {
                    captureToken != null && captureToken.openStartPlaylistSeq >= 0L -> captureToken.openStartPlaylistSeq
                    openStartPlaylistSeq >= 0L -> openStartPlaylistSeq
                    else -> initSegment.registeredAtPlaylistSeq.coerceAtLeast(0L)
                }
                val actualOpenOrder = when {
                    openOrder > 0L -> openOrder
                    captureToken != null && captureToken.captureOpenOrder > 0L -> captureToken.captureOpenOrder
                    else -> 0L
                }
                if (captureToken?.supersededByNewerInit == true) {
                    // Actively superseded by a newer in-flight init commit for the same cache key.
                    return
                }
                val committedAge = CommittedInitOpenAge(
                    openStartPlaylistSeq = maxOf(actualOpenStartSeq, 0L),
                    openOrder = actualOpenOrder
                )
                val existingOpenAge = latestCommittedInitOpenAgeByKey[initSegment.cacheKey]
                if (existingOpenAge != null) {
                    if (existingOpenAge.isStrictlyNewerThan(committedAge.openStartPlaylistSeq, committedAge.openOrder)) {
                        return
                    }
                } else {
                    val evictedOpenAge = maxEvictedCommittedInitOpenAge
                    if (evictedOpenAge != null &&
                        evictedOpenAge.isStrictlyNewerThan(committedAge.openStartPlaylistSeq, committedAge.openOrder)
                    ) {
                        return
                    }
                }
                val existingCached = initSegmentBytesCache[initSegment.cacheKey]
                if (existingCached != null) {
                    val existingIsStrictlyNewer =
                        existingCached.openStartPlaylistSeq > actualOpenStartSeq ||
                            (existingCached.openStartPlaylistSeq == actualOpenStartSeq &&
                                actualOpenOrder > 0L &&
                                existingCached.openOrder > actualOpenOrder)
                    if (existingIsStrictlyNewer) {
                        // Older init request MUST NEVER overwrite a cached init committed by a
                        // newer request (either strictly newer openStartPlaylistSeq or newer
                        // captureOpenOrder within the same playlist sequence).
                        return
                    }
                }
                latestCommittedInitOpenAgeByKey[initSegment.cacheKey] = committedAge
                if (activeInFlightCaptures.isNotEmpty()) {
                    val committedNormUrl = normalizeUrl(initSegment.url)
                    for (token in activeInFlightCaptures) {
                        if (token === captureToken || token.supersededByNewerInit) continue
                        if (token.sourceGeneration != sourceGeneration) continue
                        if (effectiveScopeRevision > 0L &&
                            token.openStartScopeRevision > 0L &&
                            token.openStartScopeRevision != effectiveScopeRevision
                        ) {
                            continue
                        }
                        if (token.boundRole == InFlightCaptureToken.BoundCaptureRole.MEDIA) continue
                        val matchesSameInit =
                            (token.boundInitCacheKey.isNotEmpty() && token.boundInitCacheKey == initSegment.cacheKey) ||
                                exactMatchesUrlAndRange(
                                    segmentUrl = initSegment.url,
                                    segmentByteRange = initSegment.byteRange,
                                    requestUrl = token.boundKeyUrl,
                                    resolvedUrl = token.resolvedUrl,
                                    byteRange = token.boundByteRange
                                ) ||
                                exactMatchesUrlAndRange(
                                    segmentUrl = initSegment.url,
                                    segmentByteRange = initSegment.byteRange,
                                    requestUrl = token.requestUrl,
                                    resolvedUrl = "",
                                    byteRange = token.requestByteRange
                                ) ||
                                (token.boundKeyUrl.isNotEmpty() &&
                                    token.boundByteRange == initSegment.byteRange &&
                                    normalizeUrl(token.boundKeyUrl) == committedNormUrl)
                        if (!matchesSameInit) continue
                        val tokenOpenSeq = token.openStartPlaylistSeq.coerceAtLeast(0L)
                        if (committedAge.isStrictlyNewerThan(tokenOpenSeq, token.captureOpenOrder)) {
                            token.supersededByNewerInit = true
                        }
                    }
                }
                committedVersion = ++nextInitCommitVersion
                latestInitCommitVersionByKey[initSegment.cacheKey] = committedVersion
                initSegmentBytesCache[initSegment.cacheKey] = CachedInitSegmentBytes(
                    bytes = bytes,
                    openStartPlaylistSeq = maxOf(actualOpenStartSeq, 0L),
                    openOrder = actualOpenOrder,
                    commitVersion = committedVersion,
                    sourceScopeRevision = effectiveScopeRevision
                )
                if (latestInitMap == null) {
                    latestInitMap = initSegment
                }
                val initContainerKind = classifySegmentContainer(
                    segmentUrl = null,
                    initMapUrl = initSegment.url,
                    initBytes = bytes,
                    hasInitMap = true
                )
                resolvedUsesFmp4 = (initContainerKind != HlsContainerKind.MPEG_TS)
                resolvedIncompatibleAudio = hasIncompatibleExternalAudio
                shouldNotifyFormatResolved = !playlistKnown
                playlistKnown = true
                usesFmp4InitMap = resolvedUsesFmp4
                reg = acquireActiveRegistrationLocked()?.also { active ->
                    active.deliveredInitKeys.add(initSegment.cacheKey)
                }
            }
        }

        val activeReg = reg ?: return
        val dropReason = conflictDropReason
        if (dropReason != null) {
            dispatchWithBarrier(
                activeReg,
                expectedSourceGeneration = sourceGeneration,
                minScopeRevision = effectiveScopeRevision
            ) { listener ->
                listener.onMediaSegmentDropped(
                    sourceGeneration = sourceGeneration,
                    reason = dropReason,
                    sourceScopeRevision = effectiveScopeRevision
                )
            }
            return
        }
        beforeInitCallbackDispatchForTest?.invoke(initSegment.cacheKey, committedVersion)
        dispatchWithBarrier(
            activeReg,
            expectedSourceGeneration = sourceGeneration,
            minScopeRevision = effectiveScopeRevision
        ) { listener ->
            val superseded = synchronized(lock) {
                isInitCommitSupersededLocked(initSegment.cacheKey, committedVersion)
            }
            if (!superseded) {
                if (shouldNotifyFormatResolved) {
                    listener.onPlaylistFormatResolved(
                        sourceGeneration = sourceGeneration,
                        usesFmp4InitMap = resolvedUsesFmp4,
                        hasIncompatibleExternalAudio = resolvedIncompatibleAudio,
                        sourceScopeRevision = effectiveScopeRevision
                    )
                }
                listener.onInitSegment(
                    sourceGeneration = sourceGeneration,
                    cacheKey = initSegment.cacheKey,
                    url = initSegment.url,
                    byteRange = initSegment.byteRange,
                    bytes = bytes,
                    sourceScopeRevision = effectiveScopeRevision,
                    initCommitVersion = committedVersion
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
        openedScopeRevision: Long = 0L,
        openStartPlaylistSeq: Long = -1L,
        captureToken: InFlightCaptureToken? = null
    ) {
        if (sourceGeneration != currentSourceGeneration) return
        if (totalBytes <= 0) {
            var conflictDropReg: ListenerRegistration? = null
            var conflictDropReason: String? = null
            var conflictDropRevision = 0L
            synchronized(lock) {
                if (sourceGeneration != currentSourceGeneration) return
                val blockedOrConflictZero = captureToken?.invalidatedDropReason
                    ?: findBlockedOrConflictMediaReasonLocked(
                        requestUrl = requestUrl,
                        resolvedUrl = resolvedUrl,
                        byteRange = requestByteRange,
                        matchedAtOpen = matchedAtOpen,
                        openStartPlaylistSeq = openStartPlaylistSeq,
                        captureToken = captureToken,
                        checkEvictionWatermark = matchedAtOpen != null &&
                            (captureToken == null || !captureToken.boundAndVerified)
                    )
                if (blockedOrConflictZero != null) {
                    val effectiveRevision = matchedAtOpen?.sourceScopeRevision?.takeIf { it > 0L } ?: openedScopeRevision
                    if (!isPlaybackStoppingOrSwitchingLocked(sourceGeneration, effectiveRevision)) {
                        conflictDropRevision = if (effectiveRevision > 0L) {
                            effectiveRevision
                        } else {
                            currentSourceScopeRevision
                        }
                        conflictDropReason = blockedOrConflictZero
                        conflictDropReg = acquireActiveRegistrationLocked()
                    }
                    if (conflictDropReg == null) return
                } else if (isResolvedUrlConflictingExternalAudioLocked(requestUrl, resolvedUrl, requestByteRange) ||
                    hasRedirectRoleConflictLocked(
                        requestUrl = requestUrl,
                        resolvedUrl = resolvedUrl,
                        byteRange = requestByteRange,
                        pinnedInit = null,
                        pinnedMedia = matchedAtOpen
                    )
                ) {
                    val exactBoundMedia = resolveExactBoundMediaForConflictLocked(
                        requestUrl = requestUrl,
                        requestByteRange = requestByteRange,
                        matchedAtOpen = matchedAtOpen
                    )
                    if (exactBoundMedia != null) {
                        val effectiveConflictRevision =
                            exactBoundMedia.sourceScopeRevision.takeIf { it > 0L } ?: openedScopeRevision
                        if (!isPlaybackStoppingOrSwitchingLocked(sourceGeneration, effectiveConflictRevision)) {
                            conflictDropRevision = if (effectiveConflictRevision > 0L) {
                                effectiveConflictRevision
                            } else {
                                currentSourceScopeRevision
                            }
                            conflictDropReason = encodeDropReason(
                                displayReason = "共享 HLS 分片重定向至冲突资源，已跳过异常响应",
                                recoveryKey = buildMediaDropRecoveryKey(
                                    mediaSeg = exactBoundMedia,
                                    requestUrl = requestUrl,
                                    requestByteRange = requestByteRange
                                )
                            )
                            conflictDropReg = acquireActiveRegistrationLocked()
                        }
                    }
                    if (conflictDropReg == null) return
                } else {
                    val exactVideoOverride = !hasIncompatibleExternalAudio && (
                        (matchedAtOpen != null &&
                            matchedAtOpen.sourceScopeRevision > 0L &&
                            matchedAtOpen.sourceScopeRevision == currentSourceScopeRevision &&
                            exactMatchesUrlAndRange(
                                segmentUrl = matchedAtOpen.url,
                                segmentByteRange = matchedAtOpen.byteRange,
                                requestUrl = requestUrl,
                                resolvedUrl = resolvedUrl,
                                byteRange = requestByteRange
                            )) ||
                            findExactCurrentScopeMediaSegmentLocked(
                                requestUrl = requestUrl,
                                resolvedUrl = resolvedUrl,
                                byteRange = requestByteRange
                            ) != null
                        )
                    if (!exactVideoOverride &&
                        isExternalAudioResourceLocked(requestUrl, resolvedUrl, requestByteRange)
                    ) {
                        return
                    }
                    if (matchedAtOpen == null &&
                        playlistKnown &&
                        currentScopeHasRegisteredMedia &&
                        unresolvedScopeDropReasonOrNull() == null &&
                        findMediaSegmentLocked(
                            requestUrl = requestUrl,
                            resolvedUrl = resolvedUrl,
                            byteRange = requestByteRange,
                            maxScopeRevision = openedScopeRevision
                        ) == null
                    ) {
                        return
                    }
                }
            }
            val dropReg = conflictDropReg
            val dropMsg = conflictDropReason
            if (dropReg != null && dropMsg != null) {
                dispatchWithBarrier(
                    dropReg,
                    expectedSourceGeneration = sourceGeneration,
                    minScopeRevision = conflictDropRevision
                ) { listener ->
                    listener.onMediaSegmentDropped(
                        sourceGeneration = sourceGeneration,
                        reason = dropMsg,
                        sourceScopeRevision = conflictDropRevision
                    )
                }
                return
            }
            val effectiveRevision = matchedAtOpen?.sourceScopeRevision?.takeIf { it > 0L } ?: openedScopeRevision
            val recoveryKey = buildMediaDropRecoveryKey(
                mediaSeg = matchedAtOpen,
                requestUrl = requestUrl.ifEmpty { resolvedUrl },
                requestByteRange = requestByteRange,
                fallbackScopeKey = currentSourceScopeKey,
                fallbackScopeRevision = effectiveRevision
            )
            onMediaSegmentDropped(
                sourceGeneration = sourceGeneration,
                reason = encodeDropReason("HLS 分片返回空内容（0 字节）", recoveryKey),
                sourceScopeRevision = effectiveRevision
            )
            return
        }
        if (activeListener == null || hasIncompatibleExternalAudio) return

        var tappedSegment: HlsTappedSegment? = null
        var pendingCachedInitSeg: RegisteredInitSegment? = null
        var pendingCachedInitBytes: ByteArray? = null
        var pendingCachedInitCommitVersion = 0L
        var pendingCachedInitScopeRevision = 0L
        var shouldNotifyFormatResolved = false
        var notifyResolvedUsesFmp4 = false
        var notifyResolvedIncompatibleAudio = false
        var dropReason: String? = null
        var dropScopeRevision = 0L
        val reg: ListenerRegistration
        synchronized(lock) {
            if (sourceGeneration != currentSourceGeneration || hasIncompatibleExternalAudio) return

            if (openedScopeRevision > 0L && openedScopeRevision < currentSourceScopeRevision) {
                // Late segment from an earlier rendition within the same generation: reject
                // BEFORE any fallback findMediaSegmentLocked so we never rebind to a newer rendition!
                return
            }
            // Enforce blocked (unresolved-init / unverified-delta), token invalidation, AND
            // alias-colliding / superseded segments at EOF BEFORE accepting matchedAtOpen so
            // same-scope refreshes during an in-flight read NEVER leak bare or ambiguous media bytes!
            val blockedOrConflictReason = captureToken?.invalidatedDropReason
                ?: findBlockedOrConflictMediaReasonLocked(
                    requestUrl = requestUrl,
                    resolvedUrl = resolvedUrl,
                    byteRange = requestByteRange,
                    matchedAtOpen = matchedAtOpen,
                    openStartPlaylistSeq = openStartPlaylistSeq,
                    captureToken = captureToken,
                    checkEvictionWatermark = matchedAtOpen != null &&
                        (captureToken == null || !captureToken.boundAndVerified)
                )
            if (blockedOrConflictReason != null) {
                val effectiveOpenRevision = matchedAtOpen?.sourceScopeRevision?.takeIf { it > 0L } ?: openedScopeRevision
                if (effectiveOpenRevision > 0L && effectiveOpenRevision < currentSourceScopeRevision) {
                    return
                }
                val effectiveScopeRevision = if (effectiveOpenRevision > 0L) {
                    effectiveOpenRevision
                } else {
                    currentSourceScopeRevision
                }
                if (isPlaybackStoppingOrSwitchingLocked(sourceGeneration, effectiveScopeRevision)) {
                    return
                }
                dropReason = blockedOrConflictReason
                dropScopeRevision = effectiveScopeRevision
                reg = acquireActiveRegistrationLocked() ?: return
            } else if (isResolvedUrlConflictingExternalAudioLocked(requestUrl, resolvedUrl, requestByteRange) ||
                hasRedirectRoleConflictLocked(
                    requestUrl = requestUrl,
                    resolvedUrl = resolvedUrl,
                    byteRange = requestByteRange,
                    pinnedInit = null,
                    pinnedMedia = matchedAtOpen
                )
            ) {
                val exactBoundMedia = resolveExactBoundMediaForConflictLocked(
                    requestUrl = requestUrl,
                    requestByteRange = requestByteRange,
                    matchedAtOpen = matchedAtOpen
                ) ?: return
                val effectiveConflictRevision =
                    exactBoundMedia.sourceScopeRevision.takeIf { it > 0L } ?: openedScopeRevision
                if (isPlaybackStoppingOrSwitchingLocked(sourceGeneration, effectiveConflictRevision)) {
                    return
                }
                dropScopeRevision = if (effectiveConflictRevision > 0L) {
                    effectiveConflictRevision
                } else {
                    currentSourceScopeRevision
                }
                dropReason = encodeDropReason(
                    displayReason = "共享 HLS 分片重定向至冲突资源，已跳过异常响应",
                    recoveryKey = buildMediaDropRecoveryKey(
                        mediaSeg = exactBoundMedia,
                        requestUrl = requestUrl,
                        requestByteRange = requestByteRange
                    )
                )
                reg = acquireActiveRegistrationLocked() ?: return
            } else {
                // Reject confirmed external audio BEFORE any host-ignoring path+query fallback lookup:
                // ONLY an exact host+resource+byteRange match in the current active video scope may override!
                val exactVideoOverride =
                    (matchedAtOpen != null &&
                        matchedAtOpen.sourceScopeRevision > 0L &&
                        matchedAtOpen.sourceScopeRevision == currentSourceScopeRevision &&
                        exactMatchesUrlAndRange(
                            segmentUrl = matchedAtOpen.url,
                            segmentByteRange = matchedAtOpen.byteRange,
                            requestUrl = requestUrl,
                            resolvedUrl = resolvedUrl,
                            byteRange = requestByteRange
                        )) ||
                        findExactCurrentScopeMediaSegmentLocked(
                            requestUrl = requestUrl,
                            resolvedUrl = resolvedUrl,
                            byteRange = requestByteRange
                        ) != null
                if (!exactVideoOverride &&
                    isExternalAudioResourceLocked(requestUrl, resolvedUrl, requestByteRange)
                ) {
                    return
                }
                val meta = matchedAtOpen ?: findMediaSegmentLocked(
                    requestUrl = requestUrl,
                    resolvedUrl = resolvedUrl,
                    byteRange = requestByteRange,
                    maxScopeRevision = openedScopeRevision
                )
                val metaScopeRevision = meta?.sourceScopeRevision ?: 0L
                val effectiveOpenRevision = if (metaScopeRevision > 0L) metaScopeRevision else openedScopeRevision
                if (effectiveOpenRevision > 0L && effectiveOpenRevision < currentSourceScopeRevision) {
                    // Late segment from an earlier rendition within the same generation (e.g. rendition A
                    // finished after rendition B became active): drop silently so we never revert scope back to A.
                    return
                }
                if (meta == null && effectiveOpenRevision == 0L && currentSourceScopeRevision > 0L) {
                    return
                }
                val effectiveScopeRevision = if (effectiveOpenRevision > 0L) {
                    effectiveOpenRevision
                } else {
                    currentSourceScopeRevision
                }
                val unresolvedReason = unresolvedScopeDropReasonOrNull()
                val fallbackMetaConflict = if (matchedAtOpen == null && meta != null) {
                    findBlockedOrConflictMediaReasonLocked(
                        requestUrl = requestUrl,
                        resolvedUrl = resolvedUrl,
                        byteRange = requestByteRange,
                        matchedAtOpen = meta,
                        openStartPlaylistSeq = openStartPlaylistSeq,
                        captureToken = captureToken,
                        checkEvictionWatermark = captureToken == null || !captureToken.boundAndVerified
                    ) ?: if ((captureToken == null || !captureToken.boundAtOpen) &&
                        openStartPlaylistSeq >= 0L &&
                        meta.roleEstablishedAtPlaylistSeq > 0L &&
                        openStartPlaylistSeq < meta.roleEstablishedAtPlaylistSeq
                    ) {
                        DEFINE_ROLE_AMBIGUITY_DROP_REASON
                    } else {
                        null
                    }
                } else {
                    null
                }
                if (fallbackMetaConflict != null) {
                    if (isPlaybackStoppingOrSwitchingLocked(sourceGeneration, effectiveScopeRevision)) {
                        return
                    }
                    dropReason = fallbackMetaConflict
                    dropScopeRevision = effectiveScopeRevision
                    reg = acquireActiveRegistrationLocked() ?: return
                } else if (meta == null &&
                    (currentScopeHasUnverifiedDeltaSkip ||
                        (playlistKnown &&
                            (currentScopeHasRegisteredMedia ||
                                currentScopeHasUnresolvedPlaylistVariables ||
                                currentScopeHasUnresolvedInitMap)))
                ) {
                    if (unresolvedReason != null &&
                        !isPlaybackStoppingOrSwitchingLocked(sourceGeneration, effectiveScopeRevision)
                    ) {
                        dropReason = unresolvedReason
                        dropScopeRevision = effectiveScopeRevision
                        reg = acquireActiveRegistrationLocked() ?: return
                    } else {
                        // Active scope already has a known media playlist with registered segments/parts;
                        // drop unregistered segments silently so an uncommitted variant's segments can never
                        // leak under the active scope with sequenceNumber == null.
                        return
                    }
                } else {
                    val rawInitMap = if (meta != null) meta.initMap else latestInitMap
                    val initMap = resolveEffectiveInitForCacheLocked(rawInitMap)
                    val initConflictReason = initMap?.let(::findInitConflictDropReasonForEntryLocked)
                    if (initConflictReason != null) {
                        dropReason = initConflictReason
                        dropScopeRevision = effectiveScopeRevision
                        reg = acquireActiveRegistrationLocked() ?: return
                    } else if (meta?.hasInvalidByteRange == true || meta?.initMap?.hasInvalidByteRange == true) {
                        dropReason = "Invalid #EXT-X-BYTERANGE declaration in HLS playlist"
                        dropScopeRevision = effectiveScopeRevision
                        reg = acquireActiveRegistrationLocked() ?: return
                    } else if (initMap?.hasInvalidByteRange == true) {
                        dropReason = "Invalid #EXT-X-MAP BYTERANGE declaration in HLS playlist"
                        dropScopeRevision = effectiveScopeRevision
                        reg = acquireActiveRegistrationLocked() ?: return
                    } else {
                        val effectiveUrl = meta?.url ?: requestUrl.ifEmpty { resolvedUrl }
                        val effectiveRange = meta?.byteRange ?: requestByteRange
                        val effectiveScopeKey = meta?.sourceScopeKey?.ifEmpty { currentSourceScopeKey }
                            ?.ifEmpty { "gen:$sourceGeneration" }
                            ?: currentSourceScopeKey.ifEmpty { "gen:$sourceGeneration" }
                        val cachedInitEntry = initMap?.let { initSegmentBytesCache[it.cacheKey] }
                        val minRequiredInitCommitVersion = if (initMap == null || initMap.cacheKey.isEmpty()) {
                            0L
                        } else {
                            val segInitKey = initMap.cacheKey
                            val keyRevoked = latestRevokedInitCommitVersionByKey[segInitKey] ?: 0L
                            val liveCommitVersion = cachedInitEntry?.commitVersion ?: 0L
                            when {
                                keyRevoked > 0L -> maxOf(keyRevoked + 1L, liveCommitVersion)
                                liveCommitVersion > 0L -> liveCommitVersion
                                maxEvictedRevokedInitCommitVersion > 0L -> maxEvictedRevokedInitCommitVersion + 1L
                                else -> 0L
                            }
                        }
                        val adjudication = adjudicateSegmentContainer(
                            segmentUrl = effectiveUrl,
                            initMapUrl = initMap?.url,
                            initBytes = cachedInitEntry?.bytes,
                            mediaChunks = chunks,
                            mediaChunkLengths = chunkLengths,
                            mediaTotalBytes = totalBytes,
                            hasInitMap = if (meta != null) meta.initMap != null else (initMap != null || usesFmp4InitMap)
                        )
                        val effectiveUsesInitMap = adjudication.kind == HlsContainerKind.FMP4
                        if (!playlistKnown &&
                            !adjudication.hasInitMediaConflict &&
                            adjudication.kind != HlsContainerKind.UNKNOWN
                        ) {
                            playlistKnown = true
                            usesFmp4InitMap = effectiveUsesInitMap
                            shouldNotifyFormatResolved = true
                            notifyResolvedUsesFmp4 = effectiveUsesInitMap
                            notifyResolvedIncompatibleAudio = hasIncompatibleExternalAudio
                        }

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
                            sourceScopeRevision = effectiveScopeRevision,
                            minRequiredInitCommitVersion = minRequiredInitCommitVersion
                        )
                        reg = acquireActiveRegistrationLocked() ?: return
                        if (initMap != null && !reg.deliveredInitKeys.contains(initMap.cacheKey)) {
                            if (cachedInitEntry != null && cachedInitEntry.bytes.isNotEmpty()) {
                                reg.deliveredInitKeys.add(initMap.cacheKey)
                                pendingCachedInitSeg = initMap
                                pendingCachedInitBytes = cachedInitEntry.bytes
                                pendingCachedInitCommitVersion = cachedInitEntry.commitVersion
                                pendingCachedInitScopeRevision = if (cachedInitEntry.sourceScopeRevision > 0L) {
                                    cachedInitEntry.sourceScopeRevision
                                } else {
                                    effectiveScopeRevision
                                }
                            }
                        }
                    }
                }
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
        val cachedInitSeg = pendingCachedInitSeg
        val cachedInitBytes = pendingCachedInitBytes
        val cachedInitVersion = pendingCachedInitCommitVersion
        val cachedInitScopeRev = pendingCachedInitScopeRevision
        dispatchWithBarrier(
            reg,
            expectedSourceGeneration = sourceGeneration,
            minScopeRevision = segment.sourceScopeRevision
        ) { listener ->
            if (shouldNotifyFormatResolved) {
                listener.onPlaylistFormatResolved(
                    sourceGeneration = sourceGeneration,
                    usesFmp4InitMap = notifyResolvedUsesFmp4,
                    hasIncompatibleExternalAudio = notifyResolvedIncompatibleAudio,
                    sourceScopeRevision = segment.sourceScopeRevision
                )
            }
            if (cachedInitSeg != null && cachedInitBytes != null) {
                val superseded = synchronized(lock) {
                    isInitCommitSupersededLocked(cachedInitSeg.cacheKey, cachedInitVersion)
                }
                if (!superseded) {
                    listener.onInitSegment(
                        sourceGeneration = sourceGeneration,
                        cacheKey = cachedInitSeg.cacheKey,
                        url = cachedInitSeg.url,
                        byteRange = cachedInitSeg.byteRange,
                        bytes = cachedInitBytes,
                        sourceScopeRevision = cachedInitScopeRev,
                        initCommitVersion = cachedInitVersion
                    )
                }
            }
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

    private fun evictPrimaryMediaSegmentKeyLocked(
        url: String,
        byteRange: HlsTapByteRange?
    ) {
        if (url.isEmpty()) return
        val key = TapResourceKey(url, byteRange)
        registeredMediaSegments.remove(key)?.let { removed ->
            unindexMediaSegmentLocked(key, removed)
        }
        conflictingPrimaryMediaKeys.remove(key)
        val norm = normalizeUrl(url)
        if (norm != url && norm.isNotEmpty()) {
            val normKey = TapResourceKey(norm, byteRange)
            registeredMediaSegments.remove(normKey)?.let { removed ->
                unindexMediaSegmentLocked(normKey, removed)
            }
            conflictingPrimaryMediaKeys.remove(normKey)
        }
    }

    private fun evictRfcFallbackMediaSegmentKeyLocked(
        url: String,
        byteRange: HlsTapByteRange?
    ) {
        if (url.isEmpty()) return
        val key = TapResourceKey(url, byteRange)
        registeredMediaSegmentsRfcFallback.remove(key)
        conflictingRfcFallbackMediaKeys.remove(key)
        val norm = normalizeUrl(url)
        if (norm != url && norm.isNotEmpty()) {
            val normKey = TapResourceKey(norm, byteRange)
            registeredMediaSegmentsRfcFallback.remove(normKey)
            conflictingRfcFallbackMediaKeys.remove(normKey)
        }
    }

    private fun blockPrimaryMediaSegmentKeyLocked(
        map: MutableMap<TapResourceKey, String>,
        pqMap: MutableMap<TapResourceKey, String>,
        url: String,
        byteRange: HlsTapByteRange?,
        reason: String
    ) {
        if (url.isEmpty()) return
        map[TapResourceKey(url, byteRange)] = reason
        val norm = normalizeUrl(url)
        if (norm != url && norm.isNotEmpty()) {
            map[TapResourceKey(norm, byteRange)] = reason
        }
        val pq = extractPathAndQuery(url)
        if (pq.isNotEmpty()) {
            pqMap[TapResourceKey(pq, byteRange)] = reason
        }
    }

    private fun unblockPrimaryMediaSegmentKeyLocked(
        url: String,
        byteRange: HlsTapByteRange?
    ) {
        if (url.isEmpty()) return
        val key = TapResourceKey(url, byteRange)
        blockedUnresolvedInitMediaKeys.remove(key)
        blockedUnverifiedDeltaMediaKeys.remove(key)
        val norm = normalizeUrl(url)
        if (norm != url && norm.isNotEmpty()) {
            val normKey = TapResourceKey(norm, byteRange)
            blockedUnresolvedInitMediaKeys.remove(normKey)
            blockedUnverifiedDeltaMediaKeys.remove(normKey)
        }
        val pq = extractPathAndQuery(url)
        if (pq.isNotEmpty()) {
            val pqKey = TapResourceKey(pq, byteRange)
            blockedUnresolvedInitPathQueries.remove(pqKey)
            blockedUnverifiedDeltaPathQueries.remove(pqKey)
        }
    }

    private fun blockRfcFallbackMediaSegmentKeyLocked(
        map: MutableMap<TapResourceKey, String>,
        url: String,
        byteRange: HlsTapByteRange?,
        reason: String
    ) {
        if (url.isEmpty()) return
        map[TapResourceKey(url, byteRange)] = reason
        val norm = normalizeUrl(url)
        if (norm != url && norm.isNotEmpty()) {
            map[TapResourceKey(norm, byteRange)] = reason
        }
    }

    private fun unblockRfcFallbackMediaSegmentKeyLocked(
        url: String,
        byteRange: HlsTapByteRange?
    ) {
        if (url.isEmpty()) return
        val key = TapResourceKey(url, byteRange)
        blockedUnresolvedInitRfcFallbackMediaKeys.remove(key)
        blockedUnverifiedDeltaRfcFallbackMediaKeys.remove(key)
        val norm = normalizeUrl(url)
        if (norm != url && norm.isNotEmpty()) {
            val normKey = TapResourceKey(norm, byteRange)
            blockedUnresolvedInitRfcFallbackMediaKeys.remove(normKey)
            blockedUnverifiedDeltaRfcFallbackMediaKeys.remove(normKey)
        }
    }

    private fun removeConflictKeysMatchingLocked(
        map: MutableMap<TapResourceKey, String>,
        normKey: TapResourceKey,
        extraRawKey: TapResourceKey? = null
    ) {
        if (map.isEmpty()) return
        map.remove(normKey)
        if (extraRawKey != null && extraRawKey != normKey) {
            map.remove(extraRawKey)
        }
        if (map.isEmpty()) return
        val iter = map.keys.iterator()
        while (iter.hasNext()) {
            val k = iter.next()
            if (k.byteRange == normKey.byteRange && normalizeUrl(k.url) == normKey.url) {
                iter.remove()
            }
        }
    }

    private fun clearMediaSegmentsLocked() {
        registeredMediaSegments.clear()
        registeredMediaPathQueries.clear()
        mediaSegmentsByPathQuery.clear()
        mediaSegmentsByPathOnly.clear()
        registeredMediaSegmentsRfcFallback.clear()
        conflictingPrimaryMediaKeys.clear()
        conflictingRfcFallbackMediaKeys.clear()
        conflictingPrimaryInitKeys.clear()
        conflictingRfcFallbackInitKeys.clear()
        lastPrimaryConflictPlaylistSeq.clear()
        lastRfcConflictPlaylistSeq.clear()
        maxEvictedPrimaryConflictMinValidOpenSeq = 0L
        lastEvictedPrimaryConflictReason = DEFINE_ROLE_AMBIGUITY_DROP_REASON
        maxEvictedRfcConflictMinValidOpenSeq = 0L
        lastEvictedRfcConflictReason = DEFINE_ROLE_AMBIGUITY_DROP_REASON
        blockedUnresolvedInitMediaKeys.clear()
        blockedUnresolvedInitPathQueries.clear()
        blockedUnresolvedInitRfcFallbackMediaKeys.clear()
        blockedUnverifiedDeltaMediaKeys.clear()
        blockedUnverifiedDeltaPathQueries.clear()
        blockedUnverifiedDeltaRfcFallbackMediaKeys.clear()
        latestCommittedInitOpenAgeByKey.clear()
        maxEvictedCommittedInitOpenAge = null
    }

    private fun registerInitSegmentForPlaylistLocked(
        initSegment: HlsPlaylistParser.HlsInitSegment,
        sourceScopeKey: String,
        sourceScopeRevision: Long,
        playlistCommitSeq: Long,
        primaryInitInThisPlaylist: MutableMap<TapResourceKey, HlsPlaylistParser.HlsInitSegment>,
        primaryInitConflictsThisPlaylist: MutableSet<TapResourceKey>,
        rfcInitInThisPlaylist: MutableMap<TapResourceKey, HlsPlaylistParser.HlsInitSegment>,
        rfcInitConflictsThisPlaylist: MutableSet<TapResourceKey>,
        priorActivePrimaryInitByNormKey: Map<TapResourceKey, RegisteredInitSegment>,
        priorActiveRfcInitByNormKey: Map<TapResourceKey, RegisteredInitSegment>,
        priorConflictingPrimaryNormKeys: Set<TapResourceKey>,
        priorConflictingRfcNormKeys: Set<TapResourceKey>,
        onInitCacheKeyRevoked: (String?) -> Unit
    ): Pair<RegisteredInitSegment, RegisteredInitSegment> {
        val tapRange = initSegment.byteRange?.toTapByteRange()
        val m3Url = initSegment.media3CompatUrl ?: initSegment.url
        val hasDistinctRfc = initSegment.media3CompatUrl != null && initSegment.media3CompatUrl != initSegment.url

        var rfcRegInit: RegisteredInitSegment? = null
        var rfcCollided = false
        if (hasDistinctRfc) {
            val rawRfcCacheKey = HlsPlaylistParser.HlsInitSegment.cacheKeyForUrl(
                effectiveUrl = initSegment.url,
                byteRange = initSegment.byteRange
            )
            val scopedRfcCacheKey = buildScopedInitMapCacheKey(sourceScopeKey, sourceScopeRevision, rawRfcCacheKey)
            val rawRfcKey = TapResourceKey(initSegment.url, tapRange)
            val normRfcKey = TapResourceKey(normalizeUrl(initSegment.url), tapRange)
            val priorSameRfcInit = priorActiveRfcInitByNormKey[normRfcKey]
            val rfcRoleEstablishedSeq = if (priorSameRfcInit != null &&
                normRfcKey !in priorConflictingRfcNormKeys &&
                priorSameRfcInit.cacheKey == scopedRfcCacheKey &&
                priorSameRfcInit.byteRange == tapRange &&
                priorSameRfcInit.hasInvalidByteRange == initSegment.hasInvalidByteRange
            ) {
                priorSameRfcInit.roleEstablishedAtPlaylistSeq
            } else {
                playlistCommitSeq
            }
            val candidateRfc = RegisteredInitSegment(
                url = initSegment.url,
                byteRange = tapRange,
                cacheKey = scopedRfcCacheKey,
                hasInvalidByteRange = initSegment.hasInvalidByteRange,
                sourceScopeRevision = sourceScopeRevision,
                isRfcFallback = true,
                rfcFallbackInit = null,
                registeredAtPlaylistSeq = playlistCommitSeq,
                roleEstablishedAtPlaylistSeq = rfcRoleEstablishedSeq
            )
            val prevRfc = rfcInitInThisPlaylist[normRfcKey]
            rfcCollided = normRfcKey in rfcInitConflictsThisPlaylist ||
                (prevRfc != null && prevRfc != initSegment)
            if (rfcCollided) {
                rfcInitConflictsThisPlaylist.add(normRfcKey)
                registeredInitSegmentsRfcFallback.remove(rawRfcKey)
                registeredInitSegmentsRfcFallback.remove(normRfcKey)
                conflictingRfcFallbackInitKeys[rawRfcKey] = DEFINE_INIT_ALIAS_COLLISION_DROP_REASON
                conflictingRfcFallbackInitKeys[normRfcKey] = DEFINE_INIT_ALIAS_COLLISION_DROP_REASON
                recordRfcConflictHistoryAndTaintLocked(
                    keys = listOf(rawRfcKey, normRfcKey),
                    minValidOpenPlaylistSeq = playlistCommitSeq + 1L,
                    reason = DEFINE_INIT_ALIAS_COLLISION_DROP_REASON,
                    scopeRevision = sourceScopeRevision
                )
                onInitCacheKeyRevoked(candidateRfc.cacheKey)
                priorSameRfcInit?.cacheKey?.takeIf { it != candidateRfc.cacheKey }?.let(onInitCacheKeyRevoked)
            } else {
                conflictingRfcFallbackInitKeys.remove(rawRfcKey)
                conflictingRfcFallbackInitKeys.remove(normRfcKey)
                rfcInitInThisPlaylist[normRfcKey] = initSegment
                registeredInitSegmentsRfcFallback[rawRfcKey] = candidateRfc
            }
            rfcRegInit = candidateRfc
        }

        val rawPrimaryCacheKey = HlsPlaylistParser.HlsInitSegment.cacheKeyForUrl(
            effectiveUrl = m3Url,
            byteRange = initSegment.byteRange
        )
        val scopedPrimaryCacheKey = buildScopedInitMapCacheKey(sourceScopeKey, sourceScopeRevision, rawPrimaryCacheKey)
        val rawM3Key = TapResourceKey(m3Url, tapRange)
        val normM3Key = TapResourceKey(normalizeUrl(m3Url), tapRange)
        val priorSamePrimaryInit = priorActivePrimaryInitByNormKey[normM3Key]
        val primaryRoleEstablishedSeq = if (priorSamePrimaryInit != null &&
            normM3Key !in priorConflictingPrimaryNormKeys &&
            priorSamePrimaryInit.cacheKey == scopedPrimaryCacheKey &&
            priorSamePrimaryInit.byteRange == tapRange &&
            priorSamePrimaryInit.hasInvalidByteRange == initSegment.hasInvalidByteRange
        ) {
            priorSamePrimaryInit.roleEstablishedAtPlaylistSeq
        } else {
            playlistCommitSeq
        }
        val primaryRegInit = RegisteredInitSegment(
            url = m3Url,
            byteRange = tapRange,
            cacheKey = scopedPrimaryCacheKey,
            hasInvalidByteRange = initSegment.hasInvalidByteRange,
            sourceScopeRevision = sourceScopeRevision,
            isRfcFallback = false,
            rfcFallbackInit = if (!rfcCollided) rfcRegInit else null,
            registeredAtPlaylistSeq = playlistCommitSeq,
            roleEstablishedAtPlaylistSeq = primaryRoleEstablishedSeq
        )
        val prevPrimary = primaryInitInThisPlaylist[normM3Key]
        val primaryCollided = normM3Key in primaryInitConflictsThisPlaylist ||
            (prevPrimary != null && prevPrimary != initSegment)
        if (primaryCollided) {
            primaryInitConflictsThisPlaylist.add(normM3Key)
            registeredInitSegments.remove(rawM3Key)
            registeredInitSegments.remove(normM3Key)
            conflictingPrimaryInitKeys[rawM3Key] = DEFINE_INIT_ALIAS_COLLISION_DROP_REASON
            conflictingPrimaryInitKeys[normM3Key] = DEFINE_INIT_ALIAS_COLLISION_DROP_REASON
            recordPrimaryConflictHistoryAndTaintLocked(
                keys = listOf(rawM3Key, normM3Key),
                minValidOpenPlaylistSeq = playlistCommitSeq + 1L,
                reason = DEFINE_INIT_ALIAS_COLLISION_DROP_REASON,
                scopeRevision = sourceScopeRevision
            )
            onInitCacheKeyRevoked(primaryRegInit.cacheKey)
            priorSamePrimaryInit?.cacheKey?.takeIf { it != primaryRegInit.cacheKey }?.let(onInitCacheKeyRevoked)
        } else {
            conflictingPrimaryInitKeys.remove(rawM3Key)
            conflictingPrimaryInitKeys.remove(normM3Key)
            primaryInitInThisPlaylist[normM3Key] = initSegment
            registeredInitSegments[rawM3Key] = primaryRegInit
        }
        return primaryRegInit to (rfcRegInit ?: primaryRegInit)
    }

    private fun <V> lookupExactInMapLocked(
        map: Map<TapResourceKey, V>,
        url: String,
        byteRange: HlsTapByteRange?
    ): V? {
        if (url.isEmpty() || map.isEmpty()) return null
        map[TapResourceKey(url, byteRange)]?.let { return it }
        val norm = normalizeUrl(url)
        if (norm != url) {
            map[TapResourceKey(norm, byteRange)]?.let { return it }
        }
        return null
    }

    private fun <V> lookupInBoundedMapLocked(
        map: LinkedHashMap<TapResourceKey, V>,
        requestUrl: String,
        resolvedUrl: String,
        byteRange: HlsTapByteRange?,
        enableCrossHostPathFallback: Boolean = true,
        maxScopeRevision: Long = Long.MAX_VALUE,
        scopeRevisionOf: (V) -> Long
    ): V? {
        // 1. Prioritize exact pre-redirect DataSpec URL + byteRange
        if (requestUrl.isNotEmpty()) {
            map[TapResourceKey(requestUrl, byteRange)]?.let { entry ->
                return if (scopeRevisionOf(entry) <= maxScopeRevision) entry else null
            }
            val normReq = normalizeUrl(requestUrl)
            if (normReq != requestUrl) {
                map[TapResourceKey(normReq, byteRange)]?.let { entry ->
                    return if (scopeRevisionOf(entry) <= maxScopeRevision) entry else null
                }
            }
        }

        // 2. Post-redirect resolved URL + byteRange
        if (resolvedUrl.isNotEmpty() && resolvedUrl != requestUrl) {
            map[TapResourceKey(resolvedUrl, byteRange)]?.let { entry ->
                return if (scopeRevisionOf(entry) <= maxScopeRevision) entry else null
            }
            val normRes = normalizeUrl(resolvedUrl)
            if (normRes != resolvedUrl) {
                map[TapResourceKey(normRes, byteRange)]?.let { entry ->
                    return if (scopeRevisionOf(entry) <= maxScopeRevision) entry else null
                }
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
            if (scopeRevisionOf(value) > maxScopeRevision) continue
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

    private fun collectUrlForms(requestUrl: String, resolvedUrl: String): Set<String> {
        val result = LinkedHashSet<String>(4)
        val reqTrim = requestUrl.trim()
        if (reqTrim.isNotEmpty()) {
            result.add(reqTrim)
            val normReq = normalizeUrl(reqTrim)
            if (normReq.isNotEmpty()) result.add(normReq)
        }
        val resTrim = resolvedUrl.trim()
        if (resTrim.isNotEmpty()) {
            result.add(resTrim)
            val normRes = normalizeUrl(resTrim)
            if (normRes.isNotEmpty()) result.add(normRes)
        }
        return result
    }

    private fun collectPlaylistUrlForms(requestUrl: String, resolvedUrl: String): Set<String> {
        val result = LinkedHashSet<String>(6)
        fun addForms(raw: String) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return
            result.add(trimmed)
            val norm = normalizeUrl(trimmed)
            if (norm.isNotEmpty()) result.add(norm)
            val scopeNorm = HlsPlaylistParser.normalizePlaylistScopeUrl(trimmed)
            if (scopeNorm.isNotEmpty()) result.add(scopeNorm)
        }
        addForms(requestUrl)
        addForms(resolvedUrl)
        return result
    }

    private fun collectPrimaryPlaylistUrlForms(requestUrl: String, resolvedUrl: String): Set<String> {
        val reqForms = collectPlaylistUrlForms(requestUrl, "")
        return if (reqForms.isNotEmpty()) reqForms else collectPlaylistUrlForms("", resolvedUrl)
    }

    private fun classifyMasterPlaylistLocked(
        requestUrl: String,
        resolvedUrl: String
    ): MasterPlaylistClassification {
        val reqForms = collectPlaylistUrlForms(requestUrl, "")
        val resForms = if (resolvedUrl.isNotEmpty() && resolvedUrl != requestUrl) {
            collectPlaylistUrlForms("", resolvedUrl)
        } else {
            emptySet()
        }

        fun classifyInTables(
            forms: Set<String>,
            demuxedMap: Map<String, Boolean>,
            assocMap: Map<String, Set<String>>,
            extAudioMap: Map<String, Boolean>,
            viaRequestUrl: Boolean
        ): MasterPlaylistClassification? {
            if (forms.isEmpty()) return null
            val isDemuxed = forms.any { demuxedMap.containsKey(it) }
            val assoc = forms.firstNotNullOfOrNull { assocMap[it] }
            val isExtAudio = !isDemuxed && assoc == null && forms.any { extAudioMap.containsKey(it) }
            return if (isDemuxed || assoc != null || isExtAudio) {
                MasterPlaylistClassification(
                    isDemuxedVideo = isDemuxed,
                    associatedAudio = assoc,
                    isExternalAudio = isExtAudio,
                    matchedViaRequestUrl = viaRequestUrl
                )
            } else {
                null
            }
        }

        // 1. Primary Media3 Master tables ALWAYS checked FIRST (requestUrl, then resolvedUrl)
        classifyInTables(
            forms = reqForms,
            demuxedMap = demuxedVariantUrls,
            assocMap = variantAssociatedAudioUrls,
            extAudioMap = externalAudioUrls,
            viaRequestUrl = true
        )?.let { return it }

        classifyInTables(
            forms = resForms,
            demuxedMap = demuxedVariantUrls,
            assocMap = variantAssociatedAudioUrls,
            extAudioMap = externalAudioUrls,
            viaRequestUrl = false
        )?.let { return it }

        // 2. Secondary RFC fallback Master tables ONLY if NO Primary Media3 entry matched
        classifyInTables(
            forms = reqForms,
            demuxedMap = rfcFallbackDemuxedVariantUrls,
            assocMap = rfcFallbackVariantAssociatedAudioUrls,
            extAudioMap = rfcFallbackExternalAudioUrls,
            viaRequestUrl = true
        )?.let { return it }

        classifyInTables(
            forms = resForms,
            demuxedMap = rfcFallbackDemuxedVariantUrls,
            assocMap = rfcFallbackVariantAssociatedAudioUrls,
            extAudioMap = rfcFallbackExternalAudioUrls,
            viaRequestUrl = false
        )?.let { return it }

        return MasterPlaylistClassification(
            isDemuxedVideo = false,
            associatedAudio = null,
            isExternalAudio = false,
            matchedViaRequestUrl = reqForms.isNotEmpty()
        )
    }

    private fun resolveMatchedExternalAudioPlaylistFormsLocked(
        requestUrl: String,
        resolvedUrl: String
    ): Set<String> {
        if (externalAudioUrls.isEmpty() && rfcFallbackExternalAudioUrls.isEmpty()) return emptySet()
        val reqForms = collectPlaylistUrlForms(requestUrl, "")
        if (reqForms.isNotEmpty()) {
            val reqIsKnownPrimaryVideo = reqForms.any {
                demuxedVariantUrls.containsKey(it) || variantAssociatedAudioUrls.containsKey(it)
            }
            if (reqIsKnownPrimaryVideo) return emptySet()
            if (reqForms.any { externalAudioUrls.containsKey(it) }) {
                return reqForms
            }
        }
        val resForms = if (resolvedUrl.isNotEmpty() && resolvedUrl != requestUrl) {
            collectPlaylistUrlForms("", resolvedUrl)
        } else {
            emptySet()
        }
        if (resForms.isNotEmpty()) {
            val resIsKnownPrimaryVideo = resForms.any {
                demuxedVariantUrls.containsKey(it) || variantAssociatedAudioUrls.containsKey(it)
            }
            if (resIsKnownPrimaryVideo) return emptySet()
            if (resForms.any { externalAudioUrls.containsKey(it) }) {
                return resForms
            }
        }
        if (rfcFallbackExternalAudioUrls.isNotEmpty()) {
            if (reqForms.isNotEmpty()) {
                val reqIsKnownRfcVideo = reqForms.any {
                    rfcFallbackDemuxedVariantUrls.containsKey(it) ||
                        rfcFallbackVariantAssociatedAudioUrls.containsKey(it)
                }
                if (reqIsKnownRfcVideo) return emptySet()
                if (reqForms.any { rfcFallbackExternalAudioUrls.containsKey(it) }) {
                    return reqForms
                }
            }
            if (resForms.isNotEmpty()) {
                val resIsKnownRfcVideo = resForms.any {
                    rfcFallbackDemuxedVariantUrls.containsKey(it) ||
                        rfcFallbackVariantAssociatedAudioUrls.containsKey(it)
                }
                if (resIsKnownRfcVideo) return emptySet()
                if (resForms.any { rfcFallbackExternalAudioUrls.containsKey(it) }) {
                    return resForms
                }
            }
        }
        return emptySet()
    }

    private fun matchesActiveVideoVariantLocked(
        requestUrl: String,
        resolvedUrl: String = ""
    ): Boolean {
        if (activeVideoVariantUrls.isEmpty()) return false
        for (form in collectPrimaryPlaylistUrlForms(requestUrl, resolvedUrl)) {
            if (form in activeVideoVariantUrls) return true
        }
        return false
    }

    private fun maxVariantInvalidationOrderForLocked(
        requestUrl: String,
        resolvedUrl: String
    ): Long {
        if (variantInvalidatedAtOrderByScopeUrl.isEmpty()) return 0L
        fun maxInForms(forms: Set<String>): Long {
            var maxOrder = 0L
            for (form in forms) {
                val scope = normalizeMasterTopologyUrl(form)
                val order = variantInvalidatedAtOrderByScopeUrl[scope]
                    ?: variantInvalidatedAtOrderByScopeUrl[form]
                    ?: 0L
                if (order > maxOrder) maxOrder = order
            }
            return maxOrder
        }
        val reqForms = collectPlaylistUrlForms(requestUrl, "")
        if (reqForms.isNotEmpty()) {
            val reqMax = maxInForms(reqForms)
            if (reqMax > 0L) return reqMax
            val reqKnownInMaster = reqForms.any {
                variantAssociatedAudioUrls.containsKey(it) ||
                    demuxedVariantUrls.containsKey(it) ||
                    rfcFallbackVariantAssociatedAudioUrls.containsKey(it) ||
                    rfcFallbackDemuxedVariantUrls.containsKey(it)
            }
            if (reqKnownInMaster) return 0L
        }
        val resForms = if (resolvedUrl.isNotEmpty() && resolvedUrl != requestUrl) {
            collectPlaylistUrlForms("", resolvedUrl)
        } else {
            emptySet()
        }
        return if (resForms.isNotEmpty()) maxInForms(resForms) else 0L
    }

    private fun maxAudioInvalidationOrderForLocked(audioPlaylistForms: Set<String>): Long {
        if (audioInvalidatedAtOrderByScopeUrl.isEmpty() || audioPlaylistForms.isEmpty()) return 0L
        var maxOrder = 0L
        for (form in audioPlaylistForms) {
            val scope = normalizeMasterTopologyUrl(form)
            val order = audioInvalidatedAtOrderByScopeUrl[scope]
                ?: audioInvalidatedAtOrderByScopeUrl[form]
                ?: 0L
            if (order > maxOrder) maxOrder = order
        }
        return maxOrder
    }

    private fun maxAudioInvalidationMasterGenForLocked(audioPlaylistForms: Set<String>): Long {
        if (audioInvalidatedAtMasterGenByScopeUrl.isEmpty() || audioPlaylistForms.isEmpty()) return 0L
        var maxGen = 0L
        for (form in audioPlaylistForms) {
            val scope = normalizeMasterTopologyUrl(form)
            val gen = audioInvalidatedAtMasterGenByScopeUrl[scope]
                ?: audioInvalidatedAtMasterGenByScopeUrl[form]
                ?: 0L
            if (gen > maxGen) maxGen = gen
        }
        return maxGen
    }

    private fun recordChangedVariantInvalidationsLocked(
        oldTopology: MasterTopologySnapshot,
        newTopology: MasterTopologySnapshot,
        invalidationOrder: Long,
        invalidationMasterGen: Long
    ) {
        if (invalidationOrder > 0L) {
            for ((variantScopeUrl, oldAudios) in oldTopology.variantAssociatedAudioScopeUrls) {
                val newAudios = newTopology.variantAssociatedAudioScopeUrls[variantScopeUrl]
                val oldDemuxed = variantScopeUrl in oldTopology.demuxedVariantScopeUrls
                val newDemuxed = variantScopeUrl in newTopology.demuxedVariantScopeUrls
                val oldAudioGroup = oldTopology.variantAudioGroupIdByScopeUrl[variantScopeUrl]
                val newAudioGroup = newTopology.variantAudioGroupIdByScopeUrl[variantScopeUrl]
                val demotedToExternalAudio = variantScopeUrl in newTopology.externalAudioScopeUrls
                if (newAudios == null ||
                    newAudios != oldAudios ||
                    oldDemuxed != newDemuxed ||
                    oldAudioGroup != newAudioGroup ||
                    demotedToExternalAudio
                ) {
                    val prev = variantInvalidatedAtOrderByScopeUrl[variantScopeUrl] ?: 0L
                    if (invalidationOrder > prev) {
                        variantInvalidatedAtOrderByScopeUrl[variantScopeUrl] = invalidationOrder
                    }
                }
            }
            for (oldAudioScopeUrl in oldTopology.externalAudioScopeUrls) {
                if (oldAudioScopeUrl in newTopology.variantAssociatedAudioScopeUrls) {
                    val prev = variantInvalidatedAtOrderByScopeUrl[oldAudioScopeUrl] ?: 0L
                    if (invalidationOrder > prev) {
                        variantInvalidatedAtOrderByScopeUrl[oldAudioScopeUrl] = invalidationOrder
                    }
                }
            }
        }
        fun invalidateAudioScope(audioScopeUrl: String) {
            if (invalidationOrder > 0L) {
                val prevOrder = audioInvalidatedAtOrderByScopeUrl[audioScopeUrl] ?: 0L
                if (invalidationOrder > prevOrder) {
                    audioInvalidatedAtOrderByScopeUrl[audioScopeUrl] = invalidationOrder
                }
            }
            if (invalidationMasterGen > 0L) {
                val prevGen = audioInvalidatedAtMasterGenByScopeUrl[audioScopeUrl] ?: 0L
                if (invalidationMasterGen > prevGen) {
                    audioInvalidatedAtMasterGenByScopeUrl[audioScopeUrl] = invalidationMasterGen
                }
            }
        }
        for (oldAudioScopeUrl in oldTopology.externalAudioScopeUrls) {
            val removedFromExternalAudio = oldAudioScopeUrl !in newTopology.externalAudioScopeUrls
            val promotedToVideo = oldAudioScopeUrl in newTopology.variantAssociatedAudioScopeUrls
            val hasUnchangedOwner = !removedFromExternalAudio && !promotedToVideo &&
                newTopology.variantAssociatedAudioScopeUrls.any { (v, newAuds) ->
                    oldAudioScopeUrl in newAuds &&
                        oldTopology.variantAssociatedAudioScopeUrls[v] == newAuds &&
                        oldTopology.variantAudioGroupIdByScopeUrl[v] ==
                        newTopology.variantAudioGroupIdByScopeUrl[v] &&
                        (v in oldTopology.demuxedVariantScopeUrls) ==
                        (v in newTopology.demuxedVariantScopeUrls)
                }
            if (removedFromExternalAudio || promotedToVideo || !hasUnchangedOwner) {
                invalidateAudioScope(oldAudioScopeUrl)
            }
        }
        for (newAudioScopeUrl in newTopology.externalAudioScopeUrls) {
            if (newAudioScopeUrl !in oldTopology.externalAudioScopeUrls) {
                invalidateAudioScope(newAudioScopeUrl)
            }
        }
    }

    private fun acceptVideoPlaylistOrderLocked(
        requestUrl: String,
        resolvedUrl: String,
        scopeKey: String,
        openedAtScopeRevision: Long,
        playlistOpenOrder: Long,
        isSameActiveVariant: Boolean,
        openedAsRefreshForActiveVariant: Boolean,
        openedAtVideoSelectionOrder: Long
    ): Boolean {
        val refreshWatermarkKey = HlsPlaylistParser.normalizePlaylistScopeUrl(requestUrl)
            .ifEmpty { scopeKey }
        if (playlistOpenOrder > 0L) {
            if (playlistOpenOrder < lastMasterSwitchOpenOrder ||
                playlistOpenOrder < maxVariantInvalidationOrderForLocked(requestUrl, resolvedUrl)
            ) {
                return false
            }
            if (openedAsRefreshForActiveVariant) {
                if (!isSameActiveVariant ||
                    (openedAtVideoSelectionOrder > 0L &&
                        lastAcceptedVideoSelectionOpenOrder > openedAtVideoSelectionOrder)
                ) {
                    return false
                }
                val lastRefreshOrder = lastAcceptedSameVariantRefreshOrderByScope[refreshWatermarkKey] ?: 0L
                if (playlistOpenOrder < lastRefreshOrder) {
                    return false
                }
                lastAcceptedSameVariantRefreshOrderByScope[refreshWatermarkKey] = playlistOpenOrder
            } else if (isSameActiveVariant) {
                val lastRefreshOrder = lastAcceptedSameVariantRefreshOrderByScope[refreshWatermarkKey] ?: 0L
                if (playlistOpenOrder < lastRefreshOrder) {
                    return false
                }
                lastAcceptedSameVariantRefreshOrderByScope[refreshWatermarkKey] = playlistOpenOrder
            } else {
                if (playlistOpenOrder < lastAcceptedVideoSelectionOpenOrder) {
                    return false
                }
                lastAcceptedVideoSelectionOpenOrder = playlistOpenOrder
                lastAcceptedSameVariantRefreshOrderByScope[refreshWatermarkKey] = playlistOpenOrder
            }
            return true
        }
        return !(openedAtScopeRevision > 0L && openedAtScopeRevision < currentSourceScopeRevision)
    }

    private fun rememberUrlFormsInMapLocked(target: MutableMap<String, Boolean>, forms: Set<String>) {
        for (form in forms) {
            if (form.isNotEmpty()) {
                target[form] = true
            }
        }
    }

    private fun rememberObservedExternalAudioLocked(
        forms: Set<String>,
        openOrder: Long = 0L,
        preserveAcrossCurrentVideoSwitch: Boolean = false
    ) {
        if (forms.isEmpty()) return
        val activeVideoSnapshot = activeVideoVariantUrls.toSet()
        val activeAssociated = findAssociatedExternalAudioForActiveVideoLocked()
        val activeAudioGroupId = findAudioGroupIdForActiveVideoLocked()
        val usedByActive = activeVideoSnapshot.isNotEmpty() &&
            activeAssociated != null &&
            forms.any { it in activeAssociated }
        for (form in forms) {
            if (form.isEmpty()) continue
            val existing = observedExternalAudioPlaylists[form]
            if (existing != null &&
                existing.masterGeneration == currentMasterGeneration &&
                openOrder > 0L &&
                existing.openOrder > openOrder
            ) {
                continue
            }
            val effectiveOpenOrder = when {
                openOrder > 0L &&
                    usedByActive &&
                    preserveAcrossCurrentVideoSwitch &&
                    lastVideoVariantSwitchOpenOrder > openOrder ->
                    lastVideoVariantSwitchOpenOrder
                openOrder > 0L -> openOrder
                existing != null && existing.masterGeneration == currentMasterGeneration -> existing.openOrder
                else -> 0L
            }
            observedExternalAudioPlaylists[form] = ObservedExternalAudio(
                openOrder = effectiveOpenOrder,
                masterGeneration = currentMasterGeneration,
                activeVideoUrlsAtObservation = activeVideoSnapshot,
                audioOpenedWhileActiveVideoUsedIt = usedByActive,
                audioGroupIdAtObservation = if (usedByActive) activeAudioGroupId else null
            )
        }
    }

    private fun normalizeMasterTopologyUrl(url: String): String {
        val scope = HlsPlaylistParser.normalizePlaylistScopeUrl(url)
        return scope.ifEmpty { normalizeUrl(url) }
    }

    private fun buildMasterTopologySnapshot(
        parsed: HlsPlaylistParser.HlsParsedPlaylist.Master,
        demuxedOnly: Boolean
    ): MasterTopologySnapshot {
        val extAudio = LinkedHashSet<String>()
        for (audioUrl in parsed.effectiveMedia3ExternalAudioUrls()) {
            val norm = normalizeMasterTopologyUrl(audioUrl)
            if (norm.isNotEmpty()) extAudio.add(norm)
        }
        val demuxedVariants = LinkedHashSet<String>()
        val variantAudio = LinkedHashMap<String, MutableSet<String>>()
        val variantAudioGroup = LinkedHashMap<String, String?>()
        for (variant in parsed.variants) {
            if (variant.isAudioOnly) continue
            val primaryVariantUrl = variant.media3CompatUrl ?: variant.url
            val variantNorm = normalizeMasterTopologyUrl(primaryVariantUrl)
            if (variantNorm.isEmpty()) continue
            val audioSet = variantAudio.getOrPut(variantNorm) { LinkedHashSet() }
            for (audioUrl in parsed.media3ExternalAudioUrlsFor(variant)) {
                val audioNorm = normalizeMasterTopologyUrl(audioUrl)
                if (audioNorm.isNotEmpty()) audioSet.add(audioNorm)
            }
            variantAudioGroup[variantNorm] = (variant.media3AudioGroupId ?: variant.audioGroupId)
                ?.takeIf { it.isNotEmpty() }
            if (parsed.hasMedia3ExternalDemuxedAudioFor(variant)) {
                demuxedVariants.add(variantNorm)
            }
        }
        return MasterTopologySnapshot(
            demuxedOnly = demuxedOnly,
            externalAudioScopeUrls = extAudio,
            demuxedVariantScopeUrls = demuxedVariants,
            variantAssociatedAudioScopeUrls = variantAudio.mapValues { it.value.toSet() },
            variantAudioGroupIdByScopeUrl = variantAudioGroup
        )
    }

    private fun isObservedExternalAudioApplicableToVariantLocked(
        obs: ObservedExternalAudio,
        videoVariantForms: Set<String>,
        incomingAudioGroupId: String? = null
    ): Boolean {
        if (obs.masterGeneration != currentMasterGeneration) return false
        // 1. Observed while THIS SAME variant B was already the active committed variant
        if (obs.activeVideoUrlsAtObservation.any { it in videoVariantForms }) {
            return obs.openOrder == 0L ||
                lastVideoVariantSwitchOpenOrder == 0L ||
                obs.openOrder >= lastVideoVariantSwitchOpenOrder
        }
        // 2. Observed while a DIFFERENT variant A was the active committed variant
        if (obs.activeVideoUrlsAtObservation.isNotEmpty()) {
            if (obs.audioOpenedWhileActiveVideoUsedIt) {
                // Media3 HlsMediaPeriod.java:720: external audio plays in its own HlsSampleStreamWrapper
                // independent of video ABR bitrate switching within the SAME Master audio group.
                // When A and B share the exact same AUDIO group ID (and we are switching directly
                // from an active variant in that same group), the confirmed active external audio
                // persists across A -> B! Switching across DIFFERENT audio groups (e.g. demuxed
                // AUDIO="demux" -> mixed AUDIO="mixed") does NOT carry over A's external audio.
                val activeAudioGroupId = findAudioGroupIdForActiveVideoLocked()
                val sameSharedAudioGroup = !incomingAudioGroupId.isNullOrEmpty() &&
                    obs.audioGroupIdAtObservation == incomingAudioGroupId &&
                    activeAudioGroupId == incomingAudioGroupId
                if (!sameSharedAudioGroup) return false
                return obs.openOrder == 0L ||
                    lastVideoVariantSwitchOpenOrder == 0L ||
                    obs.openOrder >= lastVideoVariantSwitchOpenOrder
            }
            // Otherwise, this external audio was NOT used by A (exclusive to B or another variant):
            // A merely refreshing its own playlist must NEVER invalidate this evidence!
            return obs.openOrder == 0L ||
                lastVideoVariantSwitchOpenOrder == 0L ||
                obs.openOrder >= lastVideoVariantSwitchOpenOrder
        }
        // 3. Observed before ANY video variant had committed in this Master generation
        return activeVideoVariantUrls.isEmpty()
    }

    private fun resolveExactBoundMediaForConflictLocked(
        requestUrl: String,
        requestByteRange: HlsTapByteRange?,
        matchedAtOpen: RegisteredMediaSegment?
    ): RegisteredMediaSegment? {
        if (matchedAtOpen != null &&
            exactMatchesUrlAndRange(
                segmentUrl = matchedAtOpen.url,
                segmentByteRange = matchedAtOpen.byteRange,
                requestUrl = requestUrl,
                resolvedUrl = "",
                byteRange = requestByteRange
            )
        ) {
            return matchedAtOpen
        }
        return findExactCurrentScopeMediaSegmentLocked(
            requestUrl = requestUrl,
            resolvedUrl = "",
            byteRange = requestByteRange
        )
    }

    private fun buildMediaDropRecoveryKey(
        mediaSeg: RegisteredMediaSegment?,
        requestUrl: String,
        requestByteRange: HlsTapByteRange?,
        fallbackScopeKey: String = "",
        fallbackScopeRevision: Long = 0L
    ): String? {
        val effectiveUrl = mediaSeg?.url ?: requestUrl
        val effectiveRange = mediaSeg?.byteRange ?: requestByteRange
        val dedupKey = HlsPlaylistParser.normalizeSegmentDedupKey(
            rawUrl = effectiveUrl,
            rangeOffset = effectiveRange?.offset,
            rangeLength = effectiveRange?.length
        )
        val scope = mediaSeg?.sourceScopeKey?.takeIf { it.isNotEmpty() } ?: fallbackScopeKey
        val scopeRevision = mediaSeg?.sourceScopeRevision?.takeIf { it > 0L } ?: fallbackScopeRevision
        return buildSegmentRecoveryKey(
            dedupKey = dedupKey,
            sourceScopeKey = scope,
            sourceScopeRevision = scopeRevision,
            sequenceNumber = mediaSeg?.sequenceNumber,
            partIndex = mediaSeg?.partIndex
        )
    }

    private fun hasExistingMasterTopologyMutated(
        oldTopology: MasterTopologySnapshot,
        newTopology: MasterTopologySnapshot
    ): Boolean {
        for ((variantUrl, oldAudios) in oldTopology.variantAssociatedAudioScopeUrls) {
            val newAudios = newTopology.variantAssociatedAudioScopeUrls[variantUrl] ?: return true
            if (newAudios != oldAudios) return true
            val oldDemuxed = variantUrl in oldTopology.demuxedVariantScopeUrls
            val newDemuxed = variantUrl in newTopology.demuxedVariantScopeUrls
            if (oldDemuxed != newDemuxed) return true
            if (oldTopology.variantAudioGroupIdByScopeUrl[variantUrl] !=
                newTopology.variantAudioGroupIdByScopeUrl[variantUrl]
            ) {
                return true
            }
        }
        for (oldAudioUrl in oldTopology.externalAudioScopeUrls) {
            if (oldAudioUrl !in newTopology.externalAudioScopeUrls) return true
            if (oldAudioUrl in newTopology.variantAssociatedAudioScopeUrls) return true
        }
        for (newAudioUrl in newTopology.externalAudioScopeUrls) {
            if (newAudioUrl in oldTopology.variantAssociatedAudioScopeUrls) return true
        }
        return false
    }

    private fun isStaleMasterGenerationLocked(
        openedAtMasterGeneration: Long,
        playlistOpenOrder: Long,
        audioPlaylistForms: Set<String> = emptySet()
    ): Boolean {
        // 1. A true switch to a different Master URL invalidates ALL prior-Master external audio.
        if ((openedAtMasterGeneration > 0L &&
                lastMasterSwitchGeneration > 0L &&
                openedAtMasterGeneration < lastMasterSwitchGeneration) ||
            (playlistOpenOrder > 0L &&
                lastMasterSwitchOpenOrder > 0L &&
                playlistOpenOrder < lastMasterSwitchOpenOrder)
        ) {
            return true
        }
        // 2. Same-URL Master topology edits invalidate ONLY the affected external audio tracks;
        //    unaffected audio (including in-flight audio for an upcoming variant B when unrelated
        //    variant D is removed) survives!
        if (audioPlaylistForms.isNotEmpty()) {
            val maxInvalidOrder = maxAudioInvalidationOrderForLocked(audioPlaylistForms)
            if (playlistOpenOrder > 0L && maxInvalidOrder > 0L && playlistOpenOrder < maxInvalidOrder) {
                return true
            }
            val maxInvalidGen = maxAudioInvalidationMasterGenForLocked(audioPlaylistForms)
            if (openedAtMasterGeneration > 0L && maxInvalidGen > 0L && openedAtMasterGeneration < maxInvalidGen) {
                return true
            }
            val currentTopology = lastAcceptedMasterTopology
            if (openedAtMasterGeneration > 0L &&
                openedAtMasterGeneration < currentMasterGeneration &&
                currentTopology != null
            ) {
                val stillDeclaredInCurrentMaster = audioPlaylistForms.any { form ->
                    val scope = normalizeMasterTopologyUrl(form)
                    scope.isNotEmpty() && scope in currentTopology.externalAudioScopeUrls
                }
                if (!stillDeclaredInCurrentMaster) {
                    return true
                }
            }
            return false
        }
        return openedAtMasterGeneration > 0L && openedAtMasterGeneration < currentMasterGeneration
    }

    private fun maxSwitchedAwayFromAudioOpenOrderForLocked(audioPlaylistForms: Set<String>): Long {
        if (lastSwitchedAwayFromAudioOpenOrderByScopeUrl.isEmpty() || audioPlaylistForms.isEmpty()) return 0L
        var maxOrder = 0L
        for (form in audioPlaylistForms) {
            val scope = normalizeMasterTopologyUrl(form)
            val order = lastSwitchedAwayFromAudioOpenOrderByScopeUrl[scope]
                ?: lastSwitchedAwayFromAudioOpenOrderByScopeUrl[form]
                ?: 0L
            if (order > maxOrder) maxOrder = order
        }
        return maxOrder
    }

    private fun commitActiveVideoVariantTrackingLocked(
        videoVariantForms: Set<String>,
        playlistOpenOrder: Long,
        incomingAudioGroupId: String? = null,
        incomingAssociatedAudio: Set<String>? = null
    ) {
        val isSameActiveVariant = activeVideoVariantUrls.isNotEmpty() &&
            activeVideoVariantUrls.any { it in videoVariantForms }
        if (!isSameActiveVariant) {
            if (activeVideoVariantUrls.isNotEmpty()) {
                val prevAudioGroupId = findAudioGroupIdForActiveVideoLocked()
                previousActiveVideoAudioGroupId = prevAudioGroupId
                previousActiveVideoAssociatedAudioUrls.clear()
                val prevAssoc = findAssociatedExternalAudioForActiveVideoLocked()
                val sameSharedAudioGroup = !prevAudioGroupId.isNullOrEmpty() &&
                    prevAudioGroupId == incomingAudioGroupId
                if (prevAssoc != null && prevAssoc.isNotEmpty()) {
                    previousActiveVideoAssociatedAudioUrls.addAll(prevAssoc)
                    if (playlistOpenOrder > 0L) {
                        for (audioForm in prevAssoc) {
                            // Keep shared audio active across video ABR bitrate switches inside
                            // the SAME Master audio group (Media3 HlsMediaPeriod.java:720).
                            if (sameSharedAudioGroup &&
                                incomingAssociatedAudio != null &&
                                audioForm in incomingAssociatedAudio
                            ) {
                                continue
                            }
                            val scope = normalizeMasterTopologyUrl(audioForm)
                            if (scope.isNotEmpty()) {
                                val prev = lastSwitchedAwayFromAudioOpenOrderByScopeUrl[scope] ?: 0L
                                if (playlistOpenOrder > prev) {
                                    lastSwitchedAwayFromAudioOpenOrderByScopeUrl[scope] = playlistOpenOrder
                                }
                            }
                        }
                    }
                }
                if (playlistOpenOrder > lastVideoVariantSwitchOpenOrder) {
                    previousVideoVariantSwitchOpenOrder = lastVideoVariantSwitchOpenOrder
                    lastVideoVariantSwitchOpenOrder = playlistOpenOrder
                }
                previousVideoVariantSwitchScopeRevision = currentSourceScopeRevision
            }
            videoVariantCommitEpoch += 1L
        }
        activeVideoVariantUrls.clear()
        activeVideoVariantUrls.addAll(videoVariantForms)
    }

    private fun isStaleExternalAudioAcrossVideoSwitchLocked(
        openedAtScopeRevision: Long,
        playlistOpenOrder: Long,
        audioPlaylistForms: Set<String> = emptySet(),
        openedWhileActiveVideoUsedAudio: Boolean? = null
    ): Boolean {
        val activeAssoc = findAssociatedExternalAudioForActiveVideoLocked()
        val belongsToCurrentActiveVideo = activeAssoc != null &&
            audioPlaylistForms.isNotEmpty() &&
            audioPlaylistForms.any { it in activeAssoc }
        val activeAudioGroupId = findAudioGroupIdForActiveVideoLocked()
        val sameAudioGroupAsPreviousActive = !activeAudioGroupId.isNullOrEmpty() &&
            activeAudioGroupId == previousActiveVideoAudioGroupId
        val wasUsedByPriorActiveVideo = openedWhileActiveVideoUsedAudio == true ||
            (audioPlaylistForms.isNotEmpty() &&
                audioPlaylistForms.any { it in previousActiveVideoAssociatedAudioUrls })
        val maxSwitchedAwayOrder = maxSwitchedAwayFromAudioOpenOrderForLocked(audioPlaylistForms)

        return when {
            playlistOpenOrder > 0L && lastVideoVariantSwitchOpenOrder > 0L -> {
                if (playlistOpenOrder >= lastVideoVariantSwitchOpenOrder) {
                    false
                } else if (belongsToCurrentActiveVideo &&
                    sameAudioGroupAsPreviousActive &&
                    (maxSwitchedAwayOrder == 0L || playlistOpenOrder >= maxSwitchedAwayOrder)
                ) {
                    // Media3 HlsMediaPeriod.java:720: external audio HlsSampleStreamWrapper persists
                    // across video ABR bitrate switches inside the SAME Master audio group.
                    false
                } else if (belongsToCurrentActiveVideo &&
                    !wasUsedByPriorActiveVideo &&
                    (maxSwitchedAwayOrder == 0L || playlistOpenOrder >= maxSwitchedAwayOrder) &&
                    (previousVideoVariantSwitchOpenOrder == 0L ||
                        playlistOpenOrder >= previousVideoVariantSwitchOpenOrder)
                ) {
                    // External audio exclusive to newly active variant B (NOT used by prior active A),
                    // opened during A right before B's video playlist opened: valid for B.
                    false
                } else {
                    true
                }
            }
            playlistOpenOrder == 0L &&
                videoVariantCommitEpoch > 1L &&
                openedAtScopeRevision > 0L &&
                openedAtScopeRevision < currentSourceScopeRevision -> {
                if (belongsToCurrentActiveVideo && sameAudioGroupAsPreviousActive) {
                    false
                } else if (belongsToCurrentActiveVideo &&
                    !wasUsedByPriorActiveVideo &&
                    (previousVideoVariantSwitchScopeRevision in 1L..openedAtScopeRevision ||
                        (previousVideoVariantSwitchScopeRevision == 0L && videoVariantCommitEpoch == 2L))
                ) {
                    false
                } else {
                    true
                }
            }
            else -> false
        }
    }

    private fun recordExternalAudioSegmentLocked(
        segmentUrl: String,
        byteRange: HlsTapByteRange?,
        ownerPlaylistForms: Set<String>
    ) {
        val trimmed = segmentUrl.trim()
        if (trimmed.isEmpty()) return
        val exactKey = TapResourceKey(trimmed, byteRange)
        externalAudioSegmentOwners.getOrPut(exactKey) { LinkedHashSet() }.addAll(ownerPlaylistForms)
        val normalized = normalizeUrl(trimmed)
        if (normalized.isNotEmpty() && normalized != trimmed) {
            val normKey = TapResourceKey(normalized, byteRange)
            externalAudioSegmentOwners.getOrPut(normKey) { LinkedHashSet() }.addAll(ownerPlaylistForms)
        }
    }

    private fun matchesExternalAudioSegmentLocked(
        requestUrl: String,
        resolvedUrl: String,
        byteRange: HlsTapByteRange?
    ): Boolean {
        if (externalAudioSegmentOwners.isEmpty()) return false
        if (requestUrl.isNotEmpty()) {
            val trimmedReq = requestUrl.trim()
            if (externalAudioSegmentOwners.containsKey(TapResourceKey(trimmedReq, byteRange))) return true
            val normReq = normalizeUrl(trimmedReq)
            if (normReq != trimmedReq &&
                externalAudioSegmentOwners.containsKey(TapResourceKey(normReq, byteRange))
            ) {
                return true
            }
        }
        if (resolvedUrl.isNotEmpty() && resolvedUrl != requestUrl) {
            val trimmedRes = resolvedUrl.trim()
            if (externalAudioSegmentOwners.containsKey(TapResourceKey(trimmedRes, byteRange))) return true
            val normRes = normalizeUrl(trimmedRes)
            if (normRes != trimmedRes &&
                externalAudioSegmentOwners.containsKey(TapResourceKey(normRes, byteRange))
            ) {
                return true
            }
        }
        return false
    }

    private fun findOwningAudioPlaylistsLocked(
        resourceUrls: Set<String>,
        byteRange: HlsTapByteRange?
    ): Set<String> {
        if (resourceUrls.isEmpty() || externalAudioSegmentOwners.isEmpty()) return emptySet()
        var owners: LinkedHashSet<String>? = null
        for (url in resourceUrls) {
            val mapped = externalAudioSegmentOwners[TapResourceKey(url, byteRange)] ?: continue
            if (mapped.isEmpty()) continue
            if (owners == null) {
                owners = LinkedHashSet(mapped)
            } else {
                owners.addAll(mapped)
            }
        }
        return owners ?: emptySet()
    }

    private fun findAssociatedExternalAudioForActiveVideoLocked(): Set<String>? {
        if (activeVideoVariantUrls.isEmpty()) return null
        if (variantAssociatedAudioUrls.isNotEmpty()) {
            for (form in activeVideoVariantUrls) {
                variantAssociatedAudioUrls[form]?.let { return it }
            }
        }
        if (rfcFallbackVariantAssociatedAudioUrls.isNotEmpty()) {
            for (form in activeVideoVariantUrls) {
                rfcFallbackVariantAssociatedAudioUrls[form]?.let { return it }
            }
        }
        return null
    }

    private fun findAudioGroupIdForVariantFormsLocked(variantForms: Set<String>): String? {
        if (variantForms.isEmpty()) return null
        if (variantAudioGroupIds.isNotEmpty()) {
            for (form in variantForms) {
                variantAudioGroupIds[form]?.let { return it }
            }
        }
        if (rfcFallbackVariantAudioGroupIds.isNotEmpty()) {
            for (form in variantForms) {
                rfcFallbackVariantAudioGroupIds[form]?.let { return it }
            }
        }
        return null
    }

    private fun findAudioGroupIdForActiveVideoLocked(): String? =
        findAudioGroupIdForVariantFormsLocked(activeVideoVariantUrls)

    private fun shouldFlagIncompatibleExternalAudioLocked(
        audioResourceUrls: Set<String>,
        owningAudioPlaylistUrls: Set<String>,
        openedAtScopeRevision: Long,
        playlistOpenOrder: Long
    ): Boolean {
        if (masterHasNoMuxedVariants) return true
        if (activeVideoVariantUrls.isEmpty()) {
            // When a Master with muxed variants has been loaded, wait for the active video media
            // playlist to commit instead of provisionally flagging and detaching an already-attached
            // recorder while a delayed muxed variant is still loading. observedExternalAudioPlaylists
            // still records this playlist so if a demuxed or matching mixed-group video variant
            // commits next, it immediately flags hasIncompatibleExternalAudio = true.
            return variantAssociatedAudioUrls.isEmpty() && rfcFallbackVariantAssociatedAudioUrls.isEmpty()
        }
        val activeAssociated = findAssociatedExternalAudioForActiveVideoLocked()
        if (activeAssociated != null) {
            if (activeAssociated.isEmpty()) return false
            return audioResourceUrls.any { it in activeAssociated } ||
                owningAudioPlaylistUrls.any { it in activeAssociated }
        }
        // Active video playlist was NOT listed in Master: guard with recency checks so stale
        // external audio requests cannot poison a newer video rendition.
        if (playlistOpenOrder > 0L && playlistOpenOrder < lastAcceptedVideoSelectionOpenOrder) {
            return false
        }
        if (openedAtScopeRevision > 0L && openedAtScopeRevision < currentSourceScopeRevision) {
            return false
        }
        return true
    }

    companion object {
        internal const val MAX_PLAYLIST_BYTES: Int = 512 * 1024
        internal const val MAX_INIT_SEGMENT_BYTES: Int = 512 * 1024
        internal const val MAX_SINGLE_HLS_SEGMENT_BYTES: Int = 16 * 1024 * 1024
        internal const val SEGMENT_SLAB_BYTES: Int = 64 * 1024

        internal const val MAX_REGISTERED_INIT_SEGMENTS: Int = 16
        internal const val MAX_CACHED_INIT_SEGMENTS: Int = 2
        private const val MAX_TRACKED_INIT_COMMIT_VERSIONS: Int = 32
        private const val MAX_TRACKED_REVOKED_INIT_COMMIT_VERSIONS: Int = 192
        internal const val MAX_REGISTERED_MEDIA_SEGMENTS: Int = 192
        private const val MAX_EXTERNAL_AUDIO_URLS: Int = 64
        private const val MAX_EXTERNAL_AUDIO_SEGMENT_URLS: Int = 128
        private const val MAX_PUBLISHED_PART_SPECS: Int = 32
        private const val MAX_SAME_VARIANT_REFRESH_SCOPES: Int = 16
        private const val PUBLISHED_PART_DURATION_EPSILON_SEC: Double = 0.05
        internal const val DROP_RECOVERY_KEY_DELIMITER: String = "\u001Fkey="
        internal const val UNRESOLVED_PLAYLIST_VARIABLE_DROP_REASON: String =
            "HLS 播放列表包含未解析的 #EXT-X-DEFINE 变量，无法匹配共享分片"
        internal const val DEFINE_SEGMENT_MISMATCH_DROP_REASON: String =
            "HLS #EXT-X-DEFINE 变量展开后的共享分片地址未匹配到播放列表声明"
        internal const val DEFINE_ALIAS_COLLISION_DROP_REASON: String =
            "HLS #EXT-X-DEFINE 变量展开后的多个不同分片地址发生冲突，已阻止写入歧义分片"
        internal const val DEFINE_INIT_ALIAS_COLLISION_DROP_REASON: String =
            "HLS #EXT-X-DEFINE 变量展开后的多个不同 #EXT-X-MAP 初始化段地址发生冲突，已阻止写入歧义初始化段"
        internal const val DEFINE_ROLE_AMBIGUITY_DROP_REASON: String =
            "共享 HLS 初始化段与媒体分片在同一地址及字节范围发生角色冲突，无法安全分流"
        internal const val UNRESOLVED_INIT_MAP_DROP_REASON: String =
            "HLS 播放列表包含未解析或非法的 #EXT-X-MAP 初始化段，已阻止写入无头媒体分片"
        internal const val UNRESOLVED_INIT_MAP_DEFINE_DROP_REASON: String =
            "HLS 播放列表包含未解析的 #EXT-X-MAP 初始化段（#EXT-X-DEFINE 变量未解析），已阻止写入无头媒体分片"
        internal const val UNVERIFIED_DELTA_SKIP_DROP_REASON: String =
            "HLS 增量播放列表 (#EXT-X-SKIP) 缺少可验证的历史分片上下文，无法保证连续性与初始化段完整"

        private val callbackDepth = ThreadLocal<Int>()

        private fun isIsoBmffFourCc(b4: Byte, b5: Byte, b6: Byte, b7: Byte): Boolean {
            val fourCc = ((b4.toInt() and 0xFF) shl 24) or
                ((b5.toInt() and 0xFF) shl 16) or
                ((b6.toInt() and 0xFF) shl 8) or
                (b7.toInt() and 0xFF)
            return when (fourCc) {
                0x66747970, // ftyp
                0x73747970, // styp
                0x6D6F6F76, // moov
                0x6D6F6F66, // moof
                0x73696478, // sidx
                0x70726674, // prft
                0x656D7367, // emsg
                0x66726565, // free
                0x736B6970, // skip
                0x6D646174 -> true // mdat
                else -> false
            }
        }

        internal fun sniffContainerFromBytes(
            bytes: ByteArray?,
            validLength: Int = bytes?.size ?: 0
        ): HlsContainerKind {
            if (bytes == null || validLength <= 0) return HlsContainerKind.UNKNOWN
            val len = minOf(validLength, bytes.size)
            if (len >= 8) {
                val boxSize = ((bytes[0].toInt() and 0xFF).toLong() shl 24) or
                    ((bytes[1].toInt() and 0xFF).toLong() shl 16) or
                    ((bytes[2].toInt() and 0xFF).toLong() shl 8) or
                    (bytes[3].toInt() and 0xFF).toLong()
                val validBoxSize = boxSize == 0L || boxSize == 1L || boxSize in 8L..0x3FFFFFFFL
                if (validBoxSize && isIsoBmffFourCc(bytes[4], bytes[5], bytes[6], bytes[7])) {
                    return HlsContainerKind.FMP4
                }
            }
            if (len >= 188 && bytes[0] == 0x47.toByte()) {
                if (len == 188 || (len >= 189 && bytes[188] == 0x47.toByte())) {
                    return HlsContainerKind.MPEG_TS
                }
            }
            if (len >= 197 && bytes[4] == 0x47.toByte() && bytes[196] == 0x47.toByte()) {
                return HlsContainerKind.MPEG_TS
            }
            return HlsContainerKind.UNKNOWN
        }

        internal fun sniffContainerFromChunks(
            chunks: List<ByteArray>,
            chunkLengths: IntArray,
            totalBytes: Int
        ): HlsContainerKind {
            if (chunks.isEmpty() || totalBytes <= 0) return HlsContainerKind.UNKNOWN
            val firstLen = chunkLengths[0]
            if (firstLen >= 200 || firstLen >= totalBytes) {
                return sniffContainerFromBytes(chunks[0], minOf(firstLen, totalBytes))
            }
            val probeLen = minOf(totalBytes, 200)
            val scratch = ByteArray(probeLen)
            var dst = 0
            for (i in chunks.indices) {
                if (dst >= probeLen) break
                val take = minOf(chunkLengths[i], probeLen - dst)
                if (take > 0) {
                    System.arraycopy(chunks[i], 0, scratch, dst, take)
                    dst += take
                }
            }
            return sniffContainerFromBytes(scratch, dst)
        }

        internal fun classifyContainerFromUrl(url: String?): HlsContainerKind {
            if (url.isNullOrBlank()) return HlsContainerKind.UNKNOWN
            val path = url.substringBefore('#').substringBefore('?')
            val lastSegment = path.substringAfterLast('/').lowercase(Locale.US)
            return when {
                lastSegment.endsWith(".ts") ||
                    lastSegment.endsWith(".m2ts") ||
                    lastSegment.endsWith(".mts") -> HlsContainerKind.MPEG_TS

                lastSegment.endsWith(".mp4") ||
                    lastSegment.endsWith(".m4s") ||
                    lastSegment.endsWith(".cmfv") ||
                    lastSegment.endsWith(".cmfa") ||
                    lastSegment.endsWith(".cmfm") ||
                    lastSegment.endsWith(".m4v") ||
                    lastSegment.endsWith(".m4a") ||
                    lastSegment.endsWith(".m4f") ||
                    lastSegment.endsWith(".mp4s") -> HlsContainerKind.FMP4

                else -> HlsContainerKind.UNKNOWN
            }
        }

        internal fun adjudicateSegmentContainer(
            segmentUrl: String?,
            initMapUrl: String?,
            initBytes: ByteArray? = null,
            mediaChunks: List<ByteArray>? = null,
            mediaChunkLengths: IntArray? = null,
            mediaTotalBytes: Int = 0,
            hasInitMap: Boolean = !initMapUrl.isNullOrEmpty()
        ): HlsContainerAdjudication {
            val initByteKind = sniffContainerFromBytes(initBytes)
            val mediaByteKind = if (mediaChunks != null && mediaChunkLengths != null && mediaTotalBytes > 0) {
                sniffContainerFromChunks(mediaChunks, mediaChunkLengths, mediaTotalBytes)
            } else {
                HlsContainerKind.UNKNOWN
            }
            if (initByteKind != HlsContainerKind.UNKNOWN &&
                mediaByteKind != HlsContainerKind.UNKNOWN &&
                initByteKind != mediaByteKind
            ) {
                return HlsContainerAdjudication(
                    kind = HlsContainerKind.UNKNOWN,
                    hasInitMediaConflict = true,
                    initByteKind = initByteKind,
                    mediaByteKind = mediaByteKind
                )
            }
            val resolvedKind = when {
                mediaByteKind != HlsContainerKind.UNKNOWN -> mediaByteKind
                initByteKind != HlsContainerKind.UNKNOWN -> initByteKind
                // Per RFC 8216 §4.3.2.5, fragmented MP4 in HLS requires #EXT-X-MAP. Without an
                // #EXT-X-MAP declaration (and absent explicit ISO BMFF box bytes), treat the segment
                // as MPEG-TS rather than misclassifying synthetic .m4s test fixtures without init maps.
                !hasInitMap -> HlsContainerKind.MPEG_TS
                else -> {
                    val segUrlKind = classifyContainerFromUrl(segmentUrl)
                    val initUrlKind = classifyContainerFromUrl(initMapUrl)
                    when {
                        segUrlKind == HlsContainerKind.FMP4 || initUrlKind == HlsContainerKind.FMP4 ->
                            HlsContainerKind.FMP4
                        segUrlKind == HlsContainerKind.MPEG_TS || initUrlKind == HlsContainerKind.MPEG_TS ->
                            HlsContainerKind.MPEG_TS
                        else -> HlsContainerKind.FMP4
                    }
                }
            }
            return HlsContainerAdjudication(
                kind = resolvedKind,
                hasInitMediaConflict = false,
                initByteKind = initByteKind,
                mediaByteKind = mediaByteKind
            )
        }

        internal fun classifySegmentContainer(
            segmentUrl: String?,
            initMapUrl: String?,
            initBytes: ByteArray? = null,
            mediaChunks: List<ByteArray>? = null,
            mediaChunkLengths: IntArray? = null,
            mediaTotalBytes: Int = 0,
            hasInitMap: Boolean = !initMapUrl.isNullOrEmpty()
        ): HlsContainerKind = adjudicateSegmentContainer(
            segmentUrl = segmentUrl,
            initMapUrl = initMapUrl,
            initBytes = initBytes,
            mediaChunks = mediaChunks,
            mediaChunkLengths = mediaChunkLengths,
            mediaTotalBytes = mediaTotalBytes,
            hasInitMap = hasInitMap
        ).kind

        internal fun classifySegmentContainerUrlOnlyOrNull(
            segmentUrl: String?,
            initMapUrl: String?,
            hasInitMap: Boolean,
            hasDownloadableInitMap: Boolean = hasInitMap
        ): Boolean? {
            if (!hasInitMap) {
                return false
            }
            val segUrlKind = classifyContainerFromUrl(segmentUrl)
            val initUrlKind = classifyContainerFromUrl(initMapUrl)
            return when {
                segUrlKind == HlsContainerKind.FMP4 || initUrlKind == HlsContainerKind.FMP4 -> true
                segUrlKind == HlsContainerKind.MPEG_TS || initUrlKind == HlsContainerKind.MPEG_TS -> false
                !hasDownloadableInitMap -> true
                else -> null
            }
        }

        internal fun classifyPlaylistContainerOrNull(
            media: HlsPlaylistParser.HlsParsedPlaylist.Media,
            firstSegmentOverride: HlsPlaylistParser.HlsMediaSegment? = null
        ): Boolean? {
            val firstSeg = firstSegmentOverride?.takeUnless { it.isGap } ?: media.segments.firstOrNull { !it.isGap }
            if (firstSeg != null) {
                val initMap = firstSeg.initMap
                val hasInitMap = initMap != null || firstSeg.hasUnresolvedInitMap
                val canProbe = initMap != null && !initMap.hasInvalidByteRange && !firstSeg.hasInvalidByteRange
                return classifySegmentContainerUrlOnlyOrNull(
                    segmentUrl = firstSeg.url,
                    initMapUrl = initMap?.url,
                    hasInitMap = hasInitMap,
                    hasDownloadableInitMap = canProbe
                )
            }
            val firstPart = media.partSegments.firstOrNull { !it.isPreloadHint && !it.isGap }
            if (firstPart != null) {
                val initMap = firstPart.initMap
                val hasInitMap = initMap != null || firstPart.hasUnresolvedInitMap
                val canProbe = initMap != null && !initMap.hasInvalidByteRange && !firstPart.hasInvalidByteRange
                return classifySegmentContainerUrlOnlyOrNull(
                    segmentUrl = firstPart.url,
                    initMapUrl = initMap?.url,
                    hasInitMap = hasInitMap,
                    hasDownloadableInitMap = canProbe
                )
            }
            val latestInit = media.latestInitMap
            if (latestInit != null) {
                return classifySegmentContainerUrlOnlyOrNull(
                    segmentUrl = null,
                    initMapUrl = latestInit.url,
                    hasInitMap = true,
                    hasDownloadableInitMap = !latestInit.hasInvalidByteRange
                )
            }
            return media.hasUnresolvedInitMap
        }

        internal fun classifyPlaylistUsesFmp4(
            media: HlsPlaylistParser.HlsParsedPlaylist.Media,
            firstSegmentOverride: HlsPlaylistParser.HlsMediaSegment? = null
        ): Boolean = classifyPlaylistContainerOrNull(media, firstSegmentOverride) ?: true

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

        internal fun buildRevisionedScopeKey(scopeKey: String, scopeRevision: Long): String =
            if (scopeKey.isNotEmpty() && scopeRevision > 0L) "$scopeKey#rev:$scopeRevision" else scopeKey

        internal fun buildSegmentRecoveryKey(
            dedupKey: String,
            sourceScopeKey: String,
            sourceScopeRevision: Long,
            sequenceNumber: Long?,
            partIndex: Int?
        ): String? {
            if (dedupKey.isEmpty()) return null
            val revScope = buildRevisionedScopeKey(sourceScopeKey, sourceScopeRevision)
            val sb = StringBuilder(dedupKey.length + revScope.length + 32)
            sb.append("seg:").append(dedupKey)
            if (sequenceNumber != null && revScope.isNotEmpty()) {
                sb.append("|seq:").append(revScope).append('#').append(sequenceNumber)
            } else if (revScope.isNotEmpty()) {
                sb.append("|scope:").append(revScope)
            }
            if (partIndex != null) {
                sb.append("|part:").append(partIndex)
            }
            return sb.toString()
        }

        internal fun buildTapSourceScopeKey(sourceGeneration: Long, mediaPlaylistUrl: String): String {
            val normalized = HlsPlaylistParser.normalizePlaylistScopeUrl(mediaPlaylistUrl)
            return if (normalized.isNotEmpty()) {
                "gen:$sourceGeneration:$normalized"
            } else {
                "gen:$sourceGeneration"
            }
        }

        internal fun buildScopedInitMapCacheKey(
            sourceScopeKey: String,
            sourceScopeRevision: Long,
            rawCacheKey: String
        ): String {
            if (rawCacheKey.isEmpty()) return ""
            return when {
                sourceScopeKey.isNotEmpty() && sourceScopeRevision > 0L ->
                    "$sourceScopeKey#rev:$sourceScopeRevision|$rawCacheKey"
                sourceScopeRevision > 0L ->
                    "rev:$sourceScopeRevision|$rawCacheKey"
                sourceScopeKey.isNotEmpty() ->
                    "$sourceScopeKey|$rawCacheKey"
                else -> rawCacheKey
            }
        }

        internal fun isWholeSegmentPartTakeover(
            a: RegisteredMediaSegment,
            b: RegisteredMediaSegment,
            partsCountForSeq: Int
        ): Boolean {
            if (partsCountForSeq != 1) return false
            if (a.sourceScopeKey != b.sourceScopeKey ||
                a.sequenceNumber != b.sequenceNumber ||
                a.byteRange != b.byteRange ||
                a.initMap?.cacheKey != b.initMap?.cacheKey ||
                a.hasInvalidByteRange ||
                b.hasInvalidByteRange
            ) {
                return false
            }
            val oneFullOneSolePart = (a.partIndex == null && b.partIndex == 0) ||
                (a.partIndex == 0 && b.partIndex == null)
            if (!oneFullOneSolePart) return false
            if (a.durationSec <= 0.0 || b.durationSec <= 0.0) return false
            return abs(a.durationSec - b.durationSec) <= PUBLISHED_PART_DURATION_EPSILON_SEC
        }

        internal fun extractPublishedSegmentPartSpecs(
            media: HlsPlaylistParser.HlsParsedPlaylist.Media,
            sourceScopeKey: String,
            sourceScopeRevision: Long = 0L,
            preferMedia3CompatUrls: Boolean = false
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
                if (seg.hasInvalidByteRange || seg.hasUnresolvedInitMap || seg.initMap?.hasInvalidByteRange == true) continue
                val parts = partsBySeq[seg.sequenceNumber] ?: continue
                if (parts.isEmpty()) continue
                val sorted = if (parts.size > 1) parts.sortedBy { it.partIndex } else parts
                var contiguous = true
                var sumDur = 0.0
                val expectedKeys = ArrayList<String>(sorted.size)
                for (i in sorted.indices) {
                    val p = sorted[i]
                    if (p.partIndex != i ||
                        p.isGap ||
                        p.hasInvalidByteRange ||
                        p.hasUnresolvedInitMap ||
                        p.initMap?.hasInvalidByteRange == true
                    ) {
                        contiguous = false
                        break
                    }
                    val effectivePartUrl = if (preferMedia3CompatUrls) (p.media3CompatUrl ?: p.url) else p.url
                    val partKey = HlsPlaylistParser.normalizeSegmentDedupKey(
                        rawUrl = effectivePartUrl,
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
    private var activeCaptureToken: HlsStreamTapHub.InFlightCaptureToken? = null
    private var openedAtPlaylistSeq: Long = -1L
    private var activeScopeRevision: Long = 0L
    private var openedPlaylistOrder: Long = 0L
    private var openedAtMasterGeneration: Long = 0L
    private var openedAsRefreshForActiveVariant: Boolean = false
    private var openedAtVideoSelectionOrder: Long = 0L
    private var openedWhileActiveVideoUsedAudio: Boolean = false
    private var probeUnregisteredDropReason: String? = null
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
        val masterGenAtOpenStart = hub.currentMasterGeneration
        val openCapture = if (!isPartialTailResume &&
            sourceGeneration == hub.currentSourceGeneration
        ) {
            hub.beginInFlightCapture(sourceGeneration, reqUrl, byteRange)
        } else {
            null
        }
        val preOpen = openCapture?.preOpen
        val captureToken = openCapture?.token
        activeCaptureToken = captureToken
        val openStartPlaylistSeq = preOpen?.openStartPlaylistSeq ?: -1L
        openedAtPlaylistSeq = openStartPlaylistSeq
        val isPlaylistOrSniffCandidate = !isPartialTailResume &&
            byteRange == null &&
            dataSpec.position == 0L &&
            specLength == C.LENGTH_UNSET.toLong() &&
            !hasKnownMediaSegmentExtension(reqUrl, reqUrl) &&
            !hasSubtitleOrKeyExtension(reqUrl)
        val playlistOpenContext = if ((isPlaylistOrSniffCandidate || preOpen?.isExternalAudio == true) &&
            sourceGeneration == hub.currentSourceGeneration
        ) {
            hub.capturePlaylistOpenContext(sourceGeneration, reqUrl, byteRange)
        } else {
            HlsStreamTapHub.PlaylistOpenContext(
                openOrder = 0L,
                openedAsSameActiveVariantRefresh = false,
                openedAtVideoSelectionOrder = 0L,
                openedWhileActiveVideoUsedAudio = false
            )
        }
        val playlistOrderAtOpenStart = playlistOpenContext.openOrder
        val openStartScopeRevision = preOpen?.sourceScopeRevision?.takeIf { it > 0L } ?: scopeRevisionAtOpenStart
        val openStartMasterGeneration = preOpen?.masterGeneration ?: masterGenAtOpenStart

        val openedLength = try {
            delegate.open(dataSpec)
        } catch (t: Throwable) {
            val taintedReason = releaseActiveCaptureTokenAndReadInvalidation()
            val isNonCancelFailure = t is IOException || (t is Exception && t !is CancellationException)
            if (isNonCancelFailure &&
                !isPartialTailResume &&
                sourceGeneration == hub.currentSourceGeneration &&
                hub.activeListener != null &&
                !hub.hasIncompatibleExternalAudio
            ) {
                val matched = preOpen
                if (matched != null && !matched.isExternalAudio) {
                    val initSeg = matched.initSegment
                    val mediaSeg = matched.mediaSegment
                    val detail = t.localizedMessage?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                    if (taintedReason != null) {
                        val taintedScopeRev = initSeg?.sourceScopeRevision?.takeIf { it > 0L }
                            ?: mediaSeg?.sourceScopeRevision?.takeIf { it > 0L }
                            ?: openStartScopeRevision
                        if (!hub.isPlaybackStoppingOrSwitching(sourceGeneration, taintedScopeRev)) {
                            hub.onMediaSegmentDropped(
                                sourceGeneration = sourceGeneration,
                                reason = taintedReason,
                                sourceScopeRevision = taintedScopeRev
                            )
                        }
                    } else if (initSeg != null) {
                        val openedScopeRev = initSeg.sourceScopeRevision.takeIf { it > 0L }
                            ?: openStartScopeRevision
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
                            ?: openStartScopeRevision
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
                    } else {
                        val preOpenUnrecoverable = matched.blockedDropReason ?: matched.conflictDropReason
                        if (preOpenUnrecoverable != null &&
                            !hub.isPlaybackStoppingOrSwitching(sourceGeneration, openStartScopeRevision)
                        ) {
                            hub.onMediaSegmentDropped(
                                sourceGeneration = sourceGeneration,
                                reason = preOpenUnrecoverable,
                                sourceScopeRevision = openStartScopeRevision
                            )
                        }
                    }
                }
            }
            throw t
        }
        try {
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
        activeScopeRevision = openStartScopeRevision
        openedPlaylistOrder = playlistOrderAtOpenStart
        openedAtMasterGeneration = openStartMasterGeneration
        openedAsRefreshForActiveVariant = playlistOpenContext.openedAsSameActiveVariantRefresh
        openedAtVideoSelectionOrder = playlistOpenContext.openedAtVideoSelectionOrder
        openedWhileActiveVideoUsedAudio = playlistOpenContext.openedWhileActiveVideoUsedAudio

        if (hub.hasRedirectRoleConflict(
                requestUrl = reqUrl,
                resolvedUrl = resUrl,
                byteRange = byteRange,
                pinnedInit = preOpen?.initSegment,
                pinnedMedia = preOpen?.mediaSegment
            )
        ) {
            mode = CaptureMode.PASS_THROUGH
            val pinnedInit = preOpen?.initSegment
            val pinnedMedia = preOpen?.mediaSegment
            if (pinnedInit != null) {
                val pinnedScopeRev = pinnedInit.sourceScopeRevision.takeIf { it > 0L } ?: openStartScopeRevision
                if (!hub.isPlaybackStoppingOrSwitching(sourceGeneration, pinnedScopeRev)) {
                    emitKeyedDropIfEligible(
                        captureMode = CaptureMode.INIT_SEGMENT,
                        initSeg = pinnedInit,
                        mediaSeg = null,
                        reqUrl = reqUrl,
                        resUrl = reqUrl,
                        range = pinnedInit.byteRange ?: byteRange,
                        scopeRevision = pinnedScopeRev,
                        displayReason = "共享 HLS 分片重定向至冲突资源，已跳过异常响应"
                    )
                }
            } else if (pinnedMedia != null) {
                val pinnedScopeRev = pinnedMedia.sourceScopeRevision.takeIf { it > 0L } ?: openStartScopeRevision
                if (!hub.isPlaybackStoppingOrSwitching(sourceGeneration, pinnedScopeRev)) {
                    emitKeyedDropIfEligible(
                        captureMode = CaptureMode.MEDIA_SEGMENT,
                        initSeg = null,
                        mediaSeg = pinnedMedia,
                        reqUrl = reqUrl,
                        resUrl = reqUrl,
                        range = pinnedMedia.byteRange ?: byteRange,
                        scopeRevision = pinnedScopeRev,
                        displayReason = "共享 HLS 分片重定向至冲突资源，已跳过异常响应"
                    )
                }
            }
            return openedLength
        }

        val headers = runCatching { delegate.responseHeaders }.getOrDefault(emptyMap())

        // 1. Always-on #EXT-X-MAP initialization segment interception (checked before media segments
        //    so byte-ranged init maps sharing the same .mp4 URI as media segments are classified as init maps).
        //    Pin pre-open match so an in-flight open() can NEVER be rebound to a newer rendition!
        //    Check confirmed external audio BEFORE any host-ignoring path+query init/media lookup so a
        //    cross-host redirect to external audio can NEVER be misclassified as a video init or segment.
        val isConfirmedExternalAudio = preOpen?.isExternalAudio == true ||
            hub.isConfirmedExternalAudioResource(reqUrl, resUrl, byteRange)
        if (!isConfirmedExternalAudio && preOpen?.initSegment != null) {
            val preInitScopeRev = preOpen.initSegment.sourceScopeRevision.takeIf { it > 0L }
                ?: openStartScopeRevision
            if (preInitScopeRev > 0L && preInitScopeRev < hub.currentSourceScopeRevision) {
                // Init request belongs to a superseded rendition -> pass through silently.
                mode = CaptureMode.PASS_THROUGH
                return openedLength
            }
        }
        val postOpenInitResolution = if (!isConfirmedExternalAudio) {
            hub.resolveAndBindPostOpenInit(
                requestUrl = reqUrl,
                resolvedUrl = resUrl,
                byteRange = byteRange,
                preOpen = preOpen,
                openStartScopeRevision = openStartScopeRevision,
                openStartPlaylistSeq = openStartPlaylistSeq,
                captureToken = captureToken
            )
        } else {
            HlsStreamTapHub.PostOpenInitResolution()
        }
        val initConflictReason = postOpenInitResolution.conflictDropReason
        if (initConflictReason != null) {
            val conflictRev = preOpen?.initSegment?.sourceScopeRevision?.takeIf { it > 0L }
                ?: preOpen?.mediaSegment?.sourceScopeRevision?.takeIf { it > 0L }
                ?: openStartScopeRevision
            if (hub.activeListener != null &&
                !hub.hasIncompatibleExternalAudio &&
                !hub.isPlaybackStoppingOrSwitching(sourceGeneration, conflictRev)
            ) {
                hub.onMediaSegmentDropped(
                    sourceGeneration = sourceGeneration,
                    reason = initConflictReason,
                    sourceScopeRevision = conflictRev
                )
            }
            mode = CaptureMode.PASS_THROUGH
            return openedLength
        }
        val matchedInit = postOpenInitResolution.initSegment
        if (matchedInit != null) {
            activeScopeRevision = matchedInit.sourceScopeRevision.takeIf { it > 0L } ?: openStartScopeRevision
            if (activeScopeRevision > 0L && activeScopeRevision < hub.currentSourceScopeRevision) {
                // Init request belongs to a superseded rendition -> pass through silently.
                mode = CaptureMode.PASS_THROUGH
                return openedLength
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
        //    NEVER allow fuzzy host-ignoring path+query findMediaSegment() to suppress external audio!
        if (isConfirmedExternalAudio) {
            hub.onExternalAudioResourceOpened(
                sourceGeneration = sourceGeneration,
                requestUrl = reqUrl,
                resolvedUrl = resUrl,
                openedAtScopeRevision = activeScopeRevision,
                playlistOpenOrder = openedPlaylistOrder,
                byteRange = byteRange,
                openedAtMasterGeneration = openedAtMasterGeneration,
                openedWhileActiveVideoUsedAudio = openedWhileActiveVideoUsedAudio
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
            val postOpenMediaResolution = hub.resolveAndBindPostOpenMedia(
                requestUrl = reqUrl,
                resolvedUrl = resUrl,
                byteRange = byteRange,
                preOpen = preOpen,
                openStartScopeRevision = openStartScopeRevision,
                openStartPlaylistSeq = openStartPlaylistSeq,
                captureToken = captureToken
            )
            val blockedOrConflictReason = postOpenMediaResolution.blockedOrConflictReason
            if (blockedOrConflictReason != null) {
                val blockedRevision = preOpen?.mediaSegment?.sourceScopeRevision?.takeIf { it > 0L }
                    ?: openStartScopeRevision
                if (!hub.isPlaybackStoppingOrSwitching(sourceGeneration, blockedRevision)) {
                    hub.onMediaSegmentDropped(
                        sourceGeneration = sourceGeneration,
                        reason = blockedOrConflictReason,
                        sourceScopeRevision = blockedRevision
                    )
                }
                mode = CaptureMode.PASS_THROUGH
                return openedLength
            }
            val matchedMedia = postOpenMediaResolution.mediaSegment
            activeScopeRevision = matchedMedia?.sourceScopeRevision?.takeIf { it > 0L } ?: openStartScopeRevision
            val isSupersededScope = (activeScopeRevision > 0L && activeScopeRevision < hub.currentSourceScopeRevision) ||
                (openStartScopeRevision == 0L && hub.currentSourceScopeRevision > 0L && matchedMedia == null)
            val isUnregisteredInKnownScope = matchedMedia == null &&
                (hub.currentScopeHasUnverifiedDeltaSkip ||
                    (hub.playlistKnown &&
                        (hub.currentScopeHasRegisteredMedia ||
                            hub.currentScopeHasUnresolvedPlaylistVariables ||
                            hub.currentScopeHasUnresolvedInitMap)))
            if (isSupersededScope || isUnregisteredInKnownScope) {
                val scopeDropReason = if (isUnregisteredInKnownScope && !isSupersededScope) {
                    hub.unresolvedScopeDropReasonOrNull()
                } else {
                    null
                }
                val couldBeExtensionlessPlaylist = matchedMedia == null &&
                    byteRange == null &&
                    dataSpec.position == 0L &&
                    specLength == C.LENGTH_UNSET.toLong() &&
                    (delegate !is HttpDataSource || delegate.responseCode == 200) &&
                    !hasKnownMediaSegmentExtension(reqUrl, resUrl)
                if (couldBeExtensionlessPlaylist) {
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
                        probeUnregisteredDropReason = scopeDropReason
                        mode = CaptureMode.PROBE_EXTM3U_PREFIX
                    }
                } else {
                    if (scopeDropReason != null &&
                        !hub.isPlaybackStoppingOrSwitching(sourceGeneration, activeScopeRevision)
                    ) {
                        hub.onMediaSegmentDropped(
                            sourceGeneration = sourceGeneration,
                            reason = scopeDropReason,
                            sourceScopeRevision = activeScopeRevision
                        )
                    }
                    mode = CaptureMode.PASS_THROUGH
                }
                return openedLength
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
                range = expectedMediaRange,
                scopeRevision = activeScopeRevision,
                fallbackScopeKey = hub.currentSourceScopeKey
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
            preOpen?.mediaSegment != null ||
            hub.isRegisteredMediaSegment(reqUrl, resUrl, null, maxScopeRevision = openStartScopeRevision)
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
        } finally {
            if (mode != CaptureMode.INIT_SEGMENT && mode != CaptureMode.MEDIA_SEGMENT) {
                releaseActiveCaptureToken()
            }
        }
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
            val taintedReason = releaseActiveCaptureTokenAndReadInvalidation()
            abortCapture()
            if (t is IOException &&
                !hub.isPlaybackStoppingOrSwitching(sourceGeneration, failedScopeRevision)
            ) {
                if (taintedReason != null &&
                    (failedMode == CaptureMode.INIT_SEGMENT || failedMode == CaptureMode.MEDIA_SEGMENT)
                ) {
                    hub.onMediaSegmentDropped(
                        sourceGeneration = sourceGeneration,
                        reason = taintedReason,
                        sourceScopeRevision = failedScopeRevision
                    )
                } else {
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

        // If rendition was superseded mid-read during INIT_SEGMENT or MEDIA_SEGMENT capture
        // (and we don't need playlist prefix check), immediately drop staged slabs to avoid
        // buffering dead bytes from an obsolete rendition.
        if ((mode == CaptureMode.INIT_SEGMENT || (mode == CaptureMode.MEDIA_SEGMENT && !checkMediaForExtM3uPrefix)) &&
            activeScopeRevision > 0L &&
            activeScopeRevision < hub.currentSourceScopeRevision
        ) {
            abortCapture()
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
                        releaseActiveCaptureToken()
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
            val taintedReason = releaseActiveCaptureTokenAndReadInvalidation()
            if (taintedReason != null) {
                hub.onMediaSegmentDropped(
                    sourceGeneration = sourceGeneration,
                    reason = taintedReason,
                    sourceScopeRevision = activeScopeRevision
                )
            } else {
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
            range = range,
            scopeRevision = scopeRevision,
            fallbackScopeKey = hub.currentSourceScopeKey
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
                    val dropReason = probeUnregisteredDropReason
                    if (dropReason != null &&
                        !hub.isPlaybackStoppingOrSwitching(sourceGeneration, activeScopeRevision)
                    ) {
                        hub.onMediaSegmentDropped(
                            sourceGeneration = sourceGeneration,
                            reason = dropReason,
                            sourceScopeRevision = activeScopeRevision
                        )
                    }
                    probeUnregisteredDropReason = null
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
                val dropReason = probeUnregisteredDropReason
                if (dropReason != null &&
                    !hub.isPlaybackStoppingOrSwitching(sourceGeneration, activeScopeRevision)
                ) {
                    hub.onMediaSegmentDropped(
                        sourceGeneration = sourceGeneration,
                        reason = dropReason,
                        sourceScopeRevision = activeScopeRevision
                    )
                }
                probeUnregisteredDropReason = null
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
            if (mode == CaptureMode.PROBE_EXTM3U_PREFIX) {
                val dropReason = probeUnregisteredDropReason
                if (dropReason != null &&
                    !hub.isPlaybackStoppingOrSwitching(sourceGeneration, activeScopeRevision)
                ) {
                    hub.onMediaSegmentDropped(
                        sourceGeneration = sourceGeneration,
                        reason = dropReason,
                        sourceScopeRevision = activeScopeRevision
                    )
                }
                return
            }
            if (totalStagedBytes <= 0) {
                val taintedReason = releaseActiveCaptureTokenAndReadInvalidation()
                if (taintedReason != null &&
                    (mode == CaptureMode.INIT_SEGMENT || mode == CaptureMode.MEDIA_SEGMENT) &&
                    !hub.isPlaybackStoppingOrSwitching(sourceGeneration, activeScopeRevision)
                ) {
                    hub.onMediaSegmentDropped(
                        sourceGeneration = sourceGeneration,
                        reason = taintedReason,
                        sourceScopeRevision = activeScopeRevision
                    )
                    return
                }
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
                val taintedReason = releaseActiveCaptureTokenAndReadInvalidation()
                if (taintedReason != null &&
                    (mode == CaptureMode.INIT_SEGMENT || mode == CaptureMode.MEDIA_SEGMENT) &&
                    !hub.isPlaybackStoppingOrSwitching(sourceGeneration, activeScopeRevision)
                ) {
                    hub.onMediaSegmentDropped(
                        sourceGeneration = sourceGeneration,
                        reason = taintedReason,
                        sourceScopeRevision = activeScopeRevision
                    )
                    return
                }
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
                        playlistOpenOrder = openedPlaylistOrder,
                        openedAtMasterGeneration = openedAtMasterGeneration,
                        openedAsRefreshForActiveVariant = openedAsRefreshForActiveVariant,
                        openedAtVideoSelectionOrder = openedAtVideoSelectionOrder,
                        openedWhileActiveVideoUsedAudio = openedWhileActiveVideoUsedAudio
                    )
                }

                CaptureMode.INIT_SEGMENT -> {
                    val initSeg = activeInitSegment ?: return
                    val bytes = flattenSlabs()
                    hub.onInitSegmentLoaded(
                        sourceGeneration = sourceGeneration,
                        initSegment = initSeg,
                        bytes = bytes,
                        sourceScopeRevision = activeScopeRevision,
                        requestUrl = requestUrl,
                        resolvedUrl = resolvedUrl,
                        openStartPlaylistSeq = openedAtPlaylistSeq,
                        captureToken = activeCaptureToken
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
                                playlistOpenOrder = openedPlaylistOrder,
                                openedAtMasterGeneration = openedAtMasterGeneration,
                                openedAsRefreshForActiveVariant = openedAsRefreshForActiveVariant,
                                openedAtVideoSelectionOrder = openedAtVideoSelectionOrder,
                                openedWhileActiveVideoUsedAudio = openedWhileActiveVideoUsedAudio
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
                        openedScopeRevision = activeScopeRevision,
                        openStartPlaylistSeq = openedAtPlaylistSeq,
                        captureToken = activeCaptureToken
                    )
                }

                CaptureMode.PASS_THROUGH -> Unit

                CaptureMode.PROBE_EXTM3U_PREFIX -> {
                    val dropReason = probeUnregisteredDropReason
                    if (dropReason != null &&
                        !hub.isPlaybackStoppingOrSwitching(sourceGeneration, activeScopeRevision)
                    ) {
                        hub.onMediaSegmentDropped(
                            sourceGeneration = sourceGeneration,
                            reason = dropReason,
                            sourceScopeRevision = activeScopeRevision
                        )
                    }
                }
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

    private fun releaseActiveCaptureToken() {
        val token = activeCaptureToken ?: return
        activeCaptureToken = null
        hub.releaseInFlightCapture(token)
    }

    private fun releaseActiveCaptureTokenAndReadInvalidation(): String? {
        val token = activeCaptureToken ?: return null
        activeCaptureToken = null
        return hub.releaseInFlightCaptureAndReadInvalidation(token)
    }

    private fun abortCapture() {
        releaseActiveCaptureToken()
        clearSlabs()
        prefixLen = 0
        activeInitSegment = null
        activeMediaSegment = null
        openedAtPlaylistSeq = -1L
        activeScopeRevision = 0L
        openedPlaylistOrder = 0L
        openedAtMasterGeneration = 0L
        openedAsRefreshForActiveVariant = false
        openedAtVideoSelectionOrder = 0L
        openedWhileActiveVideoUsedAudio = false
        probeUnregisteredDropReason = null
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
            range: HlsTapByteRange?,
            scopeRevision: Long = 0L,
            fallbackScopeKey: String = ""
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
                    val scope = mediaSeg?.sourceScopeKey?.takeIf { it.isNotEmpty() } ?: fallbackScopeKey
                    val rev = mediaSeg?.sourceScopeRevision?.takeIf { it > 0L } ?: scopeRevision
                    HlsStreamTapHub.buildSegmentRecoveryKey(
                        dedupKey = dedupKey,
                        sourceScopeKey = scope,
                        sourceScopeRevision = rev,
                        sequenceNumber = mediaSeg?.sequenceNumber,
                        partIndex = mediaSeg?.partIndex
                    )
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
