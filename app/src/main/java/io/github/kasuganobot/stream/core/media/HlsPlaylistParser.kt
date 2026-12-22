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
        val isValid: Boolean
            get() = offset >= 0L && length > 0L && offset <= Long.MAX_VALUE - (length - 1L)

        val httpRangeHeader: String
            get() = "bytes=$offset-${offset + (length - 1L)}"
    }

    data class HlsInitSegment(
        val url: String,
        val byteRange: HlsByteRange? = null,
        val hasInvalidByteRange: Boolean = false
    ) {
        val cacheKey: String
            get() = if (byteRange != null) "$url#${byteRange.offset}:${byteRange.length}" else url
    }

    data class HlsMediaSegment(
        val sequenceNumber: Long,
        val url: String,
        val durationSec: Double,
        val initMap: HlsInitSegment? = null,
        val byteRange: HlsByteRange? = null,
        val hasInvalidByteRange: Boolean = false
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
        val byteRange: HlsByteRange? = null,
        val hasInvalidByteRange: Boolean = false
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
                val audioGroup = variant.audioGroupId?.trim()?.takeIf { it.isNotEmpty() } ?: return emptySet()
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
                val audioGroup = variant.audioGroupId?.trim()?.takeIf { it.isNotEmpty() } ?: return false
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
                    // RFC 8216 §4.2: GROUP-ID / AUDIO quoted-string identifiers are case-sensitive.
                    if (!rawUri.isNullOrEmpty()) {
                        audioGroupUris.getOrPut(groupId) { LinkedHashSet() }
                            .add(resolveUrl(baseUrl, rawUri))
                    } else {
                        // RFC 8216 §4.3.4.2.1: omitting URI on EXT-X-MEDIA:TYPE=AUDIO declares
                        // that this audio rendition is muxed directly inside the variant's segments.
                        audioGroupHasMuxed[groupId] = true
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
            val audioGroup = variant.audioGroupId?.trim()?.takeIf { it.isNotEmpty() } ?: continue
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
        var pendingByteRangeInvalid = false
        var nextAutoByteRangeOffset: Long? = null
        var nextPartByteRangeOffset: Long? = null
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
                        val hasByteRangeAttr = attrs.containsKey("BYTERANGE")
                        val mapRange = if (hasByteRangeAttr) {
                            // RFC 8216 §4.3.2.5: if @offset is omitted on EXT-X-MAP, sub-range starts at 0.
                            parseByteRangeSpec(attrs["BYTERANGE"].orEmpty(), defaultOffset = 0L)
                        } else {
                            null
                        }
                        val mapInvalidRange = hasByteRangeAttr && mapRange == null
                        currentInitMap = HlsInitSegment(
                            url = resolvedMapUrl,
                            byteRange = mapRange,
                            hasInvalidByteRange = mapInvalidRange
                        )
                    }
                }

                line.startsWith("#EXT-X-PART:", ignoreCase = true) -> {
                    val attrs = parseAttributeList(line.substringAfter(':'))
                    val rawUri = attrs["URI"]
                    if (!rawUri.isNullOrBlank()) {
                        val dur = attrs["DURATION"]?.trim()?.toDoubleOrNull()?.coerceAtLeast(0.0) ?: 0.5
                        val indep = attrs["INDEPENDENT"].equals("YES", ignoreCase = true)
                        val hasByteRangeAttr = attrs.containsKey("BYTERANGE")
                        val partRange: HlsByteRange?
                        val partInvalidRange: Boolean
                        if (hasByteRangeAttr) {
                            val parsed = parseByteRangeSpec(attrs["BYTERANGE"].orEmpty(), nextPartByteRangeOffset)
                            if (parsed != null) {
                                partRange = parsed
                                partInvalidRange = false
                                nextPartByteRangeOffset = if (parsed.offset <= Long.MAX_VALUE - parsed.length) {
                                    parsed.offset + parsed.length
                                } else {
                                    null
                                }
                            } else {
                                partRange = null
                                partInvalidRange = true
                                nextPartByteRangeOffset = null
                            }
                        } else {
                            partRange = null
                            partInvalidRange = false
                            nextPartByteRangeOffset = null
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
                                byteRange = partRange,
                                hasInvalidByteRange = partInvalidRange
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
                        val hasByteRangeLength = attrs.containsKey("BYTERANGE-LENGTH")
                        val byteRangeStart = attrs["BYTERANGE-START"]?.trim()?.let(::parseStrictAsciiDigitsLong)
                            ?: if (hasByteRangeStart) -1L else 0L
                        val byteRangeLength = attrs["BYTERANGE-LENGTH"]?.trim()?.let(::parseStrictAsciiDigitsLong)
                        // Match Media3 HlsPlaylistParser: skip malformed or open-ended byte-ranged
                        // preload hints so they never degrade into range-less requests colliding with
                        // the parent file URI.
                        val validHintRange = (!hasByteRangeStart && !hasByteRangeLength) ||
                            (byteRangeStart >= 0L &&
                                byteRangeLength != null &&
                                byteRangeLength > 0L &&
                                byteRangeStart <= Long.MAX_VALUE - (byteRangeLength - 1L))
                        if (validHintRange) {
                            val hintRange = if (byteRangeLength != null &&
                                byteRangeLength > 0L &&
                                byteRangeStart >= 0L &&
                                byteRangeStart <= Long.MAX_VALUE - (byteRangeLength - 1L)
                            ) {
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

                line.startsWith("#EXT-X-BYTERANGE:", ignoreCase = true) ||
                    line.equals("#EXT-X-BYTERANGE", ignoreCase = true) -> {
                    val spec = if (':' in line) line.substringAfter(':').trim() else ""
                    val parsed = parseByteRangeSpec(spec, nextAutoByteRangeOffset)
                    if (parsed != null) {
                        pendingByteRange = parsed
                        pendingByteRangeInvalid = false
                        nextAutoByteRangeOffset = if (parsed.offset <= Long.MAX_VALUE - parsed.length) {
                            parsed.offset + parsed.length
                        } else {
                            null
                        }
                    } else {
                        pendingByteRange = null
                        pendingByteRangeInvalid = true
                        nextAutoByteRangeOffset = null
                    }
                }

                line.startsWith("#EXTINF:", ignoreCase = true) -> {
                    val rawDur = line.substringAfter(':').substringBefore(',').trim()
                    pendingExtInfDuration = rawDur.toDoubleOrNull()?.coerceAtLeast(0.0) ?: 0.0
                }

                !line.startsWith("#") -> {
                    val dur = pendingExtInfDuration ?: targetDurationSec
                    val seq = mediaSequence + segments.size.toLong()
                    val segInvalidRange = pendingByteRangeInvalid
                    if (pendingByteRange == null) {
                        // A non-ranged or invalid-ranged segment must NOT seed subsequent implicit sub-ranges.
                        nextAutoByteRangeOffset = null
                    }
                    segments.add(
                        HlsMediaSegment(
                            sequenceNumber = seq,
                            url = resolveUrl(baseUrl, line),
                            durationSec = dur,
                            initMap = currentInitMap,
                            byteRange = pendingByteRange,
                            hasInvalidByteRange = segInvalidRange
                        )
                    )
                    pendingExtInfDuration = null
                    pendingByteRange = null
                    pendingByteRangeInvalid = false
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

    private val SEGMENT_ID_QUERY_KEYS = listOf("seq", "segment", "part", "num", "index")
    private val TRANSIENT_LL_HLS_QUERY_KEYS = setOf("_hls_msn", "_hls_part", "_hls_skip")

    /**
     * Strict RFC 9110 §14.4 `Content-Range` validator for single byte-range responses:
     * `bytes <first-pos>-<last-pos>/<complete-length|*>` where every numeric field is strictly
     * `1*DIGIT` (ASCII `'0'..'9'` only — rejects unary `+`/`-`, internal spaces, and `Long` overflow).
     */
    fun validateByteContentRange(
        header: String,
        expectedOffset: Long,
        expectedLength: Long
    ): Boolean {
        if (expectedOffset < 0L || expectedLength <= 0L) return false
        if (expectedOffset > Long.MAX_VALUE - (expectedLength - 1L)) return false
        val expectedEnd = expectedOffset + (expectedLength - 1L)

        val trimmed = header.trim()
        if (trimmed.length < 7) return false
        if (!trimmed.regionMatches(0, "bytes", 0, 5, ignoreCase = true)) return false
        if (trimmed[5] != ' ') return false

        val body = trimmed.substring(6)
        val slashIdx = body.indexOf('/')
        if (slashIdx <= 0 || slashIdx >= body.length - 1) return false
        if (body.indexOf('/', slashIdx + 1) >= 0) return false

        val rangePart = body.substring(0, slashIdx)
        val totalPart = body.substring(slashIdx + 1)
        val dashIdx = rangePart.indexOf('-')
        if (dashIdx <= 0 || dashIdx >= rangePart.length - 1) return false
        if (rangePart.indexOf('-', dashIdx + 1) >= 0) return false

        val start = parseStrictAsciiDigitsLong(rangePart.substring(0, dashIdx)) ?: return false
        val end = parseStrictAsciiDigitsLong(rangePart.substring(dashIdx + 1)) ?: return false
        if (start != expectedOffset || end != expectedEnd) return false

        if (totalPart != "*") {
            val total = parseStrictAsciiDigitsLong(totalPart) ?: return false
            if (total <= end) return false
        }
        return true
    }

    /**
     * Normalizes an HLS Media playlist URL into a stable source-scope identifier by stripping
     * fragments and LL-HLS blocking-reload directive query parameters (`_HLS_msn`, `_HLS_part`,
     * `_HLS_skip`) while preserving scheme, authority, path, and rendition/variant query parameters.
     */
    fun normalizePlaylistScopeUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return ""
        val parsed = trimmed.toHttpUrlOrNull() ?: return trimmed.substringBefore('#')
        val builder = parsed.newBuilder().fragment(null)
        if (parsed.querySize > 0) {
            val kept = ArrayList<Pair<String, String?>>(parsed.querySize)
            for (i in 0 until parsed.querySize) {
                val name = parsed.queryParameterName(i)
                if (name.lowercase(Locale.ROOT) !in TRANSIENT_LL_HLS_QUERY_KEYS) {
                    kept.add(name to parsed.queryParameterValue(i))
                }
            }
            builder.query(null)
            for ((k, v) in kept) {
                builder.addQueryParameter(k, v)
            }
        }
        return builder.build().toString()
    }

    /**
     * Computes the canonical segment/part deduplication key shared between playlist manifest proof
     * extraction and recorder staging/dedup tracking.
     */
    fun normalizeSegmentDedupKey(
        rawUrl: String,
        rangeOffset: Long? = null,
        rangeLength: Long? = null
    ): String {
        val trimmed = rawUrl.trim()
        val parsed = trimmed.toHttpUrlOrNull()
        val basePath = if (parsed != null) {
            val segQueryPart = SEGMENT_ID_QUERY_KEYS.mapNotNull { key ->
                parsed.queryParameter(key)?.takeIf { it.isNotEmpty() }?.let { "$key=$it" }
            }.joinToString("&")
            if (segQueryPart.isNotEmpty()) "${parsed.encodedPath}?$segQueryPart" else parsed.encodedPath
        } else {
            val withoutQuery = trimmed.substringBefore('?').substringBefore('#')
            val schemeEnd = withoutQuery.indexOf("://")
            val pathStart = if (schemeEnd >= 0) withoutQuery.indexOf('/', schemeEnd + 3) else -1
            if (pathStart >= 0) withoutQuery.substring(pathStart) else withoutQuery
        }
        return if (rangeOffset != null && rangeLength != null) {
            "$basePath#$rangeOffset:$rangeLength"
        } else {
            basePath
        }
    }

    internal fun parseStrictAsciiDigitsLong(raw: String): Long? {
        if (raw.isEmpty()) return null
        for (i in raw.indices) {
            if (raw[i] !in '0'..'9') return null
        }
        return raw.toLongOrNull()
    }

    internal fun parseByteRangeSpec(spec: String, defaultOffset: Long?): HlsByteRange? {
        val cleaned = spec.trim().removeSurrounding("\"")
        if (cleaned.isEmpty()) return null
        val atIdx = cleaned.indexOf('@')
        val length: Long
        val offset: Long
        if (atIdx >= 0) {
            val lenStr = cleaned.substring(0, atIdx)
            val offStr = cleaned.substring(atIdx + 1)
            length = parseStrictAsciiDigitsLong(lenStr) ?: return null
            offset = parseStrictAsciiDigitsLong(offStr) ?: return null
        } else {
            length = parseStrictAsciiDigitsLong(cleaned) ?: return null
            offset = defaultOffset ?: return null
        }
        if (length <= 0L || offset < 0L || offset > Long.MAX_VALUE - (length - 1L)) return null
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
