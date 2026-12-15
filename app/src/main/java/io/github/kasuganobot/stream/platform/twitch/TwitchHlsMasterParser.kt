package io.github.kasuganobot.stream.platform.twitch

import io.github.kasuganobot.stream.core.model.StreamQuality
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Uncapped multi-codec HLS Master Playlist parser and variant sorter for Twitch (`/api/v2/channel/hls/`
 * and legacy `/api/channel/hls/`).
 *
 * Supports:
 * - Full `#EXT-X-MEDIA` and `#EXT-X-STREAM-INF` attribute extraction (`BANDWIDTH`, `AVERAGE-BANDWIDTH`,
 *   `RESOLUTION`, `FRAME-RATE`, `CODECS`, `STABLE-VARIANT-ID`, `IVS-NAME`, `IVS-GROUPS`,
 *   `IVS-VARIANT-SOURCE`, `VIDEO`).
 * - Uncapped UHD/QHD/FHD+ resolutions (`3840x2160` 4K, `2560x1440` 2K, `1920x1080`, `1600x900`,
 *   `1280x720`, `852x480`, `640x360`, `284x160`, and arbitrary higher/intermediate tiers).
 * - Multi-codec recognition (`HEVC` `hvc1`/`hev1`, `AVC` `avc1`/`avc3`, `AV1` `av01`).
 * - Dual-Format portrait separation (`IVS-GROUPS="portrait"`, `-portrait` variant IDs, or `width < height`)
 *   and `audio_only` isolation at the tail of the quality list.
 */
object TwitchHlsMasterParser {

    const val AUDIO_ONLY_QUALITY_ID = "audio_only"

    enum class VariantCategory(val sortRank: Int) {
        LANDSCAPE(3),
        PORTRAIT(2),
        AUDIO_ONLY(1)
    }

    /**
     * Hardware-friendly codec tie-breaker at identical `(category, pixelArea, frameRate, isSource)`:
     * `HEVC >= AVC >= AV1`. Higher resolution ALWAYS wins regardless of codec.
     */
    enum class VideoCodec(val hardwarePriority: Int, val idSuffix: String, val labelTag: String?) {
        HEVC(3, "hevc", "HEVC"),
        AVC(2, "h264", null),
        UNKNOWN_VIDEO(2, "video", null),
        AV1(1, "av1", "AV1"),
        NONE(0, "", null)
    }

    data class MediaGroupInfo(
        val type: String,
        val groupId: String,
        val name: String,
        val isDefault: Boolean,
        val isAutoselect: Boolean,
        val uri: String?
    )

    data class ParsedVariant(
        val quality: StreamQuality,
        val url: String,
        val category: VariantCategory,
        val width: Int,
        val height: Int,
        val frameRate: Double,
        val bandwidth: Long,
        val averageBandwidth: Long,
        val codecs: String,
        val videoCodec: VideoCodec,
        val isSource: Boolean,
        val stableVariantId: String,
        val ivsName: String,
        val ivsGroups: String,
        val ivsVariantSource: String,
        val videoGroup: String,
        val mediaName: String
    ) {
        val pixelArea: Long get() = width.toLong() * height.toLong()
        val effectiveBandwidth: Long get() = if (averageBandwidth > 0L) maxOf(bandwidth, averageBandwidth) else bandwidth
    }

    data class MasterParseResult(
        val mediaGroups: Map<String, MediaGroupInfo>,
        val variants: List<ParsedVariant>
    ) {
        val qualities: List<StreamQuality> get() = variants.map { it.quality }

        /**
         * Selects the target variant matching [preferredQualityId].
         *
         * - `audio_only` is ONLY selected when the caller explicitly passes `preferredQualityId == "audio_only"`.
         * - When [preferredQualityId] is null or unmatched, picks the highest-ranked non-audio variant
         *   (falling back to the sole variant only if the playlist literally contains nothing but audio).
         */
        fun selectVariant(preferredQualityId: String?): ParsedVariant? {
            if (variants.isEmpty()) return null
            val requested = preferredQualityId?.trim().orEmpty()
            if (requested.equals(AUDIO_ONLY_QUALITY_ID, ignoreCase = true)) {
                return variants.firstOrNull { it.category == VariantCategory.AUDIO_ONLY }
                    ?: variants.first()
            }

            if (requested.isNotEmpty()) {
                // 1. Exact quality.id match (excluding accidental audio_only since handled above)
                variants.firstOrNull {
                    it.category != VariantCategory.AUDIO_ONLY &&
                        it.quality.id.equals(requested, ignoreCase = true)
                }?.let { return it }

                // 2. Base variant ID / group ID match (picks highest-priority codec for that tier)
                variants.firstOrNull {
                    it.category != VariantCategory.AUDIO_ONLY &&
                        (it.stableVariantId.equals(requested, ignoreCase = true) ||
                            it.ivsName.equals(requested, ignoreCase = true) ||
                            it.videoGroup.equals(requested, ignoreCase = true))
                }?.let { return it }
            }

            return variants.firstOrNull { it.category != VariantCategory.AUDIO_ONLY }
                ?: variants.first()
        }
    }

    private data class RawVariantCandidate(
        val url: String,
        val category: VariantCategory,
        val width: Int,
        val height: Int,
        val frameRate: Double,
        val fpsBucket: Int,
        val bandwidth: Long,
        val averageBandwidth: Long,
        val codecs: String,
        val videoCodec: VideoCodec,
        val isSource: Boolean,
        val stableVariantId: String,
        val ivsName: String,
        val ivsGroups: String,
        val ivsVariantSource: String,
        val videoGroup: String,
        val mediaName: String
    ) {
        val pixelArea: Long get() = width.toLong() * height.toLong()
        val effectiveBandwidth: Long get() = maxOf(bandwidth, averageBandwidth)
    }

    private val TIER_HINT_REGEX = Regex("""(\d{3,4})p(\d{2,3})?""", RegexOption.IGNORE_CASE)

    fun parse(masterM3u8: String, baseUrl: String? = null): MasterParseResult {
        val baseHttpUrl = baseUrl?.toHttpUrlOrNull()
        val lines = masterM3u8.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()

        val videoMediaByGroup = LinkedHashMap<String, MediaGroupInfo>()
        val allMediaByGroup = LinkedHashMap<String, MediaGroupInfo>()

        // Pass 1: collect #EXT-X-MEDIA renditions before resolving #EXT-X-STREAM-INF references
        for (line in lines) {
            if (!line.startsWith("#EXT-X-MEDIA:", ignoreCase = true)) continue
            val attrs = parseAttributeList(line.substringAfter(':'))
            val groupId = attrs["GROUP-ID"].orEmpty().trim()
            if (groupId.isEmpty()) continue
            val type = attrs["TYPE"].orEmpty().trim().uppercase(Locale.ROOT)
            val rawUri = attrs["URI"]?.trim()?.takeIf { it.isNotEmpty() }
            val resolvedUri = rawUri?.let { resolveUri(it, baseHttpUrl) }
            val info = MediaGroupInfo(
                type = type,
                groupId = groupId,
                name = attrs["NAME"].orEmpty().trim(),
                isDefault = attrs["DEFAULT"].equals("YES", ignoreCase = true),
                isAutoselect = attrs["AUTOSELECT"].equals("YES", ignoreCase = true),
                uri = resolvedUri
            )
            if (type == "VIDEO" || !allMediaByGroup.containsKey(groupId)) {
                allMediaByGroup[groupId] = info
            }
            if (type == "VIDEO") {
                videoMediaByGroup[groupId] = info
            }
        }

        // Pass 2: collect #EXT-X-STREAM-INF variants
        val rawCandidates = ArrayList<RawVariantCandidate>()
        val seenUrls = HashSet<String>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (line.startsWith("#EXT-X-STREAM-INF:", ignoreCase = true)) {
                val attrs = parseAttributeList(line.substringAfter(':'))
                var uriIndex = i + 1
                while (uriIndex < lines.size && lines[uriIndex].startsWith("#")) {
                    if (lines[uriIndex].startsWith("#EXT-X-STREAM-INF:", ignoreCase = true)) {
                        break
                    }
                    uriIndex++
                }
                if (uriIndex < lines.size && !lines[uriIndex].startsWith("#")) {
                    val resolvedUrl = resolveUri(lines[uriIndex], baseHttpUrl)
                    if (resolvedUrl.isNotEmpty() && seenUrls.add(resolvedUrl)) {
                        rawCandidates.add(
                            buildRawCandidate(
                                attrs = attrs,
                                url = resolvedUrl,
                                videoMediaByGroup = videoMediaByGroup,
                                allMediaByGroup = allMediaByGroup
                            )
                        )
                    }
                    i = uriIndex + 1
                    continue
                }
            }
            i++
        }

        // Fallback: if an audio_only #EXT-X-MEDIA carried a standalone URI without a matching STREAM-INF
        if (rawCandidates.none { it.category == VariantCategory.AUDIO_ONLY }) {
            val standaloneAudio = allMediaByGroup.values.firstOrNull {
                !it.uri.isNullOrBlank() &&
                    (it.groupId.equals(AUDIO_ONLY_QUALITY_ID, ignoreCase = true) ||
                        it.name.equals("Audio Only", ignoreCase = true))
            }
            if (standaloneAudio?.uri != null && seenUrls.add(standaloneAudio.uri)) {
                rawCandidates.add(
                    RawVariantCandidate(
                        url = standaloneAudio.uri,
                        category = VariantCategory.AUDIO_ONLY,
                        width = 0,
                        height = 0,
                        frameRate = 0.0,
                        fpsBucket = 0,
                        bandwidth = 0L,
                        averageBandwidth = 0L,
                        codecs = "mp4a.40.2",
                        videoCodec = VideoCodec.NONE,
                        isSource = false,
                        stableVariantId = AUDIO_ONLY_QUALITY_ID,
                        ivsName = AUDIO_ONLY_QUALITY_ID,
                        ivsGroups = "",
                        ivsVariantSource = "",
                        videoGroup = standaloneAudio.groupId,
                        mediaName = standaloneAudio.name
                    )
                )
            }
        }

        // Sort strictly descending per specification:
        // 1. Landscape > Portrait > Audio-only
        // 2. Pixel area (width * height) descending (4K > 2K > 1080p > 900p > 720p > 480p > 360p > 160p)
        // 3. Frame rate bucket descending (120 > 60 > 30)
        // 4. isSource (IVS-VARIANT-SOURCE == "source" or VIDEO == "chunked") descending
        // 5. Hardware-friendly codec priority (HEVC >= AVC >= AV1) descending
        // 6. Bandwidth descending
        val sorted = rawCandidates.sortedWith(
            compareByDescending<RawVariantCandidate> { it.category.sortRank }
                .thenByDescending { it.pixelArea }
                .thenByDescending { it.fpsBucket }
                .thenByDescending { if (it.isSource) 1 else 0 }
                .thenByDescending { it.videoCodec.hardwarePriority }
                .thenByDescending { it.effectiveBandwidth }
                .thenByDescending { it.bandwidth }
        )

        val maxLandscapePixelArea = sorted
            .firstOrNull { it.category == VariantCategory.LANDSCAPE }
            ?.pixelArea ?: 0L

        val usedIds = HashSet<String>()
        val baseDisplayNames = sorted.map { candidate ->
            formatBaseDisplayName(candidate, maxLandscapePixelArea)
        }
        val displayNameCounts = baseDisplayNames.groupingBy { it }.eachCount()
        val usedNames = HashSet<String>()

        val total = sorted.size
        val finalized = sorted.mapIndexed { index, candidate ->
            val uniqueId = allocateUniqueQualityId(candidate, usedIds)
            val baseName = baseDisplayNames[index]
            val finalName = disambiguateDisplayName(
                baseName = baseName,
                candidate = candidate,
                duplicateCount = displayNameCounts[baseName] ?: 1,
                usedNames = usedNames
            )
            val kbps = ((candidate.effectiveBandwidth + 500L) / 1000L)
                .coerceIn(0L, Int.MAX_VALUE.toLong())
                .toInt()
            val sortOrder = (total - index) * 10
            ParsedVariant(
                quality = StreamQuality(
                    id = uniqueId,
                    name = finalName,
                    bitrate = kbps,
                    sortOrder = sortOrder
                ),
                url = candidate.url,
                category = candidate.category,
                width = candidate.width,
                height = candidate.height,
                frameRate = candidate.frameRate,
                bandwidth = candidate.bandwidth,
                averageBandwidth = candidate.averageBandwidth,
                codecs = candidate.codecs,
                videoCodec = candidate.videoCodec,
                isSource = candidate.isSource,
                stableVariantId = candidate.stableVariantId,
                ivsName = candidate.ivsName,
                ivsGroups = candidate.ivsGroups,
                ivsVariantSource = candidate.ivsVariantSource,
                videoGroup = candidate.videoGroup,
                mediaName = candidate.mediaName
            )
        }

        return MasterParseResult(
            mediaGroups = allMediaByGroup,
            variants = finalized
        )
    }

    private fun buildRawCandidate(
        attrs: Map<String, String>,
        url: String,
        videoMediaByGroup: Map<String, MediaGroupInfo>,
        allMediaByGroup: Map<String, MediaGroupInfo>
    ): RawVariantCandidate {
        val bandwidth = attrs["BANDWIDTH"]?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        val averageBandwidth = attrs["AVERAGE-BANDWIDTH"]?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        val codecs = attrs["CODECS"].orEmpty().trim()
        val stableVariantId = attrs["STABLE-VARIANT-ID"].orEmpty().trim()
        val ivsName = attrs["IVS-NAME"].orEmpty().trim()
        val ivsGroups = attrs["IVS-GROUPS"].orEmpty().trim()
        val ivsVariantSource = attrs["IVS-VARIANT-SOURCE"].orEmpty().trim()
        val videoGroup = attrs["VIDEO"].orEmpty().trim()

        val mediaInfo = videoMediaByGroup[videoGroup]
            ?: allMediaByGroup[videoGroup]
            ?: allMediaByGroup[stableVariantId]
        val mediaName = mediaInfo?.name.orEmpty().trim()

        val explicitRes = parseResolution(attrs["RESOLUTION"])
        val hintText = sequenceOf(stableVariantId, ivsName, mediaName, videoGroup)
            .firstOrNull { it.isNotBlank() }
            .orEmpty()

        val isExplicitPortrait = isPortraitByMetadata(
            ivsGroups = ivsGroups,
            stableVariantId = stableVariantId,
            ivsName = ivsName,
            videoGroup = videoGroup
        )

        val isExplicitAudioOnly =
            stableVariantId.equals(AUDIO_ONLY_QUALITY_ID, ignoreCase = true) ||
                ivsName.equals(AUDIO_ONLY_QUALITY_ID, ignoreCase = true) ||
                videoGroup.equals(AUDIO_ONLY_QUALITY_ID, ignoreCase = true) ||
                mediaName.equals("Audio Only", ignoreCase = true) ||
                mediaName.equals(AUDIO_ONLY_QUALITY_ID, ignoreCase = true)

        val detectedCodec = detectVideoCodec(codecs, isExplicitAudioOnly, explicitRes != null || !isExplicitAudioOnly)

        val (width, height) = when {
            isExplicitAudioOnly -> 0 to 0
            explicitRes != null -> explicitRes
            else -> inferResolutionFromHint(hintText, isExplicitPortrait) ?: (0 to 0)
        }

        val category = when {
            isExplicitAudioOnly || (width == 0 && height == 0 && detectedCodec == VideoCodec.NONE) ->
                VariantCategory.AUDIO_ONLY
            isExplicitPortrait || (width > 0 && height > 0 && width < height) ->
                VariantCategory.PORTRAIT
            else ->
                VariantCategory.LANDSCAPE
        }

        val rawFps = attrs["FRAME-RATE"]?.toDoubleOrNull()?.takeIf { it > 0.0 }
            ?: inferFrameRateFromHint(hintText)
            ?: 0.0
        val fpsBucket = normalizeFpsBucket(rawFps)

        val isSource = category != VariantCategory.AUDIO_ONLY && (
            ivsVariantSource.equals("source", ignoreCase = true) ||
                videoGroup.equals("chunked", ignoreCase = true) ||
                stableVariantId.equals("chunked", ignoreCase = true) ||
                mediaName.contains("(source)", ignoreCase = true)
            )

        val finalVideoCodec = when {
            category == VariantCategory.AUDIO_ONLY -> VideoCodec.NONE
            detectedCodec == VideoCodec.NONE -> VideoCodec.UNKNOWN_VIDEO
            else -> detectedCodec
        }

        return RawVariantCandidate(
            url = url,
            category = category,
            width = width,
            height = height,
            frameRate = rawFps,
            fpsBucket = fpsBucket,
            bandwidth = bandwidth,
            averageBandwidth = averageBandwidth,
            codecs = codecs,
            videoCodec = finalVideoCodec,
            isSource = isSource,
            stableVariantId = stableVariantId,
            ivsName = ivsName,
            ivsGroups = ivsGroups,
            ivsVariantSource = ivsVariantSource,
            videoGroup = videoGroup,
            mediaName = mediaName
        )
    }

    private fun isPortraitByMetadata(
        ivsGroups: String,
        stableVariantId: String,
        ivsName: String,
        videoGroup: String
    ): Boolean {
        if (ivsGroups.equals("portrait", ignoreCase = true)) return true
        if (ivsGroups.isNotEmpty()) {
            val tokens = ivsGroups.split(',').map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }
            if ("portrait" in tokens && "landscape" !in tokens) return true
        }
        return stableVariantId.contains("portrait", ignoreCase = true) ||
            ivsName.contains("portrait", ignoreCase = true) ||
            videoGroup.contains("portrait", ignoreCase = true)
    }

    internal fun detectVideoCodec(
        codecs: String,
        isExplicitAudioOnly: Boolean = false,
        hasVideoHint: Boolean = true
    ): VideoCodec {
        if (isExplicitAudioOnly) return VideoCodec.NONE
        if (codecs.isBlank()) {
            return if (hasVideoHint) VideoCodec.UNKNOWN_VIDEO else VideoCodec.NONE
        }
        val parts = codecs.split(',').map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }
        for (part in parts) {
            when {
                part.startsWith("hev1") || part.startsWith("hvc1") || part == "hevc" || part == "h265" ->
                    return VideoCodec.HEVC
                part.startsWith("av01") || part == "av1" ->
                    return VideoCodec.AV1
                part.startsWith("avc1") || part.startsWith("avc3") || part == "h264" ->
                    return VideoCodec.AVC
            }
        }
        val onlyAudioCodecs = parts.isNotEmpty() && parts.all {
            it.startsWith("mp4a") || it.startsWith("opus") || it.startsWith("ac-3") || it.startsWith("ec-3") || it.startsWith("flac")
        }
        return if (onlyAudioCodecs) VideoCodec.NONE else VideoCodec.UNKNOWN_VIDEO
    }

    private fun parseResolution(raw: String?): Pair<Int, Int>? {
        if (raw.isNullOrBlank()) return null
        val sep = raw.indexOf('x').takeIf { it > 0 } ?: raw.indexOf('X').takeIf { it > 0 } ?: return null
        val w = raw.substring(0, sep).trim().toIntOrNull() ?: return null
        val h = raw.substring(sep + 1).trim().toIntOrNull() ?: return null
        if (w <= 0 || h <= 0) return null
        return w to h
    }

    private fun inferResolutionFromHint(hint: String, isPortrait: Boolean): Pair<Int, Int>? {
        val match = TIER_HINT_REGEX.find(hint) ?: return null
        val shortSide = match.groupValues[1].toIntOrNull() ?: return null
        val longSide = when (shortSide) {
            2160 -> 3840
            1440 -> 2560
            1080 -> 1920
            900 -> 1600
            720 -> 1280
            480 -> 852
            360 -> 640
            160 -> 284
            else -> (shortSide * 16 + 4) / 9
        }
        return if (isPortrait) shortSide to longSide else longSide to shortSide
    }

    private fun inferFrameRateFromHint(hint: String): Double? {
        val match = TIER_HINT_REGEX.find(hint) ?: return null
        val fps = match.groupValues.getOrNull(2)?.toIntOrNull() ?: return null
        return if (fps > 0) fps.toDouble() else null
    }

    private fun normalizeFpsBucket(fps: Double): Int {
        if (fps <= 0.0) return 0
        return when {
            fps in 119.0..121.0 -> 120_000
            fps in 59.0..61.0 -> 60_000
            fps in 49.0..51.0 -> 50_000
            fps in 29.0..31.0 -> 30_000
            fps in 23.5..25.5 -> (fps.roundToInt() * 1_000)
            else -> (fps * 1_000.0).roundToInt()
        }
    }

    private fun displayFpsInt(fps: Double): Int {
        if (fps <= 0.0) return 0
        return when {
            fps in 119.0..121.0 -> 120
            fps in 59.0..61.0 -> 60
            fps in 49.0..51.0 -> 50
            fps in 29.0..31.0 -> 30
            else -> fps.roundToInt()
        }
    }

    private fun allocateUniqueQualityId(
        candidate: RawVariantCandidate,
        usedIds: MutableSet<String>
    ): String {
        if (candidate.category == VariantCategory.AUDIO_ONLY) {
            if (usedIds.add(AUDIO_ONLY_QUALITY_ID)) return AUDIO_ONLY_QUALITY_ID
            var idx = 2
            while (!usedIds.add("${AUDIO_ONLY_QUALITY_ID}_$idx")) idx++
            return "${AUDIO_ONLY_QUALITY_ID}_$idx"
        }

        val shortSide = minOf(candidate.width, candidate.height)
        val fpsInt = displayFpsInt(candidate.frameRate)
        val fallbackTier = buildString {
            if (shortSide > 0) {
                append(shortSide).append('p')
                if (fpsInt >= 48) append(fpsInt)
            } else {
                append("stream")
            }
            if (candidate.category == VariantCategory.PORTRAIT) {
                append("-portrait")
            }
        }

        val rawBase = candidate.stableVariantId
            .ifBlank { candidate.ivsName }
            .ifBlank { candidate.videoGroup }
            .ifBlank { fallbackTier }
            .trim()
            .lowercase(Locale.ROOT)
            .replace(' ', '_')

        val baseWithPortrait = if (
            candidate.category == VariantCategory.PORTRAIT &&
            !rawBase.contains("portrait")
        ) {
            "$rawBase-portrait"
        } else {
            rawBase
        }

        val preferredId = when (candidate.videoCodec) {
            VideoCodec.HEVC -> if (baseWithPortrait.endsWith("_hevc") || baseWithPortrait.endsWith("-hevc")) {
                baseWithPortrait
            } else {
                "${baseWithPortrait}_hevc"
            }
            VideoCodec.AV1 -> if (baseWithPortrait.endsWith("_av1") || baseWithPortrait.endsWith("-av1")) {
                baseWithPortrait
            } else {
                "${baseWithPortrait}_av1"
            }
            VideoCodec.AVC, VideoCodec.UNKNOWN_VIDEO, VideoCodec.NONE -> baseWithPortrait
        }

        if (usedIds.add(preferredId)) return preferredId

        val codecDisambiguated = if (candidate.videoCodec.idSuffix.isNotEmpty() && !preferredId.endsWith("_${candidate.videoCodec.idSuffix}")) {
            "${preferredId}_${candidate.videoCodec.idSuffix}"
        } else if (!candidate.isSource) {
            "${preferredId}_alt"
        } else {
            "${preferredId}_2"
        }
        if (usedIds.add(codecDisambiguated)) return codecDisambiguated

        var counter = 2
        while (!usedIds.add("${preferredId}_$counter")) {
            counter++
        }
        return "${preferredId}_$counter"
    }

    private fun formatBaseDisplayName(
        candidate: RawVariantCandidate,
        maxLandscapePixelArea: Long
    ): String {
        if (candidate.category == VariantCategory.AUDIO_ONLY) {
            return "仅音频"
        }

        val shortSide = if (candidate.width > 0 && candidate.height > 0) {
            minOf(candidate.width, candidate.height)
        } else {
            0
        }
        val longSide = maxOf(candidate.width, candidate.height)
        val fpsInt = displayFpsInt(candidate.frameRate)

        val resTierLabel = when {
            shortSide >= 2160 || longSide >= 3840 -> {
                if (shortSide > 2160 && shortSide >= 4320) {
                    if (fpsInt >= 48) "8K$fpsInt" else "8K"
                } else {
                    if (fpsInt >= 48) "4K$fpsInt" else "4K"
                }
            }
            shortSide == 1440 || longSide == 2560 -> {
                if (fpsInt >= 48) "2K$fpsInt" else "2K"
            }
            shortSide > 0 -> {
                if (fpsInt >= 48) "${shortSide}p$fpsInt" else "${shortSide}p"
            }
            else -> {
                candidate.mediaName
                    .ifBlank { candidate.ivsName }
                    .ifBlank { candidate.stableVariantId }
                    .ifBlank { candidate.videoGroup }
                    .ifBlank { "高清" }
            }
        }

        // Prefix "原画 " on genuine source landscape renditions (4K / 2K / 1080p+ source or the stream's top source tier),
        // while keeping sub-1080p lower ladders cleanly labeled as "720p60", "480p", "360p", "160p".
        val isOriginalTier = candidate.category == VariantCategory.LANDSCAPE &&
            candidate.isSource &&
            (
                candidate.videoGroup.equals("chunked", ignoreCase = true) ||
                    shortSide >= 1080 ||
                    (maxLandscapePixelArea > 0L && candidate.pixelArea >= maxLandscapePixelArea) ||
                    shortSide == 0
                )

        val prefix = when {
            candidate.category == VariantCategory.PORTRAIT -> "竖屏 "
            isOriginalTier -> "原画 "
            else -> ""
        }

        val codecSuffix = candidate.videoCodec.labelTag?.let { " ($it)" }.orEmpty()
        return "$prefix$resTierLabel$codecSuffix"
    }

    private fun disambiguateDisplayName(
        baseName: String,
        candidate: RawVariantCandidate,
        duplicateCount: Int,
        usedNames: MutableSet<String>
    ): String {
        if (duplicateCount <= 1 && usedNames.add(baseName)) {
            return baseName
        }
        val mbps = candidate.effectiveBandwidth / 1_000_000.0
        val withBitrate = if (mbps >= 0.1) {
            String.format(Locale.US, "%s (%.1fMbps)", baseName, mbps)
        } else {
            baseName
        }
        if (usedNames.add(withBitrate)) return withBitrate

        var idx = 2
        while (!usedNames.add("$baseName #$idx")) idx++
        return "$baseName #$idx"
    }

    private fun resolveUri(rawUri: String, baseHttpUrl: okhttp3.HttpUrl?): String {
        val trimmed = rawUri.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.startsWith("https://", ignoreCase = true) || trimmed.startsWith("http://", ignoreCase = true)) {
            return trimmed
        }
        if (trimmed.startsWith("//")) {
            return "https:$trimmed"
        }
        return baseHttpUrl?.resolve(trimmed)?.toString() ?: trimmed
    }

    /**
     * Zero-regex RFC 8216 HLS attribute-list parser handling quoted strings with embedded commas
     * (e.g. `CODECS="avc1.4D402A,mp4a.40.2"` and `IVS-GROUPS="landscape,portrait"`).
     */
    internal fun parseAttributeList(rawAttributes: String): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        var i = 0
        val len = rawAttributes.length

        while (i < len) {
            while (i < len && (rawAttributes[i].isWhitespace() || rawAttributes[i] == ',')) {
                i++
            }
            if (i >= len) break

            val keyStart = i
            while (i < len && rawAttributes[i] != '=' && rawAttributes[i] != ',') {
                i++
            }
            val key = rawAttributes.substring(keyStart, i).trim().uppercase(Locale.ROOT)
            if (i >= len || rawAttributes[i] != '=') {
                i++
                continue
            }
            i++ // skip '='
            while (i < len && rawAttributes[i].isWhitespace()) {
                i++
            }
            if (i >= len) {
                if (key.isNotEmpty()) result[key] = ""
                break
            }

            val value: String
            if (rawAttributes[i] == '"') {
                i++ // skip opening quote
                val sb = StringBuilder()
                while (i < len) {
                    val ch = rawAttributes[i]
                    if (ch == '\\' && i + 1 < len) {
                        sb.append(rawAttributes[i + 1])
                        i += 2
                    } else if (ch == '"') {
                        i++ // skip closing quote
                        break
                    } else {
                        sb.append(ch)
                        i++
                    }
                }
                value = sb.toString()
                while (i < len && rawAttributes[i] != ',') {
                    i++
                }
            } else {
                val valStart = i
                while (i < len && rawAttributes[i] != ',') {
                    i++
                }
                value = rawAttributes.substring(valStart, i).trim()
            }

            if (key.isNotEmpty()) {
                result[key] = value
            }
        }
        return result
    }
}
