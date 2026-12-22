package io.github.kasuganobot.stream.core.media

import java.util.Locale
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Pure-Kotlin RFC 8216 HLS playlist parser & relative segment / `EXT-X-MAP` resolver
 * supporting both Multivariant (Master) playlists and live sliding-window Media playlists
 * (MPEG-TS `.ts` as well as fragmented MP4 `#EXT-X-MAP` `.m4s`/`.mp4`).
 */
object HlsPlaylistParser {

    data class HlsByteRange(
        val length: Long,
        val offset: Long
    ) {
        val httpRangeHeader: String
            get() = "bytes=$offset-${offset + length - 1}"
    }

    data class HlsInitSegment(
        val url: String,
        val byteRange: HlsByteRange? = null
    ) {
        val cacheKey: String
            get() = if (byteRange != null) "$url#${byteRange.offset}:${byteRange.length}" else url
    }

    data class HlsMediaSegment(
        val sequenceNumber: Long,
        val url: String,
        val durationSec: Double,
        val initMap: HlsInitSegment? = null,
        val byteRange: HlsByteRange? = null
    )

    /**
     * Apple Low-Latency HLS (`#EXT-X-PART` / `#EXT-X-PRELOAD-HINT:TYPE=PART`) partial segment
     * belonging to [parentSequenceNumber] at zero-based [partIndex].
     */
    data class HlsPartSegment(
        val parentSequenceNumber: Long,
        val partIndex: Int,
        val url: String,
        val durationSec: Double,
        val independent: Boolean = false,
        val isPreloadHint: Boolean = false,
        val initMap: HlsInitSegment? = null,
        val byteRange: HlsByteRange? = null
    )

    private val VIDEO_CODEC_TOKENS = listOf(
        "avc", "hev", "hvc", "av01", "vp09", "vp08", "vp9", "dvh1", "dvhe"
    )

    data class HlsVariantStream(
        val url: String,
        val bandwidth: Long,
        val resolution: String? = null,
        val codecs: String? = null,
        val videoGroupId: String? = null,
        val audioGroupId: String? = null
    ) {
        val hasVideoCodec: Boolean
            get() {
                val c = codecs?.lowercase(Locale.US)?.trim().orEmpty()
                if (c.isEmpty()) return false
                return VIDEO_CODEC_TOKENS.any { token -> c.contains(token) }
            }

        val pixelCount: Long
            get() {
                val res = resolution?.trim().orEmpty()
                val xIdx = res.indexOf('x', ignoreCase = true)
                if (xIdx <= 0 || xIdx >= res.length - 1) return 0L
                val w = res.substring(0, xIdx).trim().toLongOrNull() ?: return 0L
                val h = res.substring(xIdx + 1).trim().toLongOrNull() ?: return 0L
                return if (w > 0L && h > 0L) w * h else 0L
            }

        val isAudioOnly: Boolean
            get() {
                if (pixelCount > 0L) return false
                val trimmedRes = resolution?.trim().orEmpty()
                if (trimmedRes.isNotEmpty() && !trimmedRes.equals("0x0", ignoreCase = true)) return false
                if (hasVideoCodec) return false
                if (!codecs.isNullOrBlank()) return true
                if (videoGroupId.equals("audio_only", ignoreCase = true)) return true
                return false
            }
    }

    sealed interface HlsParsedPlaylist {
        data class Master(
            val baseUrl: String,
            val variants: List<HlsVariantStream>,
            val externalAudioUrls: Set<String> = emptySet(),
            val audioGroupExternalUrls: Map<String, Set<String>> = emptyMap(),
            val audioGroupHasMuxedRendition: Map<String, Boolean> = emptyMap()
        ) : HlsParsedPlaylist {
            val hasExternalDemuxedAudio: Boolean
                get() = if (variants.isNotEmpty()) {
                    variants.any { hasExternalDemuxedAudioFor(it) }
                } else {
                    externalAudioUrls.isNotEmpty()
                }

            fun externalAudioUrlsFor(variant: HlsVariantStream): Set<String> {
                if (variant.isAudioOnly) return emptySet()
                val audioGroup = variant.audioGroupId?.trim()?.lowercase(Locale.US) ?: return emptySet()
                val groupUrls = audioGroupExternalUrls[audioGroup] ?: return emptySet()
                val result = LinkedHashSet<String>()
                for (audioUrl in groupUrls) {
                    if (!audioUrl.equals(variant.url, ignoreCase = true)) {
                        result.add(audioUrl)
                    }
                }
                return result
            }

            fun hasExternalDemuxedAudioFor(variant: HlsVariantStream): Boolean {
                if (variant.isAudioOnly) return false
                val audioGroup = variant.audioGroupId?.trim()?.lowercase(Locale.US) ?: return false
                if (audioGroupHasMuxedRendition[audioGroup] == true) return false
                return externalAudioUrlsFor(variant).isNotEmpty()
            }

            fun bestVariant(): HlsVariantStream? {
                val pool = variants.filterNot { it.isAudioOnly }.ifEmpty { variants }
                return pool.maxWithOrNull(
                    compareBy<HlsVariantStream> { it.bandwidth }
                        .thenBy { it.pixelCount }
                ) ?: variants.firstOrNull()
            }

            /**
             * Picks the highest-bandwidth non-audio-only variant that does NOT depend on an external
             * `#EXT-X-MEDIA:TYPE=AUDIO` URI. If the master playlist contains only audio-only variants
             * (pure audio radio stream), falls back to the highest-bandwidth audio variant. Returns
             * `null` when video variants exist but every single one requires external demuxed audio.
             */
            fun bestMuxedVariant(): HlsVariantStream? {
                val videoVariants = variants.filterNot { it.isAudioOnly }
                if (videoVariants.isEmpty()) {
                    return variants.maxWithOrNull(
                        compareBy<HlsVariantStream> { it.bandwidth }
                            .thenBy { it.pixelCount }
                    )
                }
                val muxedVideo = videoVariants.filterNot { hasExternalDemuxedAudioFor(it) }
                return muxedVideo.maxWithOrNull(
                    compareBy<HlsVariantStream> { it.bandwidth }
                        .thenBy { it.pixelCount }
                )
            }
        }

        data class Media(
            val baseUrl: String,
            val targetDurationSec: Double,
            val mediaSequence: Long,
            val isEndList: Boolean,
            val segments: List<HlsMediaSegment>,
            val partSegments: List<HlsPartSegment> = emptyList(),
            val latestInitMap: HlsInitSegment? = segments.lastOrNull { it.initMap != null }?.initMap
                ?: partSegments.lastOrNull { it.initMap != null }?.initMap
        ) : HlsParsedPlaylist {
            val hasInitMap: Boolean
                get() = latestInitMap != null || segments.any { it.initMap != null } || partSegments.any { it.initMap != null }
        }
    }

    fun parse(playlistText: String, baseUrl: String): HlsParsedPlaylist {
        val lines = playlistText
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()

        val isMaster = lines.any { it.startsWith("#EXT-X-STREAM-INF:", ignoreCase = true) }
        return if (isMaster) {
            parseMaster(lines, baseUrl)
        } else {
            parseMedia(lines, baseUrl)
        }
    }

    private fun parseMaster(lines: List<String>, baseUrl: String): HlsParsedPlaylist.Master {
        val variants = ArrayList<HlsVariantStream>()
        val audioGroupUris = LinkedHashMap<String, MutableSet<String>>()
        val audioGroupHasMuxed = LinkedHashMap<String, Boolean>()
        var pendingAttrs: Map<String, String>? = null

        for (line in lines) {
            if (line.startsWith("#EXT-X-MEDIA:", ignoreCase = true)) {
                val mediaAttrs = parseAttributeList(line.substringAfter(':'))
                val type = mediaAttrs["TYPE"]?.trim()
                val groupId = mediaAttrs["GROUP-ID"]?.trim()
                val rawUri = mediaAttrs["URI"]?.trim()
                if (type.equals("AUDIO", ignoreCase = true) && !groupId.isNullOrEmpty()) {
                    val groupKey = groupId.lowercase(Locale.US)
                    if (!rawUri.isNullOrEmpty()) {
                        audioGroupUris.getOrPut(groupKey) { LinkedHashSet() }
                            .add(resolveUrl(baseUrl, rawUri))
                    } else {
                        // RFC 8216 §4.3.4.2.1: omitting URI on EXT-X-MEDIA:TYPE=AUDIO declares
                        // that this audio rendition is muxed directly inside the variant's segments.
                        audioGroupHasMuxed[groupKey] = true
                    }
                }
            } else if (line.startsWith("#EXT-X-STREAM-INF:", ignoreCase = true)) {
                pendingAttrs = parseAttributeList(line.substringAfter(':'))
            } else if (!line.startsWith("#")) {
                val attrs = pendingAttrs
                if (attrs != null) {
                    val bw = attrs["AVERAGE-BANDWIDTH"]?.toLongOrNull()
                        ?: attrs["BANDWIDTH"]?.toLongOrNull()
                        ?: 0L
                    variants.add(
                        HlsVariantStream(
                            url = resolveUrl(baseUrl, line),
                            bandwidth = bw,
                            resolution = attrs["RESOLUTION"],
                            codecs = attrs["CODECS"],
                            videoGroupId = attrs["VIDEO"],
                            audioGroupId = attrs["AUDIO"]
                        )
                    )
                    pendingAttrs = null
                }
            }
        }

        val referencedExternalAudioUrls = LinkedHashSet<String>()
        for (variant in variants) {
            if (variant.isAudioOnly) continue
            val audioGroup = variant.audioGroupId?.trim()?.lowercase(Locale.US) ?: continue
            val groupUrls = audioGroupUris[audioGroup] ?: continue
            for (audioUrl in groupUrls) {
                if (!audioUrl.equals(variant.url, ignoreCase = true)) {
                    referencedExternalAudioUrls.add(audioUrl)
                }
            }
        }

        return HlsParsedPlaylist.Master(
            baseUrl = baseUrl,
            variants = variants,
            externalAudioUrls = referencedExternalAudioUrls,
            audioGroupExternalUrls = audioGroupUris.mapValues { it.value.toSet() },
            audioGroupHasMuxedRendition = audioGroupHasMuxed.toMap()
        )
    }

    private fun parseMedia(lines: List<String>, baseUrl: String): HlsParsedPlaylist.Media {
        var targetDurationSec = 4.0
        var mediaSequence = 0L
        var isEndList = false
        var currentInitMap: HlsInitSegment? = null

        var pendingExtInfDuration: Double? = null
        var pendingByteRange: HlsByteRange? = null
        var nextAutoByteRangeOffset = 0L
        var nextMapByteRangeOffset = 0L
        var nextPartByteRangeOffset = 0L
        var currentPartIndex = 0

        val segments = ArrayList<HlsMediaSegment>()
        val partSegments = ArrayList<HlsPartSegment>()

        for (line in lines) {
            when {
                line.startsWith("#EXT-X-TARGETDURATION:", ignoreCase = true) -> {
                    targetDurationSec = line.substringAfter(':').trim().toDoubleOrNull()
                        ?.coerceAtLeast(0.5) ?: targetDurationSec
                }

                line.startsWith("#EXT-X-MEDIA-SEQUENCE:", ignoreCase = true) -> {
                    mediaSequence = line.substringAfter(':').trim().toLongOrNull() ?: mediaSequence
                }

                line.startsWith("#EXT-X-ENDLIST", ignoreCase = true) -> {
                    isEndList = true
                }

                line.startsWith("#EXT-X-MAP:", ignoreCase = true) -> {
                    val attrs = parseAttributeList(line.substringAfter(':'))
                    val rawUri = attrs["URI"]
                    if (!rawUri.isNullOrBlank()) {
                        val resolvedMapUrl = resolveUrl(baseUrl, rawUri)
                        val mapRange = attrs["BYTERANGE"]?.let { rawRange ->
                            val parsed = parseByteRangeSpec(rawRange, nextMapByteRangeOffset)
                            if (parsed != null) {
                                nextMapByteRangeOffset = parsed.offset + parsed.length
                            }
                            parsed
                        }
                        currentInitMap = HlsInitSegment(url = resolvedMapUrl, byteRange = mapRange)
                    }
                }

                line.startsWith("#EXT-X-PART:", ignoreCase = true) -> {
                    val attrs = parseAttributeList(line.substringAfter(':'))
                    val rawUri = attrs["URI"]
                    if (!rawUri.isNullOrBlank()) {
                        val dur = attrs["DURATION"]?.trim()?.toDoubleOrNull()?.coerceAtLeast(0.0) ?: 0.5
                        val indep = attrs["INDEPENDENT"].equals("YES", ignoreCase = true)
                        val partRange = attrs["BYTERANGE"]?.let { rawRange ->
                            val parsed = parseByteRangeSpec(rawRange, nextPartByteRangeOffset)
                            if (parsed != null) {
                                nextPartByteRangeOffset = parsed.offset + parsed.length
                            }
                            parsed
                        }
                        val parentSeq = mediaSequence + segments.size.toLong()
                        partSegments.add(
                            HlsPartSegment(
                                parentSequenceNumber = parentSeq,
                                partIndex = currentPartIndex,
                                url = resolveUrl(baseUrl, rawUri),
                                durationSec = dur,
                                independent = indep,
                                isPreloadHint = false,
                                initMap = currentInitMap,
                                byteRange = partRange
                            )
                        )
                        currentPartIndex += 1
                    }
                }

                line.startsWith("#EXT-X-PRELOAD-HINT:", ignoreCase = true) -> {
                    val attrs = parseAttributeList(line.substringAfter(':'))
                    val hintType = attrs["TYPE"]?.trim()
                    val rawUri = attrs["URI"]
                    if (hintType.equals("PART", ignoreCase = true) && !rawUri.isNullOrBlank()) {
                        val hasByteRangeStart = attrs.containsKey("BYTERANGE-START")
                        val byteRangeStart = attrs["BYTERANGE-START"]?.trim()?.toLongOrNull() ?: 0L
                        val byteRangeLength = attrs["BYTERANGE-LENGTH"]?.trim()?.toLongOrNull()
                        // Match Media3 HlsPlaylistParser: skip open-ended byte-ranged preload hints
                        // where BYTERANGE-START is specified without a positive BYTERANGE-LENGTH,
                        // preventing an un-ranged key from colliding with the parent file URI.
                        if (!hasByteRangeStart || (byteRangeLength != null && byteRangeLength > 0L)) {
                            val hintRange = if (byteRangeLength != null && byteRangeLength > 0L) {
                                HlsByteRange(length = byteRangeLength, offset = byteRangeStart)
                            } else {
                                null
                            }
                            val parentSeq = mediaSequence + segments.size.toLong()
                            partSegments.add(
                                HlsPartSegment(
                                    parentSequenceNumber = parentSeq,
                                    partIndex = currentPartIndex,
                                    url = resolveUrl(baseUrl, rawUri),
                                    durationSec = 0.0,
                                    independent = attrs["INDEPENDENT"].equals("YES", ignoreCase = true),
                                    isPreloadHint = true,
                                    initMap = currentInitMap,
                                    byteRange = hintRange
                                )
                            )
                            currentPartIndex += 1
                        }
                    }
                }

                line.startsWith("#EXT-X-BYTERANGE:", ignoreCase = true) -> {
                    val spec = line.substringAfter(':').trim()
                    val parsed = parseByteRangeSpec(spec, nextAutoByteRangeOffset)
                    if (parsed != null) {
                        pendingByteRange = parsed
                        nextAutoByteRangeOffset = parsed.offset + parsed.length
                    }
                }

                line.startsWith("#EXTINF:", ignoreCase = true) -> {
                    val rawDur = line.substringAfter(':').substringBefore(',').trim()
                    pendingExtInfDuration = rawDur.toDoubleOrNull()?.coerceAtLeast(0.0) ?: 0.0
                }

                !line.startsWith("#") -> {
                    val dur = pendingExtInfDuration ?: targetDurationSec
                    val seq = mediaSequence + segments.size.toLong()
                    segments.add(
                        HlsMediaSegment(
                            sequenceNumber = seq,
                            url = resolveUrl(baseUrl, line),
                            durationSec = dur,
                            initMap = currentInitMap,
                            byteRange = pendingByteRange
                        )
                    )
                    pendingExtInfDuration = null
                    pendingByteRange = null
                    currentPartIndex = 0
                }
            }
        }

        return HlsParsedPlaylist.Media(
            baseUrl = baseUrl,
            targetDurationSec = targetDurationSec,
            mediaSequence = mediaSequence,
            isEndList = isEndList,
            segments = segments,
            partSegments = partSegments,
            latestInitMap = currentInitMap
                ?: segments.lastOrNull { it.initMap != null }?.initMap
                ?: partSegments.lastOrNull { it.initMap != null }?.initMap
        )
    }

    /**
     * Resolves an HLS relative, root-relative, scheme-relative, or absolute segment/map reference
     * against [baseUrl], preserving query tokens even when CDN queries contain unescaped characters.
     */
    fun resolveUrl(baseUrl: String, reference: String): String {
        val ref = reference.trim()
        if (ref.isEmpty()) return baseUrl
        if (ref.startsWith("http://", ignoreCase = true) || ref.startsWith("https://", ignoreCase = true)) {
            return ref
        }

        val parsedBase = baseUrl.trim().toHttpUrlOrNull()
        if (parsedBase != null) {
            parsedBase.resolve(ref)?.let { return it.toString() }
        }

        // Manual fallback for CDN URLs with non-RFC characters in query strings
        val baseNoQuery = baseUrl.substringBefore('?').substringBefore('#')
        val scheme = baseNoQuery.substringBefore("://", "https")
        if (ref.startsWith("//")) {
            return "$scheme:$ref"
        }
        val authorityEnd = baseNoQuery.indexOf('/', startIndex = scheme.length + 3)
        if (ref.startsWith("/")) {
            val origin = if (authorityEnd > 0) baseNoQuery.substring(0, authorityEnd) else baseNoQuery
            return "$origin$ref"
        }
        val parentDir = baseNoQuery.substringBeforeLast('/', missingDelimiterValue = baseNoQuery)
        return "$parentDir/$ref"
    }

    internal fun parseByteRangeSpec(spec: String, defaultOffset: Long): HlsByteRange? {
        val cleaned = spec.trim().removeSurrounding("\"")
        val lenStr = cleaned.substringBefore('@').trim()
        val length = lenStr.toLongOrNull() ?: return null
        if (length <= 0L) return null
        val offset = if ('@' in cleaned) {
            cleaned.substringAfter('@').trim().toLongOrNull() ?: defaultOffset
        } else {
            defaultOffset
        }
        return HlsByteRange(length = length, offset = offset)
    }

    /**
     * Parses RFC 8216 KEY=VALUE,"QUOTED,VALUE" attribute lists without splitting commas inside quotes.
     */
    fun parseAttributeList(raw: String): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        var i = 0
        val n = raw.length
        while (i < n) {
            while (i < n && (raw[i] == ',' || raw[i].isWhitespace())) i++
            if (i >= n) break

            val eqIdx = raw.indexOf('=', startIndex = i)
            if (eqIdx < 0) break
            val key = raw.substring(i, eqIdx).trim().uppercase(Locale.ROOT)
            i = eqIdx + 1

            if (i < n && raw[i] == '"') {
                i++ // skip opening quote
                val sb = StringBuilder()
                while (i < n && raw[i] != '"') {
                    if (raw[i] == '\\' && i + 1 < n) {
                        i++
                    }
                    sb.append(raw[i])
                    i++
                }
                if (i < n && raw[i] == '"') i++
                result[key] = sb.toString()
            } else {
                val commaIdx = raw.indexOf(',', startIndex = i)
                val value = if (commaIdx < 0) {
                    val v = raw.substring(i).trim()
                    i = n
                    v
                } else {
                    val v = raw.substring(i, commaIdx).trim()
                    i = commaIdx + 1
                    v
                }
                result[key] = value
            }
        }
        return result
    }
}
