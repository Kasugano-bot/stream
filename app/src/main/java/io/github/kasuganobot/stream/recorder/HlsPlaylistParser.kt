package io.github.kasuganobot.stream.recorder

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

    private val VIDEO_CODEC_TOKENS = listOf(
        "avc", "hev", "hvc", "av01", "vp09", "vp08", "vp9", "dvh1", "dvhe"
    )

    data class HlsVariantStream(
        val url: String,
        val bandwidth: Long,
        val resolution: String? = null,
        val codecs: String? = null,
        val videoGroupId: String? = null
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
            val variants: List<HlsVariantStream>
        ) : HlsParsedPlaylist {
            fun bestVariant(): HlsVariantStream? {
                val pool = variants.filterNot { it.isAudioOnly }.ifEmpty { variants }
                return pool.maxWithOrNull(
                    compareBy<HlsVariantStream> { it.bandwidth }
                        .thenBy { it.pixelCount }
                ) ?: variants.firstOrNull()
            }
        }

        data class Media(
            val baseUrl: String,
            val targetDurationSec: Double,
            val mediaSequence: Long,
            val isEndList: Boolean,
            val segments: List<HlsMediaSegment>
        ) : HlsParsedPlaylist {
            val hasInitMap: Boolean
                get() = segments.any { it.initMap != null }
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
        var pendingAttrs: Map<String, String>? = null

        for (line in lines) {
            if (line.startsWith("#EXT-X-STREAM-INF:", ignoreCase = true)) {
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
                            videoGroupId = attrs["VIDEO"]
                        )
                    )
                    pendingAttrs = null
                }
            }
        }
        return HlsParsedPlaylist.Master(baseUrl = baseUrl, variants = variants)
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

        val segments = ArrayList<HlsMediaSegment>()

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
                }
            }
        }

        return HlsParsedPlaylist.Media(
            baseUrl = baseUrl,
            targetDurationSec = targetDurationSec,
            mediaSequence = mediaSequence,
            isEndList = isEndList,
            segments = segments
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
    internal fun parseAttributeList(raw: String): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        var i = 0
        val n = raw.length
        while (i < n) {
            while (i < n && (raw[i] == ',' || raw[i].isWhitespace())) i++
            if (i >= n) break

            val eqIdx = raw.indexOf('=', startIndex = i)
            if (eqIdx < 0) break
            val key = raw.substring(i, eqIdx).trim().uppercase()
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
